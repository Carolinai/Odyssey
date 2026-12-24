package org.odyssey.service.kb;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.config.OdysseyProperties;
import org.odyssey.service.AiGatewayClient;
import org.odyssey.service.TaskExecutor;
import org.odyssey.store.TaskStore;
import org.odyssey.store.kb.KbChunkMeta;
import org.odyssey.store.kb.KbFolderStore;
import org.odyssey.store.kb.KbDocumentStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 解析任务端到端测试（TempDir 真实 SQLite + 打桩 extract/ocr/embed/qdrant）：
 * 覆盖文本文档成功链路（状态流转/切片元数据/Qdrant 载荷）、图片 OCR 链路、
 * 加密 PDF 失败文案、OCR 低质量仍入库、嵌入 429 退避重试、嵌入持续失败、
 * Qdrant 异常失败后重新入队可恢复、解析超时自动重跑一次（成功与仍失败两种）。
 */
class KbParseTaskHandlerTest {

    @TempDir
    Path tempDir;

    private JdbcTemplate jdbc;
    private KbFolderStore folderStore;
    private KbDocumentStore docStore;
    private TaskStore taskStore;
    private TaskExecutor executor;

    @BeforeEach
    void setUp() {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("odyssey.db"));
        jdbc = new JdbcTemplate(ds);
        // task 表结构（TaskExecutor/TaskStore 依赖），参照 TaskExecutorTest
        new org.odyssey.store.TicketSchemaInitializer(jdbc).run(null);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        docStore = new KbDocumentStore(jdbc, tx);
        folderStore = new KbFolderStore(jdbc, docStore, tx);
        taskStore = new TaskStore(jdbc);
        executor = new TaskExecutor(taskStore);
        // 进度写库限流（progressMinIntervalMs）不调：终值 100% 必写，测试只断言终值进度
    }

    // ------------------------------------------------------------------
    // 打桩工具
    // ------------------------------------------------------------------

    /** 可编排行为的文档提取打桩：按脚本逐次返回/抛异常（记录调用次数） */
    private static class StubExtract extends DocumentExtractService {
        final List<Object> script = new ArrayList<>(); // ExtractResult 或 Exception
        int calls = 0;

        StubExtract(Object... steps) {
            script.addAll(Arrays.asList(steps));
        }

        @Override
        public ExtractResult extract(byte[] bytes, String fileName)
                throws UnsupportedFormatException, EncryptedDocException, java.io.IOException {
            Object step = script.get(Math.min(calls, script.size() - 1));
            calls++;
            // 按声明的受检异常逐类抛出；其余步骤一律视为「返回值步骤」直接返回
            if (step instanceof RuntimeException) {
                throw (RuntimeException) step;
            }
            if (step instanceof EncryptedDocException) {
                throw (EncryptedDocException) step;
            }
            if (step instanceof UnsupportedFormatException) {
                throw (UnsupportedFormatException) step;
            }
            if (step instanceof java.io.IOException) {
                throw (java.io.IOException) step;
            }
            return (ExtractResult) step;
        }
    }

    /** 记录调用入参的 Qdrant 打桩（可注入指定阶段的异常） */
    private static class StubQdrant extends QdrantClient {
        final List<Integer> ensuredDims = new ArrayList<>();
        final List<String> deletedDocs = new ArrayList<>();
        final List<QdrantClient.Point> upserts = new ArrayList<>();
        RuntimeException throwOnEnsure;
        RuntimeException throwOnUpsert;

        StubQdrant() {
            super(new OdysseyProperties());
        }

        @Override
        public void ensureCollection(int dims) {
            if (throwOnEnsure != null) {
                throw throwOnEnsure;
            }
            ensuredDims.add(dims);
        }

        @Override
        public void deleteByDoc(String docId) {
            deletedDocs.add(docId);
        }

        @Override
        public void upsertPoints(List<QdrantClient.Point> points) {
            if (throwOnUpsert != null) {
                throw throwOnUpsert;
            }
            upserts.addAll(points);
        }
    }

    /** 组装 OpenAI 兼容嵌入响应：每个文本固定 2 维向量 [1.0, 2.0] */
    private static String embedResponse(int n) {
        StringBuilder sb = new StringBuilder("{\"data\":[");
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"index\":").append(i).append(",\"embedding\":[1.0,2.0]}");
        }
        return sb.append("]}").toString();
    }

    /** 可编排行为的嵌入打桩：按脚本逐次返回响应或抛异常（记录调用次数） */
    private static class StubEmbedInvoker implements KbEmbeddingService.EmbedInvoker {
        final List<Object> script = new ArrayList<>(); // String 响应 或 RuntimeException
        int calls = 0;

        StubEmbedInvoker(Object... steps) {
            script.addAll(Arrays.asList(steps));
        }

        @Override
        public String invoke(String model, List<String> texts) {
            Object step = script.get(Math.min(calls, script.size() - 1));
            calls++;
            if (step instanceof RuntimeException) {
                throw (RuntimeException) step;
            }
            return embedResponse(texts.size());
        }
    }

    /** OCR 打桩 invoker：固定返回指定模型输出 */
    private static VisionOcrService stubOcr(String modelOutput) {
        return new VisionOcrService((image, mediaType, prompt) -> modelOutput, new OdysseyProperties());
    }

    /** 记录 OCR 入参的打桩 invoker（断言媒体类型用） */
    private static class CapturingOcrInvoker implements VisionOcrService.OcrChatInvoker {
        final String reply;
        String mediaType;

        CapturingOcrInvoker(String reply) {
            this.reply = reply;
        }

        @Override
        public String invoke(byte[] image, String mediaType, String prompt) {
            this.mediaType = mediaType;
            return reply;
        }
    }

    // ------------------------------------------------------------------
    // 公共编排工具
    // ------------------------------------------------------------------

    /** 组装 handler：注入打桩依赖，退避调小便于测试（超时预算取配置默认 120s，用例按需覆写） */
    private KbParseTaskHandler handler(DocumentExtractService extract, VisionOcrService ocr,
                                       KbEmbeddingService embedding, QdrantClient qdrant) {
        KbParseTaskHandler h = new KbParseTaskHandler(executor, docStore, extract, ocr,
                embedding, qdrant, new OdysseyProperties());
        h.embedRetryBackoffMs = 1;
        return h;
    }

    /** 建文件夹+文档记录并写入假文件字节，返回 docId */
    private String newDoc(String fileName) throws Exception {
        String folderId = folderStore.create("测试文件夹", null, "tester");
        String docId = docStore.create(folderId, fileName, ext(fileName), 10, "hash-" + fileName, "tester");
        Path file = tempDir.resolve(fileName);
        Files.write(file, "raw-bytes".getBytes(StandardCharsets.UTF_8));
        return docId;
    }

    /** 提交解析任务（filePath 指向 TempDir 中的假文件） */
    private long submitParse(KbParseTaskHandler h, String docId, String fileName) {
        return h.submit(docId, tempDir.resolve(fileName).toString(), fileName, "", "tester");
    }

    /** 轮询等待任务进入目标状态（工作线程异步执行） */
    private Map<String, Object> awaitTask(long id, String status) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        Map<String, Object> task = null;
        while (System.currentTimeMillis() < deadline) {
            task = taskStore.get(id);
            if (task != null && status.equals(task.get("status"))) {
                return task;
            }
            Thread.sleep(20);
        }
        assertNotNull(task, "任务不存在");
        assertEquals(status, task.get("status"), "等待任务超时，当前: " + task.get("status")
                + " error=" + task.get("error"));
        return task;
    }

    private static String ext(String fileName) {
        return fileName.substring(fileName.lastIndexOf('.') + 1);
    }

    /** 两个足够长的文本块（各 ≥20 字符，避开短块合并逻辑） */
    private static ExtractResult twoBlocks() {
        return new ExtractResult(Arrays.asList(
                new ExtractedBlock("page", "第1页", "第一章 系统部署说明：本节介绍生产环境的部署流程与回滚步骤。"),
                new ExtractedBlock("page", "第2页", "第二章 日常运维：本节介绍监控告警的处理流程与值班安排。")));
    }

    // ------------------------------------------------------------------
    // ① 文本文档成功链路
    // ------------------------------------------------------------------

    @Test
    void 文本文档成功链路_状态流转到可检索_切片元数据与Qdrant载荷完整() throws Exception {
        String docId = newDoc("manual.txt");
        StubExtract extract = new StubExtract(twoBlocks());
        StubQdrant qdrant = new StubQdrant();
        KbParseTaskHandler h = handler(extract, stubOcr("unused"), new KbEmbeddingService(
                new StubEmbedInvoker(""), "test-model"), qdrant);

        long taskId = submitParse(h, docId, "manual.txt");
        Map<String, Object> done = awaitTask(taskId, "done");

        // 任务侧：进度 100%、无错误
        assertEquals(100L, ((Number) done.get("progress")).longValue());
        assertNull(done.get("error"));

        // 文档侧：待解析 → 解析中 → 可检索，chunk_count=2
        Map<String, Object> doc = docStore.get(docId);
        assertEquals(KbDocumentStore.STATUS_READY, doc.get("parseStatus"));
        assertNull(doc.get("parseError"));
        assertEquals(2, ((Number) doc.get("chunkCount")).intValue());

        // SQLite 侧切片元数据：seq/locator/ocr_flag 与切片一致
        List<KbChunkMeta> metas = docStore.listChunkMeta(docId);
        assertEquals(2, metas.size());
        assertEquals(1, metas.get(0).getSeq());
        assertEquals("第1页", metas.get(0).getLocator());
        assertTrue(metas.get(0).getText().contains("系统部署说明"));
        assertTrue(!metas.get(1).isOcrFlag());

        // Qdrant 侧：ensureCollection 维度=2、先清旧向量、payload 六字段完整
        assertEquals(1, qdrant.ensuredDims.size());
        assertEquals(2, qdrant.ensuredDims.get(0).intValue());
        assertEquals(Arrays.asList(docId), qdrant.deletedDocs);
        assertEquals(2, qdrant.upserts.size());
        QdrantClient.Point p1 = qdrant.upserts.get(0);
        Map<String, Object> payload = p1.getPayload();
        assertEquals(doc.get("folderId"), payload.get("folder_id"));
        assertEquals(docId, payload.get("doc_id"));
        assertEquals(1, ((Number) payload.get("seq")).intValue());
        assertEquals(metas.get(0).getText(), payload.get("text"));
        assertEquals("第1页", payload.get("locator"));
        assertEquals(false, payload.get("ocr_flag"));
        assertNotNull(p1.getId(), "点 id 必须非空（UUID）");
        assertEquals(2, p1.getVector().length);
    }

    // ------------------------------------------------------------------
    // ② 图片文档走 OCR 链路
    // ------------------------------------------------------------------

    @Test
    void 图片文档_走视觉OCR链路_切片带ocr标记与块定位() throws Exception {
        String docId = newDoc("chart.png");
        StubExtract extract = new StubExtract((ExtractResult) null); // 被误用即失败
        CapturingOcrInvoker ocrInvoker = new CapturingOcrInvoker(
                "{\"blocks\":[{\"text\":\"服务器部署架构图：应用服务器两台负载均衡对外提供服务\"},"
                        + "{\"text\":\"数据库主备部署端口6333与8787映射关系如下表所示\"}],"
                        + "\"summary\":\"一张部署架构图\"}");
        VisionOcrService ocr = new VisionOcrService(ocrInvoker, new OdysseyProperties());
        StubQdrant qdrant = new StubQdrant();
        KbParseTaskHandler h = handler(extract, ocr,
                new KbEmbeddingService(new StubEmbedInvoker(""), "test-model"), qdrant);

        long taskId = submitParse(h, docId, "chart.png");
        awaitTask(taskId, "done");

        Map<String, Object> doc = docStore.get(docId);
        assertEquals(KbDocumentStore.STATUS_READY, doc.get("parseStatus"));
        assertEquals(2, ((Number) doc.get("chunkCount")).intValue());
        assertEquals(0, extract.calls, "图片不应走文档提取服务");

        // OCR 媒体类型按扩展名推导为 image/png
        assertEquals("image/png", ocrInvoker.mediaType);

        // 切片：locatorType=ocr_block、locator=块k、ocr_flag=true
        List<KbChunkMeta> metas = docStore.listChunkMeta(docId);
        assertEquals(2, metas.size());
        assertEquals("ocr_block", metas.get(0).getLocatorType());
        assertEquals("块1", metas.get(0).getLocator());
        assertTrue(metas.get(0).isOcrFlag());
        assertTrue(metas.get(0).getText().contains("负载均衡"), "块文字应剥掉「块k：」前缀后保留正文");
        assertTrue(!metas.get(0).getText().contains("块1："), "正文不应残留块前缀");

        // Qdrant payload 的 ocr_flag 双写一致
        assertEquals(true, qdrant.upserts.get(0).getPayload().get("ocr_flag"));
    }

    // ------------------------------------------------------------------
    // ③ 加密 PDF → 解析失败带加密文案
    // ------------------------------------------------------------------

    @Test
    void 加密PDF_解析失败带加密文案_任务失败落库() throws Exception {
        String docId = newDoc("secret.pdf");
        StubExtract extract = new StubExtract(
                new EncryptedDocException("PDF 受密码保护，无法读取"));
        KbParseTaskHandler h = handler(extract, stubOcr("unused"),
                new KbEmbeddingService(new StubEmbedInvoker(""), "test-model"), new StubQdrant());

        long taskId = submitParse(h, docId, "secret.pdf");
        Map<String, Object> failed = awaitTask(taskId, "failed");

        assertEquals("文件已加密，请上传解密版本", failed.get("error"), "任务失败原因应可见");
        Map<String, Object> doc = docStore.get(docId);
        assertEquals(KbDocumentStore.STATUS_FAILED, doc.get("parseStatus"));
        assertEquals("文件已加密，请上传解密版本", doc.get("parseError"));
    }

    // ------------------------------------------------------------------
    // ④ OCR 低质量 → 低质量解析但切片仍入库
    // ------------------------------------------------------------------

    @Test
    void OCR低质量_标记低质量解析_空切片入库且任务完成() throws Exception {
        String docId = newDoc("blank.png");
        // 识别文字去空白仅 2 字符（<默认阈值 50）→ VisionOcrService 置空 text
        VisionOcrService ocr = stubOcr("{\"blocks\":[{\"text\":\"登录\"}],\"summary\":\"登录页截图\"}");
        StubQdrant qdrant = new StubQdrant();
        KbParseTaskHandler h = handler(new StubExtract(), ocr,
                new KbEmbeddingService(new StubEmbedInvoker(""), "test-model"), qdrant);

        long taskId = submitParse(h, docId, "blank.png");
        Map<String, Object> done = awaitTask(taskId, "done");

        assertNull(done.get("error"), "低质量是业务终态而非任务失败");
        Map<String, Object> doc = docStore.get(docId);
        assertEquals(KbDocumentStore.STATUS_LOW_QUALITY, doc.get("parseStatus"));
        assertEquals("OCR 识别内容较少", doc.get("parseError"));
        assertEquals(0, ((Number) doc.get("chunkCount")).intValue());
        assertTrue(docStore.listChunkMeta(docId).isEmpty(), "空文本切片元数据为空列表");
        assertTrue(qdrant.upserts.isEmpty(), "无切片则无向量入库");
        assertTrue(qdrant.ensuredDims.isEmpty(), "无切片则不建集合");
    }

    // ------------------------------------------------------------------
    // ⑤ 嵌入 429 → 退避重试后成功
    // ------------------------------------------------------------------

    @Test
    void 嵌入429_退避重试后成功_文档可检索() throws Exception {
        String docId = newDoc("retry.txt");
        AiGatewayClient.AiCallException rateLimited =
                new AiGatewayClient.AiCallException("嵌入调用失败（HTTP 429）：rate limited");
        StubEmbedInvoker embedInvoker = new StubEmbedInvoker(rateLimited, "");
        KbParseTaskHandler h = handler(new StubExtract(twoBlocks()), stubOcr("unused"),
                new KbEmbeddingService(embedInvoker, "test-model"), new StubQdrant());

        long taskId = submitParse(h, docId, "retry.txt");
        awaitTask(taskId, "done");

        assertEquals(2, embedInvoker.calls, "429 应退避重试：共调用 2 次");
        Map<String, Object> doc = docStore.get(docId);
        assertEquals(KbDocumentStore.STATUS_READY, doc.get("parseStatus"));
        assertEquals(2, ((Number) doc.get("chunkCount")).intValue());
    }

    // ------------------------------------------------------------------
    // ⑥ 嵌入持续失败 → 解析失败
    // ------------------------------------------------------------------

    @Test
    void 嵌入持续失败_退避两次仍失败_解析失败带向量化原因() throws Exception {
        String docId = newDoc("embed-fail.txt");
        StubEmbedInvoker embedInvoker = new StubEmbedInvoker(
                new AiGatewayClient.AiCallException("嵌入调用失败（HTTP 500）"));
        KbParseTaskHandler h = handler(new StubExtract(twoBlocks()), stubOcr("unused"),
                new KbEmbeddingService(embedInvoker, "test-model"), new StubQdrant());

        long taskId = submitParse(h, docId, "embed-fail.txt");
        Map<String, Object> failed = awaitTask(taskId, "failed");

        assertEquals(3, embedInvoker.calls, "退避重试上限 2 次，共 3 次调用");
        assertTrue(String.valueOf(failed.get("error")).contains("向量化失败"));
        Map<String, Object> doc = docStore.get(docId);
        assertEquals(KbDocumentStore.STATUS_FAILED, doc.get("parseStatus"));
        assertTrue(String.valueOf(doc.get("parseError")).contains("向量化失败"));
    }

    // ------------------------------------------------------------------
    // ⑦ Qdrant 异常 → 解析失败，重新入队后可恢复
    // ------------------------------------------------------------------

    @Test
    void Qdrant异常_解析失败可重试_重新入队后恢复为可检索() throws Exception {
        String docId = newDoc("qdrant-fail.txt");
        StubQdrant broken = new StubQdrant();
        broken.throwOnUpsert = new QdrantClient.QdrantException("Qdrant 请求失败（HTTP 503）");
        KbParseTaskHandler h = handler(new StubExtract(twoBlocks()), stubOcr("unused"),
                new KbEmbeddingService(new StubEmbedInvoker(""), "test-model"), broken);

        long taskId = submitParse(h, docId, "qdrant-fail.txt");
        Map<String, Object> failed = awaitTask(taskId, "failed");
        assertTrue(String.valueOf(failed.get("error")).contains("向量入库失败"));
        assertEquals(KbDocumentStore.STATUS_FAILED, docStore.get(docId).get("parseStatus"));

        // 重试入口 = 重新入队同 docId：换好桩再跑一次应完全恢复
        StubQdrant healthy = new StubQdrant();
        StubExtract extract = new StubExtract(twoBlocks());
        KbParseTaskHandler h2 = handler(extract, stubOcr("unused"),
                new KbEmbeddingService(new StubEmbedInvoker(""), "test-model"), healthy);
        long taskId2 = submitParse(h2, docId, "qdrant-fail.txt");
        awaitTask(taskId2, "done");

        Map<String, Object> doc = docStore.get(docId);
        assertEquals(KbDocumentStore.STATUS_READY, doc.get("parseStatus"));
        assertNull(doc.get("parseError"));
        // 重跑幂等：先清旧向量（第一次失败前可能已 deleteByDoc，这里断言两次合计至少含本 doc）
        assertTrue(healthy.deletedDocs.contains(docId));
        assertEquals(2, healthy.upserts.size());
    }

    // ------------------------------------------------------------------
    // ⑧ 解析超时自动重跑一次：成功与仍失败两种
    // ------------------------------------------------------------------

    @Test
    void 解析超时_自动重跑一次后成功_状态可检索() throws Exception {
        String docId = newDoc("slow.txt");
        StubExtract extract = new StubExtract(
                new RuntimeException("解析线程被卡死模拟"),
                twoBlocks());
        KbParseTaskHandler h = handler(extract, stubOcr("unused"),
                new KbEmbeddingService(new StubEmbedInvoker(""), "test-model"), new StubQdrant());
        h.parseTimeoutMs = -1; // 预算取 -1：任何失败都必然判为超时（避免毫秒级时间差抖动）→ 触发重跑

        long taskId = submitParse(h, docId, "slow.txt");
        awaitTask(taskId, "done");

        assertEquals(2, extract.calls, "超时应自动重跑一次，共 2 次提取");
        assertEquals(KbDocumentStore.STATUS_READY, docStore.get(docId).get("parseStatus"));
    }

    @Test
    void 解析超时_重跑仍失败_标解析失败超时() throws Exception {
        String docId = newDoc("dead.txt");
        StubExtract extract = new StubExtract(new RuntimeException("一直卡死"));
        KbParseTaskHandler h = handler(extract, stubOcr("unused"),
                new KbEmbeddingService(new StubEmbedInvoker(""), "test-model"), new StubQdrant());
        h.parseTimeoutMs = -1;

        long taskId = submitParse(h, docId, "dead.txt");
        Map<String, Object> failed = awaitTask(taskId, "failed");

        assertEquals(2, extract.calls, "超时重跑一次后放弃，共 2 次提取");
        assertEquals("解析失败（超时）", failed.get("error"));
        Map<String, Object> doc = docStore.get(docId);
        assertEquals(KbDocumentStore.STATUS_FAILED, doc.get("parseStatus"));
        assertEquals("解析失败（超时）", doc.get("parseError"));
    }

    // ------------------------------------------------------------------
    // ⑩ 切片阶段异常 → 兜底转解析失败（状态机不停留在「解析中」）
    // ------------------------------------------------------------------

    @Test
    void 切片阶段异常_兜底转解析失败_文档不停留在解析中() throws Exception {
        String docId = newDoc("chunk-crash.txt");
        KbParseTaskHandler h = handler(new StubExtract(twoBlocks()), stubOcr("unused"),
                new KbEmbeddingService(new StubEmbedInvoker(""), "test-model"), new StubQdrant());
        // 切片服务打桩：抛运行时异常（不涉及管道契约，仅触发兜底路径）
        h.chunkService = new ChunkService() {
            @Override
            public List<Chunk> chunk(ExtractResult result) {
                throw new IllegalStateException("切片引擎崩溃模拟");
            }
        };

        long taskId = submitParse(h, docId, "chunk-crash.txt");
        Map<String, Object> failed = awaitTask(taskId, "failed");

        assertTrue(String.valueOf(failed.get("error")).contains("切片引擎崩溃模拟"), "任务失败原因可见");
        Map<String, Object> doc = docStore.get(docId);
        assertEquals(KbDocumentStore.STATUS_FAILED, doc.get("parseStatus"), "文档必须收敛到解析失败而非停在解析中");
        assertTrue(String.valueOf(doc.get("parseError")).contains("切片引擎崩溃模拟"));
    }

    // ------------------------------------------------------------------
    // ⑪ 超时重跑命中确定性别名 → 按原名分类，不误标超时
    // ------------------------------------------------------------------

    @Test
    void 超时重跑时抛加密异常_按确定性别名分类_不误标超时() throws Exception {
        String docId = newDoc("timeout-then-encrypted.pdf");
        StubExtract extract = new StubExtract(
                new RuntimeException("第一次卡死"),
                new EncryptedDocException("PDF 受密码保护，无法读取"));
        KbParseTaskHandler h = handler(extract, stubOcr("unused"),
                new KbEmbeddingService(new StubEmbedInvoker(""), "test-model"), new StubQdrant());
        h.parseTimeoutMs = -1; // 强制走超时重跑分支

        long taskId = submitParse(h, docId, "timeout-then-encrypted.pdf");
        Map<String, Object> failed = awaitTask(taskId, "failed");

        assertEquals(2, extract.calls, "超时触发重跑，共 2 次提取");
        assertEquals("文件已加密，请上传解密版本", failed.get("error"),
                "重跑命中确定性别名应按原名分类，而非「解析失败（超时）」");
        Map<String, Object> doc = docStore.get(docId);
        assertEquals(KbDocumentStore.STATUS_FAILED, doc.get("parseStatus"));
        assertEquals("文件已加密，请上传解密版本", doc.get("parseError"));
    }

    // ------------------------------------------------------------------
    // ⑫ 不支持格式 → 解析失败带固定文案
    // ------------------------------------------------------------------

    @Test
    void 不支持的文件格式_解析失败带固定文案() throws Exception {
        String docId = newDoc("legacy.doc");
        StubExtract extract = new StubExtract(new UnsupportedFormatException("不支持的文档格式：doc"));
        KbParseTaskHandler h = handler(extract, stubOcr("unused"),
                new KbEmbeddingService(new StubEmbedInvoker(""), "test-model"), new StubQdrant());

        long taskId = submitParse(h, docId, "legacy.doc");
        awaitTask(taskId, "failed");

        Map<String, Object> doc = docStore.get(docId);
        assertEquals(KbDocumentStore.STATUS_FAILED, doc.get("parseStatus"));
        assertEquals("不支持的文件格式", doc.get("parseError"), "应转为固定文案而非底层异常消息");
    }
}
