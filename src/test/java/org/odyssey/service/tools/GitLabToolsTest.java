package org.odyssey.service.tools;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.odyssey.model.GitBlobHit;
import org.odyssey.model.GitCommit;
import org.odyssey.model.GitFileDiff;
import org.odyssey.model.GitLabProject;
import org.odyssey.model.GlobalConfig;
import org.odyssey.service.GitLabClient;
import org.odyssey.store.GlobalConfigStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GitLab 代码工具测试（spec-smart-support-m1 Task 8）：
 * @MockBean GitLabClient + 真实 GlobalConfigStore（@TempDir 数据目录，配 gitlabProjectMapping）。
 * 覆盖：未知项目报可用清单；search_code 输出格式与精读提示；read_file 行号切片与续读提示、
 * maxLines>800 收敛为 800、默认分支回填、超大文件拒绝；list_commits 默认 dev 与格式；
 * commit_diff 正文；GitLabNotConfiguredException 转友好文本。
 */
@SpringBootTest
class GitLabToolsTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @MockBean
    private GitLabClient client;

    @Autowired
    private GlobalConfigStore configStore;

    @Autowired
    private GitLabTools.SearchCodeTool searchTool;

    @Autowired
    private GitLabTools.ReadFileTool readTool;

    @Autowired
    private GitLabTools.ListCommitsTool listCommitsTool;

    @Autowired
    private GitLabTools.CommitDiffTool commitDiffTool;

    /** 映射的仓库路径（与全局配置一致） */
    private static final String REPO = "mdzy-qdt/mdzy-qdt-service-qdtms";

    /** 组工具入参（Java 8 无 Map.of） */
    private static Map<String, Object> args(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    @BeforeEach
    void setUpMapping() {
        // 真实 GlobalConfigStore：数据目录指向 @TempDir，每次现配项目映射
        GlobalConfig cfg = configStore.get();
        Map<String, String> mapping = new LinkedHashMap<>();
        mapping.put("qdt", REPO);
        mapping.put("dt", "mdzy-dt/mdzy-dt-service");
        cfg.setGitlabProjectMapping(mapping);
        configStore.save(cfg);
    }

    /** 构造带默认分支的仓库 stub */
    private static GitLabProject project(String defaultBranch) {
        GitLabProject p = new GitLabProject();
        p.setId(17);
        p.setPathWithNamespace(REPO);
        p.setDefaultBranch(defaultBranch);
        return p;
    }

    @Test
    void 未知项目返回可用项目清单() {
        String out = searchTool.execute("tester", null, 0L, args("project", "nope", "query", "kw"));
        assertTrue(out.contains("未知项目"), "实际：" + out);
        assertTrue(out.contains("qdt"), "应列出映射 keys，实际：" + out);
        assertTrue(out.contains("dt"), "应列出映射 keys，实际：" + out);

        String missing = readTool.execute("tester", null, 0L, args("path", "a.java"));
        assertTrue(missing.contains("未知项目"), "缺 project 也应提示，实际：" + missing);
    }

    @Test
    void searchCode输出路径行文本与精读提示() throws Exception {
        GitBlobHit hit = new GitBlobHit();
        hit.setPath("src/main/java/Foo.java");
        hit.setLineText("void bar(){}\n第二行");
        Mockito.when(client.searchCode(REPO, "bar", 50))
                .thenReturn(new ArrayList<>(Arrays.asList(hit)));

        String out = searchTool.execute("tester", null, 0L, args("project", "qdt", "query", "bar"));

        assertTrue(out.contains("src/main/java/Foo.java: void bar(){} 第二行"), "格式应为 路径:行文本，实际：" + out);
        assertTrue(out.contains("精读请用 gitlab_read_file"), "末尾应有精读提示，实际：" + out);
    }

    @Test
    void searchCode无命中与未配置转友好文本() throws Exception {
        Mockito.when(client.searchCode(REPO, "kw", 50)).thenReturn(new ArrayList<>());
        String empty = searchTool.execute("tester", null, 0L, args("project", "qdt", "query", "kw"));
        assertTrue(empty.contains("未搜索到匹配代码"), "实际：" + empty);

        Mockito.when(client.searchCode(REPO, "kw", 50))
                .thenThrow(new GitLabClient.GitLabNotConfiguredException("GitLab 未配置：请在全局配置填写"));
        String bad = searchTool.execute("tester", null, 0L, args("project", "qdt", "query", "kw"));
        assertTrue(bad.contains("GitLab 未配置或不可达"), "应转友好文案，实际：" + bad);
    }

    @Test
    void readFile行号切片与续读提示() throws Exception {
        Mockito.when(client.resolveProject("qdt")).thenReturn(Optional.of(project("dev")));
        // 4 行文件读第 2~3 行：真实中段切片，末尾应给续读提示（读不到末尾场景另测）
        Mockito.when(client.fetchFileRaw(REPO, "a.java", "dev"))
                .thenReturn("line1\nline2\nline3\nline4");

        String out = readTool.execute("tester", null, 0L,
                args("project", "qdt", "path", "a.java", "startLine", 2, "maxLines", 2));

        assertTrue(out.contains("2: line2"), "应带行号前缀，实际：" + out);
        assertTrue(out.contains("3: line3"), "应带行号前缀，实际：" + out);
        assertFalse(out.contains("1: line1"), "不应包含切片前的行");
        assertFalse(out.contains("4: line4"), "不应包含切片后的行");
        assertTrue(out.contains("已读到第 3 行，续读传 startLine=4"), "末尾应有续读提示，实际：" + out);
    }

    @Test
    void readFile缺ref回填默认分支且读到末尾() throws Exception {
        Mockito.when(client.resolveProject("qdt")).thenReturn(Optional.of(project("master")));
        Mockito.when(client.fetchFileRaw(REPO, "b.java", "master")).thenReturn("l1\nl2");

        String out = readTool.execute("tester", null, 0L, args("project", "qdt", "path", "b.java"));

        assertTrue(out.contains("1: l1"), "缺 ref 应从第 1 行读，实际：" + out);
        assertTrue(out.contains("文件末尾"), "读到末尾应明示，实际：" + out);
    }

    @Test
    void readFile超过800行收敛为800() throws Exception {
        Mockito.when(client.resolveProject("qdt")).thenReturn(Optional.of(project("dev")));
        StringBuilder big = new StringBuilder();
        for (int i = 1; i <= 1000; i++) {
            if (i > 1) {
                big.append('\n');
            }
            big.append("row").append(i);
        }
        Mockito.when(client.fetchFileRaw(REPO, "big.java", "dev")).thenReturn(big.toString());

        String out = readTool.execute("tester", null, 0L,
                args("project", "qdt", "path", "big.java", "maxLines", 5000));

        assertTrue(out.contains("800: row800"), "maxLines>800 应收敛为 800 行，实际尾部：" + out.substring(out.length() - 200));
        assertFalse(out.contains("801: row801"), "不应读到第 801 行");
        assertTrue(out.contains("续读传 startLine=801"), "应提示从 801 续读，实际尾部：" + out.substring(out.length() - 200));
    }

    @Test
    void readFile超大文件拒绝整读() throws Exception {
        Mockito.when(client.resolveProject("qdt")).thenReturn(Optional.of(project("dev")));
        byte[] bytes = new byte[2 * 1024 * 1024 + 1]; // >2MB
        Arrays.fill(bytes, (byte) 'a');
        Mockito.when(client.fetchFileRaw(REPO, "huge.java", "dev"))
                .thenReturn(new String(bytes, StandardCharsets.UTF_8));

        String out = readTool.execute("tester", null, 0L, args("project", "qdt", "path", "huge.java"));

        assertTrue(out.contains("文件过大"), "实际：" + out);
        assertTrue(out.contains("gitlab_search_code"), "应引导用 search_code 定位，实际：" + out);
    }

    @Test
    void readFile文件不存在提示() throws Exception {
        Mockito.when(client.resolveProject("qdt")).thenReturn(Optional.of(project("dev")));
        Mockito.when(client.fetchFileRaw(REPO, "none.java", "dev")).thenReturn(null);

        String out = readTool.execute("tester", null, 0L, args("project", "qdt", "path", "none.java"));
        assertTrue(out.contains("文件不存在"), "404 应转提示文本，实际：" + out);
    }

    @Test
    void listCommits默认dev与格式() throws Exception {
        GitCommit c = new GitCommit();
        c.setSha("f79814b1aaa");
        c.setShortId("f79814b1");
        c.setTitle("#344757 消息推送签名通知");
        c.setAuthorName("张三");
        c.setCreatedAt("2026-05-08T10:00:00.000+08:00");
        Mockito.when(client.listCommits(REPO, "dev", 10))
                .thenReturn(new ArrayList<>(Arrays.asList(c)));

        String out = listCommitsTool.execute("tester", null, 0L, args("project", "qdt"));

        assertTrue(out.contains("f79814b1 #344757 消息推送签名通知（张三 2026-05-08）"), "格式应为 短sha 标题（作者 时间），实际：" + out);
        assertTrue(out.contains("解读某次改动请用 gitlab_commit_diff"), "末尾应有解读提示，实际：" + out);

        // 显式传 branch/max 时透传给客户端
        Mockito.when(client.listCommits(REPO, "release-x", 20)).thenReturn(new ArrayList<>());
        String empty = listCommitsTool.execute("tester", null, 0L,
                args("project", "qdt", "branch", "release-x", "max", 20));
        assertTrue(empty.contains("release-x 暂无提交"), "实际：" + empty);
    }

    @Test
    void commitDiff输出文件diff正文() throws Exception {
        GitFileDiff f = new GitFileDiff();
        f.setOldPath("a.java");
        f.setNewPath("src/a.java");
        f.setDiff("@@ -1 +1 @@\n-old line\n+new line");
        Mockito.when(client.commitDiff(REPO, "f79814b1"))
                .thenReturn(new ArrayList<>(Arrays.asList(f)));

        String out = commitDiffTool.execute("tester", null, 0L, args("project", "qdt", "sha", "f79814b1"));

        assertTrue(out.contains("【src/a.java】"), "应含文件路径标题，实际：" + out);
        assertTrue(out.contains("+new line"), "应含 diff 正文，实际：" + out);
    }

    @Test
    void commitDiff无改动或未配置转友好文本() throws Exception {
        Mockito.when(client.commitDiff(REPO, "empty")).thenReturn(new ArrayList<>());
        String empty = commitDiffTool.execute("tester", null, 0L, args("project", "qdt", "sha", "empty"));
        assertTrue(empty.contains("无文件改动"), "实际：" + empty);

        Mockito.when(client.commitDiff(REPO, "bad"))
                .thenThrow(new GitLabClient.GitLabNotConfiguredException("Token 无效"));
        String bad = commitDiffTool.execute("tester", null, 0L, args("project", "qdt", "sha", "bad"));
        assertTrue(bad.contains("GitLab 未配置或不可达"), "应转友好文案，实际：" + bad);
    }
}
