package org.odyssey.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.model.GlobalConfig;
import org.odyssey.model.GitCompare;
import org.odyssey.model.GitCommit;
import org.odyssey.model.GitLabProject;
import org.odyssey.store.GlobalConfigStore;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GitLab 客户端测试：JDK 内置 HttpServer 起本地假 GitLab，
 * 覆盖配置缺失/Token 无效的降级信号、仓库解析（配置映射 > 搜索回退）、
 * compare/commits 解析与分页、连通性测试。
 */
class GitLabClientTest {

    @TempDir
    Path tempDir;

    private HttpServer server;
    private GlobalConfigStore configStore;
    private GitLabClient client;

    /** 假 GitLab 路由表：路径（不含 query）→ 响应体 JSON */
    private final Map<String, String> routes = new java.util.HashMap<>();
    /** commits 接口的分页响应体（第 1、2、… 页） */
    private final List<String> commitPages = new java.util.ArrayList<>();
    /** 全局状态码（默认 200；401 测试时改为 401） */
    private volatile int status = 200;
    /** 按路由返回 404 的路径集合（raw 文件不存在测试用） */
    private final java.util.Set<String> notFound = new java.util.HashSet<>();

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

    /** 起假 GitLab：所有 /api/v4/* 路径按路由表响应，commits 接口按 page 取分页体 */
    private void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            // 用 getRawPath 保持 %2F 编码形式（getPath 会解码，映射直查路由就对不上了）
            String path = exchange.getRequestURI().getRawPath();
            String query = exchange.getRequestURI().getQuery();
            if (notFound.contains(path)) {
                exchange.sendResponseHeaders(404, -1); // 404 无响应体
                return;
            }
            String body;
            if (path.endsWith("/repository/commits")) {
                String page = query == null ? null : java.util.Arrays.stream(query.split("&"))
                        .filter(kv -> kv.startsWith("page=")).findFirst().orElse("page=1")
                        .substring(5);
                int idx = Integer.parseInt(page == null || page.isEmpty() ? "1" : page) - 1;
                body = idx < commitPages.size() ? commitPages.get(idx) : "[]";
            } else {
                body = routes.getOrDefault(path, "{\"message\":\"404 Not Found\"}");
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();

        GlobalConfig cfg = configStore.get();
        cfg.setGitlabBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        cfg.setGitlabApiToken("test-token");
        configStore.save(cfg);
    }

    /** 只配了 base URL、没配 token 的场景 */
    private void startServerWithoutToken() throws IOException {
        startServer();
        GlobalConfig cfg = configStore.get();
        cfg.setGitlabApiToken(null);
        configStore.save(cfg);
    }

    @Test
    void 未配置时抛可识别的降级信号() throws IOException {
        startServerWithoutToken();
        GitLabClient.GitLabNotConfiguredException e = assertThrows(
                GitLabClient.GitLabNotConfiguredException.class, () -> client.resolveProject("qdt"));
        assertTrue(e.getMessage().contains("GitLab 未配置"), "实际：" + e.getMessage());
    }

    @Test
    void token无效抛配置类异常而非IOException() throws IOException {
        startServer();
        status = 401;
        routes.put("/api/v4/projects", "[]");
        GitLabClient.GitLabNotConfiguredException e = assertThrows(
                GitLabClient.GitLabNotConfiguredException.class, () -> client.resolveProject("qdt"));
        assertTrue(e.getMessage().contains("Token 无效"), "实际：" + e.getMessage());
    }

    @Test
    void 配置映射优先按路径直查仓库() throws IOException {
        startServer();
        GlobalConfig cfg = configStore.get();
        cfg.setGitlabProjectMapping(Map.of("qdt", "mdzy-qdt/mdzy-qdt-service-qdtms"));
        configStore.save(cfg);
        routes.put("/api/v4/projects/mdzy-qdt%2Fmdzy-qdt-service-qdtms",
                "{\"id\":17,\"path_with_namespace\":\"mdzy-qdt/mdzy-qdt-service-qdtms\","
                        + "\"default_branch\":\"master\"}");

        Optional<GitLabProject> p = client.resolveProject("qdt");

        assertTrue(p.isPresent());
        assertEquals(17, p.get().getId());
        assertEquals("mdzy-qdt/mdzy-qdt-service-qdtms", p.get().getPathWithNamespace());
        assertEquals("master", p.get().getDefaultBranch());
    }

    @Test
    void 无映射时搜索回退优先service仓库() throws IOException {
        // 样例结构取自 2026-11-13 实测 search=qdt 抓包（裁剪）：service 仓库应胜出 frontend 与 plugin
        startServer();
        routes.put("/api/v4/projects", "["
                + "{\"id\":406,\"path_with_namespace\":\"mdzy-qdt/mdzy-qdt-frontend\",\"default_branch\":\"main\"},"
                + "{\"id\":17,\"path_with_namespace\":\"mdzy-qdt/mdzy-qdt-service-qdtms\",\"default_branch\":\"master\"},"
                + "{\"id\":400,\"path_with_namespace\":\"mdzy-ai/qdt-plugin\",\"default_branch\":\"dev\"}"
                + "]");

        Optional<GitLabProject> p = client.resolveProject("qdt");

        assertTrue(p.isPresent());
        assertEquals(17, p.get().getId(), "应优先匹配 -service- 仓库");
    }

    @Test
    void 搜索无匹配返回empty() throws IOException {
        startServer();
        routes.put("/api/v4/projects", "[]");

        assertTrue(client.resolveProject("不存在的仓库").isEmpty());
    }

    @Test
    void compare解析commit与diff文件路径() throws IOException {
        // 样例结构取自 2026-11-13 实测 compare 抓包（裁剪）
        startServer();
        routes.put("/api/v4/projects/17/repository/compare", "{"
                + "\"commit\":{},"
                + "\"commits\":["
                + "{\"id\":\"f79814b1aaa\",\"short_id\":\"f79814b1\",\"title\":\"#344757 消息推送签名通知\",\"created_at\":\"2026-05-08T10:00:00.000+08:00\",\"author_name\":\"张三\"},"
                + "{\"id\":\"29e6b6c4bbb\",\"short_id\":\"29e6b6c4\",\"title\":\"fix: 主控打印记录状态列不可编辑\",\"created_at\":\"2026-05-08T11:00:00.000+08:00\",\"author_name\":\"李四\"}"
                + "],"
                + "\"diffs\":[{\"old_path\":\"a.java\",\"new_path\":\"qdms/mdzy-qdms-bail/pom.xml\",\"diff\":\"@@ -1 +1 @@\"},"
                + "{\"old_path\":\"b.java\",\"new_path\":\".gitignore\",\"diff\":\"@@ -1 +1 @@\"}]"
                + "}");

        GitCompare c = client.compare("17", "release-2026R1.0-20260624-saifushi", "dev");

        assertEquals(2, c.getCommits().size());
        GitCommit first = c.getCommits().get(0);
        assertEquals("f79814b1aaa", first.getSha());
        assertEquals("f79814b1", first.getShortId());
        assertEquals("张三", first.getAuthorName());
        assertEquals(2, c.getDiffPaths().size());
        assertTrue(c.getDiffPaths().contains("qdms/mdzy-qdms-bail/pom.xml"));
    }

    @Test
    void listCommits跨页拼接并带ref_name() throws IOException {
        startServer();
        commitPages.add("[{\"id\":\"sha1\",\"short_id\":\"s1\",\"title\":\"提交1\",\"author_name\":\"甲\",\"created_at\":\"2026-05-08T10:00:00.000+08:00\"},"
                + "{\"id\":\"sha2\",\"short_id\":\"s2\",\"title\":\"提交2\",\"author_name\":\"乙\",\"created_at\":\"2026-05-09T10:00:00.000+08:00\"}]");
        commitPages.add("[{\"id\":\"sha3\",\"short_id\":\"s3\",\"title\":\"提交3\",\"author_name\":\"丙\",\"created_at\":\"2026-05-10T10:00:00.000+08:00\"}]");

        List<GitCommit> commits = client.listCommits("17", "dev", 10);

        assertEquals(3, commits.size());
        assertEquals("提交1", commits.get(0).getTitle());
    }

    @Test
    void 连通测试返回版本() throws IOException {
        startServer();
        routes.put("/api/v4/version", "{\"version\":\"17.4.1\",\"edition\":\"CE\"}");

        Map<String, Object> result = client.testConnectivity();

        assertEquals(Boolean.TRUE, result.get("ok"));
        assertTrue(String.valueOf(result.get("message")).contains("17.4.1"));
    }

    @Test
    void 连通测试在未配置时返回不可用而非抛异常() throws IOException {
        startServerWithoutToken();

        Map<String, Object> result = client.testConnectivity();

        assertEquals(Boolean.FALSE, result.get("ok"));
        assertTrue(String.valueOf(result.get("message")).contains("GitLab 未配置"));
    }

    @Test
    void fetchFileRaw读文件原文_404返回null() throws IOException {
        startServer();
        routes.put("/api/v4/projects/17/repository/files/REPOWIKI.md/raw", "# 架构文档\n模块清单");
        notFound.add("/api/v4/projects/17/repository/files/none%2Fexist.java/raw");

        String content = client.fetchFileRaw("17", "REPOWIKI.md", "release-x");
        assertEquals("# 架构文档\n模块清单", content);
        assertNull(client.fetchFileRaw("17", "none/exist.java", "release-x"), "404 应返回 null 而非抛异常");
    }
}
