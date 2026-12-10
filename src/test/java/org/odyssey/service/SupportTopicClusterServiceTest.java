package org.odyssey.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.odyssey.store.TaskStore;
import org.odyssey.store.TicketSchemaInitializer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 热门问题主题（AI 聚类）服务测试（spec-smart-support-m3 Task 5）：
 * - 聚类结果落库且 askId 幻觉号校验剔除（999 不存在被丢弃，count 按校验后重算）；
 * - 语料上限 1500 行且取最近优先（id 降序，最早的行被截断）；
 * - AI 未配置抛可读异常（信息含「全局 AI 未配置」），且不落任何结果行。
 * fake AI 照 brief 约定用 Mockito 直假 ai.chat 返回簇 JSON；
 * 任务体经 runForTest 同步执行（进度上报为无对应行 id，无落库副作用）。
 */
class SupportTopicClusterServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private JdbcTemplate jdbc;
    private AiGatewayClient ai;
    private SupportTopicClusterService service;

    @BeforeEach
    void setUp() {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("odyssey.db"));
        jdbc = new JdbcTemplate(ds);
        new TicketSchemaInitializer(jdbc).run(null);
        ai = mock(AiGatewayClient.class);
        // TaskExecutor 仅承载进度上报与异步提交；测试经 runForTest 同步直跑任务体
        service = new SupportTopicClusterService(jdbc, ai, new TaskExecutor(new TaskStore(jdbc)));
    }

    /** 直插一行提问（user/customer 固定，语料行格式断言可预期），返回自增 id */
    private long 插入提问(String question) {
        jdbc.update("INSERT INTO support_ask(session_id, user, question, ok, customer, created_at)"
                        + " VALUES (NULL, 'tester', ?, 1, '金斯瑞', ?)",
                question, System.currentTimeMillis());
        return jdbc.queryForObject("SELECT MAX(id) FROM support_ask", Long.class);
    }

    /** 放开 AI 配置桩：isConfigured=true、聚类模型覆盖为空 map */
    private void 允许AI() {
        when(ai.isConfigured()).thenReturn(true);
        when(ai.clusterModelBody()).thenReturn(Collections.emptyMap());
    }

    /** 用例 1：聚类落库且 askId 校验真实存在（幻觉号 999 被剔除） */
    @Test
    void 聚类落库且askId校验真实存在() throws Exception {
        插入提问("登录页面提示账号或密码错误");
        插入提问("登录一直失败，提示账号密码错误");
        允许AI();
        // fake AI 归并输出：999 是幻觉号，应被校验剔除；count 字段由服务按校验后 askIds 重算
        when(ai.chat(anyString(), anyString(), anyString(), anyList(), anyInt(), any(Map.class)))
                .thenReturn("[{\"topic\":\"登录失败\",\"count\":2,\"askIds\":[1,2,999]}]");

        service.runForTest("tester", 30);

        Map<String, Object> latest = service.latest();
        assertEquals(30, latest.get("days"));
        assertEquals(2, latest.get("corpus_count"));
        assertEquals("tester", latest.get("updated_by"));
        assertNotNull(latest.get("updated_at"), "updated_at 应落库");
        org.springframework.jdbc.core.JdbcTemplate jdbcTemplate = jdbc;
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM support_topic_cluster", Integer.class), "每次重跑插新行，当前应恰一行");

        com.fasterxml.jackson.databind.JsonNode clusters =
                MAPPER.readTree((String) latest.get("clusters_json"));
        assertEquals(1, clusters.size(), "两条相似提问应归并为 1 个簇");
        assertEquals("登录失败", clusters.get(0).path("topic").asText());
        assertEquals(2, clusters.get(0).path("count").asInt(), "count 按校验后 askIds 重算");
        // 999 不存在被剔除，只留真实存在的 1、2
        assertEquals(Arrays.asList(1L, 2L), Arrays.asList(
                clusters.get(0).path("askIds").get(0).asLong(),
                clusters.get(0).path("askIds").get(1).asLong()));
    }

    /** 用例 2：语料上限 1500 行，取最近优先（id 降序，最早 100 行被截断） */
    @Test
    void 语料上限1500行且取最近优先() {
        for (int i = 1; i <= 1600; i++) {
            jdbc.update("INSERT INTO support_ask(session_id, user, question, ok, customer, created_at)"
                            + " VALUES (NULL, 'tester', ?, 1, '金斯瑞', ?)",
                    "测试提问" + i, System.currentTimeMillis());
        }
        允许AI();
        when(ai.chat(anyString(), anyString(), anyString(), anyList(), anyInt(), any(Map.class)))
                .thenReturn("[]");

        service.runForTest("tester", 30);

        assertEquals(1500, service.latest().get("corpus_count"));
        // 取最近优先：参与聚类的是 id 101-1600，语料应含 #1600、不含被挤出的 #100 及更早
        ArgumentCaptor<String> prompts = ArgumentCaptor.forClass(String.class);
        verify(ai, atLeastOnce())
                .chat(anyString(), anyString(), prompts.capture(), anyList(), anyInt(), any(Map.class));
        StringBuilder all = new StringBuilder();
        for (String p : prompts.getAllValues()) {
            all.append(p).append('\n');
        }
        assertTrue(all.toString().contains("#1600 |"), "最近的问题应进语料");
        assertFalse(all.toString().contains("#100 |"), "超出上限的最早行应被截断");
    }

    /** 用例 3：AI 未配置抛可读异常（信息含「全局 AI 未配置」），且不落任何结果行 */
    @Test
    void AI未配置抛出可读异常() {
        // mock 默认 isConfigured() = false，无需额外打桩
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.runNow("tester", 30));
        assertTrue(e.getMessage().contains("全局 AI 未配置"), "异常信息应可读定位到配置入口");
        // 任务体路径同样拒绝（异步提交兜底，markFailed 语义为任务失败原因可读）
        assertThrows(IllegalStateException.class, () -> service.runForTest("tester", 30));
        // 未配置不落任何结果行（latest 为空 map）
        assertTrue(service.latest().isEmpty());
    }
}
