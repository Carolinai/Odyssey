package org.odyssey.service;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JenkinsService 静态解析方法纯单测（spec-smart-support-m1 Task 9）：
 * 只测 parseJobsJson / parseBuildsJson / tailConsole，不起 Spring 上下文、不连网络
 * （Jenkins 实例不可达，网络调用由冒烟阶段人工验证）。
 */
class JenkinsServiceParseTest {

    // ---- parseJobsJson ----

    @Test
    void parseJobsJsonNormal() throws Exception {
        String json = "{\"jobs\":[{\"name\":\"capsapi\"},{\"name\":\"odyssey\"},{\"name\":\"_folders\"}]}";
        List<String> names = JenkinsService.parseJobsJson(json);
        assertEquals(Arrays.asList("capsapi", "odyssey", "_folders"), names);
    }

    @Test
    void parseJobsJsonEmpty() throws Exception {
        assertEquals(Collections.emptyList(), JenkinsService.parseJobsJson("{\"jobs\":[]}"));
    }

    // ---- parseBuildsJson ----

    @Test
    void parseBuildsJsonMixed() throws Exception {
        // 一条构建中（无 result），一条成功（带毫秒时间戳），一条结果为 null 且无时间戳
        String json = "{\"builds\":["
                + "{\"number\":123,\"building\":true,\"result\":null,\"timestamp\":1765000000123},"
                + "{\"number\":122,\"building\":false,\"result\":\"SUCCESS\",\"timestamp\":1730000000000},"
                + "{\"number\":121,\"building\":false,\"result\":null,\"timestamp\":0}"
                + "]}";
        List<String> lines = JenkinsService.parseBuildsJson(json);
        assertEquals(3, lines.size());
        // 构建中：显示「构建中」+ ISO 本地时间（时间戳 1765000000123 → 取系统时区格式化）
        assertTrue(lines.get(0).startsWith("#123 构建中 "), "实际输出：" + lines.get(0));
        assertTrue(lines.get(0).matches("#123 构建中 \\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}"),
                "时间应为秒级 ISO 本地时间，实际：" + lines.get(0));
        // 成功：#122 SUCCESS + ISO 本地时间（时间戳 0 毫秒即 1970-01-01，按本地时区偏移）
        assertEquals("#122 SUCCESS " + java.time.Instant.ofEpochMilli(1730000000000L)
                        .atZone(java.time.ZoneId.systemDefault()).toLocalDateTime()
                        .truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
                        .format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME),
                lines.get(1));
        // 无时间戳：只有 #号 + 结果占位
        assertEquals("#121 -", lines.get(2));
    }

    @Test
    void parseBuildsJsonEmpty() throws Exception {
        assertEquals(Collections.emptyList(), JenkinsService.parseBuildsJson("{\"builds\":[]}"));
    }

    // ---- tailConsole ----

    /** 构造 n 行文本：第 i 行内容为 line-i（1 起） */
    private static String lines(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= n; i++) {
            sb.append("line-").append(i).append('\n');
        }
        return sb.toString();
    }

    @Test
    void tailConsoleTruncatesWithHeader() {
        String out = JenkinsService.tailConsole(lines(1000), 100);
        // 头部说明：仅末尾 100 行，全文 1000 行
        assertTrue(out.startsWith("（仅末尾 100 行，全文 1000 行）\n"), "头部说明不符：" + out.substring(0, 40));
        String[] outLines = out.split("\r?\n");
        // 头部 1 行 + 正文 100 行
        assertEquals(101, outLines.length);
        assertEquals("line-901", outLines[1]);
        assertEquals("line-1000", outLines[100]);
    }

    @Test
    void tailConsoleKeepsAllWhenShorterThanLimit() {
        String out = JenkinsService.tailConsole(lines(50), 100);
        assertTrue(out.startsWith("（全文共 50 行）\n"), "不足上限时应全量返回并注明全文行数");
        String[] outLines = out.split("\r?\n");
        assertEquals(51, outLines.length);
        assertEquals("line-1", outLines[1]);
        assertEquals("line-50", outLines[50]);
    }

    @Test
    void tailConsoleHandlesTrailingBlankLines() {
        // 末尾多余空行/换行不应计入全文行数
        String out = JenkinsService.tailConsole(lines(10) + "\n\n", 5);
        assertTrue(out.contains("全文 10 行"));
        assertEquals("line-6", out.split("\r?\n")[1]);
    }

    @Test
    void tailConsoleHandlesEmptyAndNull() {
        assertEquals("（全文共 0 行）\n", JenkinsService.tailConsole("", 200));
        assertEquals("（全文共 0 行）\n", JenkinsService.tailConsole(null, 200));
    }
}
