package org.odyssey.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * BuildInfoService 纯逻辑单测：端口展开与 /actuator/info 构建信息解析。
 * 样例 JSON 结构对齐 WorkOrderNeed/fetch-build-info.sh 的 jq 提取式（96-105 行）。
 */
class BuildInfoServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();

    /** 与实现同一口径的期望时间格式：epochSecond → 系统时区 yyyy-MM-dd HH:mm:ss */
    private static String fmt(long epochSecond) {
        return Instant.ofEpochSecond(epochSecond).atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    @Test
    void expandPorts_空入参默认8080与9000到9100() {
        List<Integer> ports = BuildInfoService.expandPorts(null);
        assertEquals(102, ports.size());
        assertEquals(8080, ports.get(0));
        assertTrue(ports.contains(9000));
        assertTrue(ports.contains(9100));
    }

    @Test
    void expandPorts_范围展开去重升序跳过非法项() {
        List<Integer> ports = BuildInfoService.expandPorts(List.of("9001-9003", "8080", "abc", "9001-9003"));
        assertEquals(List.of(8080, 9001, 9002, 9003), ports);
    }

    @Test
    void expandPorts_超过1024个端口抛异常() {
        assertThrows(IllegalArgumentException.class, () -> BuildInfoService.expandPorts(List.of("1-65535")));
    }

    @Test
    void parseInfo_build与git齐全() throws Exception {
        // commit.id 为对象时取 full（台账裁决：返回完整值，截断仅由前端展示层处理）
        String json = "{"
                + "\"build\":{\"artifact\":\"odyssey\",\"version\":\"1.2.3\","
                + "\"time\":{\"epochSecond\":1763636045}},"
                + "\"git\":{\"branch\":\"feature_workorder\","
                + "\"commit\":{\"id\":{\"full\":\"f79814b1aaa1234\",\"abbrev\":\"f79814b1\"},"
                + "\"time\":{\"epochSecond\":1763636000}},"
                + "\"dirty\":false}}";
        String[] cols = BuildInfoService.parseInfo(mapper.readTree(json));
        assertArrayEquals(new String[]{
                "odyssey", "feature_workorder", "1.2.3", "f79814b1aaa1234",
                fmt(1763636045), fmt(1763636000), "false"}, cols);
    }

    @Test
    void parseInfo_commitId为字符串时直接取() throws Exception {
        String json = "{\"git\":{\"commit\":{\"id\":\"abc123\"}}}";
        String[] cols = BuildInfoService.parseInfo(mapper.readTree(json));
        assertEquals("abc123", cols[3]);
    }

    @Test
    void parseInfo_无构建信息返回null() throws Exception {
        // 无 build/git 字段（如 health 聚合响应）应返回 null，由 scan 归为「非Actuator」
        assertNull(BuildInfoService.parseInfo(mapper.readTree("{\"status\":\"UP\"}")));
    }

    @Test
    void parseInfo_缺失字段降级为横杠() throws Exception {
        // 缺失字段一律 "-"，不出现 "null" 字样
        String[] cols = BuildInfoService.parseInfo(mapper.readTree("{\"git\":{\"branch\":\"dev\"}}"));
        assertArrayEquals(new String[]{"-", "dev", "-", "-", "-", "-", "-"}, cols);
    }

    @Test
    void parseInfo_epochSecond为数字字符串时也格式化() throws Exception {
        // 2026-11-20 实测 10.0.106.110:9001：git-build-info 插件输出的 epochSecond 是字符串而非数字
        String json = "{"
                + "\"git\":{\"branch\":\"dev\","
                + "\"build\":{\"version\":\"dev-SNAPSHOT\",\"time\":{\"epochSecond\":\"1795187770\"}},"
                + "\"commit\":{\"id\":{\"full\":\"91a40d3daa6e440ba05d89936c5c153301eec20b\"},"
                + "\"time\":{\"epochSecond\":\"1795165988\"}}}}";
        String[] cols = BuildInfoService.parseInfo(mapper.readTree(json));
        assertEquals(fmt(1795187770L), cols[4]);
        assertEquals(fmt(1795165988L), cols[5]);
    }

    // ---------- scan 并发探测（Task 2） ----------

    /** 与 parseInfo_build与git齐全 同一数据的 /actuator/info 响应体 */
    private static final String FULL_INFO_JSON = "{"
            + "\"build\":{\"artifact\":\"odyssey\",\"version\":\"1.2.3\","
            + "\"time\":{\"epochSecond\":1763636045}},"
            + "\"git\":{\"branch\":\"feature_workorder\","
            + "\"commit\":{\"id\":{\"full\":\"f79814b1aaa1234\",\"abbrev\":\"f79814b1\"},"
            + "\"time\":{\"epochSecond\":1763636000}},"
            + "\"dirty\":false}}";

    /** 起一个固定响应的 HttpServer（127.0.0.1 随机端口），用完须 server.stop(0) */
    private static HttpServer startServer(int status, String contentType, String body) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        server.createContext("/actuator/info", (HttpExchange ex) -> {
            ex.getResponseHeaders().set("Content-Type", contentType);
            ex.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        return server;
    }

    @Test
    void scan_本地HttpServer命中OK与HTTP404与未响应() throws Exception {
        HttpServer ok = startServer(200, "application/json", FULL_INFO_JSON);
        HttpServer notFound = startServer(404, "application/json", "{}");
        try {
            BuildInfoService.ScanRequest req = new BuildInfoService.ScanRequest();
            // ips 含空白项：应被跳过，不产生多余行
            req.setIps(List.of("127.0.0.1", " ", ""));
            req.setPorts(List.of(String.valueOf(ok.getAddress().getPort()),
                    String.valueOf(notFound.getAddress().getPort()), "1"));
            req.setTimeout(2);
            req.setConcurrency(3);
            BuildInfoService.ScanResult result = new BuildInfoService(null).scan(req);

            assertEquals(3, result.getRows().size());
            // rows 按 ip、port 升序
            assertTrue(IntStream.range(1, result.getRows().size()).allMatch(i ->
                    Comparator.comparing((BuildInfoService.ScanRow r) -> r.getIp())
                            .thenComparingInt(BuildInfoService.ScanRow::getPort)
                            .compare(result.getRows().get(i - 1), result.getRows().get(i)) < 0));
            for (BuildInfoService.ScanRow row : result.getRows()) {
                if (row.getPort() == ok.getAddress().getPort()) {
                    assertEquals("OK", row.getStatus());
                    assertEquals("odyssey", row.getApp());
                    assertEquals("feature_workorder", row.getBranch());
                    assertEquals("1.2.3", row.getVersion());
                    assertEquals("f79814b1aaa1234", row.getCommit());
                    assertEquals("false", row.getDirty());
                } else if (row.getPort() == notFound.getAddress().getPort()) {
                    assertEquals("HTTP 404", row.getStatus());
                } else {
                    assertEquals(1, row.getPort());
                    assertEquals("未响应", row.getStatus());
                }
            }
            assertEquals(1, result.getOkCount());
            assertEquals(1, result.getNoInfoCount());
            assertEquals(1, result.getNoRespCount());
        } finally {
            ok.stop(0);
            notFound.stop(0);
        }
    }

    @Test
    void scan_200非JSON归为非Actuator() throws Exception {
        HttpServer login = startServer(200, "text/html", "<html>login</html>");
        try {
            BuildInfoService.ScanRequest req = new BuildInfoService.ScanRequest();
            req.setIps(List.of("127.0.0.1"));
            req.setPorts(List.of(String.valueOf(login.getAddress().getPort())));
            req.setTimeout(2);
            req.setConcurrency(1);
            BuildInfoService.ScanResult result = new BuildInfoService(null).scan(req);

            assertEquals(1, result.getRows().size());
            assertEquals("非Actuator", result.getRows().get(0).getStatus());
            assertEquals(0, result.getOkCount());
            assertEquals(1, result.getNoInfoCount());
            assertEquals(0, result.getNoRespCount());
        } finally {
            login.stop(0);
        }
    }

    // ---------- 全端口扫描（增量 B） ----------

    @Test
    void fullScanPorts_1到65535() {
        List<Integer> ports = BuildInfoService.fullScanPorts();
        assertEquals(65535, ports.size());
        assertEquals(1, ports.get(0));
        assertEquals(65535, ports.get(65534));
    }

    @Test
    void probeAll_全端口模式未响应行不进rows但计数保留() throws Exception {
        HttpServer ok = startServer(200, "application/json", FULL_INFO_JSON);
        HttpServer notFound = startServer(404, "application/json", "{}");
        try {
            BuildInfoService.ScanResult result = new BuildInfoService(null).probeAll(
                    List.of("127.0.0.1"),
                    List.of(ok.getAddress().getPort(), notFound.getAddress().getPort(), 1),
                    2, 1, true);

            // 全端口模式：未响应行（端口 1）不进 rows，但计数保留
            assertEquals(2, result.getRows().size());
            assertEquals(1, result.getOkCount());
            assertEquals(1, result.getNoInfoCount());
            assertEquals(1, result.getNoRespCount());
        } finally {
            ok.stop(0);
            notFound.stop(0);
        }
    }

    @Test
    void probeAll_非全端口模式rows含未响应行() throws Exception {
        HttpServer ok = startServer(200, "application/json", FULL_INFO_JSON);
        try {
            BuildInfoService.ScanResult result = new BuildInfoService(null).probeAll(
                    List.of("127.0.0.1"), List.of(ok.getAddress().getPort(), 1), 2, 1, false);

            assertEquals(2, result.getRows().size());
            assertEquals(1, result.getOkCount());
            assertEquals(1, result.getNoRespCount());
        } finally {
            ok.stop(0);
        }
    }

    @Test
    void probeAll_非HTTP服务归为非Actuator() throws Exception {
        // 模拟 SSH 类服务：accept 后返回非 HTTP 文本。2026-11-21 实测 getResponseCode 返回 -1，
        // 旧实现输出「HTTP -1」误导，新口径归为「非Actuator」
        java.net.ServerSocket ss = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"));
        int port = ss.getLocalPort();
        Thread t = new Thread(() -> {
            try (java.net.Socket s = ss.accept()) {
                s.getOutputStream().write("SSH-2.0-OpenSSH_9.0\r\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                s.getOutputStream().flush();
                Thread.sleep(300);
            } catch (Exception ignored) { }
        });
        t.start();
        try {
            BuildInfoService.ScanResult result = new BuildInfoService(null).probeAll(
                    List.of("127.0.0.1"), List.of(port), 2, 1, false);

            assertEquals(1, result.getRows().size());
            assertEquals("非Actuator", result.getRows().get(0).getStatus());
        } finally {
            ss.close();
            t.join();
        }
    }
}
