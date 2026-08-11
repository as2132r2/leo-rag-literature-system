package com.yizhaoqi.smartpai.controller;

import com.yizhaoqi.smartpai.service.HybridSearchService;
import com.yizhaoqi.smartpai.utils.LogUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import com.yizhaoqi.smartpai.entity.SearchResult;

import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.Collections;
import java.util.OptionalDouble;

// 提供混合检索接口
@RestController
@RequestMapping("/api/v1/search")
public class SearchController {

    private static final Logger logger = LoggerFactory.getLogger(SearchController.class);

    @Autowired
    private HybridSearchService hybridSearchService;

    @Autowired
    private com.yizhaoqi.smartpai.service.ElasticsearchService elasticsearchService;

    /**
     * 混合检索接口
     * 
     * URL: /api/v1/search/hybrid
     * Method: GET
     * Parameters:
     *   - query: 搜索查询字符串（必需）
     *   - topK: 返回结果数量（可选，默认10）
     * 
     * 示例: /api/v1/search/hybrid?query=人工智能的发展&topK=10
     * 
     * Response:
     * [
     *   {
     *     "fileMd5": "abc123...",
     *     "chunkId": 1,
     *     "textContent": "人工智能是未来科技发展的核心方向。",
     *     "score": 0.92,
     *     "userId": "user123",
     *     "orgTag": "TECH_DEPT",
     *     "isPublic": true
     *   }
     * ]
     */
    @GetMapping("/hybrid")
    public Map<String, Object> hybridSearch(@RequestParam String query,
                                            @RequestParam(defaultValue = "10") int topK,
                                            @RequestAttribute(value = "userId", required = false) String userId,
                                            @RequestAttribute(value = "role", required = false) String role) {
        LogUtils.PerformanceMonitor monitor = LogUtils.startPerformanceMonitor("HYBRID_SEARCH");
        try {
            LogUtils.logBusiness("HYBRID_SEARCH", userId != null ? userId : "anonymous",
                    "开始混合检索: query=%s, topK=%d, role=%s", query, topK, role);

            List<SearchResult> results;
            if (userId != null) {
                // 已登录用户：使用带权限过滤的搜索（管理员可以查看所有文件）
                boolean isAdmin = "ADMIN".equals(role);
                results = hybridSearchService.searchWithPermission(query, userId, isAdmin, topK);
            } else {
                // 未登录用户：只返回公开文档
                logger.warn("未登录用户访问搜索接口，仅返回公开文档");
                results = hybridSearchService.searchPublicOnly(query, topK);
            }

            LogUtils.logUserOperation(userId != null ? userId : "anonymous", "HYBRID_SEARCH", 
                    "search_query", "SUCCESS");
            LogUtils.logBusiness("HYBRID_SEARCH", userId != null ? userId : "anonymous", 
                    "混合检索完成: 返回结果数量=%d", results.size());
            monitor.end("混合检索成功");

            // 计算总体搜索质量评估
            Map<String, Object> qualityAssessment = calculateSearchQuality(results);

            // 构造统一响应结构
            Map<String, Object> responseBody = new HashMap<>(8);
            responseBody.put("code", 200);
            responseBody.put("message", "success");
            responseBody.put("data", results);
            responseBody.put("quality", qualityAssessment);
            
            return responseBody;
        } catch (Exception e) {
            LogUtils.logBusinessError("HYBRID_SEARCH", userId != null ? userId : "anonymous", 
                    "混合检索失败: query=%s", e, query);
            monitor.end("混合检索失败: " + e.getMessage());
            
            Map<String, Object> errorBody = new HashMap<>(8);
            errorBody.put("code", 500);
            errorBody.put("message", e.getMessage());
            errorBody.put("data", Collections.emptyList());
            errorBody.put("quality", Map.of(
                "overallLevel", "ERROR",
                "overallHint", "搜索服务异常，请稍后重试",
                "averageScore", 0.0,
                "resultCount", 0
            ));
            return errorBody;
        }
    }

    /**
     * 计算搜索结果质量评估
     * @param results 搜索结果列表
     * @return 质量评估信息
     */
    private Map<String, Object> calculateSearchQuality(List<SearchResult> results) {
        Map<String, Object> quality = new HashMap<>(6);
        
        if (results == null || results.isEmpty()) {
            quality.put("overallLevel", "NO_RESULT");
            quality.put("overallHint", "未找到相关文档，建议尝试其他关键词或检查知识库内容");
            quality.put("suggestion", "请尝试：1. 简化关键词 2. 使用同义词 3. 检查知识库是否有相关文档");
            quality.put("averageScore", 0.0);
            quality.put("resultCount", 0);
            quality.put("lowRelevanceCount", 0);
            return quality;
        }

        int resultCount = results.size();
        double averageScore = results.stream()
                .mapToDouble(r -> r.getScore() != null ? r.getScore() : 0.0)
                .average()
                .orElse(0.0);

        long lowRelevanceCount = results.stream()
                .filter(r -> r.getRelevanceLevel() != null && 
                        (r.getRelevanceLevel() == SearchResult.RelevanceLevel.LOW ||
                         r.getRelevanceLevel() == SearchResult.RelevanceLevel.VERY_LOW))
                .count();

        // 评估总体质量等级
        String overallLevel;
        String overallHint;
        String suggestion;

        if (averageScore >= 1.0) {
            overallLevel = "HIGH";
            overallHint = "搜索结果质量优秀，找到多个高度相关的文档";
            suggestion = "";
        } else if (averageScore >= 0.5) {
            overallLevel = "MEDIUM";
            overallHint = "搜索结果有一定相关性，可以参考";
            suggestion = "如果结果不够满意，可以尝试调整关键词或增加更多关键词";
        } else if (averageScore >= 0.2) {
            overallLevel = "LOW";
            overallHint = "搜索结果相关性较低，建议优化搜索词";
            suggestion = "建议：1. 使用更精确的关键词 2. 拆分复杂问题 3. 检查关键词拼写";
        } else {
            overallLevel = "VERY_LOW";
            overallHint = "搜索结果相关性很差，未找到匹配的文档";
            suggestion = "建议：1. 简化查询语句 2. 使用更常见的术语 3. 检查知识库是否有相关主题的文档";
        }

        quality.put("overallLevel", overallLevel);
        quality.put("overallHint", overallHint);
        quality.put("suggestion", suggestion);
        quality.put("averageScore", Math.round(averageScore * 100.0) / 100.0);
        quality.put("resultCount", resultCount);
        quality.put("lowRelevanceCount", lowRelevanceCount);

        return quality;
    }

    @GetMapping("/debug/public-files-count")
    public ResponseEntity<Map<String, Object>> getPublicFilesCount() {
        Map<String, Object> response = new HashMap<>();
        try {
            long totalPublicDocs = elasticsearchService.countPublicDocuments();
            Map<String, Long> userIdDistribution = elasticsearchService.getPublicDocumentsByUserId();
            response.put("code", 200);
            response.put("message", "查询成功");
            response.put("data", Map.of(
                "totalPublicDocuments", totalPublicDocs,
                "userIdDistribution", userIdDistribution
            ));
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            logger.error("查询公开文档数量失败", e);
            response.put("code", 500);
            response.put("message", "查询失败: " + e.getMessage());
            return ResponseEntity.status(500).body(response);
        }
    }
}
