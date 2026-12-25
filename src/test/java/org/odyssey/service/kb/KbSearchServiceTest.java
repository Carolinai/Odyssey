package org.odyssey.service.kb;

import org.junit.jupiter.api.Test;
import org.odyssey.config.OdysseyProperties;
import org.odyssey.service.AiGatewayClient;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 知识库检索服务测试（打桩 Embedder/VectorSearch/DocLookup/FolderLookup）：
 * 覆盖无命中返回空 hits、命中元信息补齐（fileName/folderName）、scope 口径
 * （"ALL"→folder 过滤 null、普通值原样传）、minScore 过滤、minHits 不足返回空、
 * embed 退避重试（2s/4s 口径，测试置 0 免等待）与重试耗尽抛异常。
 */
class KbSearchServiceTest {

    /** 记录一次向量检索入参的快照 */
    private static class SearchCall {
        float[] vector;
        String folderIdOrNull;
        int topK;
    }

    /** 按脚本逐次返回命中列表的向量检索桩 */
    private static class StubSearch implements KbSearchService.VectorSearch {
        final List<List<QdrantClient.ScoredPoint>> script;
        final List<SearchCall> calls = new ArrayList<>();
        int cursor = 0;

        StubSearch(List<List<QdrantClient.ScoredPoint>> script) {
            this.script = script;
        }

        @Override
        public List<QdrantClient.ScoredPoint> search(float[] vector, String folderIdOrNull, int topK) {
            SearchCall c = new SearchCall();
            c.vector = vector;
            c.folderIdOrNull = folderIdOrNull;
            c.topK = topK;
            calls.add(c);
            if (script.isEmpty()) {
                return new ArrayList<>(); // 空脚本 = 恒返回空命中
            }
            return script.get(Math.min(cursor++, script.size() - 1));
        }
    }

    /** 嵌入桩：按脚本逐次返回向量或抛异常，记录调用次数 */
    private static class StubEmbed implements KbSearchService.Embedder {
        final List<float[]> vectors = new ArrayList<>();
        final List<AiGatewayClient.AiCallException> failures = new ArrayList<>();
        int calls = 0;

        @Override
        public List<float[]> embed(List<String> texts) {
            calls++;
            if (calls <= failures.size()) {
                throw failures.get(calls - 1);
            }
            return Collections.singletonList(new float[]{0.1f, 0.2f});
        }
    }

    /** 组装一个 Qdrant 命中点 */
    private static QdrantClient.ScoredPoint point(String id, double score, String docId,
                                                  String folderId, int seq, String text, String locator) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("doc_id", docId);
        payload.put("folder_id", folderId);
        payload.put("seq", (long) seq);
        payload.put("text", text);
        payload.put("locator", locator);
        payload.put("ocr_flag", false);
        return new QdrantClient.ScoredPoint(id, score, payload);
    }

    /** 构造带默认配置（topK=5/minHits=1/minScore=0）的服务 */
    private static KbSearchService newService(KbSearchService.Embedder embedder,
                                              KbSearchService.VectorSearch search) {
        Map<String, Object> docs = new HashMap<>();
        docs.put("doc1", (Object) docMap("doc1", "fld1", "部署手册.pdf"));
        docs.put("doc2", (Object) docMap("doc2", "fld2", "网络配置.docx"));
        Map<String, Object> folders = new HashMap<>();
        folders.put("fld1", (Object) folderMap("fld1", "运维知识库"));
        folders.put("fld2", (Object) folderMap("fld2", "网络知识库"));
        OdysseyProperties props = new OdysseyProperties();
        // Map.get 返回 Object，lambda 内强转为 camelCase 元信息 Map
        return new KbSearchService(embedder, search,
                docId -> (Map<String, Object>) docs.get(docId),
                folderId -> (Map<String, Object>) folders.get(folderId),
                props);
    }

    private static Map<String, Object> docMap(String docId, String folderId, String fileName) {
        Map<String, Object> m = new HashMap<>();
        m.put("docId", docId);
        m.put("folderId", folderId);
        m.put("fileName", fileName);
        return m;
    }

    private static Map<String, Object> folderMap(String folderId, String name) {
        Map<String, Object> m = new HashMap<>();
        m.put("folderId", folderId);
        m.put("name", name);
        return m;
    }

    @Test
    void 无命中时返回空hits供调用方拒答() {
        StubEmbed embedder = new StubEmbed();
        StubSearch search = new StubSearch(new ArrayList<>());
        KbSearchService service = newService(embedder, search);
        KbSearchService.SearchResult result = service.search("不存在的主题", "fld1");
        assertTrue(result.getHits().isEmpty(), "无命中应返回空 hits");
        assertEquals(1, embedder.calls, "单问题应只嵌一次（无失败不重试）");
    }

    @Test
    void 命中时补齐fileName且普通scope原样传给向量检索() {
        StubSearch search = new StubSearch(Collections.singletonList(
                Arrays.asList(point("p1", 0.9, "doc1", "fld1", 3, "重启步骤如下", "第 3 页"))));
        KbSearchService service = newService(new StubEmbed(), search);
        KbSearchService.SearchResult result = service.search("怎么重启服务", "fld1");
        assertEquals(1, result.getHits().size());
        KbSearchService.Hit hit = result.getHits().get(0);
        assertEquals("p1", hit.pointId);
        assertEquals("doc1", hit.docId);
        assertEquals("fld1", hit.folderId);
        assertEquals(3, hit.seq);
        assertEquals("重启步骤如下", hit.text);
        assertEquals("第 3 页", hit.locator);
        assertEquals(0.9, hit.score, 1e-9);
        assertEquals("部署手册.pdf", hit.fileName, "fileName 应由文档存储按 docId 补齐");
        assertNull(hit.folderName, "非 ALL 范围不补 folderName");
        assertEquals(1, search.calls.size());
        assertEquals("fld1", search.calls.get(0).folderIdOrNull, "普通 scope 原样传递");
        assertEquals(5, search.calls.get(0).topK, "topK 取配置默认 5");
        assertNotNull(search.calls.get(0).vector, "应传入问题向量");
    }

    @Test
    void ALL范围时folder过滤为null且补齐folderName() {
        StubSearch search = new StubSearch(Collections.singletonList(
                Arrays.asList(point("p1", 0.9, "doc1", "fld1", 0, "内容", "第 1 页"),
                        point("p2", 0.8, "doc2", "fld2", 1, "内容2", "第 2 页"))));
        KbSearchService service = newService(new StubEmbed(), search);
        KbSearchService.SearchResult result = service.search("跨库问题", KbSearchService.SCOPE_ALL);
        assertEquals(2, result.getHits().size());
        assertNull(search.calls.get(0).folderIdOrNull, "ALL 应传 null（不加 folder 过滤）");
        assertEquals("运维知识库", result.getHits().get(0).folderName, "ALL 范围应补齐 folderName");
        assertEquals("网络知识库", result.getHits().get(1).folderName);
    }

    @Test
    void 低于最低得分的命中被剔除() {
        OdysseyProperties props = new OdysseyProperties();
        props.getKb().getSearch().setMinScore(0.5);
        StubSearch search = new StubSearch(Collections.singletonList(
                Arrays.asList(point("p1", 0.9, "doc1", "fld1", 0, "高分命中", "第 1 页"),
                        point("p2", 0.3, "doc2", "fld1", 1, "低分命中", "第 2 页"))));
        KbSearchService service = new KbSearchService(new StubEmbed(), search,
                docId -> "doc1".equals(docId) ? docMap("doc1", "fld1", "部署手册.pdf") : null,
                folderId -> null, props);
        KbSearchService.SearchResult result = service.search("问题", "fld1");
        assertEquals(1, result.getHits().size(), "低于 minScore 的命中应被剔除");
        assertEquals("高分命中", result.getHits().get(0).text);
    }

    @Test
    void 命中数不足minHits时返回空hits() {
        OdysseyProperties props = new OdysseyProperties();
        props.getKb().getSearch().setMinHits(2);
        StubSearch search = new StubSearch(Collections.singletonList(
                Collections.singletonList(point("p1", 0.9, "doc1", "fld1", 0, "仅一条命中", "第 1 页"))));
        KbSearchService service = new KbSearchService(new StubEmbed(), search,
                docId -> docMap("doc1", "fld1", "部署手册.pdf"), folderId -> null, props);
        KbSearchService.SearchResult result = service.search("问题", "fld1");
        assertTrue(result.getHits().isEmpty(), "命中数不足 minHits 应返回空 hits");
    }

    @Test
    void embed失败按退避重试后成功() {
        StubEmbed embedder = new StubEmbed();
        // 脚本：前 2 次抛异常（429 场景），第 3 次成功 —— 对应 2s/4s 两次退避
        embedder.failures.add(new AiGatewayClient.AiCallException("HTTP 429 限流"));
        embedder.failures.add(new AiGatewayClient.AiCallException("HTTP 429 限流"));
        StubSearch search = new StubSearch(Collections.singletonList(new ArrayList<>()));
        KbSearchService service = newService(embedder, search);
        service.setBackoffBaseMs(0); // 测试免等待
        KbSearchService.SearchResult result = service.search("问题", "fld1");
        assertNotNull(result);
        assertEquals(3, embedder.calls, "失败 2 次后第 3 次应成功（共 3 次调用）");
    }

    @Test
    void embed重试耗尽后抛AiCallException() {
        StubEmbed embedder = new StubEmbed();
        // 脚本：3 次全部失败（首次 + 2 次重试），耗尽后原样抛出
        embedder.failures.add(new AiGatewayClient.AiCallException("HTTP 429"));
        embedder.failures.add(new AiGatewayClient.AiCallException("HTTP 429"));
        embedder.failures.add(new AiGatewayClient.AiCallException("HTTP 429"));
        StubSearch search = new StubSearch(Collections.singletonList(new ArrayList<>()));
        KbSearchService service = newService(embedder, search);
        service.setBackoffBaseMs(0);
        AiGatewayClient.AiCallException e = assertThrows(AiGatewayClient.AiCallException.class,
                () -> service.search("问题", "fld1"));
        assertEquals(3, embedder.calls, "重试耗尽后不再继续（共 3 次调用）");
        assertTrue(search.calls.isEmpty(), "嵌入失败时不应发起向量检索");
    }

    @Test
    void 空问题直接拒绝() {
        KbSearchService service = newService(new StubEmbed(),
                new StubSearch(Collections.singletonList(new ArrayList<>())));
        assertThrows(IllegalArgumentException.class, () -> service.search("  ", "fld1"));
    }
}
