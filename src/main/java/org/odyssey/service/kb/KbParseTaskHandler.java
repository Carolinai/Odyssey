package org.odyssey.service.kb;

import org.odyssey.config.OdysseyProperties;
import org.odyssey.service.AiGatewayClient;
import org.odyssey.service.TaskExecutor;
import org.odyssey.store.kb.KbChunkMeta;
import org.odyssey.store.kb.KbDocumentStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 知识库解析任务（AI 知识库 B1 Task 6）：把前序任务的组件编排成完整入库管道，
 * 经 {@link TaskExecutor} 以 task type「kb_parse」后台执行。
 *
 * <p>管道流程（参数 {docId, filePath, fileName, mediaType?}）：
 * <ol>
 *   <li>文档状态 → 解析中（进度 5%）；</li>
 *   <li>读文件字节并分发：图片（png/jpg/jpeg/webp）走 {@link VisionOcrService}，
 *       其余走 {@link DocumentExtractService}（进度沿用 5%→40% 之间的解析阶段）；
 *       加密 / 格式不支持 → 解析失败带固定文案；OCR 低质量 → 低质量解析但仍继续入库（PRD EX-06）；</li>
 *   <li>{@link ChunkService} 切片（进度 40%）；</li>
 *   <li>{@link KbEmbeddingService} 嵌入——<b>单文档小列表粒度</b>（一次只嵌入本文档的切片，
 *       Task 5 审查契约）；AiCallException（尤其 429）退避重试两次（2s/4s，测试可调），
 *       仍失败转解析失败（进度 70%）；</li>
 *   <li>ensureCollection（维度取自实际向量）+ 清旧向量（幂等）+ Qdrant upsertPoints
 *       （payload：folder_id/doc_id/seq/text/locator/ocr_flag，进度 90%）；</li>
 *   <li>replaceChunkMeta + markStatus（可检索 / 低质量解析，带 chunk_count，进度 100%）。</li>
 * </ol>
 *
 * <p>失败语义（PRD EX-05/06/07）：
 * <ul>
 *   <li>解析/嵌入/Qdrant 异常 → markStatus(解析失败, 原因摘要)，任务体抛出由
 *       TaskExecutor 落任务失败（页面可见）；</li>
 *   <li>超时自动重试 1 次：解析阶段（读文件+提取/OCR）耗时超 {@link #parseTimeoutMs}
 *       且失败时自动重跑一次，仍失败标「解析失败（超时）」。
 *       取舍说明：无法中断阻塞中的解析线程，故超时只在失败时据耗时诊断；
 *       第一次就成功（哪怕慢）不重跑，避免无谓的重复开销；</li>
 *   <li>断点续跑粒度 = 单文档：失败重试 = 整文档重跑（重试入口 = 重新入队同 docId），
 *       不做半文档续跑；Qdrant 侧先按 doc_id 清旧向量再写入，保证重跑幂等。</li>
 * </ul>
 */
@Service
public class KbParseTaskHandler {

    private static final Logger log = LoggerFactory.getLogger(KbParseTaskHandler.class);

    /** 任务类型（TaskStore.type 字段） */
    public static final String TASK_TYPE = "kb_parse";

    /** 图片扩展名（走视觉 OCR 分发） */
    private static final Set<String> IMAGE_EXTS = new HashSet<>(Arrays.asList("png", "jpg", "jpeg", "webp"));

    /** OCR 文本中的块标记（VisionOcrService 输出「块k：」前缀），据此还原逐块结构 */
    private static final Pattern OCR_BLOCK_MARK = Pattern.compile("块(\\d+)：");

    /** 嵌入失败退避重试次数（2s/4s 两次，第 3 次仍失败才转解析失败） */
    private static final int EMBED_MAX_RETRY = 2;

    private final TaskExecutor taskExecutor;
    private final KbDocumentStore docStore;
    private final DocumentExtractService extractService;
    private final VisionOcrService ocrService;
    private final KbEmbeddingService embeddingService;
    private final QdrantClient qdrantClient;
    /** 切片服务（非 Spring bean，直接实例化；包级可见便于测试替换） */
    ChunkService chunkService = new ChunkService();

    /** 嵌入退避重试基础间隔（毫秒，逐次翻倍；测试调小避免真实等待） */
    long embedRetryBackoffMs = 2_000;
    /** 解析阶段时间预算（毫秒）：失败且超预算 → 自动重跑一次（odyssey.kb.parse-timeout-ms，测试可调） */
    long parseTimeoutMs;

    public KbParseTaskHandler(TaskExecutor taskExecutor, KbDocumentStore docStore,
                              DocumentExtractService extractService, VisionOcrService ocrService,
                              KbEmbeddingService embeddingService, QdrantClient qdrantClient,
                              OdysseyProperties properties) {
        this.taskExecutor = taskExecutor;
        this.docStore = docStore;
        this.extractService = extractService;
        this.ocrService = ocrService;
        this.embeddingService = embeddingService;
        this.qdrantClient = qdrantClient;
        this.parseTimeoutMs = properties.getKb().getParseTimeoutMs();
    }

    /**
     * 提交解析任务（重试入口 = 再次调用本方法重新入队同 docId）。
     *
     * @param docId     文档 id（kb_document 主键）
     * @param filePath  原始文件路径（上传侧写入 data/kb/{folderId}/{docId}/ 后传入，
     *                  绝对或相对路径均可——选「params 传 filePath」而非由 handler 从
     *                  dataDir 推导，减少对目录约定的耦合，测试也易造文件）
     * @param fileName  原始文件名（扩展名用于图片/文档分发）
     * @param mediaType 图片 MIME（可空，空则按扩展名推导；非图片文件忽略）
     * @param createdBy 提交人（审计字段）
     * @return 后台任务 id（页面轮询进度用）
     */
    public long submit(String docId, String filePath, String fileName,
                       String mediaType, String createdBy) {
        if (docId == null || docId.trim().isEmpty()) {
            throw new IllegalArgumentException("docId 不能为空");
        }
        if (filePath == null || filePath.trim().isEmpty()) {
            throw new IllegalArgumentException("filePath 不能为空");
        }
        if (fileName == null || fileName.trim().isEmpty()) {
            throw new IllegalArgumentException("fileName 不能为空");
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("docId", docId);
        params.put("filePath", filePath);
        params.put("fileName", fileName);
        params.put("mediaType", mediaType == null ? "" : mediaType);
        return taskExecutor.submit(TASK_TYPE, params, createdBy,
                ctx -> run(ctx, params));
    }

    /**
     * 管道本体（也可在已持有的 TaskContext 下直接调用，便于测试）。
     * 业务失败一律先 markStatus(解析失败, 摘要) 再抛出（任务失败由 TaskExecutor 落库）。
     */
    public void run(TaskExecutor.TaskContext ctx, Map<String, Object> params) {
        String docId = str(params.get("docId"));
        String filePath = str(params.get("filePath"));
        String fileName = str(params.get("fileName"));
        String mediaType = str(params.get("mediaType"));

        Map<String, Object> doc = docStore.get(docId);
        if (doc == null) {
            throw new IllegalArgumentException("文档不存在：" + docId);
        }
        String folderId = str(doc.get("folderId"));
        int prevChunkCount = doc.get("chunkCount") == null
                ? 0 : ((Number) doc.get("chunkCount")).intValue();

        try {
            runPipeline(ctx, docId, filePath, fileName, mediaType, folderId, prevChunkCount);
        } catch (PipelineFailure e) {
            throw e; // 业务失败已标「解析失败」，异常向上落任务失败
        } catch (RuntimeException e) {
            // 兜底：切片/元数据/状态推进等残余异常也必须收敛文档状态，不停留在「解析中」
            // （boot cleanup 只清任务不清文档状态，这里漏标会导致状态机永不收敛）
            Map<String, Object> current = docStore.get(docId);
            String curStatus = current == null ? "" : str(current.get("parseStatus"));
            if (KbDocumentStore.STATUS_READY.equals(curStatus)
                    || KbDocumentStore.STATUS_LOW_QUALITY.equals(curStatus)) {
                // 管道已成功收敛到终态（残余异常发生在终态之后的进度写库等收尾），
                // 文档状态正确，不回写失败，仅落任务失败可见
                throw new PipelineFailure("解析失败：" + summary(e));
            }
            throw pipelineFail(docId, "解析失败：" + summary(e), prevChunkCount);
        }
    }

    /** 管道本体（run 的内层：从「标解析中」到「终态 + 100%」） */
    private void runPipeline(TaskExecutor.TaskContext ctx, String docId, String filePath,
                             String fileName, String mediaType, String folderId, int prevChunkCount) {
        // 1. 状态 → 解析中（保留旧 chunk_count，成功后才覆写）
        docStore.markStatus(docId, KbDocumentStore.STATUS_PARSING, null, prevChunkCount);
        ctx.progress(5, "解析中：" + fileName);

        // 2. 提取（图片走 OCR；加密/不支持/超时重试在内部转语义失败）
        ParseOutcome outcome = extractWithRetry(docId, filePath, fileName, mediaType, prevChunkCount);
        if (outcome.lowQuality) {
            // OCR 低质量：先落低质量标记（PRD EX-06），仍继续切片入库（文本为空则切片为空）
            docStore.markStatus(docId, KbDocumentStore.STATUS_LOW_QUALITY,
                    "OCR 识别内容较少", prevChunkCount);
        }

        // 3. 切片
        List<Chunk> chunks = chunkService.chunk(outcome.result);
        ctx.progress(40, "切片完成，共 " + chunks.size() + " 片");

        // 4-5. 嵌入 + Qdrant 入库（切片为空则跳过，仅落空切片元数据）
        if (!chunks.isEmpty()) {
            List<String> texts = new ArrayList<>(chunks.size());
            for (Chunk c : chunks) {
                texts.add(c.getText());
            }
            // 契约：embed 以单文档小列表粒度调用（本文档切片一次传入，批次由嵌入服务内部分批）
            List<float[]> vectors = embedWithRetry(docId, texts, prevChunkCount);
            ctx.progress(70, "向量化完成（" + vectors.size() + " 片）");
            try {
                int dims = vectors.get(0).length;
                qdrantClient.ensureCollection(dims);
                // 重跑幂等：先清本 doc 旧向量再写入（ensureCollection 之后 collection 必然存在）
                qdrantClient.deleteByDoc(docId);
                qdrantClient.upsertPoints(buildPoints(folderId, docId, chunks, vectors));
            } catch (RuntimeException e) {
                throw pipelineFail(docId, "解析失败：向量入库失败（" + summary(e) + "）", prevChunkCount);
            }
            ctx.progress(90, "向量入库完成");
        }

        // 6. SQLite 侧切片元数据 + 终态（低质量保持低质量标记，仍可检索）
        List<KbChunkMeta> metas = new ArrayList<>(chunks.size());
        for (Chunk c : chunks) {
            metas.add(new KbChunkMeta(c.getSeq(), c.getText(), c.getLocatorType(),
                    c.getLocator(), c.isOcrFlag()));
        }
        docStore.replaceChunkMeta(docId, metas);
        docStore.markStatus(docId,
                outcome.lowQuality ? KbDocumentStore.STATUS_LOW_QUALITY : KbDocumentStore.STATUS_READY,
                outcome.lowQuality ? "OCR 识别内容较少" : null,
                chunks.size());
        ctx.progress(100, "解析完成，共 " + chunks.size() + " 片");
    }

    // ------------------------------------------------------------------
    // 提取阶段（含超时重试语义）
    // ------------------------------------------------------------------

    /** 提取中间结果：提取块列表 + 是否 OCR 低质量 */
    private static class ParseOutcome {
        final ExtractResult result;
        final boolean lowQuality;

        ParseOutcome(ExtractResult result, boolean lowQuality) {
            this.result = result;
            this.lowQuality = lowQuality;
        }
    }

    /**
     * 读文件并分发提取；带超时自动重跑一次语义。
     * 语义异常（加密/不支持）确定性失败，不重试；其余异常若解析阶段超时间预算
     * 则自动重跑一次（超时诊断口径见类注释取舍说明），仍失败标「解析失败（超时）」。
     */
    private ParseOutcome extractWithRetry(String docId, String filePath, String fileName,
                                          String mediaType, int prevChunkCount) {
        long t0 = System.currentTimeMillis();
        try {
            return doExtract(filePath, fileName, mediaType);
        } catch (EncryptedDocException e) {
            throw pipelineFail(docId, "文件已加密，请上传解密版本", prevChunkCount);
        } catch (UnsupportedFormatException e) {
            throw pipelineFail(docId, "不支持的文件格式", prevChunkCount);
        } catch (PipelineFailure e) {
            throw e;
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - t0;
            if (elapsed > parseTimeoutMs) {
                // 解析阶段超时：自动重跑一次（TaskExecutor 工作线程串行，重跑不并发挤占）
                log.warn("文档 {} 解析阶段耗时 {}ms 超预算 {}ms，自动重跑一次", docId, elapsed, parseTimeoutMs);
                try {
                    return doExtract(filePath, fileName, mediaType);
                } catch (EncryptedDocException e2) {
                    // 重跑命中确定性别名时按原名分类，不误标超时
                    throw pipelineFail(docId, "文件已加密，请上传解密版本", prevChunkCount);
                } catch (UnsupportedFormatException e2) {
                    throw pipelineFail(docId, "不支持的文件格式", prevChunkCount);
                } catch (Exception e2) {
                    throw pipelineFail(docId, "解析失败（超时）", prevChunkCount);
                }
            }
            throw pipelineFail(docId, "解析失败：" + summary(e), prevChunkCount);
        }
    }

    /** 单次提取：读文件字节 → 图片走 OCR / 其余走文档提取 */
    private ParseOutcome doExtract(String filePath, String fileName, String mediaType) throws Exception {
        byte[] bytes = Files.readAllBytes(Paths.get(filePath));
        String ext = extensionOf(fileName);
        if (IMAGE_EXTS.contains(ext)) {
            String mt = mediaType == null || mediaType.trim().isEmpty()
                    ? imageMediaType(ext) : mediaType;
            OcrResult ocr = ocrService.ocr(bytes, mt);
            if (ocr.getText() == null || ocr.getText().trim().isEmpty()) {
                // 低质量：text 为空（VisionOcrService 已按阈值置空），切片自然为空但仍走完管道
                return new ParseOutcome(new ExtractResult(new ArrayList<ExtractedBlock>()), true);
            }
            return new ParseOutcome(new ExtractResult(splitOcrBlocks(ocr.getText())), false);
        }
        return new ParseOutcome(extractService.extract(bytes, fileName), false);
    }

    /**
     * 把 OCR 文本（「块k：」前缀、块间换行分隔）还原为逐块结构：
     * locatorType=ocr_block、locator=块k、text=块文字（剥掉「块k：」前缀，定位信息由 locator 承载）。
     * 无任何块标记的异常形态兜底为单块（locator=块1）。
     */
    static List<ExtractedBlock> splitOcrBlocks(String ocrText) {
        List<ExtractedBlock> blocks = new ArrayList<>();
        Matcher m = OCR_BLOCK_MARK.matcher(ocrText);
        List<Integer> starts = new ArrayList<>();
        List<String> nums = new ArrayList<>();
        while (m.find()) {
            starts.add(m.start());
            nums.add(m.group(1));
        }
        if (starts.isEmpty()) {
            blocks.add(new ExtractedBlock("ocr_block", "块1", ocrText.trim()));
            return blocks;
        }
        for (int i = 0; i < starts.size(); i++) {
            int from = starts.get(i) + ("块" + nums.get(i) + "：").length();
            int to = i + 1 < starts.size() ? starts.get(i + 1) : ocrText.length();
            String text = ocrText.substring(from, to).trim();
            if (!text.isEmpty()) {
                blocks.add(new ExtractedBlock("ocr_block", "块" + nums.get(i), text));
            }
        }
        return blocks;
    }

    // ------------------------------------------------------------------
    // 嵌入阶段（AiCallException 退避重试）
    // ------------------------------------------------------------------

    /**
     * 嵌入 + 退避重试：AiCallException（含网关 429）退避重试 {@link #EMBED_MAX_RETRY} 次
     * （间隔 2s/4s，测试可调小）；其余异常（含 AiConfigException 配置缺失）不重试直接失败。
     */
    private List<float[]> embedWithRetry(String docId, List<String> texts, int prevChunkCount) {
        long backoff = embedRetryBackoffMs;
        for (int attempt = 0; ; attempt++) {
            try {
                return embeddingService.embed(texts);
            } catch (AiGatewayClient.AiCallException e) {
                if (attempt >= EMBED_MAX_RETRY) {
                    throw pipelineFail(docId, "解析失败：向量化失败（" + summary(e) + "）", prevChunkCount);
                }
                log.warn("文档 {} 嵌入失败（第 {} 次），{}ms 后退避重试：{}",
                        docId, attempt + 1, backoff, e.getMessage());
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw pipelineFail(docId, "解析失败：向量化失败（被中断）", prevChunkCount);
                }
                backoff *= 2;
            } catch (RuntimeException e) {
                throw pipelineFail(docId, "解析失败：向量化失败（" + summary(e) + "）", prevChunkCount);
            }
        }
    }

    // ------------------------------------------------------------------
    // Qdrant 点构造与辅助
    // ------------------------------------------------------------------

    /** 组装 Qdrant 向量点：id 用随机 UUID，payload 六字段与 SQLite 侧 kb_chunk_meta 双写一致 */
    private static List<QdrantClient.Point> buildPoints(String folderId, String docId,
                                                        List<Chunk> chunks, List<float[]> vectors) {
        if (chunks.size() != vectors.size()) {
            throw new IllegalStateException("切片数与向量数不一致：" + chunks.size() + " vs " + vectors.size());
        }
        List<QdrantClient.Point> points = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            Chunk c = chunks.get(i);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("folder_id", folderId);
            payload.put("doc_id", docId);
            payload.put("seq", c.getSeq());
            payload.put("text", c.getText());
            payload.put("locator", c.getLocator());
            payload.put("ocr_flag", c.isOcrFlag());
            points.add(new QdrantClient.Point(UUID.randomUUID().toString(), vectors.get(i), payload));
        }
        return points;
    }

    /** 标记解析失败（带原因摘要）并返回待抛异常（任务失败由 TaskExecutor 落库，页面可见） */
    private PipelineFailure pipelineFail(String docId, String message, int prevChunkCount) {
        log.warn("文档 {} 解析失败：{}", docId, message);
        docStore.markStatus(docId, KbDocumentStore.STATUS_FAILED, message, prevChunkCount);
        return new PipelineFailure(message);
    }

    /** 管道业务失败：文档已标解析失败，异常消息 = 失败原因（TaskExecutor 落任务 error 字段） */
    private static class PipelineFailure extends RuntimeException {
        PipelineFailure(String message) {
            super(message);
        }
    }

    /** 异常原因摘要：消息截断 200 字符，空消息用类名兜底 */
    private static String summary(Exception e) {
        String msg = e.getMessage() == null || e.getMessage().trim().isEmpty()
                ? e.getClass().getSimpleName() : e.getMessage().trim();
        return msg.length() > 200 ? msg.substring(0, 200) + "…" : msg;
    }

    /** 文件名小写扩展名（无扩展名返回空串） */
    private static String extensionOf(String fileName) {
        if (fileName == null) {
            return "";
        }
        String lower = fileName.toLowerCase(java.util.Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        return dot >= 0 ? lower.substring(dot + 1) : "";
    }

    /** 扩展名 → 图片 MIME（仅图片分发路径使用，非法扩展不会进入此处） */
    private static String imageMediaType(String ext) {
        switch (ext) {
            case "png":
                return "image/png";
            case "webp":
                return "image/webp";
            default: // jpg / jpeg
                return "image/jpeg";
        }
    }

    /** Map 取值转字符串（null → 空串） */
    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }
}
