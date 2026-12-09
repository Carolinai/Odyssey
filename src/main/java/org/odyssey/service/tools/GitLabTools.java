package org.odyssey.service.tools;

import org.odyssey.model.GitBlobHit;
import org.odyssey.model.GitCommit;
import org.odyssey.model.GitFileDiff;
import org.odyssey.model.GitLabProject;
import org.odyssey.service.GitLabClient;
import org.odyssey.service.SupportTool;
import org.odyssey.store.GlobalConfigStore;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * GitLab 代码工具集（spec-smart-support-m1 Task 8）：4 个工具，每个是独立 SupportTool bean
 * （静态嵌套类由组件扫描注册）。GitLab 走全局 Token，credential 参数一律不用。
 *
 * 共用规则：project 参数必须在全局配置 gitlabProjectMapping（项目名→仓库路径）中找到，
 * 找不到返回「未知项目，可用项目：...」列出映射 keys，供模型改选；
 * GitLabNotConfiguredException 统一转「GitLab 未配置或不可达」友好文本。
 */
public class GitLabTools {

    private GitLabTools() {
    }

    /** 代码搜索单次返回上限（GitLabClient 内部还会收敛一次） */
    private static final int SEARCH_MAX = 50;
    /** 提交列表上限 */
    private static final int COMMITS_MAX = 20;
    /** 单次读文件默认行数 */
    private static final int READ_DEFAULT_LINES = 400;
    /** 单次读文件行数上限（防止单次输出撑爆上下文） */
    private static final int READ_MAX_LINES = 800;
    /** 文件原文大小上限：超过则拒绝整读，引导用 search_code 定位 */
    private static final int FILE_SIZE_LIMIT = 2 * 1024 * 1024;
    /** commit diff 正文最多展开的文件数（超出截断，防上下文爆炸） */
    private static final int DIFF_MAX_FILES = 20;

    /** 搜索命中文本截断长度 */
    private static final int HIT_TEXT_MAX = 200;

    // ---- 四个工具的公共基类 ----

    abstract static class Base implements SupportTool {

        protected final GitLabClient client;
        protected final GlobalConfigStore configStore;

        protected Base(GitLabClient client, GlobalConfigStore configStore) {
            this.client = client;
            this.configStore = configStore;
        }

        /** 解析 project 名为映射的仓库路径；映射未命中返回 null（调用方回「未知项目，可用项目」） */
        protected String resolveRepo(Map<String, Object> args) {
            String name = strArg(args, "project");
            if (name == null) {
                return null;
            }
            Map<String, String> mapping = configStore.get().getGitlabProjectMapping();
            String repo = mapping == null ? null : mapping.get(name);
            return repo == null || repo.trim().isEmpty() ? null : repo.trim();
        }

        /** 未知项目提示：列出映射 keys 供模型改选 */
        protected String unknownProject() {
            Map<String, String> mapping = configStore.get().getGitlabProjectMapping();
            String keys = mapping == null || mapping.isEmpty()
                    ? "（无，请先在「系统管理 → 全局配置」配置 gitlab_project_mapping）"
                    : String.join("、", mapping.keySet());
            return "未知项目，可用项目：" + keys;
        }

        /** 异常转文本：GitLab 未配置/不可达是可识别降级信号，单独给友好文案 */
        protected String friendly(Exception e) {
            if (e instanceof GitLabClient.GitLabNotConfiguredException) {
                return "GitLab 未配置或不可达：" + e.getMessage();
            }
            return "工具执行失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
        }

        /** 从工具入参取字符串：AI 传 JSON 时值可能不是 String，统一 String.valueOf 并校验空 */
        protected static String strArg(Map<String, Object> args, String key) {
            if (args == null || !args.containsKey(key) || args.get(key) == null) {
                return null;
            }
            String s = String.valueOf(args.get(key)).trim();
            return s.isEmpty() || "null".equals(s) ? null : s;
        }

        /** 从工具入参取整数：支持 JSON 数字/字符串两种形态，解析失败回默认，最后收敛到 [min, max] */
        protected static int intArg(Map<String, Object> args, String key, int def, int min, int max) {
            int v = def;
            if (args != null && args.get(key) != null) {
                try {
                    v = (int) Double.parseDouble(String.valueOf(args.get(key)).trim());
                } catch (NumberFormatException e) {
                    v = def; // 模型传了非数字，回默认值
                }
            }
            return Math.max(min, Math.min(max, v));
        }

        /** 压成单行（换行/连续空白归一），避免破坏「一行一命中」的输出结构 */
        protected static String oneLine(String s) {
            return s == null ? "" : s.replaceAll("\\s+", " ").trim();
        }

        protected static String truncate(String s, int max) {
            return s.length() > max ? s.substring(0, max) + "…" : s;
        }

        // ---- JSON Schema 组装辅助 ----

        protected static Map<String, Object> strProp(String desc) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", "string");
            m.put("description", desc);
            return m;
        }

        protected static Map<String, Object> intProp(String desc) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", "integer");
            m.put("description", desc);
            return m;
        }

        protected static Map<String, Object> schema(Map<String, Object> properties, String... required) {
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", "object");
            schema.put("properties", properties);
            java.util.List<String> req = new java.util.ArrayList<>();
            java.util.Collections.addAll(req, required);
            schema.put("required", req);
            return schema;
        }
    }

    // ---- gitlab_search_code ----

    /** 全局代码搜索：先定位文件与行，精读再走 gitlab_read_file */
    @Service
    public static class SearchCodeTool extends Base {

        public SearchCodeTool(GitLabClient client, GlobalConfigStore configStore) {
            super(client, configStore);
        }

        @Override
        public String name() {
            return "gitlab_search_code";
        }

        @Override
        public String description() {
            return "在 GitLab 项目代码中全文搜索关键字（按需读代码排查问题用）。"
                    + "返回命中的「路径:行文本」列表；需要看完整文件时再用 gitlab_read_file。";
        }

        @Override
        public Map<String, Object> inputSchema() {
            Map<String, Object> props = new LinkedHashMap<>();
            props.put("project", strProp("项目名，须在全局配置的项目映射中（如 qdt）"));
            props.put("query", strProp("搜索关键字（类名/方法名/配置项等）"));
            return schema(props, "project", "query");
        }

        @Override
        public String execute(String user, String credential, long sessionId, Map<String, Object> args) {
            try {
                String repo = resolveRepo(args);
                if (repo == null) {
                    return unknownProject();
                }
                String query = strArg(args, "query");
                if (query == null) {
                    return "参数错误：query 不能为空";
                }
                List<GitBlobHit> hits = client.searchCode(repo, query, SEARCH_MAX);
                if (hits.isEmpty()) {
                    return "未搜索到匹配代码";
                }
                StringBuilder sb = new StringBuilder();
                for (GitBlobHit h : hits) {
                    sb.append(h.getPath() == null ? "-" : h.getPath()).append(": ")
                            .append(truncate(oneLine(h.getLineText()), HIT_TEXT_MAX)).append('\n');
                }
                sb.append("\n精读请用 gitlab_read_file（传 project 与 path）");
                return sb.toString().trim();
            } catch (Exception e) {
                return friendly(e);
            }
        }
    }

    // ---- gitlab_read_file ----

    /** 按行读仓库文件：行号前缀 + 续读提示，支持指定分支 */
    @Service
    public static class ReadFileTool extends Base {

        public ReadFileTool(GitLabClient client, GlobalConfigStore configStore) {
            super(client, configStore);
        }

        @Override
        public String name() {
            return "gitlab_read_file";
        }

        @Override
        public String description() {
            return "读取 GitLab 项目中单个文件的指定行区间（带行号前缀）。"
                    + "ref 缺省用项目默认分支；单次最多 800 行，未读完时用返回的 startLine 续读。"
                    + "超大文件（>2MB）不支持整读，请先用 gitlab_search_code 定位行号。";
        }

        @Override
        public Map<String, Object> inputSchema() {
            Map<String, Object> props = new LinkedHashMap<>();
            props.put("project", strProp("项目名，须在全局配置的项目映射中（如 qdt）"));
            props.put("path", strProp("仓库内文件相对路径（如 src/main/java/Foo.java）"));
            props.put("ref", strProp("分支/Tag 名，缺省用项目默认分支"));
            props.put("startLine", intProp("起始行号（从 1 开始），缺省 1"));
            props.put("maxLines", intProp("本次读取行数，缺省 400，最大 800"));
            return schema(props, "project", "path");
        }

        @Override
        public String execute(String user, String credential, long sessionId, Map<String, Object> args) {
            try {
                String repo = resolveRepo(args);
                if (repo == null) {
                    return unknownProject();
                }
                String path = strArg(args, "path");
                if (path == null) {
                    return "参数错误：path 不能为空";
                }
                String ref = strArg(args, "ref");
                if (ref == null) {
                    // ref 缺省取项目默认分支
                    Optional<GitLabProject> proj = client.resolveProject(strArg(args, "project"));
                    ref = proj.isPresent() && proj.get().getDefaultBranch() != null
                            ? proj.get().getDefaultBranch() : null;
                    if (ref == null) {
                        return "无法确定默认分支，请显式传 ref 参数";
                    }
                }
                int startLine = intArg(args, "startLine", 1, 1, Integer.MAX_VALUE);
                int maxLines = intArg(args, "maxLines", READ_DEFAULT_LINES, 1, READ_MAX_LINES);

                String content = client.fetchFileRaw(repo, path, ref);
                if (content == null) {
                    return "文件不存在或路径有误：" + path + "（ref=" + ref + "）";
                }
                if (content.getBytes(StandardCharsets.UTF_8).length > FILE_SIZE_LIMIT) {
                    return "文件过大（>2MB），请用 gitlab_search_code 定位后再按行读取";
                }

                String[] lines = content.split("\r\n|\r|\n");
                if (startLine > lines.length) {
                    return "startLine=" + startLine + " 超出文件范围（共 " + lines.length + " 行）";
                }
                int end = Math.min(lines.length, startLine - 1 + maxLines);
                StringBuilder sb = new StringBuilder();
                for (int i = startLine - 1; i < end; i++) {
                    sb.append(i + 1).append(": ").append(lines[i]).append('\n');
                }
                // 读完给续读提示；到文件末尾则明示，避免模型无意义续读
                sb.append(end < lines.length
                        ? "\n已读到第 " + end + " 行，续读传 startLine=" + (end + 1)
                        : "\n已读到第 " + end + " 行（文件末尾，共 " + lines.length + " 行）");
                return sb.toString().trim();
            } catch (Exception e) {
                return friendly(e);
            }
        }
    }

    // ---- gitlab_list_commits ----

    /** 分支提交列表：短 sha + 标题 + 作者 + 时间 */
    @Service
    public static class ListCommitsTool extends Base {

        public ListCommitsTool(GitLabClient client, GlobalConfigStore configStore) {
            super(client, configStore);
        }

        @Override
        public String name() {
            return "gitlab_list_commits";
        }

        @Override
        public String description() {
            return "列出 GitLab 项目某分支最近的提交（短 sha + 标题 + 作者 + 日期），默认 dev 分支。"
                    + "提交标题普遍带 #工单号，可据此定位与工单相关的改动；"
                    + "解读某次改动正文请用 gitlab_commit_diff。";
        }

        @Override
        public Map<String, Object> inputSchema() {
            Map<String, Object> props = new LinkedHashMap<>();
            props.put("project", strProp("项目名，须在全局配置的项目映射中（如 qdt）"));
            props.put("branch", strProp("分支名，缺省 dev"));
            props.put("max", intProp("返回条数，缺省 10，最大 20"));
            return schema(props, "project");
        }

        @Override
        public String execute(String user, String credential, long sessionId, Map<String, Object> args) {
            try {
                String repo = resolveRepo(args);
                if (repo == null) {
                    return unknownProject();
                }
                String branch = strArg(args, "branch");
                if (branch == null) {
                    branch = "dev"; // 默认分支约定为 dev
                }
                int max = intArg(args, "max", 10, 1, COMMITS_MAX);
                List<GitCommit> commits = client.listCommits(repo, branch, max);
                if (commits.isEmpty()) {
                    return "分支 " + branch + " 暂无提交";
                }
                StringBuilder sb = new StringBuilder();
                for (GitCommit c : commits) {
                    String sha = c.getShortId() != null ? c.getShortId() : c.getSha();
                    sb.append(sha == null ? "-" : sha).append(' ')
                            .append(c.getTitle() == null ? "-" : c.getTitle())
                            .append('（').append(c.getAuthorName() == null ? "-" : c.getAuthorName())
                            .append(' ').append(datePart(c.getCreatedAt())).append("）\n");
                }
                sb.append("\n解读某次改动请用 gitlab_commit_diff（传 project 与 sha）");
                return sb.toString().trim();
            } catch (Exception e) {
                return friendly(e);
            }
        }

        /** ISO 时间串取日期部分（2026-05-08T10:00:00.000+08:00 → 2026-05-08），非 ISO 原样返回 */
        private static String datePart(String createdAt) {
            if (createdAt == null || createdAt.isEmpty()) {
                return "-";
            }
            int t = createdAt.indexOf('T');
            return t > 0 ? createdAt.substring(0, t) : createdAt;
        }
    }

    // ---- gitlab_commit_diff ----

    /** 单 commit 的文件 diff 正文 */
    @Service
    public static class CommitDiffTool extends Base {

        public CommitDiffTool(GitLabClient client, GlobalConfigStore configStore) {
            super(client, configStore);
        }

        @Override
        public String name() {
            return "gitlab_commit_diff";
        }

        @Override
        public String description() {
            return "查看 GitLab 项目某次提交的文件 diff 正文（改了哪些文件、每处怎么改的）。"
                    + "配合 gitlab_list_commits 使用：先用列表拿 sha，再解读改动。";
        }

        @Override
        public Map<String, Object> inputSchema() {
            Map<String, Object> props = new LinkedHashMap<>();
            props.put("project", strProp("项目名，须在全局配置的项目映射中（如 qdt）"));
            props.put("sha", strProp("提交 sha（短号即可）"));
            return schema(props, "project", "sha");
        }

        @Override
        public String execute(String user, String credential, long sessionId, Map<String, Object> args) {
            try {
                String repo = resolveRepo(args);
                if (repo == null) {
                    return unknownProject();
                }
                String sha = strArg(args, "sha");
                if (sha == null) {
                    return "参数错误：sha 不能为空";
                }
                List<GitFileDiff> diffs = client.commitDiff(repo, sha);
                if (diffs.isEmpty()) {
                    return "该提交无文件改动（或 sha 不存在）：" + sha;
                }
                StringBuilder sb = new StringBuilder();
                int limit = Math.min(diffs.size(), DIFF_MAX_FILES);
                for (int i = 0; i < limit; i++) {
                    GitFileDiff f = diffs.get(i);
                    sb.append("【").append(f.getNewPath() == null ? "-" : f.getNewPath()).append("】\n")
                            .append(f.getDiff() == null ? "" : f.getDiff()).append("\n\n");
                }
                if (diffs.size() > limit) {
                    sb.append("（其余 ").append(diffs.size() - limit).append(" 个文件略，可逐文件读取）");
                }
                return sb.toString().trim();
            } catch (Exception e) {
                return friendly(e);
            }
        }
    }
}
