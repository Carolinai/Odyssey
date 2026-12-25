package org.odyssey.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 应用配置项。
 */
@ConfigurationProperties(prefix = "odyssey")
public class OdysseyProperties {

    /**
     * 数据根目录：内含 data/（各环境 YAML）与 keys/（RSA 私钥）。
     * 默认 ~/.odyssey，将来可指向部门 git 仓库的本地克隆。
     */
    private String dataDir = System.getProperty("user.home") + "/.odyssey";

    /** 知识库相关配置项（odyssey.kb.*） */
    private final Kb kb = new Kb();

    public String getDataDir() {
        return dataDir;
    }

    public void setDataDir(String dataDir) {
        this.dataDir = dataDir;
    }

    public Kb getKb() {
        return kb;
    }

    /** 知识库配置项 */
    public static class Kb {

        /** 嵌入模型名（odyssey.kb.embedding-model）：知识库向量管道用，与既有工单问答语义检索（3-small）互不影响 */
        private String embeddingModel = "text-embedding-3-large";

        /**
         * 知识库问答生成模型（odyssey.kb.chat-model，默认 gpt-6.3-astra）：
         * 问答走 AI 网关流式通道，独立于全局 aiModel，可按知识库场景单独换模型。
         */
        private String chatModel = "gpt-6.3-astra";

        /** 向量检索参数（odyssey.kb.search.*） */
        private final Search search = new Search();

        /** Qdrant 服务地址（odyssey.kb.qdrant.url）：REST 直调，与 Odyssey 同机 Docker */
        private String qdrantUrl = "http://localhost:6333";

        /** Qdrant collection 名（odyssey.kb.qdrant.collection）：知识库切片向量集合 */
        private String qdrantCollection = "kb_chunks";

        /**
         * 视觉 OCR 低质量阈值：识别文字去空白后少于该字符数 → text 置空返回
         * （由调用方标记低质量），便于联调时调整。
         */
        private int ocrMinChars = 50;

        /**
         * 解析任务时间预算（毫秒，odyssey.kb.parse-timeout-ms，默认 120000 = 2 分钟）：
         * 解析阶段（读文件+提取/OCR）失败且耗时超预算 → 自动重跑一次
         * （PRD EX-07：解析超时自动重试 1 次），仍失败标「解析失败（超时）」。
         */
        private long parseTimeoutMs = 120_000;

        public long getParseTimeoutMs() {
            return parseTimeoutMs;
        }

        public void setParseTimeoutMs(long parseTimeoutMs) {
            this.parseTimeoutMs = parseTimeoutMs;
        }

        public String getEmbeddingModel() {
            return embeddingModel;
        }

        public void setEmbeddingModel(String embeddingModel) {
            this.embeddingModel = embeddingModel;
        }

        public String getQdrantUrl() {
            return qdrantUrl;
        }

        public void setQdrantUrl(String qdrantUrl) {
            this.qdrantUrl = qdrantUrl;
        }

        public String getQdrantCollection() {
            return qdrantCollection;
        }

        public void setQdrantCollection(String qdrantCollection) {
            this.qdrantCollection = qdrantCollection;
        }

        public int getOcrMinChars() {
            return ocrMinChars;
        }

        public void setOcrMinChars(int ocrMinChars) {
            this.ocrMinChars = ocrMinChars;
        }

        public String getChatModel() {
            return chatModel;
        }

        public void setChatModel(String chatModel) {
            this.chatModel = chatModel;
        }

        public Search getSearch() {
            return search;
        }

        /** 向量检索参数：返回条数 / 拒答最少命中数 / 最低相似度得分 */
        public static class Search {

            /** 每次检索返回条数（odyssey.kb.search.top-k，默认 5） */
            private int topK = 5;

            /** 拒答最少命中条数（odyssey.kb.search.min-hits，默认 1）：过滤后命中不足即拒答 */
            private int minHits = 1;

            /** 最低相似度得分（odyssey.kb.search.min-score，默认 0）：低于该得分的命中剔除 */
            private double minScore = 0.0;

            public int getTopK() {
                return topK;
            }

            public void setTopK(int topK) {
                this.topK = topK;
            }

            public int getMinHits() {
                return minHits;
            }

            public void setMinHits(int minHits) {
                this.minHits = minHits;
            }

            public double getMinScore() {
                return minScore;
            }

            public void setMinScore(double minScore) {
                this.minScore = minScore;
            }
        }
    }
}
