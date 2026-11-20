package org.odyssey.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.odyssey.model.GitCompare;
import org.odyssey.model.GitFileDiff;
import org.odyssey.model.GitLabProject;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GitLab 客户端解析逻辑单测：样例 JSON 结构取自 2026-11-13 实测抓包（mdzy-qdt-service-qdtms 仓库），
 * 体积裁剪、字段保真。
 */
class GitLabClientParseTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void 项目列表解析_带命名空间与默认分支() throws Exception {
        String json = "["
                + "{\"id\":406,\"path_with_namespace\":\"mdzy-qdt/mdzy-qdt-frontend\",\"default_branch\":\"main\"},"
                + "{\"id\":17,\"path_with_namespace\":\"mdzy-qdt/mdzy-qdt-service-qdtms\",\"default_branch\":\"master\"}"
                + "]";

        List<GitLabProject> ps = GitLabClient.parseProjects(mapper.readTree(json));

        assertEquals(2, ps.size());
        assertEquals(17, ps.get(1).getId());
        assertEquals("mdzy-qdt/mdzy-qdt-service-qdtms", ps.get(1).getPathWithNamespace());
        assertEquals("master", ps.get(1).getDefaultBranch());
    }

    @Test
    void compare解析_commit与diff文件路径分离() throws Exception {
        // 实测：commits 全量返回（2525 条），diffs 被 GitLab 截断到 1000 个文件——
        // AI 相关性过滤基于 commit 标题（含 #工单号），diff 内容按需走单 commit 接口
        String json = "{"
                + "\"commits\":["
                + "{\"id\":\"f79814b1aaa\",\"short_id\":\"f79814b1\",\"title\":\"#344757 消息推送签名通知\",\"created_at\":\"2026-05-08T10:00:00.000+08:00\",\"author_name\":\"张三\"}"
                + "],"
                + "\"diffs\":[{\"old_path\":\"a.java\",\"new_path\":\"qdms/x/pom.xml\",\"diff\":\"@@\"}]"
                + "}";

        GitCompare c = GitLabClient.parseCompare(mapper.readTree(json));

        assertEquals(1, c.getCommits().size());
        assertEquals("#344757 消息推送签名通知", c.getCommits().get(0).getTitle());
        assertEquals(List.of("qdms/x/pom.xml"), c.getDiffPaths());
    }

    @Test
    void 单commit详情解析_文件diff() throws Exception {
        String json = "{\"id\":\"f79814b1aaa\",\"short_id\":\"f79814b1\",\"title\":\"#344757 消息推送\","
                + "\"created_at\":\"2026-05-08T10:00:00.000+08:00\",\"author_name\":\"张三\","
                + "\"diffs\":[{\"old_path\":\"src/A.java\",\"new_path\":\"src/A.java\","
                + "\"diff\":\"@@ -10,6 +10,8 @@ public class A {\"}]}";

        List<GitFileDiff> diffs = GitLabClient.parseCommitDetail(mapper.readTree(json));

        assertEquals(1, diffs.size());
        assertEquals("src/A.java", diffs.get(0).getNewPath());
        assertTrue(diffs.get(0).getDiff().startsWith("@@ -10,6"));
    }
}
