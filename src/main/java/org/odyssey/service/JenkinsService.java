package org.odyssey.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.odyssey.config.JenkinsProperties;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Jenkins 脚本代理：执行 Groovy 脚本并解析结果。
 * 单线路：服务器直连配置的 base-url（内网地址，2026-11 已打通）。
 * 注意：提交给 Jenkins 的脚本必须为纯 ASCII——该版本 Jenkins 对表单中的
 * 非 ASCII 字符解析会直接 500；中文只在「输出结果」中出现没有问题。
 */
@Service
public class JenkinsService {

    private static final Pattern PRE_BLOCK = Pattern.compile("<pre>([\\s\\S]*?)</pre>");
    /** 连接超时 */
    private static final int CONNECT_TIMEOUT = 3_000;
    private static final int READ_TIMEOUT = 30_000;

    /** 列出全部视图及备注的脚本（纯 ASCII，输出行格式 VIEW|视图名|备注） */
    private static final String LIST_VIEWS_SCRIPT =
            "import jenkins.model.Jenkins\n"
            + "Jenkins.instance.getViews().each { v ->\n"
            + "    def d = v.getDescription()\n"
            + "    println \"VIEW|\" + v.getViewName() + \"|\" + (d == null ? \"\" : d)\n"
            + "}";

    private final JenkinsProperties props;
    private final ObjectMapper jsonMapper = new ObjectMapper();

    public JenkinsService(JenkinsProperties props) {
        this.props = props;
    }

    /**
     * 会话 Cookie 存储，键为「用户@主机:端口」。
     * Jenkins 的 CSRF crumb 与 Web 会话（JSESSIONID）绑定，会话必须按用户隔离：
     * 全局共享时后取 crumb 的用户会覆盖前者的会话，前者提交脚本即 403（No valid crumb）。
     */
    private static final Map<String, Map<String, String>> COOKIE_STORE = new java.util.concurrent.ConcurrentHashMap<>();

    /** 请求前回带该用户在该主机上的会话 Cookie */
    private static void applyCookies(String username, HttpURLConnection conn) {
        Map<String, String> cookies = COOKIE_STORE.get(cookieKey(username, conn));
        if (cookies == null || cookies.isEmpty()) {
            return;
        }
        StringBuilder ck = new StringBuilder();
        for (Map.Entry<String, String> c : cookies.entrySet()) {
            if (ck.length() > 0) {
                ck.append("; ");
            }
            ck.append(c.getKey()).append('=').append(c.getValue());
        }
        conn.setRequestProperty("Cookie", ck.toString());
    }

    /** 响应后记录该用户在该主机上的会话 Cookie */
    private static void storeCookies(String username, HttpURLConnection conn) {
        Map<String, List<String>> fields = conn.getHeaderFields();
        if (fields == null) {
            return;
        }
        for (Map.Entry<String, List<String>> entry : fields.entrySet()) {
            if (entry.getKey() == null || !"Set-Cookie".equalsIgnoreCase(entry.getKey())) {
                continue;
            }
            for (String header : entry.getValue()) {
                int end = header.indexOf(';');
                String kv = end < 0 ? header : header.substring(0, end);
                int eq = kv.indexOf('=');
                if (eq > 0) {
                    COOKIE_STORE.computeIfAbsent(cookieKey(username, conn),
                            k -> new java.util.LinkedHashMap<>())
                            .put(kv.substring(0, eq).trim(), kv.substring(eq + 1).trim());
                }
            }
        }
    }

    private static String cookieKey(String username, HttpURLConnection conn) {
        return (username == null ? "" : username) + "@"
                + conn.getURL().getHost() + ":" + conn.getURL().getPort();
    }

    /** Jenkins 视图信息 */
    public static class ViewInfo {
        private final String name;
        private final String desc;

        public ViewInfo(String name, String desc) {
            this.name = name;
            this.desc = desc;
        }

        public String getName() {
            return name;
        }

        public String getDesc() {
            return desc;
        }
    }

    public String getBaseUrl() {
        // 展示/拼视图详情链接用：始终返回配置的真实地址（用户浏览器可达）
        return props.getBaseUrl() == null ? "" : props.getBaseUrl().replaceAll("/+$", "");
    }

    /** 单线路调用：直连配置的 base-url，连接层失败与业务错误均直接抛出 */
    private <T> T forAnyBase(BaseCall<T> call) {
        String base = getBaseUrl();
        if (base.isEmpty()) {
            throw new IllegalStateException("未配置 Jenkins 连接（jenkins.base-url）");
        }
        try {
            return call.run(base);
        } catch (IllegalStateException e) {
            throw e; // HTTP 状态类错误保持原样
        } catch (Exception e) {
            throw new IllegalStateException("Jenkins 连接失败：" + e.getMessage(), e);
        }
    }

    private interface BaseCall<T> {
        T run(String base) throws Exception;
    }

    public List<ViewInfo> fetchViews(String username, String credential) {
        String output = executeScript(username, credential, LIST_VIEWS_SCRIPT);
        List<ViewInfo> views = new ArrayList<>();
        for (String line : output.split("\r?\n")) {
            if (!line.startsWith("VIEW|")) {
                continue;
            }
            String[] parts = line.split("\\|", -1);
            if (parts.length >= 3) {
                String desc = parts[2].trim();
                views.add(new ViewInfo(parts[1].trim(), desc.isEmpty() ? null : desc));
            }
        }
        return views;
    }

    /**
     * 校验 Jenkins 账号凭据（登录用）：调 /me/api/json，
     * HTTP 200 返回显示名（fullName，空则退回账号名）；
     * 401/403 视为凭据错误返回 null。
     */
    public String authenticate(String username, String credential) {
        return forAnyBase(base -> {
            HttpURLConnection conn = (HttpURLConnection) new URL(base + "/me/api/json").openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT);
            conn.setReadTimeout(READ_TIMEOUT);
            conn.setRequestProperty("Authorization", basicAuth(username, credential));

            int status = conn.getResponseCode();
            if (status == 200) {
                String body = readStream(conn.getInputStream());
                JsonNode node = jsonMapper.readTree(body);
                String fullName = node.path("fullName").asText("");
                return fullName.trim().isEmpty() ? username : fullName.trim();
            }
            if (status == 401 || status == 403) {
                return null;
            }
            // 消费并关闭流，避免连接泄漏
            readStream(status < 400 ? conn.getInputStream() : conn.getErrorStream());
            throw new IllegalStateException("Jenkins 账号校验失败（HTTP " + status + "）");
        });
    }

    /** 执行 Groovy 脚本，返回结果 <pre> 块中的纯文本 */
    private String executeScript(String username, String credential, String script) {
        return forAnyBase(base -> {
            String crumb = fetchCrumb(base, username, credential);

            HttpURLConnection conn = (HttpURLConnection) new URL(base + "/script").openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(CONNECT_TIMEOUT);
            conn.setReadTimeout(READ_TIMEOUT);
            conn.setDoOutput(true);
            conn.setRequestProperty("Authorization", basicAuth(username, credential));
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
            if (crumb != null) {
                conn.setRequestProperty("Jenkins-Crumb", crumb);
            }
            applyCookies(username, conn);

            String body = "script=" + java.net.URLEncoder.encode(script, "UTF-8")
                    + "&Submit=Run";
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }

            int status = conn.getResponseCode();
            storeCookies(username, conn);
            String html = readStream(
                    status < 400 ? conn.getInputStream() : conn.getErrorStream());
            if (status != 200) {
                throw new IllegalStateException("Jenkins 脚本执行失败（HTTP " + status + "）");
            }

            // 结果在响应 HTML 的最后一个 <pre> 块中
            Matcher matcher = PRE_BLOCK.matcher(html);
            String last = null;
            while (matcher.find()) {
                last = matcher.group(1);
            }
            return last == null ? "" : unescapeHtml(last);
        });
    }

    /** 获取 CSRF crumb；未启用 CSRF 时返回 null */
    private String fetchCrumb(String base, String username, String credential) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(base + "/crumbIssuer/api/json").openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(CONNECT_TIMEOUT);
        conn.setReadTimeout(READ_TIMEOUT);
        conn.setRequestProperty("Authorization", basicAuth(username, credential));
        applyCookies(username, conn);

        int status = conn.getResponseCode();
        storeCookies(username, conn);
        if (status == 404) {
            return null; // 未启用 CSRF
        }
        String body = readStream(status < 400 ? conn.getInputStream() : conn.getErrorStream());
        if (status != 200) {
            throw new IllegalStateException("获取 Jenkins crumb 失败（HTTP " + status + "），请检查账号凭据");
        }
        JsonNode node = jsonMapper.readTree(body);
        return node.path("crumb").asText(null);
    }

    /** 拼接 Basic 认证头（密码或 API Token 通用） */
    private String basicAuth(String username, String credential) {
        String token = username + ":" + credential;
        return "Basic " + Base64.getEncoder().encodeToString(token.getBytes(StandardCharsets.UTF_8));
    }

    private String readStream(java.io.InputStream in) throws Exception {
        if (in == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    /** Jenkins 输出中的基础 HTML 实体还原 */
    private static String unescapeHtml(String text) {
        return text.replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'");
    }

    // ================== 智能支持 Jenkins 查询（spec-smart-support-m1 Task 9） ==================
    //
    // 与上面 Groovy 脚本通道不同，本节走 Jenkins 标准 REST JSON 接口：
    // GET 请求不需要 crumb，仅 Basic Auth。credential 参数为「用户名:API Token/密码」
    // 组合串（工具层用提问用户名 + 会话凭据拼出），解析方法为包级可见静态方法供单测。

    /** 任务列表接口一次最多拉取的任务数 */
    private static final int JOBS_FETCH_MAX = 200;
    /** 构建列表接口一次最多拉取的构建数 */
    private static final int BUILDS_FETCH_MAX = 20;
    /** 构建时间戳格式化（本地时区，秒级 ISO-8601，如 2026-12-08T10:30:00） */
    private static final java.time.format.DateTimeFormatter BUILD_TIME_FMT =
            java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    /**
     * 列出 Jenkins 任务名：GET {base}/api/json?tree=jobs[name]{0,200}，
     * 客户端按 keyword 过滤（大小写不敏感，任务名 contains），max 收敛到 [1,30]。
     * 失败以 IllegalStateException 抛中文消息（「Jenkins 未配置」「Jenkins 认证失败…」等），
     * 由工具层转友好文本返回，不向模型抛出。
     */
    public List<String> listJobs(String credential, String keyword, int max) {
        if (getBaseUrl().isEmpty()) {
            throw new IllegalStateException("Jenkins 未配置");
        }
        int limit = Math.max(1, Math.min(30, max));
        String json = forAnyBase(base -> httpGet(
                base + "/api/json?tree=jobs[name]{0," + JOBS_FETCH_MAX + "}", credential));
        List<String> names;
        try {
            names = parseJobsJson(json);
        } catch (Exception e) {
            throw new IllegalStateException("Jenkins 任务列表解析失败：" + e.getMessage(), e);
        }
        // 客户端过滤：keyword 大小写不敏感 contains
        String kw = keyword == null ? "" : keyword.trim().toLowerCase();
        List<String> result = new ArrayList<>();
        for (String name : names) {
            if (kw.isEmpty() || name.toLowerCase().contains(kw)) {
                result.add(name);
                if (result.size() >= limit) {
                    break;
                }
            }
        }
        return result;
    }

    /**
     * 列出任务最近构建：GET {base}/job/{job}/api/json?tree=builds[number,building,result,timestamp]{0,20}，
     * 输出行格式「#号 构建中/结果 ISO本地时间」。失败以 IllegalStateException 抛中文消息。
     */
    public List<String> listBuilds(String credential, String job, int max) {
        if (job == null || job.trim().isEmpty()) {
            throw new IllegalStateException("参数错误：job 不能为空");
        }
        if (getBaseUrl().isEmpty()) {
            throw new IllegalStateException("Jenkins 未配置");
        }
        int limit = Math.max(1, Math.min(BUILDS_FETCH_MAX, max));
        String json = forAnyBase(base -> httpGet(
                base + "/job/" + jobPath(job) + "/api/json?tree=builds[number,building,result,timestamp]{0,"
                        + BUILDS_FETCH_MAX + "}", credential));
        List<String> lines;
        try {
            lines = parseBuildsJson(json);
        } catch (Exception e) {
            throw new IllegalStateException("Jenkins 构建列表解析失败：" + e.getMessage(), e);
        }
        return lines.size() > limit ? lines.subList(0, limit) : lines;
    }

    /**
     * 读取构建控制台日志末尾：GET {base}/job/{job}/{build}/consoleText，
     * 只返回末尾 tailLines 行（收敛到 [1,500]，缺省 200），
     * 头部注明「（仅末尾 N 行，全文 XX 行）」。任何失败均返回友好中文文本，不抛出。
     */
    public String consoleText(String credential, String job, int build, int tailLines) {
        try {
            if (job == null || job.trim().isEmpty()) {
                return "参数错误：job 不能为空";
            }
            int tail = tailLines <= 0 ? 200 : Math.max(1, Math.min(500, tailLines));
            String text = forAnyBase(base -> httpGet(
                    base + "/job/" + jobPath(job) + "/" + build + "/consoleText", credential));
            return tailConsole(text, tail);
        } catch (IllegalStateException e) {
            // HTTP 状态/配置类错误：消息本身已是友好中文文案
            return e.getMessage();
        } catch (Exception e) {
            return "Jenkins 调用失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    /** 解析 /api/json?tree=jobs[name] 响应，返回任务名列表（包级可见供单测） */
    static List<String> parseJobsJson(String json) throws Exception {
        List<String> names = new ArrayList<>();
        JsonNode jobs = new ObjectMapper().readTree(json).path("jobs");
        for (JsonNode job : jobs) {
            names.add(job.path("name").asText(""));
        }
        return names;
    }

    /** 解析构建列表 JSON，输出「#号 构建中/结果 ISO本地时间」行（包级可见供单测） */
    static List<String> parseBuildsJson(String json) throws Exception {
        List<String> lines = new ArrayList<>();
        JsonNode builds = new ObjectMapper().readTree(json).path("builds");
        for (JsonNode b : builds) {
            StringBuilder sb = new StringBuilder("#").append(b.path("number").asInt(0)).append(' ');
            if (b.path("building").asBoolean(false)) {
                sb.append("构建中");
            } else {
                String result = b.path("result").asText("");
                sb.append(result.isEmpty() ? "-" : result);
            }
            long ts = b.path("timestamp").asLong(0);
            if (ts > 0) {
                // 毫秒时间戳 → 本地时区 ISO 时间（截到秒，避免毫秒小数干扰阅读）
                String iso = BUILD_TIME_FMT.format(java.time.Instant.ofEpochMilli(ts)
                        .atZone(java.time.ZoneId.systemDefault()).toLocalDateTime()
                        .truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
                sb.append(' ').append(iso);
            }
            lines.add(sb.toString());
        }
        return lines;
    }

    /** 控制台日志尾行截取：全文不足 n 行时全量返回，否则头部注明「（仅末尾 n 行，全文 XX 行）」（包级可见供单测） */
    static String tailConsole(String text, int n) {
        List<String> lines = new ArrayList<>(Arrays.asList(
                (text == null ? "" : text).split("\r?\n")));
        // readStream 每行补 '\n'，split 会多出一个尾部空串，去掉
        while (!lines.isEmpty() && lines.get(lines.size() - 1).trim().isEmpty()) {
            lines.remove(lines.size() - 1);
        }
        int total = lines.size();
        if (total <= n) {
            return "（全文共 " + total + " 行）\n" + String.join("\n", lines);
        }
        StringBuilder sb = new StringBuilder("（仅末尾 ").append(n).append(" 行，全文 ").append(total).append(" 行）");
        for (int i = total - n; i < total; i++) {
            sb.append('\n').append(lines.get(i));
        }
        return sb.toString();
    }

    /** job 参数转 URL 路径：按 '/' 分段逐段编码，兼容文件夹任务（如 folder/job） */
    private static String jobPath(String job) {
        StringBuilder sb = new StringBuilder();
        for (String seg : job.trim().split("/")) {
            if (seg.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('/');
            }
            try {
                sb.append(java.net.URLEncoder.encode(seg, "UTF-8"));
            } catch (java.io.UnsupportedEncodingException e) {
                sb.append(seg); // UTF-8 恒可用，理论不到达
            }
        }
        return sb.toString();
    }

    /** GET Jenkins REST 接口（credential 为「用户名:凭据」组合串的 Basic Auth），非 200 抛中文 IllegalStateException */
    private String httpGet(String url, String credential) throws Exception {
        int colon = credential == null ? -1 : credential.indexOf(':');
        String username = colon >= 0 ? credential.substring(0, colon) : "";
        String secret = colon >= 0 ? credential.substring(colon + 1) : "";
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(CONNECT_TIMEOUT);
        conn.setReadTimeout(READ_TIMEOUT);
        conn.setRequestProperty("Authorization", basicAuth(username, secret));

        int status = conn.getResponseCode();
        String body = readStream(status < 400 ? conn.getInputStream() : conn.getErrorStream());
        if (status == 401 || status == 403) {
            throw new IllegalStateException("Jenkins 认证失败（HTTP " + status + "），请检查账号凭据");
        }
        if (status == 404) {
            throw new IllegalStateException("任务不存在（HTTP 404），请确认任务名与构建号");
        }
        if (status != 200) {
            throw new IllegalStateException("Jenkins 请求失败（HTTP " + status + "）");
        }
        return body;
    }
}
