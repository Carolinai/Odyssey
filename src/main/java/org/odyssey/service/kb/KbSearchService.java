package org.odyssey.service.kb;

import org.odyssey.config.OdysseyProperties;
import org.odyssey.service.AiGatewayClient;
import org.odyssey.store.kb.KbDocumentStore;
import org.odyssey.store.kb.KbFolderStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 知识库向量检索服务（AI 知识库 B2 Task 12）：问题 → 嵌入向量 → Qdrant 相似检索
 * → 得分/命中数过滤 → 带文档元信息的命中列表。拒答判定不在本服务（返回空 hits
 * 由调用方决定拒答），保持「检索」与「问答编排」单一职责。
 *
 * <p>口径（Task 12 继承契约）：
 * <ul>
 *   <li>scope 口径：「全部知识库」= 固定标识 {@link #SCOPE_ALL}（"ALL"），检索时转
 *       null 传给 Qdrant（不加 folder 过滤）；普通 folder_id 原样传递；</li>
 *   <li>embed 粒度：单问题单次嵌入（{@link KbEmbeddingService#embed} 传单元素列表）；
 *       AiCallException（如 429 限流）按 2s/4s 退避重试，重试耗尽后原样抛出，
 *       由调用方转 error 语义（不无限重试）；</li>
 *   <li>fileName 由 {@link KbDocumentStore} 按 docId 补齐；scope=ALL 时额外补齐
 *       folderName（{@link KbFolderStore}）；文档/目录已删（查不到）时相应字段为 null，
 *       不阻断其余命中返回；</li>
 *   <li>过滤顺序：先按 minScore 剔除低分命中，再按 minHits 判定不足 → 返回空 hits。</li>
 * </ul>
 *
 * <p>依赖全部经打桩薄接口注入（Embedder/VectorSearch/DocLookup/FolderLookup），
 * 生产构造包装真实 Bean，测试构造注入桩（模式同 {@link KbEmbeddingService}）。
 */
@Service
public class KbSearchService {

    private static final Logger log = LoggerFactory.getLogger(KbSearchService.class);

    /** 「全部知识库」固定标识（与 KbConversationStore/KbUsageLog 口径一致） */
    public static final String SCOPE_ALL = "ALL";

    /** 嵌入重试次数上限（首次 + 2 次退避重试，2s/4s） */
    private static final int EMBED_MAX_RETRY = 2;

    private final Embedder embedder;
    private final VectorSearch vectorSearch;
    private final DocLookup docLookup;
    private final FolderLookup folderLookup;
    private final OdysseyProperties.Kb config;
    /** 嵌入重试退避基数（毫秒，默认 2000 → 2s/4s）；测试置 0 免等待 */
    private long backoffBaseMs = 2_000;

    /** 嵌入通道打桩接口：包装 {@link KbEmbeddingService#embed} */
    @FunctionalInterface
    public interface Embedder {
        List<float[]> embed(List<String> texts);
    }

    /** 向量检索打桩接口：包装 {@link QdrantClient#search} */
    @FunctionalInterface
    public interface VectorSearch {
        List<QdrantClient.ScoredPoint> search(float[] query, String folderIdOrNull, int topK);
    }

    /** 文档元信息打桩接口：包装 {@link KbDocumentStore#get}（camelCase Map，含 fileName） */
    @FunctionalInterface
    public interface DocLookup {
        Map<String, Object> get(String docId);
    }

    /** 目录元信息打桩接口：包装 {@link KbFolderStore#get}（camelCase Map，含 name） */
    @FunctionalInterface
    public interface FolderLookup {
        Map<String, Object> get(String folderId);
    }

    /** 生产构造：包装真实嵌入/Qdrant/文档与目录存储，检索参数取 odyssey.kb.* 配置 */
    @Autowired
    public KbSearchService(KbEmbeddingService embeddingService, QdrantClient qdrantClient,
                           KbDocumentStore documentStore, KbFolderStore folderStore,
                           OdysseyProperties properties) {
        this(embeddingService::embed, qdrantClient::search, documentStore::get, folderStore::get,
                properties);
    }

    /** 打桩构造（包级私有）：测试注入桩与配置 */
    KbSearchService(Embedder embedder, VectorSearch vectorSearch, DocLookup docLookup,
                    FolderLookup folderLookup, OdysseyProperties properties) {
        this.embedder = embedder;
        this.vectorSearch = vectorSearch;
        this.docLookup = docLookup;
        this.folderLookup = folderLookup;
        this.config = properties.getKb();
    }

    /** 测试注入：退避基数置 0，重试路径不真实等待 */
    void setBackoffBaseMs(long backoffBaseMs) {
        this.backoffBaseMs = backoffBaseMs;
    }

    // ========== 检索 ==========

    /**
     * 检索：问题嵌入 → Qdrant 相似检索 → minScore 过滤 → minHits 判定 → 命中列表。
     *
     * @param question       用户问题（非空）
     * @param scopeFolderId  检索范围：{@link #SCOPE_ALL} = 全部知识库（不过滤 folder），
     *                       其余为 folder_id 原样过滤
     * @return 检索结果；过滤后命中数不足 minHits 时 hits 为空（拒答判定由调用方做）
     * @throws AiGatewayClient.AiCallException 嵌入重试耗尽（调用方转 error 语义）
     * @throws QdrantClient.QdrantException    Qdrant 检索失败（调用方转 error 语义）
     */
    public SearchResult search(String question, String scopeFolderId) {
        if (question == null || question.trim().isEmpty()) {
            throw new IllegalArgumentException("检索问题不能为空");
        }
        // ① 单问题单次嵌入（429 等按 2s/4s 退避重试）
        float[] vector = embedQuestion(question.trim());
        // ② Qdrant 相似检索："ALL" → folder 过滤 null，普通值原样传
        String folderIdOrNull = SCOPE_ALL.equals(scopeFolderId) ? null : scopeFolderId;
        List<QdrantClient.ScoredPoint> points =
                vectorSearch.search(vector, folderIdOrNull, config.getSearch().getTopK());
        // ③ minScore 过滤 + 命中元信息补齐
        boolean allScope = SCOPE_ALL.equals(scopeFolderId);
        List<Hit> hits = new ArrayList<>();
        for (QdrantClient.ScoredPoint p : points) {
            if (p.getScore() < config.getSearch().getMinScore()) {
                continue;
            }
            Map<String, Object> payload = p.getPayload();
            Hit hit = new Hit();
            hit.pointId = p.getId();
            hit.docId = asString(payload.get("doc_id"));
            hit.folderId = asString(payload.get("folder_id"));
            hit.seq = asInt(payload.get("seq"));
            hit.text = asString(payload.get("text"));
            hit.locator = asString(payload.get("locator"));
            hit.score = p.getScore();
            // fileName 由文档存储按 docId 补齐（文档已删查不到则保持 null）
            if (hit.docId != null) {
                Map<String, Object> doc = docLookup.get(hit.docId);
                if (doc != null) {
                    hit.fileName = asString(doc.get("fileName"));
                }
            }
            // 「全部知识库」模式额外补齐 folderName（目录已删则保持 null）
            if (allScope && hit.folderId != null) {
                Map<String, Object> folder = folderLookup.get(hit.folderId);
                if (folder != null) {
                    hit.folderName = asString(folder.get("name"));
                }
            }
            hits.add(hit);
        }
        // ④ 命中数不足 minHits → 空 hits（拒答判定由调用方）
        if (hits.size() < config.getSearch().getMinHits()) {
            log.debug("检索命中不足（{} < minHits={}），返回空命中供调用方拒答",
                    hits.size(), config.getSearch().getMinHits());
            return new SearchResult(new ArrayList<>());
        }
        log.debug("检索完成：scope={}，命中 {} 条", scopeFolderId, hits.size());
        return new SearchResult(hits);
    }

    // ========== 内部 ==========

    /** 单问题嵌入：AiCallException 按 2s/4s 退避重试，耗尽后原样抛出（不无限重试） */
    private float[] embedQuestion(String question) {
        AiGatewayClient.AiCallException last = null;
        for (int attempt = 0; attempt <= EMBED_MAX_RETRY; attempt++) {
            if (attempt > 0) {
                long backoff = backoffBaseMs * (1L << (attempt - 1)); // 2s / 4s
                log.warn("问题嵌入失败（第 {} 次），{} ms 后重试：{}", attempt, backoff,
                        last == null ? "" : last.getMessage());
                sleep(backoff);
            }
            try {
                List<float[]> vectors = embedder.embed(Collections.singletonList(question));
                if (vectors == null || vectors.isEmpty() || vectors.get(0) == null) {
                    throw new AiGatewayClient.AiCallException("问题嵌入响应为空");
                }
                return vectors.get(0);
            } catch (AiGatewayClient.AiCallException e) {
                // 只对调用类异常（限流/网关拒绝等）退避重试；配置类错误直接抛出
                last = e;
            }
        }
        throw last;
    }

    private void sleep(long ms) {
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AiGatewayClient.AiCallException("嵌入重试等待被中断", e);
        }
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static int asInt(Object value) {
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        try {
            return value == null ? 0 : Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // ========== 值对象 ==========

    /** 检索命中：切片向量点 + 文档/目录元信息（引用与提示词组装的统一数据源） */
    public static class Hit {
        /** Qdrant 点 id（UUID） */
        public String pointId;
        /** 切片所属文档 id（payload.doc_id） */
        public String docId;
        /** 切片所属目录 id（payload.folder_id） */
        public String folderId;
        /** 切片序号（payload.seq） */
        public int seq;
        /** 切片正文（payload.text） */
        public String text;
        /** 位置描述（payload.locator，如「第 3 页」） */
        public String locator;
        /** 相似度得分（Cosine，越大越相似） */
        public double score;
        /** 文件名（KbDocumentStore 按 docId 补齐，文档已删为 null） */
        public String fileName;
        /** 目录名（仅 scope=ALL 时补齐，其余场景为 null） */
        public String folderName;
    }

    /** 检索结果：命中列表（空列表 = 供调用方拒答判定） */
    public static class SearchResult {
        private final List<Hit> hits;

        public SearchResult(List<Hit> hits) {
            this.hits = hits == null ? new ArrayList<>() : hits;
        }

        public List<Hit> getHits() {
            return hits;
        }
    }
}
