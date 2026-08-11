package com.yizhaoqi.smartpai.entity;

import lombok.Data;

@Data
public class SearchResult {
    private String fileMd5;    // 文件指纹
    private Integer chunkId;   // 文本分块序号
    private String textContent; // 文本内容
    private Double score;      // 搜索得分
    private String fileName;   // 原始文件名
    private String userId;     // 上传用户ID
    private String orgTag;     // 组织标签
    private Boolean isPublic;  // 是否公开
    private RelevanceLevel relevanceLevel; // 相关性等级
    private String relevanceHint; // 相关性提示语

    public SearchResult(String fileMd5, Integer chunkId, String textContent, Double score) {
        this(fileMd5, chunkId, textContent, score, null, null, false, null);
    }

    public SearchResult(String fileMd5, Integer chunkId, String textContent, Double score, String fileName) {
        this(fileMd5, chunkId, textContent, score, null, null, false, fileName);
    }

    public SearchResult(String fileMd5, Integer chunkId, String textContent, Double score, String userId, String orgTag, boolean isPublic) {
        this(fileMd5, chunkId, textContent, score, userId, orgTag, isPublic, null);
    }

    public SearchResult(String fileMd5, Integer chunkId, String textContent, Double score, String userId, String orgTag, boolean isPublic, String fileName) {
        this.fileMd5 = fileMd5;
        this.chunkId = chunkId;
        this.textContent = textContent;
        this.score = score;
        this.userId = userId;
        this.orgTag = orgTag;
        this.isPublic = isPublic;
        this.fileName = fileName;
        this.relevanceLevel = evaluateRelevance(score);
        this.relevanceHint = generateRelevanceHint(this.relevanceLevel, score);
    }

    /**
     * 设置最大分数（保留接口兼容性）
     */
    public void setMaxScore(Double maxScore) {
        this.relevanceLevel = evaluateRelevance(score);
        this.relevanceHint = generateRelevanceHint(this.relevanceLevel, score);
    }

    /**
     * 评估相关性等级（基于绝对分数）
     * @param score 搜索得分
     * @return 相关性等级
     */
    private RelevanceLevel evaluateRelevance(Double score) {
        if (score == null) return RelevanceLevel.NO_RESULT;
        if (score >= 13.0) return RelevanceLevel.HIGH;
        if (score >= 10.0) return RelevanceLevel.MEDIUM;
        if (score >= 5.0) return RelevanceLevel.LOW;
        return RelevanceLevel.VERY_LOW;
    }

    /**
     * 生成相关性提示语
     * @param level 相关性等级
     * @param score 搜索得分
     * @return 提示语
     */
    private String generateRelevanceHint(RelevanceLevel level, Double score) {
        switch (level) {
            case HIGH:
                return "搜索结果非常相关，放心参考";
            case MEDIUM:
                return "搜索结果有一定相关性，建议仔细阅读";
            case LOW:
                return "搜索结果相关性较低，可能需要调整关键词";
            case VERY_LOW:
                return "搜索结果相关性很差，建议尝试其他关键词或检查知识库";
            case NO_RESULT:
            default:
                return "未找到相关文档";
        }
    }

    /**
     * 相关性等级枚举
     */
    public enum RelevanceLevel {
        HIGH("高", "text-success"),
        MEDIUM("中", "text-warning"),
        LOW("低", "text-danger"),
        VERY_LOW("极差", "text-danger"),
        NO_RESULT("无结果", "text-disabled");

        private final String description;
        private final String styleClass;

        RelevanceLevel(String description, String styleClass) {
            this.description = description;
            this.styleClass = styleClass;
        }

        public String getDescription() {
            return description;
        }

        public String getStyleClass() {
            return styleClass;
        }
    }
}
