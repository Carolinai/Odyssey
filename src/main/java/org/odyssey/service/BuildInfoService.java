package org.odyssey.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.odyssey.store.BuildInfoScanStore;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 构建（部署）信息采集服务：探测内网 Spring Boot 应用的 /actuator/info，
 * 提取应用名、分支、版本、提交、构建/提交时间与 dirty（工作区是否 dirty）。
 * 逻辑移植自同事脚本 WorkOrderNeed/fetch-build-info.sh，结果即时返回、不落库。
 * 出站探测用 JDK 自带的 HttpURLConnection（生产镜像运行时为 JRE 8，java.net.http 不可用）。
 */
@Service
public class BuildInfoService {

    private final BuildInfoScanStore scanStore;

    /** scanStore 允许为 null（纯单测直接 new 时不入库）；生产由 Spring 注入 */
    public BuildInfoService(BuildInfoScanStore scanStore) {
        this.scanStore = scanStore;
    }

    /** 端口展开上限：防止超大范围（如 1-65535）拖垮探测 */
    static final int MAX_PORTS = 1024;

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * 展开端口参数："8080" → [8080]，"9000-9100" → 9000..9100。
     * 空/null 入参返回默认 [8080] + 9000..9100（与源脚本一致）；非法项跳过；去重升序。
     * 展开后超过 {@link #MAX_PORTS} 个抛 IllegalArgumentException。
     */
    static List<Integer> expandPorts(List<String> portArgs) {
        List<String> args = (portArgs == null || portArgs.isEmpty())
                ? Arrays.asList("8080", "9000-9100") : portArgs;
        TreeSet<Integer> ports = new TreeSet<>();
        for (String arg : args) {
            String s = arg == null ? "" : arg.trim();
            if (s.isEmpty()) {
                continue;
            }
            int dash = s.indexOf('-');
            try {
                if (dash > 0) {
                    int start = Integer.parseInt(s.substring(0, dash));
                    int end = Integer.parseInt(s.substring(dash + 1));
                    for (int p = start; p <= end; p++) {
                        ports.add(p);
                    }
                } else {
                    ports.add(Integer.parseInt(s));
                }
            } catch (NumberFormatException e) {
                // 非法端口项按源脚本口径跳过，不让单个坏参数废掉整次扫描
            }
        }
        if (ports.size() > MAX_PORTS) {
            throw new IllegalArgumentException("端口数量超过上限 " + MAX_PORTS);
        }
        return new ArrayList<>(ports);
    }

    /**
     * 解析 /actuator/info 响应体，输出 7 列：app、branch、version、commit、buildTime、commitTime、dirty。
     * 无 build/git 字段返回 null（调用方归为「非Actuator」）；缺失字段降级为 "-"。
     * commit 返回完整值，展示层（前端）自行截前 8 位。
     */
    static String[] parseInfo(JsonNode body) {
        if (body == null || body.isMissingNode() || body.isNull()
                || (!body.has("build") && !body.has("git"))) {
            return null;
        }
        JsonNode build = body.path("build");
        JsonNode git = body.path("git");
        // 应用名：build.artifact 回落 build.name
        String app = text(build.path("artifact"));
        if ("-".equals(app)) {
            app = text(build.path("name"));
        }
        // 版本：build.version 回落 git.build.version
        String version = text(build.path("version"));
        if ("-".equals(version)) {
            version = text(git.path("build").path("version"));
        }
        // commit：id 为对象取 full 否则 abbrev，为字符串直接取
        JsonNode id = git.path("commit").path("id");
        String commit;
        if (id.isObject()) {
            commit = text(id.path("full"));
            if ("-".equals(commit)) {
                commit = text(id.path("abbrev"));
            }
        } else {
            commit = text(id);
        }
        // 构建时间：顶层 build.time 回落 git.build.time（git-build-info 插件把 build 嵌在 git 下）
        String buildTime = epoch(build.path("time"));
        if ("-".equals(buildTime)) {
            buildTime = epoch(git.path("build").path("time"));
        }
        return new String[]{
                app,
                text(git.path("branch")),
                version,
                commit,
                buildTime,
                epoch(git.path("commit").path("time")),
                text(git.path("dirty"))
        };
    }

    /** JsonNode 转展示文本：缺失/空串一律 "-"（含 dirty 的 true/false 与 null） */
    private static String text(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "-";
        }
        String s = node.asText();
        return s.isEmpty() ? "-" : s;
    }

    /** 时间节点取 epochSecond 格式化为 yyyy-MM-dd HH:mm:ss（系统时区）；无该字段时 "-"。
     *  epochSecond 兼容数字与数字字符串两种形态（git-build-info 插件实测输出字符串） */
    private static String epoch(JsonNode timeNode) {
        JsonNode sec = timeNode == null ? null : timeNode.path("epochSecond");
        if (sec == null) {
            return "-";
        }
        if (sec.isNumber()) {
            return TIME_FMT.format(Instant.ofEpochSecond(sec.longValue()).atZone(ZoneId.systemDefault()));
        }
        String s = sec.asText();
        return s.matches("\\d+") ? TIME_FMT.format(Instant.ofEpochSecond(Long.parseLong(s)).atZone(ZoneId.systemDefault())) : "-";
    }

    // ---------- 并发探测（对应源脚本的并发 curl 部分） ----------

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 扫描请求：ips 可多个；ports 支持范围写法（"9000-9100"）；fullScan=true 时忽略 ports 改扫 1-65535；
     *  timeout 秒、concurrency 缺省同源脚本（2/20） */
    public static class ScanRequest {
        private List<String> ips;
        private List<String> ports;
        private Integer timeout;
        private Integer concurrency;
        private Boolean fullScan;

        public List<String> getIps() { return ips; }
        public void setIps(List<String> ips) { this.ips = ips; }
        public List<String> getPorts() { return ports; }
        public void setPorts(List<String> ports) { this.ports = ports; }
        public Integer getTimeout() { return timeout; }
        public void setTimeout(Integer timeout) { this.timeout = timeout; }
        public Integer getConcurrency() { return concurrency; }
        public void setConcurrency(Integer concurrency) { this.concurrency = concurrency; }
        public Boolean getFullScan() { return fullScan; }
        public void setFullScan(Boolean fullScan) { this.fullScan = fullScan; }
    }

    /** 单个 IP:端口的探测结果行；status 口径见类注释与 Global Constraints */
    public static class ScanRow {
        private String ip;
        private int port;
        private String status;
        private String app;
        private String branch;
        private String version;
        private String commit;
        private String buildTime;
        private String commitTime;
        private String dirty;

        public String getIp() { return ip; }
        public void setIp(String ip) { this.ip = ip; }
        public int getPort() { return port; }
        public void setPort(int port) { this.port = port; }
        public String getStatus() { return status; }
        public void setStatus(String status) { this.status = status; }
        public String getApp() { return app; }
        public void setApp(String app) { this.app = app; }
        public String getBranch() { return branch; }
        public void setBranch(String branch) { this.branch = branch; }
        public String getVersion() { return version; }
        public void setVersion(String version) { this.version = version; }
        public String getCommit() { return commit; }
        public void setCommit(String commit) { this.commit = commit; }
        public String getBuildTime() { return buildTime; }
        public void setBuildTime(String buildTime) { this.buildTime = buildTime; }
        public String getCommitTime() { return commitTime; }
        public void setCommitTime(String commitTime) { this.commitTime = commitTime; }
        public String getDirty() { return dirty; }
        public void setDirty(String dirty) { this.dirty = dirty; }
    }

    /** 扫描结果：全部行 + 三类汇总计数 + 入库后的扫描 id（未入库时为 null） */
    public static class ScanResult {
        private List<ScanRow> rows;
        private int okCount;
        private int noInfoCount;
        private int noRespCount;
        private Long scanId;

        public List<ScanRow> getRows() { return rows; }
        public void setRows(List<ScanRow> rows) { this.rows = rows; }
        public int getOkCount() { return okCount; }
        public void setOkCount(int okCount) { this.okCount = okCount; }
        public int getNoInfoCount() { return noInfoCount; }
        public void setNoInfoCount(int noInfoCount) { this.noInfoCount = noInfoCount; }
        public int getNoRespCount() { return noRespCount; }
        public void setNoRespCount(int noRespCount) { this.noRespCount = noRespCount; }
        public Long getScanId() { return scanId; }
        public void setScanId(Long scanId) { this.scanId = scanId; }
    }

    /** 全端口扫描范围：1-65535（放开 expandPorts 的 1024 上限，仅全端口模式使用） */
    static List<Integer> fullScanPorts() {
        List<Integer> ports = new ArrayList<>(65535);
        for (int p = 1; p <= 65535; p++) {
            ports.add(p);
        }
        return ports;
    }

    /**
     * 扫描入口：fullScan=true 时忽略 ports 改扫 1-65535。
     */
    public ScanResult scan(ScanRequest req) {
        int timeoutSec = (req.getTimeout() != null && req.getTimeout() > 0) ? req.getTimeout() : 2;
        int concurrency = (req.getConcurrency() != null && req.getConcurrency() > 0) ? req.getConcurrency() : 20;
        boolean fullScan = Boolean.TRUE.equals(req.getFullScan());
        List<Integer> ports = fullScan ? fullScanPorts() : expandPorts(req.getPorts());
        // ips：trim、去空白项与重复项（前端已 trim，这里兜底）
        List<String> ips = new ArrayList<>();
        if (req.getIps() != null) {
            for (String ip : req.getIps()) {
                String s = ip == null ? "" : ip.trim();
                if (!s.isEmpty() && !ips.contains(s)) {
                    ips.add(s);
                }
            }
        }
        ScanResult result = probeAll(ips, ports, timeoutSec, concurrency, fullScan);
        // 扫描完成自动入库（spec 增补 §3）：主记录 + 有响应明细；纯单测无 store 时跳过
        if (scanStore != null) {
            String ipsDesc = String.join(",", ips);
            String portsDesc = fullScan ? "1-65535" : String.join(", ", req.getPorts());
            long id = scanStore.insert(ipsDesc, portsDesc, fullScan, timeoutSec, concurrency,
                    result.getRows(), result.getOkCount(), result.getNoInfoCount(), result.getNoRespCount());
            result.setScanId(id);
        }
        return result;
    }

    /**
     * 并发探测所有 ip × 端口 的 /actuator/info，汇总为结果。
     * 状态口径：OK / HTTP x（200 以外）/ 非Actuator（200 但无 build/git）/ 无构建信息（四主字段全 "-"）/ 未响应（连接失败或超时）。
     * rows 按 ip、port 升序；全端口模式下「未响应」行不进 rows（6 万行 DOM 会卡且无查询价值），计数保留。
     */
    ScanResult probeAll(List<String> ips, List<Integer> ports, int timeoutSec, int concurrency, boolean fullScan) {
        List<ScanRow> rows = Collections.synchronizedList(new ArrayList<>());
        int total = ips.size() * ports.size();
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, Math.min(concurrency, total)));
        try {
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            for (String ip : ips) {
                for (int port : ports) {
                    futures.add(CompletableFuture.runAsync(() -> rows.add(probe(ip, port, timeoutSec)), pool));
                }
            }
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        } finally {
            pool.shutdown();
        }

        rows.sort(Comparator.comparing(ScanRow::getIp).thenComparingInt(ScanRow::getPort));
        ScanResult result = new ScanResult();
        int ok = 0, noInfo = 0, noResp = 0;
        List<ScanRow> out = new ArrayList<>();
        for (ScanRow r : rows) {
            if ("OK".equals(r.getStatus())) ok++;
            else if ("未响应".equals(r.getStatus())) {
                noResp++;
                continue; // 全端口模式不返回未响应行
            } else noInfo++;
            out.add(r);
        }
        if (!fullScan) {
            // 非全端口模式：未响应行也进入结果表（扫描目标少，可逐行查看）
            List<ScanRow> withNoResp = new ArrayList<>(rows.size());
            for (ScanRow r : rows) {
                withNoResp.add(r);
            }
            result.setRows(withNoResp);
        } else {
            result.setRows(out);
        }
        result.setOkCount(ok);
        result.setNoInfoCount(noInfo);
        result.setNoRespCount(noResp);
        return result;
    }

    /**
     * 单点探测：GET http://ip:port/actuator/info，任何网络异常归为「未响应」。
     * 用 HttpURLConnection（生产运行时为 JRE 8，java.net.http 不可用；与项目出站调用惯例一致）。
     */
    private ScanRow probe(String ip, int port, int timeoutSec) {
        ScanRow row = new ScanRow();
        row.setIp(ip);
        row.setPort(port);
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL("http://" + ip + ":" + port + "/actuator/info").openConnection();
            conn.setConnectTimeout(timeoutSec * 1000);
            conn.setReadTimeout(timeoutSec * 1000);
            int code = conn.getResponseCode();
            if (code != 200) {
                // code < 0 = 非 HTTP 服务的响应（如 SSH banner，实测返回 -1），归为「非Actuator」
                row.setStatus(code < 0 ? "非Actuator" : "HTTP " + code);
                return row;
            }
            // actuator 响应为 UTF-8，显式指定（zh-CN Windows 平台默认编码是 GBK，不能省）
            String body;
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream buf = new ByteArrayOutputStream()) {
                byte[] chunk = new byte[8192];
                int n;
                while ((n = in.read(chunk)) > 0) {
                    buf.write(chunk, 0, n);
                }
                body = new String(buf.toByteArray(), StandardCharsets.UTF_8);
            }
            String[] cols;
            try {
                cols = parseInfo(MAPPER.readTree(body));
            } catch (Exception e) {
                cols = null; // 200 但响应体不是 JSON（如登录页 HTML）
            }
            if (cols == null) {
                row.setStatus("非Actuator");
                return row;
            }
            if ("----".equals(cols[0] + cols[1] + cols[2] + cols[3])) {
                row.setStatus("无构建信息");
                return row;
            }
            row.setStatus("OK");
            row.setApp(cols[0]);
            row.setBranch(cols[1]);
            row.setVersion(cols[2]);
            row.setCommit(cols[3]);
            row.setBuildTime(cols[4]);
            row.setCommitTime(cols[5]);
            row.setDirty(cols[6]);
            return row;
        } catch (Exception e) {
            // 连接拒绝、超时、未知主机等一律「未响应」（对应源脚本 curl 的 HTTP 000）
            row.setStatus("未响应");
            return row;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }
}
