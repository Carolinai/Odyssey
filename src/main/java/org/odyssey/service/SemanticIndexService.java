package org.odyssey.service;

import org.odyssey.store.EmbeddingStore;
import org.odyssey.store.TicketStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 工单语义检索索引服务（issue 27）：把工单主文本（标题+描述+评论）嵌入成向量存库，
 * 供问答按语义（而非词面）检索。同步完成后由 TicketSyncService 提交后台任务增量补齐。
 *
 * 设计约束：
 * - AI 未配置时整体 no-op（问答仍有工单号/客户名/关键词等词面链路）
 * - 批量嵌入（每批 EMBED_BATCH_SIZE 条）减少请求数；单批失败跳过该批，不阻断整轮
 * - 模型或工单内容变更（server_update_stamp）的工单自动重嵌
 */
@Service
public class SemanticIndexService {

    private static final Logger log = LoggerFactory.getLogger(SemanticIndexService.class);

    /** 每批嵌入的文本数（网关已验证批量数组可用） */
    static final int EMBED_BATCH_SIZE = 16;
    /** 单条工单参与嵌入的主文本总长上限（字符） */
    static final int TEXT_MAX = 4000;
    /** 单条评论参与嵌入的长度上限 */
    static final int COMMENT_MAX = 300;

    private final TicketStore ticketStore;
    private final EmbeddingStore embeddingStore;
    private final AiGatewayClient ai;

    public SemanticIndexService(TicketStore ticketStore, EmbeddingStore embeddingStore,
                                AiGatewayClient ai) {
        this.ticketStore = ticketStore;
        this.embeddingStore = embeddingStore;
        this.ai = ai;
    }

    /**
     * 增量补齐语义索引（后台任务体）：找过期工单 → 批量嵌入 → 落库。
     * AI 未配置时记一条日志直接返回；单批失败记日志跳过，下一轮同步重试。
     *
     * @return 本次成功嵌入的工单数
     */
    public int indexOutdated(TaskExecutor.TaskContext ctx, String user) {
        String model = AiGatewayClient.EMBEDDING_MODEL;
        List<String> uuids = embeddingStore.outdatedUuids(model);
        if (uuids.isEmpty()) {
            return 0;
        }
        int done = 0;
        for (int from = 0; from < uuids.size(); from += EMBED_BATCH_SIZE) {
            List<String> batch = uuids.subList(from, Math.min(from + EMBED_BATCH_SIZE, uuids.size()));
            List<String> texts = new ArrayList<>();
            for (String uuid : batch) {
                texts.add(textFor(uuid));
            }
            try {
                float[][] vectors = ai.embedBatch(user, texts);
                for (int i = 0; i < batch.size(); i++) {
                    embeddingStore.upsert(batch.get(i), model, vectors[i]);
                    done++;
                }
            } catch (AiGatewayClient.AiConfigException e) {
                log.info("语义索引跳过（AI 未配置）：{}", e.getMessage());
                return done;
            } catch (Exception e) {
                log.warn("语义索引批次失败（{} 条，从第 {} 条起）：{}，下轮同步重试",
                        batch.size(), from + 1, e.getMessage());
            }
            if (ctx != null) {
                ctx.progress(Math.min(99, 100 * (from + batch.size()) / uuids.size()),
                        "语义索引 " + (from + batch.size()) + "/" + uuids.size());
            }
        }
        log.info("语义索引完成：本次嵌入 {} 条（待嵌入共 {} 条）", done, uuids.size());
        return done;
    }

    /** 嵌入文本 = 标题 + 描述 + 评论（压缩空白后截断到 TEXT_MAX） */
    String textFor(String ticketUuid) {
        Map<String, Object> t = ticketStore.findByUuid(ticketUuid);
        StringBuilder sb = new StringBuilder();
        if (t != null) {
            sb.append(orDash(t.get("name"))).append('\n')
                    .append(t.get("description_text") == null ? "" : t.get("description_text"));
        }
        for (Map<String, Object> c : ticketStore.comments(ticketUuid)) {
            String text = c.get("text") == null ? "" : String.valueOf(c.get("text"));
            String trimmed = text.replaceAll("\\s+", " ").trim();
            sb.append('\n').append(trimmed, 0, Math.min(COMMENT_MAX, trimmed.length()));
        }
        // 嵌入链路同样过脱敏器（IT 整改补漏）：描述/评论原文含明文凭据，
        // 文本向量虽不可逆，但原文会经网关 /v1/embeddings 出站
        String result = org.odyssey.security.SensitiveDataSanitizer.redact(
                sb.toString().replaceAll("\\s+", " ").trim());
        return result.length() > TEXT_MAX ? result.substring(0, TEXT_MAX) : result;
    }

    private static String orDash(Object v) {
        return v == null || String.valueOf(v).trim().isEmpty() ? "（无）" : String.valueOf(v);
    }
}
