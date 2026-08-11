package com.yizhaoqi.smartpai.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.entity.EsDocument;
import com.yizhaoqi.smartpai.entity.SearchResult;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.exception.CustomException;
import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.model.FileUpload;
import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import co.elastic.clients.elasticsearch._types.query_dsl.Operator;

import java.util.Collections;
import java.util.List;
import java.util.ArrayList;
import java.util.Set;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 混合搜索服务，结合文本匹配和向量相似度搜索
 * 支持权限过滤，确保用户只能搜索其有权限访问的文档
 */
@Service
public class HybridSearchService {

    private final float BM25_WEIGHT = 0.3f;
    private final float VECTOR_WEIGHT = 0.7f;

    private static final Logger logger = LoggerFactory.getLogger(HybridSearchService.class);

    @Autowired
    private ElasticsearchClient esClient;

    @Autowired
    private EmbeddingClient embeddingClient;

    @Autowired
    private UserService userService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private FileUploadRepository fileUploadRepository;

    /**
     * 使用文本匹配和向量相似度进行混合搜索，支持权限过滤
     * 该方法确保用户只能搜索其有权限访问的文档（自己的文档、公开文档）
     *
     * @param query  查询字符串
     * @param userId 用户ID
     * @param topK   返回结果数量
     * @return 搜索结果列表
     */
    public List<SearchResult> searchWithPermission(String query, String userId, int topK) {
        return searchWithPermission(query, userId, false, topK);
    }

    /**
     * 使用文本匹配和向量相似度进行混合搜索，支持权限过滤
     * 该方法确保用户只能搜索其有权限访问的文档（自己的文档、公开文档）
     * 管理员用户可以查看所有文档
     *
     * @param query   查询字符串
     * @param userId  用户ID
     * @param isAdmin 是否为管理员
     * @param topK    返回结果数量
     * @return 搜索结果列表
     */
    public List<SearchResult> searchWithPermission(String query, String userId, boolean isAdmin, int topK) {
        /**
         * 日志打印
         */
        logger.info("开始带权限搜索，查询: {}, 用户ID: {}, isAdmin: {}", query, userId, isAdmin);

        try {
            // 获取用户的数据库ID用于权限过滤
            String userDbId = getUserDbId(userId);
            logger.info("用户 {} 的数据库ID: {}, 开始执行混合搜索", userId, userDbId);

            // 生成查询向量
            /**
             * 这里传入的是用户输入的文本
             */
            final List<Float> queryVector = embedToVectorList(query);

            // 如果向量生成失败，仅使用文本匹配
            if (queryVector == null) {
                logger.warn("向量生成失败，仅使用文本匹配进行搜索");
                /**
                 * 如果向量为空
                 * 表示ES存储的没有对应的关键词
                 * 使用文本匹配
                 */
                return textOnlySearchWithPermission(query, userDbId, isAdmin, topK);
            }

            /**
             * 这里是生成了向量
             * 就是用户输入已经向量化了
             * 进行KNN搜索
             */
            logger.debug("向量生成成功，开始执行混合搜索 KNN，isAdmin={}", isAdmin);

            SearchResponse<EsDocument> response;
            if (isAdmin) {
                // 管理员可以搜索所有文档
                response = esClient.search(s -> {
                    s.index("knowledge_base");

                    int recallK = topK * 30;
                    s.knn(kn -> kn
                            .field("vector")
                            .queryVector(queryVector)
                            .k(recallK)
                            .numCandidates(recallK)
                    );

                    // 关键词匹配（OR，不强制所有词都匹配）
                    s.query(q -> q.bool(b -> b
                            .should(mst -> mst.match(m -> m.field("textContent").query(query)))
                    ));

                    s.rescore(r -> r
                            .windowSize(recallK)
                            .query(rq -> rq
                                    .queryWeight(0.7d)               // 向量相似度权重
                                    .rescoreQueryWeight(0.3d)        // 关键词匹配权重
                                    .query(rqq -> rqq.match(m -> m
                                            .field("textContent")
                                            .query(query)
                                    ))
                            )
                    );
                    s.size(topK);
                    return s;
                }, EsDocument.class);
            } else {
                response = esClient.search(s -> {
                    s.index("knowledge_base");

                    // 1. KNN 向量召回
                    /**
                     * 这是"懂意思"的搜索。它将用户的提问转成一串数字（向量），在 ES 中寻找含义最接近的内容。
                     */
                    int recallK = topK * 30;
                    s.knn(kn -> kn
                        .field("vector")
                        .queryVector(queryVector)
                        .k(recallK)
                        .numCandidates(recallK)
                    );

                // 2. 混合查询（包含关键词匹配和权限过滤）
                /**
                 * 从海量文档中，找出内容相关且用户有权查看的所有文档。
                 */
                s.query(q -> q.bool(b -> b
                        // A. 关键词匹配（OR，不强制所有词都匹配）
                        .should(mst -> mst.match(m -> m.field("textContent").query(query)))

                        // B. 权限过滤块 - 用户可以访问自己的文档或公开文档
                        .filter(f -> f.bool(bf -> bf
                                // 确保两个 should 条件至少中一个
                                .minimumShouldMatch("1")

                                // 条件1: 匹配本人
                                .should(s1 -> s1.term(t -> t.field("userId").value(userDbId)))

                                // 条件2: 公开文档
                                .should(s2 -> s2.term(t -> t.field("isPublic").value(true)))
                        ))
                ));

                /**
                 * 这一步是RAG 效果好坏的关键。
                 * 前面的 KNN（向量搜索）和 match（关键词搜索）可能召回了几百条文档（recallK），其中有些可能只是偶尔提到了关键词，但不是重点。
                 * Rescore 的作用就是在一个小范围内（比如前 150 条），用更严格的标准重新打分，把真正的“标准答案”顶到最前面。
                 *
                 * 本质就是答案再过滤
                 */
                        // 第二阶段 BM25 rescore
                        s.rescore(r -> r
                                .windowSize(recallK)
                                .query(rq -> rq
                                        .queryWeight(0.7d)               // 向量相似度权重
                                        .rescoreQueryWeight(0.3d)        // 关键词匹配权重
                                        .query(rqq -> rqq.match(m -> m
                                                .field("textContent")
                                                .query(query)
                                        ))
                                )
                        );
                        s.size(topK);
                        return s;
                    }, EsDocument.class);
            }

            logger.debug("Elasticsearch查询执行完成，命中数量: {}, 最大分数: {}", 
                response.hits().total().value(), response.hits().maxScore());


            /**
             * 这个就是给查询道德查询结果
             * 进行结构封装
             * 同时放回
             */
            List<SearchResult> results = response.hits().hits().stream()
                    .map(hit -> {
                        assert hit.source() != null;
                        EsDocument source = hit.source();
                        logger.debug("搜索结果 - 文件: {}, 块: {}, 分数: {}, isPublic: {}, userId: {}, 内容: {}",
                            source.getFileMd5(), source.getChunkId(), hit.score(),
                            source.isPublic(), source.getUserId(),
                            source.getTextContent().substring(0, Math.min(50, source.getTextContent().length())));
                        return new SearchResult(
                                source.getFileMd5(),
                                source.getChunkId(),
                                source.getTextContent(),
                                hit.score(),
                                source.getUserId(),
                                source.getOrgTag(),
                                source.isPublic(),
                                source.getFileName()
                        );
                    })
                    // 安全二次过滤：确保只返回自己的文档或公开文档（管理员除外）
                    .filter(result -> {
                        if (isAdmin) {
                            return true;
                        }
                        boolean hasPermission = userDbId.equals(result.getUserId()) ||
                                (result.getIsPublic() != null && result.getIsPublic());
                        if (!hasPermission) {
                            logger.warn("过滤掉无权限的文档 - fileMd5: {}, userId: {}, isPublic: {}",
                                    result.getFileMd5(), result.getUserId(), result.getIsPublic());
                        }
                        return hasPermission;
                    })
                    .toList();

            Double maxScore = response.hits().maxScore();
            if (maxScore != null && maxScore > 0) {
                results.forEach(result -> result.setMaxScore(maxScore));
            }

            long publicCount = results.stream().filter(r -> r.getIsPublic() != null && r.getIsPublic()).count();
            long ownCount = results.stream().filter(r -> userDbId.equals(r.getUserId())).count();
            logger.info("搜索结果统计 - 总数: {}, 公开文件: {}, 我的文件: {}, 当前用户ID: {}",
                    results.size(), publicCount, ownCount, userDbId);
            logger.debug("返回搜索结果数量: {}", results.size());
            return results;
        } catch (Exception e) {
            /**
             * 异常处理
             */
            logger.error("带权限的搜索失败", e);
            // 发生异常时尝试使用纯文本搜索作为后备方案
            try {
                logger.info("尝试使用纯文本搜索作为后备方案");
                return textOnlySearchWithPermission(query, getUserDbId(userId), isAdmin, topK);
            } catch (Exception fallbackError) {
                logger.error("后备搜索也失败", fallbackError);
                return Collections.emptyList();
            }
        }
    }

    /**
     * 仅使用文本匹配的带权限搜索方法
     */
    private List<SearchResult> textOnlySearchWithPermission(String query, String userDbId, boolean isAdmin, int topK) {
        try {
            /**
             * 开始文本搜索
             */
            logger.debug("开始执行纯文本搜索，用户数据库ID: {}, isAdmin: {}", userDbId, isAdmin);

            SearchResponse<EsDocument> response;
            if (isAdmin) {
                // 管理员可以搜索所有文档
                response = esClient.search(s -> s
                        .index("knowledge_base")
                        .query(q -> q
                                .match(m -> m
                                        .field("textContent")
                                        .query(query)
                                )
                        )
                        .minScore(0.3d)
                        .size(topK),
                        EsDocument.class
                );
            } else {
                // 普通用户只能搜索自己的文档和公开文档
                response = esClient.search(s -> s
                        .index("knowledge_base")
                        .query(q -> q
                                .bool(b -> b
                                        // 匹配内容相关性
                                        /**
                                         * 这里是通过文本进行查询
                                         * 就是es中的模糊查询
                                         */
                                        .must(m -> m
                                                .match(ma -> ma
                                                        .field("textContent")
                                                        .query(query)
                                                )
                                        )
                                        // 权限过滤
                                        /**
                                         * 这个是对查询的内容进行过滤
                                         * 只有自己可以访问的才能进行输出
                                         */
                                        .filter(f -> f
                                                .bool(bf -> bf
                                                        // 【关键修复】确保两个 should 条件至少中一个
                                                        .minimumShouldMatch("1")

                                                        // 条件1: 用户可以访问自己的文档
                                                        .should(s1 -> s1
                                                                .term(t -> t
                                                                        .field("userId")
                                                                        .value(userDbId)
                                                                )
                                                        )
                                                        // 条件2: 用户可以访问公开的文档
                                                        .should(s2 -> s2
                                                                .term(t -> t
                                                                        .field("isPublic")
                                                                        .value(true)
                                                                )
                                                        )
                                                )
                                        )
                                )
                        )
                                /**
                                 * 置信度设置
                                 */
                        .minScore(0.3d)
                        .size(topK),
                        EsDocument.class
                );
            }

            logger.debug("纯文本查询执行完成，命中数量: {}, 最大分数: {}", 
                response.hits().total().value(), response.hits().maxScore());

            /**
             * 这里是处理结果
             * 转为自己的定义的格式
             */
            List<SearchResult> results = response.hits().hits().stream()
                    .map(hit -> {
                        assert hit.source() != null;
                        logger.debug("纯文本搜索结果 - 文件: {}, 块: {}, 分数: {}, 内容: {}", 
                            hit.source().getFileMd5(), hit.source().getChunkId(), hit.score(), 
                            hit.source().getTextContent().substring(0, Math.min(50, hit.source().getTextContent().length())));
                        return new SearchResult(
                                hit.source().getFileMd5(),
                                hit.source().getChunkId(),
                                hit.source().getTextContent(),
                                hit.score(),
                                hit.source().getUserId(),
                                hit.source().getOrgTag(),
                                hit.source().isPublic(),
                                hit.source().getFileName()
                        );
                    })
                    .toList();

            Double maxScore = response.hits().maxScore();
            if (maxScore != null && maxScore > 0) {
                results.forEach(result -> result.setMaxScore(maxScore));
            }

            logger.debug("返回纯文本搜索结果数量: {}", results.size());
            return results;
        } catch (Exception e) {
            logger.error("纯文本搜索失败", e);
            return new ArrayList<>();
        }
    }

    /**
     * 原始搜索方法，不包含权限过滤，保留向后兼容性
     */
    public List<SearchResult> search(String query, int topK) {
        try {
            logger.debug("开始混合检索，查询: {}, topK: {}", query, topK);
            logger.warn("使用了没有权限过滤的搜索方法，建议使用 searchWithPermission 方法");

            // 生成查询向量
            final List<Float> queryVector = embedToVectorList(query);
            
            // 如果向量生成失败，仅使用文本匹配
            if (queryVector == null) {
                logger.warn("向量生成失败，仅使用文本匹配进行搜索");
                return textOnlySearch(query, topK);
            }

            SearchResponse<EsDocument> response = esClient.search(s -> {
                        s.index("knowledge_base");
                        int recallK = topK * 30;
                        s.knn(kn -> kn
                                .field("vector")
                                .queryVector(queryVector)
                                .k(recallK)
                                .numCandidates(recallK)
                        );

                        // 过滤仅保留包含关键词的文本
                        s.query(q -> q.match(m -> m.field("textContent").query(query)));

                        // rescore BM25
                        s.rescore(r -> r
                                .windowSize(recallK)
                                .query(rq -> rq
                                        .queryWeight(0.2d)
                                        .rescoreQueryWeight(1.0d)
                                        .query(rqq -> rqq.match(m -> m
                                                .field("textContent")
                                                .query(query)
                                                .operator(Operator.And)
                                        ))
                                )
                        );
                        s.size(topK);
                        return s;
                    }, EsDocument.class);

            return response.hits().hits().stream()
                    .map(hit -> {
                        assert hit.source() != null;
                        return new SearchResult(
                                hit.source().getFileMd5(),
                                hit.source().getChunkId(),
                                hit.source().getTextContent(),
                                hit.score(),
                                hit.source().getUserId(),
                                hit.source().getOrgTag(),
                                hit.source().isPublic(),
                                hit.source().getFileName()
                        );
                    })
                    .toList();
        } catch (Exception e) {
            logger.error("搜索失败", e);
            // 发生异常时尝试使用纯文本搜索作为后备方案
            try {
                logger.info("尝试使用纯文本搜索作为后备方案");
                return textOnlySearch(query, topK);
            } catch (Exception fallbackError) {
                logger.error("后备搜索也失败", fallbackError);
                throw new RuntimeException("搜索完全失败", fallbackError);
            }
        }
    }

    /**
     * 仅搜索公开文档（未登录用户使用）
     * 
     * @param query 查询字符串
     * @param topK  返回结果数量
     * @return 公开文档的搜索结果列表
     */
    public List<SearchResult> searchPublicOnly(String query, int topK) {
        try {
            logger.debug("开始仅搜索公开文档，查询: {}, topK: {}", query, topK);

            // 生成查询向量
            final List<Float> queryVector = embedToVectorList(query);
            
            // 如果向量生成失败，仅使用文本匹配
            if (queryVector == null) {
                logger.warn("向量生成失败，仅使用文本匹配进行搜索");
                return textOnlySearchPublic(query, topK);
            }

            SearchResponse<EsDocument> response = esClient.search(s -> {
                        s.index("knowledge_base");
                        int recallK = topK * 30;
                        s.knn(kn -> kn
                                .field("vector")
                                .queryVector(queryVector)
                                .k(recallK)
                                .numCandidates(recallK)
                        );

                        // 过滤仅保留公开文档和包含关键词的文本
                        s.query(q -> q.bool(b -> b
                                .must(mst -> mst.match(m -> m.field("textContent").query(query)))
                                .filter(f -> f.term(t -> t.field("isPublic").value(true)))
                        ));

                        // rescore BM25
                        s.rescore(r -> r
                                .windowSize(recallK)
                                .query(rq -> rq
                                        .queryWeight(0.2d)
                                        .rescoreQueryWeight(1.0d)
                                        .query(rqq -> rqq.match(m -> m
                                                .field("textContent")
                                                .query(query)
                                                .operator(Operator.And)
                                        ))
                                )
                        );
                        s.size(topK);
                        return s;
                    }, EsDocument.class);

            return response.hits().hits().stream()
                    .map(hit -> {
                        assert hit.source() != null;
                        return new SearchResult(
                                hit.source().getFileMd5(),
                                hit.source().getChunkId(),
                                hit.source().getTextContent(),
                                hit.score(),
                                hit.source().getUserId(),
                                hit.source().getOrgTag(),
                                hit.source().isPublic(),
                                hit.source().getFileName()
                        );
                    })
                    .toList();
        } catch (Exception e) {
            logger.error("搜索公开文档失败", e);
            // 发生异常时尝试使用纯文本搜索作为后备方案
            try {
                logger.info("尝试使用纯文本搜索作为后备方案");
                return textOnlySearchPublic(query, topK);
            } catch (Exception fallbackError) {
                logger.error("后备搜索也失败", fallbackError);
                throw new RuntimeException("搜索完全失败", fallbackError);
            }
        }
    }

    /**
     * 仅搜索公开文档的纯文本搜索方法（后备方案）
     */
    private List<SearchResult> textOnlySearchPublic(String query, int topK) {
        try {
            logger.debug("开始仅搜索公开文档的纯文本搜索，查询: {}, topK: {}", query, topK);

            SearchResponse<EsDocument> response = esClient.search(s -> {
                        s.index("knowledge_base");

                        // 仅搜索公开文档
                        s.query(q -> q.bool(b -> b
                                .must(mst -> mst.match(m -> m.field("textContent").query(query)))
                                .filter(f -> f.term(t -> t.field("isPublic").value(true)))
                        ));

                        s.size(topK);
                        return s;
                    }, EsDocument.class);

            return response.hits().hits().stream()
                    .map(hit -> {
                        assert hit.source() != null;
                        return new SearchResult(
                                hit.source().getFileMd5(),
                                hit.source().getChunkId(),
                                hit.source().getTextContent(),
                                hit.score(),
                                hit.source().getUserId(),
                                hit.source().getOrgTag(),
                                hit.source().isPublic(),
                                hit.source().getFileName()
                        );
                    })
                    .toList();
        } catch (Exception e) {
            logger.error("纯文本搜索公开文档失败", e);
            return new ArrayList<>();
        }
    }

    /**
     * 仅使用文本匹配的搜索方法
     */
    private List<SearchResult> textOnlySearch(String query, int topK) throws Exception {
        SearchResponse<EsDocument> response = esClient.search(s -> s
                .index("knowledge_base")
                .query(q -> q
                        .match(m -> m
                                .field("textContent")
                                .query(query)
                        )
                )
                .size(topK),
                EsDocument.class
        );

        List<SearchResult> results = response.hits().hits().stream()
                .map(hit -> {
                    assert hit.source() != null;
                    return new SearchResult(
                            hit.source().getFileMd5(),
                            hit.source().getChunkId(),
                            hit.source().getTextContent(),
                            hit.score(),
                            hit.source().getUserId(),
                            hit.source().getOrgTag(),
                            hit.source().isPublic(),
                            hit.source().getFileName()
                    );
                })
                .toList();

        Double maxScore = response.hits().maxScore();
        if (maxScore != null && maxScore > 0) {
            results.forEach(result -> result.setMaxScore(maxScore));
        }
        return results;
    }

    /**
     * 生成查询向量，返回 List<Float>，失败时返回 null
     */
    private List<Float> embedToVectorList(String text) {
        try {
            List<float[]> vecs = embeddingClient.embed(List.of(text));
            if (vecs == null || vecs.isEmpty()) {
                logger.warn("生成的向量为空");
                return null;
            }
            float[] raw = vecs.get(0);
            List<Float> list = new ArrayList<>(raw.length);
            for (float v : raw) {
                list.add(v);
            }
            return list;
        } catch (Exception e) {
            logger.error("生成向量失败", e);
            return null;
        }
    }
    
    /**
     * 获取用户的数据库ID用于权限过滤
     */
    private String getUserDbId(String userId) {
        logger.debug("获取用户数据库ID，用户ID: {}", userId);
        try {
            // 获取用户名
            User user;
            try {
                Long userIdLong = Long.parseLong(userId);
                logger.debug("解析用户ID为Long: {}", userIdLong);
                user = userRepository.findById(userIdLong)
                    .orElseThrow(() -> new CustomException("User not found with ID: " + userId, HttpStatus.NOT_FOUND));
                logger.debug("通过ID找到用户: {}", user.getUsername());
                return userIdLong.toString(); // 如果输入已经是数字ID，直接返回
            } catch (NumberFormatException e) {
                // 如果userId不是数字格式，则假设它就是username
                logger.debug("用户ID不是数字格式，作为用户名查找: {}", userId);
                user = userRepository.findByUsername(userId)
                    .orElseThrow(() -> new CustomException("User not found: " + userId, HttpStatus.NOT_FOUND));
                logger.debug("通过用户名找到用户: {}, ID: {}", user.getUsername(), user.getId());
                return user.getId().toString(); // 返回用户的数据库ID
            }
        } catch (Exception e) {
            logger.error("获取用户数据库ID失败: {}", e.getMessage(), e);
            throw new RuntimeException("获取用户数据库ID失败", e);
        }
    }

    /**
     * 这个代码是将md5进行补充
     * 替换为数据库中的数据
     * @param results
     */
    private void attachFileNames(List<SearchResult> results) {
        if (results == null || results.isEmpty()) {
            logger.debug("Search results empty, skip file name attach");
            return;
        }
        try {
            Set<String> md5Set = results.stream()
                    .map(SearchResult::getFileMd5)
                    .collect(Collectors.toSet());
            logger.info("attachFileNames: {} unique MD5s: {}", md5Set.size(), md5Set);
            
            List<FileUpload> uploads = fileUploadRepository.findByFileMd5In(new java.util.ArrayList<>(md5Set));
            logger.info("attachFileNames: Found {} file upload records in DB", uploads.size());
            
            Map<String, String> md5ToName = uploads.stream()
                    .collect(Collectors.toMap(
                            FileUpload::getFileMd5, 
                            FileUpload::getFileName,
                            (existing, replacement) -> existing));
            
            results.forEach(r -> {
                String fileName = md5ToName.get(r.getFileMd5());
                r.setFileName(fileName);
                logger.info("attachFileNames: MD5={} -> fileName={}", r.getFileMd5(), fileName);
            });
            
            long missingCount = results.stream().filter(r -> r.getFileName() == null).count();
            if (missingCount > 0) {
                logger.warn("attachFileNames: {} results have no matching file name", missingCount);
            }
        } catch (Exception e) {
            logger.error("attachFileNames failed", e);
        }
    }
}
