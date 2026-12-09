package org.odyssey.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.model.GitBlobHit;
import org.odyssey.store.GlobalConfigStore;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GitLab 代码搜索（searchCode）测试：JDK 内置 HttpServer 起本地假 GitLab（stub 方式照 GitLabClientTest），
 * 覆盖请求路径/参数（scope=blobs、search、分页）、响应解析（行文本取 data 字段）、
 * 分页聚合到 max、max>50 收敛为 50、未配置时的降级信号。
 */
class GitLabClientSearchCodeTest {

    @TempDir
    Path tempDir;

    private HttpServer server;
    private GlobalConfigStore configStore;
    private GitLabClient client;

    /** 假 GitLab 搜索接口的响应体（按 page 区分，空列表表示翻到末页） */
    private final List<String> searchPages = new ArrayList<>();
    /** 捕获到的 /search 请求 query 串（按请求顺序） */
    private final List<String> searchQueries = new ArrayList<>();

    @BeforeEach
    void setUp() {
        configStore = new GlobalConfigStore(tempDir);
        client = new GitLabClient(configStore);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    /** 起假 GitLab：/api/v4/projects/{id}/search 按 page 取分页体，并捕获 query 供断言 */
    private void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getRawPath();
            // 用 getRawQuery 保持 %xx 编码形式（getQuery 会解码，中文关键字编码断言会对不上）
            String query = exchange.getRequestURI().getRawQuery();
            if (path.endsWith("/search")) {
                searchQueries.add(query);
                String page = query == null ? null : java.util.Arrays.stream(query.split("&"))
                        .filter(kv -> kv.startsWith("page=")).findFirst().orElse("page=1")
                        .substring(5);
                int idx = Integer.parseInt(page == null || page.isEmpty() ? "1" : page) - 1;
                String body = idx < searchPages.size() ? searchPages.get(idx) : "[]";
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
                return;
            }
            byte[] rest = "{\"message\":\"404 Not Found\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(404, rest.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(rest);
            }
        });
        server.start();

        org.odyssey.model.GlobalConfig cfg = configStore.get();
        cfg.setGitlabBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        cfg.setGitlabApiToken("test-token");
        configStore.save(cfg);
    }

    /** 组一条 blobs 搜索响应（GitLab 实测样例结构：basename/data/path/startline/ref/project_id） */
    private static String blob(String path, String data) {
        return "{\"basename\":\"Foo.java\",\"data\":\"" + data + "\",\"path\":\"" + path
                + "\",\"startline\":12,\"ref\":\"dev\",\"project_id\":17}";
    }

    @Test
    void searchCode请求参数正确且解析data行文本() throws IOException {
        startServer();
        searchPages.add("[" + blob("src/main/java/Foo.java", "void bar(){}") + "]");

        List<GitBlobHit> hits = client.searchCode("17", "bar", 10);

        assertEquals(1, hits.size());
        assertEquals("src/main/java/Foo.java", hits.get(0).getPath());
        assertEquals("void bar(){}", hits.get(0).getLineText());
        // 请求路径与参数：scope=blobs、search=bar、项目 id 直拼
        assertEquals(1, searchQueries.size());
        String q = searchQueries.get(0);
        assertTrue(q.contains("scope=blobs"), "应带 scope=blobs，实际：" + q);
        assertTrue(q.contains("search=bar"), "应带 search 关键字，实际：" + q);
        assertTrue(q.contains("per_page=10"), "per_page 应为 max，实际：" + q);
    }

    @Test
    void searchCode中文关键字URL编码() throws IOException {
        startServer();
        searchPages.add("[]");

        client.searchCode("17", "签名", 10);

        // 「签名」UTF-8 编码为 %E7%AD%BE%E5%90%8D，须原样出现在 query 里
        assertTrue(searchQueries.get(0).contains("search=%E7%AD%BE%E5%90%8D"),
                "中文关键字应 URL 编码，实际：" + searchQueries.get(0));
    }

    @Test
    void searchCode满页即满max不再翻页() throws IOException {
        startServer();
        // per_page = max：第 1 页即返回满 max 条（服务端可能还有更多），结果已满 max，
        // 再翻页结果恒等且白花一次请求——应恰好 1 次请求，按 max 截断，末条为第 1 页第 50 条
        StringBuilder page1 = new StringBuilder("[");
        for (int i = 0; i < 50; i++) {
            if (i > 0) {
                page1.append(',');
            }
            page1.append(blob("p1-" + i + ".java", "hit" + i));
        }
        page1.append(']');
        searchPages.add(page1.toString());
        // 若误翻第 2 页，此页非空会把 53 条聚合进来，暴露超取
        searchPages.add("[" + blob("p2-a.java", "tail1") + "]");

        List<GitBlobHit> hits = client.searchCode("17", "kw", 50);

        assertEquals(50, hits.size(), "按 max 截断");
        assertEquals("hit49", hits.get(49).getLineText(), "末条应为第 1 页第 50 条");
        assertEquals(1, searchQueries.size(), "已收集满 max 不应再翻页，实际：" + searchQueries.size());
        assertTrue(searchQueries.get(0).contains("per_page=50"), "per_page 应为 50，实际：" + searchQueries.get(0));
    }

    @Test
    void searchCode数据不足max时单页即耗尽() throws IOException {
        startServer();
        // 命中总数 6 < max 10：第 1 页不足 per_page 即已耗尽，不应再翻页
        StringBuilder few = new StringBuilder("[");
        for (int i = 0; i < 6; i++) {
            if (i > 0) {
                few.append(',');
            }
            few.append(blob("f" + i + ".java", "hit" + i));
        }
        few.append(']');
        searchPages.add(few.toString());

        List<GitBlobHit> hits = client.searchCode("17", "kw", 10);

        assertEquals(6, hits.size(), "不足 max 时应返回全量");
        assertEquals("hit5", hits.get(5).getLineText());
        assertEquals(1, searchQueries.size(), "不足一页即耗尽，不应翻第 2 页，实际：" + searchQueries.size());
        assertTrue(searchQueries.get(0).contains("per_page=10"), "per_page 应为 max，实际：" + searchQueries.get(0));
    }

    @Test
    void searchCode超过50收敛为50() throws IOException {
        startServer();
        StringBuilder many = new StringBuilder("[");
        for (int i = 0; i < 60; i++) {
            if (i > 0) {
                many.append(',');
            }
            many.append(blob("f" + i + ".java", "hit" + i));
        }
        many.append(']');
        searchPages.add(many.toString());

        List<GitBlobHit> hits = client.searchCode("17", "kw", 500);

        assertEquals(50, hits.size(), "max>50 应收敛为 50");
        assertTrue(searchQueries.get(0).contains("per_page=50"), "per_page 应收敛为 50，实际：" + searchQueries.get(0));
    }

    @Test
    void 未配置时抛可识别的降级信号() throws IOException {
        startServer();
        org.odyssey.model.GlobalConfig cfg = configStore.get();
        cfg.setGitlabApiToken(null);
        configStore.save(cfg);

        GitLabClient.GitLabNotConfiguredException e = assertThrows(
                GitLabClient.GitLabNotConfiguredException.class, () -> client.searchCode("17", "kw", 10));
        assertTrue(e.getMessage().contains("GitLab 未配置"), "实际：" + e.getMessage());
    }
}
