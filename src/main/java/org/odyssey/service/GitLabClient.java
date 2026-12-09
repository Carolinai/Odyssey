package org.odyssey.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.odyssey.model.GitBlobHit;
import org.odyssey.model.GitCompare;
import org.odyssey.model.GitCommit;
import org.odyssey.model.GitFileDiff;
import org.odyssey.model.GitLabProject;
import org.odyssey.model.GlobalConfig;
import org.odyssey.store.GlobalConfigStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * GitLab API 客户端（v4，仅 REST，不 clone 仓库），预修复单分支对比用（spec-phase2 §3.2）。
 *
 * 配置为全局配置（gitlab_base_url / gitlab_api_token / gitlab_project_mapping），每次调用现读（热更新）。
 * 配置缺失或 Token 无效统一抛 {@link GitLabNotConfiguredException} —— 这是预修复单的降级信号：
 * 调用方捕获后转入 paste 模式（用户手动粘贴 commit 列表），不应作为意外错误上报。
 *
 * 仓库解析（resolveProject）优先级：全局配置映射 > 搜索结果精确路径 > 搜索回退启发式
 * （优先 -service- 仓库，如 qdt → mdzy-qdt/mdzy-qdt-service-qdtms）；全部未命中返回 empty，由上层标注跳过。
 *
 * 2026-11-13 实测：compare 接口 commits 全量返回、diffs 截断到 1000 个文件；
 * commit 标题普遍带 #工单号，是 AI 相关性过滤的关键信号；diff 正文按需走单 commit 接口。
 */
@Service
public class GitLabClient {

    private static final Logger log = LoggerFactory.getLogger(GitLabClient.class);

    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 60_000;
    private static final int PAGE_SIZE = 100;

    private final GlobalConfigStore configStore;
    private final ObjectMapper mapper = new ObjectMapper();

    public GitLabClient(GlobalConfigStore configStore) {
        this.configStore = configStore;
    }

    /** GitLab 未配置/Token 无效（可识别异常，预修复单据此转入 paste 降级模式） */
    public static class GitLabNotConfiguredException extends RuntimeException {
        public GitLabNotConfiguredException(String message) {
            super(message);
        }
    }

    // ---- 对外接口 ----

    /**
     * 解析环境数据的 project 名为 GitLab 仓库。找不到返回 empty（上层标注跳过，不报错）。
     *
     * @param projectName 环境数据 CodeEntry.project，如 qdt / dt / 药名生物
     */
    public Optional<GitLabProject> resolveProject(String projectName) throws IOException {
        GlobalConfig cfg = requireConfig();
        String name = projectName == null ? "" : projectName.trim();
        if (name.isEmpty()) {
            return Optional.empty();
        }

        // 1) 全局配置映射（如 qdt=mdzy-qdt/mdzy-qdt-service-qdtms）
        String mapped = cfg.getGitlabProjectMapping() == null ? null
                : cfg.getGitlabProjectMapping().get(name);
        if (mapped != null && !mapped.trim().isEmpty()) {
            return fetchProjectByPath(cfg, mapped.trim());
        }

        // 2) 搜索回退
        List<GitLabProject> candidates = searchProjects(cfg, name);
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(pickBest(candidates, name));
    }

    /**
     * 分支 commit 列表（refName 分支上可达的提交），per_page=100 翻页拉取至 max 条。
     * @param projectIdOrPath GitLab 项目 id（推荐用 resolveProject 得到的 id）
     */
    public List<GitCommit> listCommits(String projectIdOrPath, String refName, int max) throws IOException {
        GlobalConfig cfg = requireConfig();
        List<GitCommit> result = new ArrayList<>();
        for (int page = 1; result.size() < max; page++) {
            String url = api(cfg, "/api/v4/projects/" + encode(projectIdOrPath)
                    + "/repository/commits?ref_name=" + encode(refName)
                    + "&per_page=" + PAGE_SIZE + "&page=" + page);
            JsonNode node = getJson(cfg, url);
            List<GitCommit> batch = parseCommits(node);
            if (batch.isEmpty()) {
                break; // 翻到末页之后
            }
            result.addAll(batch);
        }
        if (result.size() > max) {
            result = result.subList(0, max);
        }
        log.info("GitLab commit 列表：project={} ref={} 共 {} 条", projectIdOrPath, refName, result.size());
        return result;
    }

    /**
     * 两分支对比：返回 to 分支有、from 分支没有的 commit（即 from 侧缺失的修复）。
     * 典型调用：compare(projectId, 客户环境分支, 基准分支 dev)。
     */
    public GitCompare compare(String projectIdOrPath, String from, String to) throws IOException {
        GlobalConfig cfg = requireConfig();
        String url = api(cfg, "/api/v4/projects/" + encode(projectIdOrPath)
                + "/repository/compare?from=" + encode(from) + "&to=" + encode(to));
        return parseCompare(getJson(cfg, url));
    }

    /** 单 commit 详情（含文件 diff 正文），按需拉取用于 AI 代码分析 */
    public List<GitFileDiff> commitDiff(String projectIdOrPath, String sha) throws IOException {
        GlobalConfig cfg = requireConfig();
        String url = api(cfg, "/api/v4/projects/" + encode(projectIdOrPath) + "/repository/commits/" + encode(sha));
        return parseCommitDetail(getJson(cfg, url));
    }

    /**
     * 按分支读仓库单个文件原文（raw API，两遍式定点读代码用，issue 26）。
     * 内容只在内存短暂持有（拼 AI 语料），不落盘。404 返回 null（上层按「文件不存在」跳过）。
     */
    public String fetchFileRaw(String projectIdOrPath, String path, String ref) throws IOException {
        GlobalConfig cfg = requireConfig();
        String url = api(cfg, "/api/v4/projects/" + encode(projectIdOrPath)
                + "/repository/files/" + encode(path) + "/raw?ref=" + encode(ref));
        return getRaw(cfg, url);
    }

    /**
     * 连通性测试（全局配置页「测试连通」按钮）：GET /api/v4/version。
     * 不抛异常，结果放入 ok/message。
     */
    public Map<String, Object> testConnectivity() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", false);
        String base = configStore.get().getGitlabBaseUrl();
        String token = configStore.get().getGitlabApiToken();
        if (isBlank(base) || isBlank(token)) {
            result.put("message", "GitLab 未配置：请在「系统管理 → 全局配置」中填写 GitLab Base URL 与 API Token");
            return result;
        }
        try {
            GlobalConfig cfg = configStore.get();
            JsonNode node = getJson(cfg, api(cfg, "/api/v4/version"));
            String version = node.path("version").asText("");
            result.put("ok", true);
            result.put("message", "GitLab 连通正常，版本 " + version);
        } catch (GitLabNotConfiguredException e) {
            result.put("message", e.getMessage());
        } catch (IOException e) {
            result.put("message", "连接失败：" + e.getMessage());
        }
        return result;
    }

    /**
     * 全局代码搜索（高级搜索 scope=blobs，需要 GitLab 开启 Elasticsearch/高级搜索），
     * 智能支持 GitLab 代码工具（spec-smart-support-m1 Task 8）用。
     *
     * @param projectIdOrPath GitLab 项目 id 或 path_with_namespace
     * @param query           搜索关键字
     * @param max             返回条数上限（>50 收敛为 50，GitLab blobs 搜索单页约定上限）
     */
    public List<GitBlobHit> searchCode(String projectIdOrPath, String query, int max) throws IOException {
        GlobalConfig cfg = requireConfig();
        int limit = Math.min(Math.max(max, 1), 50);
        List<GitBlobHit> result = new ArrayList<>();
        for (int page = 1; result.size() < limit; page++) {
            String url = api(cfg, "/api/v4/projects/" + encode(projectIdOrPath)
                    + "/search?scope=blobs&search=" + encode(query)
                    + "&per_page=" + limit + "&page=" + page);
            List<GitBlobHit> batch = parseBlobHits(getJson(cfg, url));
            if (batch.isEmpty()) {
                break; // 翻到末页之后
            }
            result.addAll(batch);
            if (batch.size() < limit) {
                break; // 本批不足一整页，说明已到末页，不必再翻
            }
        }
        if (result.size() > limit) {
            result = result.subList(0, limit);
        }
        log.info("GitLab 代码搜索：project={} query={} 共 {} 条", projectIdOrPath, query, result.size());
        return result;
    }

    // ---- 仓库解析 ----

    private Optional<GitLabProject> fetchProjectByPath(GlobalConfig cfg, String path) throws IOException {
        String url = api(cfg, "/api/v4/projects/" + encode(path));
        JsonNode node = getJson(cfg, url);
        if (node.path("id").isMissingNode() || node.path("id").isNull()) {
            return Optional.empty(); // 映射指向的仓库不存在（删除/无权限）
        }
        return Optional.of(parseProject(node));
    }

    private List<GitLabProject> searchProjects(GlobalConfig cfg, String name) throws IOException {
        String url = api(cfg, "/api/v4/projects?search=" + encode(name) + "&per_page=20");
        return parseProjects(getJson(cfg, url));
    }

    /**
     * 搜索结果择优：精确路径 > 路径以 /name 结尾 > 含 -service- 且含 name（qdt → mdzy-qdt-service-qdtms）
     * > 含 name；同级取路径最短者。
     */
    static GitLabProject pickBest(List<GitLabProject> candidates, String name) {
        String lower = name.toLowerCase();
        return candidates.stream()
                .sorted((a, b) -> Integer.compare(score(b, lower), score(a, lower)))
                .findFirst()
                .orElse(candidates.get(0));
    }

    /** 匹配得分：越高越好；同级再按路径长度取短 */
    private static int score(GitLabProject p, String lowerName) {
        String path = p.getPathWithNamespace() == null ? "" : p.getPathWithNamespace().toLowerCase();
        int score = 0;
        if (path.equals(lowerName) || path.endsWith("/" + lowerName)) {
            score += 100;
        } else if (path.contains("-service-" + lowerName) || path.contains("service-" + lowerName)) {
            score += 50;
        } else if (path.contains(lowerName)) {
            score += 10;
        }
        // service 仓库整体优先于 frontend/plugin 等
        if (path.contains("service")) {
            score += 5;
        }
        return score;
    }

    // ---- 解析（包级可见，供单元测试喂实测样例 JSON） ----

    static List<GitLabProject> parseProjects(JsonNode node) {
        List<GitLabProject> list = new ArrayList<>();
        for (JsonNode n : node) {
            list.add(parseProject(n));
        }
        return list;
    }

    static GitLabProject parseProject(JsonNode n) {
        GitLabProject p = new GitLabProject();
        p.setId(n.path("id").asInt());
        p.setPathWithNamespace(n.path("path_with_namespace").asText(null));
        p.setDefaultBranch(n.path("default_branch").asText(null));
        return p;
    }

    static List<GitCommit> parseCommits(JsonNode node) {
        List<GitCommit> list = new ArrayList<>();
        for (JsonNode n : node) {
            GitCommit c = new GitCommit();
            c.setSha(n.path("id").asText(null));
            c.setShortId(n.path("short_id").asText(null));
            c.setTitle(n.path("title").asText(null));
            c.setAuthorName(n.path("author_name").asText(null));
            c.setCreatedAt(n.path("created_at").asText(null));
            list.add(c);
        }
        return list;
    }

    static GitCompare parseCompare(JsonNode node) {
        GitCompare c = new GitCompare();
        c.setCommits(parseCommits(node.path("commits")));
        // diffs 被 GitLab 截断到 1000 个文件且体积大，只留文件路径（diff 正文按需走单 commit 接口）
        List<String> paths = new ArrayList<>();
        for (JsonNode d : node.path("diffs")) {
            String path = d.path("new_path").asText(null);
            if (path != null && !paths.contains(path)) {
                paths.add(path);
            }
        }
        c.setDiffPaths(paths);
        return c;
    }

    static List<GitFileDiff> parseCommitDetail(JsonNode node) {
        List<GitFileDiff> list = new ArrayList<>();
        for (JsonNode d : node.path("diffs")) {
            GitFileDiff f = new GitFileDiff();
            f.setOldPath(d.path("old_path").asText(null));
            f.setNewPath(d.path("new_path").asText(null));
            f.setDiff(d.path("diff").asText(null));
            list.add(f);
        }
        return list;
    }

    /**
     * blobs 搜索结果解析（包级可见，供单元测试喂实测样例 JSON）。
     * GitLab blobs scope 每条含 basename/data/path/startline/ref/project_id，行文本在 data 字段。
     */
    static List<GitBlobHit> parseBlobHits(JsonNode node) {
        List<GitBlobHit> list = new ArrayList<>();
        for (JsonNode n : node) {
            GitBlobHit h = new GitBlobHit();
            h.setPath(n.path("path").asText(null));
            h.setLineText(n.path("data").asText(""));
            list.add(h);
        }
        return list;
    }

    // ---- HTTP ----

    /** 读全局配置并校验；缺失抛 GitLabNotConfiguredException（每次调用现读，支持热更新） */
    private GlobalConfig requireConfig() {
        GlobalConfig cfg = configStore.get();
        if (isBlank(cfg.getGitlabBaseUrl()) || isBlank(cfg.getGitlabApiToken())) {
            throw new GitLabNotConfiguredException(
                    "GitLab 未配置：请在「系统管理 → 全局配置」中填写 GitLab Base URL 与 API Token");
        }
        return cfg;
    }

    private String api(GlobalConfig cfg, String pathAndQuery) {
        String base = cfg.getGitlabBaseUrl().trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + pathAndQuery;
    }

    private static String encode(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8"); // Java 8 没有 Charset 重载
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException("UTF-8 编码不可用", e); // 理论上不可达
        }
    }

    private JsonNode getJson(GlobalConfig cfg, String url) throws IOException {
        String text = getRaw(cfg, url);
        return mapper.readTree(text == null || text.isEmpty() ? "{}" : text);
    }

    /** 原文 GET（raw 文件接口用）：404 返回 null，401/403 抛配置异常，其余 >=400 抛 IOException */
    private String getRaw(GlobalConfig cfg, String url) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new java.net.URL(url).openConnection();
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestMethod("GET");
        conn.setRequestProperty("PRIVATE-TOKEN", cfg.getGitlabApiToken().trim());
        int status = conn.getResponseCode();
        if (status == 404) {
            if (conn.getErrorStream() != null) {
                conn.getErrorStream().close();
            }
            return null;
        }
        InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String text = readStream(in);
        if (status == 401 || status == 403) {
            throw new GitLabNotConfiguredException("GitLab Token 无效或无权限（HTTP " + status + "）");
        }
        if (status >= 400) {
            throw new IOException("GitLab 请求失败：HTTP " + status + "，" + abbreviate(text));
        }
        return text;
    }

    private static String readStream(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = in.read(chunk)) > 0) {
            buf.write(chunk, 0, n);
        }
        in.close();
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String abbreviate(String s) {
        if (s == null) {
            return "";
        }
        String flat = s.replaceAll("\\s+", " ").trim();
        return flat.length() > 200 ? flat.substring(0, 200) + "…" : flat;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
