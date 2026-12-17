package org.odyssey.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.model.OnesComment;
import org.odyssey.model.OnesHistory;
import org.odyssey.model.OnesRef;
import org.odyssey.model.OnesTaskMessages;
import org.odyssey.model.OnesTicket;
import org.odyssey.model.UserConfig;
import org.odyssey.store.GlobalConfigStore;
import org.odyssey.store.InsightStore;
import org.odyssey.store.TicketSchemaInitializer;
import org.odyssey.store.TicketStore;
import org.odyssey.store.TaskStore;
import org.odyssey.store.UserConfigStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工单同步编排测试：假 ONES 客户端 + 真实 SQLite，覆盖全量、增量、失败、
 * Cookie 个人化（未配置拦截 / 自动同步取 Cookie）路径。
 */
class TicketSyncServiceTest {

    /** 测试用触发用户（同步用其个人 Cookie） */
    private static final String TEST_USER = "tester";

    @TempDir
    Path tempDir;

    private TicketStore store;
    private UserConfigStore configStore;
    private GlobalConfigStore globalConfigStore;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("odyssey.db"));
        jdbc = new JdbcTemplate(ds);
        new TicketSchemaInitializer(jdbc).run(null);
        store = new TicketStore(jdbc);
        configStore = new UserConfigStore(tempDir);
        globalConfigStore = new GlobalConfigStore(tempDir);
    }

    /** 给测试用户配置一份个人 Cookie（手动同步前置条件） */
    private void saveUserCookie(String user) {
        UserConfig cfg = new UserConfig();
        cfg.setOnesCookie("ones-uid=test;");
        configStore.save(user, cfg);
    }

    /** 构造被测服务（附真实依赖；AI 配置默认未保存，经验提炼联动即便触发也只空转） */
    private TicketSyncService newService(OnesClient client) {
        TaskExecutor taskExecutor = new TaskExecutor(new TaskStore(jdbc));
        // AI 配置已全局化：网关客户端统一读 GlobalConfigStore（configStore 仅承载 ONES Cookie 等个人项）
        org.odyssey.store.GlobalConfigStore aiConfigStore = new org.odyssey.store.GlobalConfigStore(tempDir);
        InsightService insightService = new InsightService(
                new InsightStore(jdbc), new AiGatewayClient(aiConfigStore), configStore,
                new TicketImageStore(tempDir, client), client, tempDir);
        PreRepairService preRepairService = new PreRepairService(
                new org.odyssey.store.PreRepairStore(jdbc), store,
                new org.odyssey.store.EnvironmentStore(tempDir.resolve("envs")),
                new GitLabClient(globalConfigStore),
                new AiGatewayClient(aiConfigStore), configStore,
                new TicketImageStore(tempDir, new OnesClient()), new OnesClient(),
                taskExecutor);
        return new TicketSyncService(client, store, configStore, globalConfigStore,
                taskExecutor, insightService, preRepairService,
                new SemanticIndexService(store,
                        new org.odyssey.store.EmbeddingStore(jdbc),
                        new AiGatewayClient(aiConfigStore)));
    }

    // ---- 假客户端 ----

    /** 固定返回 t1（全量）/ t2（增量）两张工单，动态流各一条评论 + 一条历史 */
    private OnesClient fakeClient(AtomicInteger fullCalls, AtomicInteger incCalls) {
        return new OnesClient() {
            @Override
            public List<OnesTicket> fetchTicketsCreatedSince(String cookie, long sinceMs) {
                fullCalls.incrementAndGet();
                return Collections.singletonList(ticket("t1", 100, "张三公司"));
            }

            @Override
            public List<OnesTicket> fetchTicketsUpdatedSince(String cookie, long sinceMs) {
                incCalls.incrementAndGet();
                return Collections.singletonList(ticket("t2", 200, "李四公司"));
            }

            @Override
            public Map<String, String> fetchUserNames(String cookie) {
                Map<String, String> names = new HashMap<>();
                names.put("u1", "张三");
                return names;
            }

            @Override
            public OnesTaskMessages fetchMessages(String cookie, String taskUuid) {
                OnesTaskMessages m = new OnesTaskMessages();
                // 评论 uuid 全局唯一（真实 ONES 语义），跨工单不能撞 uuid
                m.getComments().add(new OnesComment("c-" + taskUuid, taskUuid, "u1", 1000L, "已修复"));
                m.getHistories().add(new OnesHistory(taskUuid, 2000L, "u1", "状态", "待办", "已处理"));
                return m;
            }
        };
    }

    private OnesTicket ticket(String uuid, int number, String customer) {
        OnesTicket t = new OnesTicket();
        t.setUuid(uuid);
        t.setNumber(number);
        t.setName("工单" + number);
        t.setStatusCategory("done");
        t.setStatusName("已处理");
        t.setCustomerUuid("c-" + customer);
        t.setCustomerName(customer);
        t.setCreateTimeMs(1793615397426L);
        t.setServerUpdateStampMs(1793615404029L);
        t.getProducts().add(new OnesRef("p1", "QMS"));
        return t;
    }

    /** 等待同步结束（最多 5 秒） */
    private void awaitSync(TicketSyncService service) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (service.isRunning() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        Thread.sleep(100); // finally 中清进度状态
    }

    /** 等待自动生成的预修复单落终态（最多 10 秒） */
    private void awaitPreRepairDone() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10000;
        while (System.currentTimeMillis() < deadline) {
            String status = jdbc.queryForObject(
                    "SELECT status FROM pre_repair LIMIT 1", String.class);
            if (!"pending".equals(status) && !"running".equals(status)) {
                break;
            }
            Thread.sleep(100);
        }
    }

    @Test
    void 首次手动同步走全量_二次走增量_水位推进() throws Exception {
        AtomicInteger fullCalls = new AtomicInteger();
        AtomicInteger incCalls = new AtomicInteger();
        TicketSyncService service = newService(fakeClient(fullCalls, incCalls));
        saveUserCookie(TEST_USER);

        assertTrue(service.startSync("manual", TEST_USER), "首次触发应成功");
        awaitSync(service);

        // 全量落库：工单 + 产品线 + 动态流 + 用户缓存
        assertEquals("工单100", jdbc.queryForObject(
                "SELECT name FROM ticket WHERE uuid = 't1'", String.class));
        assertEquals("QMS", jdbc.queryForObject(
                "SELECT product_name FROM ticket_product WHERE ticket_uuid = 't1'", String.class));
        assertEquals("张三", jdbc.queryForObject(
                "SELECT from_name FROM ticket_comment WHERE uuid = 'c-t1'", String.class));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM ticket_history WHERE ticket_uuid = 't1'", Integer.class));
        assertEquals("张三", jdbc.queryForObject(
                "SELECT name FROM ones_user WHERE uuid = 'u1'", String.class));
        // 解决时间随同步落库（issue 25）：最后一次转入已解决类状态的历史时间
        assertEquals(2000L, ((Number) jdbc.queryForMap(
                "SELECT resolved_at FROM ticket WHERE uuid = 't1'").get("resolved_at")).longValue());

        // 水位与成功时间推进，同步日志 done 且计数正确
        assertNotNull(store.getState(TicketSyncService.KEY_WATERMARK));
        assertNotNull(store.getState(TicketSyncService.KEY_LAST_SUCCESS));
        assertNull(store.getState(TicketSyncService.KEY_LAST_ERROR));
        Map<String, Object> logRow = store.recentSyncLogs(1).get(0);
        assertEquals("full", logRow.get("type"));
        assertEquals("manual", logRow.get("trigger_type"));
        assertEquals("done", logRow.get("status"));
        assertEquals(1, ((Number) logRow.get("ticket_count")).intValue());
        assertEquals(1, ((Number) logRow.get("comment_count")).intValue());

        // 有水位后触发走增量：写入 t2
        String watermark = store.getState(TicketSyncService.KEY_WATERMARK);
        service.startSync("manual", TEST_USER);
        awaitSync(service);
        assertEquals(1, incCalls.get(), "有水位应走增量拉取");
        assertEquals("工单200", jdbc.queryForObject(
                "SELECT name FROM ticket WHERE uuid = 't2'", String.class));
        // 增量同步同样重算解决时间（issue 25）
        assertEquals(2000L, ((Number) jdbc.queryForMap(
                "SELECT resolved_at FROM ticket WHERE uuid = 't2'").get("resolved_at")).longValue());
        assertTrue(store.recentSyncLogs(1).get(0).get("type").toString().equals("incremental"));

        // 幂等：同一批增量再跑一次，t2 动态流不产生重复数据
        service.startSync("manual", TEST_USER);
        awaitSync(service);
        assertEquals(2, incCalls.get(), "第二次触发仍走增量");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM ticket_comment WHERE ticket_uuid = 't2'", Integer.class));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM ticket_comment WHERE ticket_uuid = 't1'", Integer.class));

        assertNotNull(store.getState(TicketSyncService.KEY_WATERMARK));
        // 水位只推进不回退
        assertTrue(Long.parseLong(store.getState(TicketSyncService.KEY_WATERMARK)) >= Long.parseLong(watermark));
        assertEquals(1, fullCalls.get(), "全量拉取只应发生一次");
    }

    @Test
    void 同步失败_水位不动_失败原因可查_进度清空() throws Exception {
        OnesClient failing = new OnesClient() {
            @Override
            public List<OnesTicket> fetchTicketsCreatedSince(String cookie, long sinceMs) {
                throw new OnesClient.OnesAuthException("ONES Cookie 已失效，请管理员到「系统管理 → 全局配置」更新");
            }
        };
        TicketSyncService service = newService(failing);
        saveUserCookie(TEST_USER);

        assertTrue(service.startSync("manual", TEST_USER));
        awaitSync(service);

        Map<String, Object> logRow = store.recentSyncLogs(1).get(0);
        assertEquals("failed", logRow.get("status"));
        assertTrue(String.valueOf(logRow.get("error")).contains("Cookie 已失效"));
        assertNull(store.getState(TicketSyncService.KEY_WATERMARK), "失败不应推进水位");
        assertTrue(String.valueOf(store.getState(TicketSyncService.KEY_LAST_ERROR)).contains("Cookie"));
        assertNull(store.getState(TicketSyncService.KEY_CURRENT), "结束后进度应清空");

        // 失败后再次触发仍可执行（running 标志复位）
        assertTrue(service.startSync("manual", TEST_USER));
        awaitSync(service);
    }

    @Test
    void 未配置Cookie时手动同步被拦截_记录失败日志并引导() throws Exception {
        TicketSyncService service = newService(
                fakeClient(new AtomicInteger(), new AtomicInteger()));

        assertTrue(service.startSync("manual", "无配置用户"));
        awaitSync(service);

        Map<String, Object> logRow = store.recentSyncLogs(1).get(0);
        assertEquals("failed", logRow.get("status"));
        assertTrue(String.valueOf(logRow.get("error")).contains("全局配置"),
                "失败原因应含引导文案（ONES Cookie 已全局化，指向全局配置）");
        assertTrue(String.valueOf(store.getState(TicketSyncService.KEY_LAST_ERROR)).contains("ONES Cookie"));
        assertNull(store.getState(TicketSyncService.KEY_WATERMARK), "未拉取数据不应推进水位");
    }

    @Test
    void 无人配置Cookie时自动同步跳过_有人配置则用其Cookie执行() throws Exception {
        TicketSyncService service = newService(
                fakeClient(new AtomicInteger(), new AtomicInteger()));

        // 没有任何用户配置 Cookie：自动同步直接跳过，不产生同步日志
        assertTrue(service.startSync("auto", null));
        awaitSync(service);
        assertTrue(store.recentSyncLogs(20).isEmpty(), "跳过时不应产生同步日志");
        assertNull(store.getState(TicketSyncService.KEY_LAST_ERROR));

        // 任一用户配置后：自动同步用该用户的 Cookie 正常执行，并记住同步用户
        saveUserCookie(TEST_USER);
        assertTrue(service.startSync("auto", null));
        awaitSync(service);
        assertEquals("done", store.recentSyncLogs(1).get(0).get("status"));
        assertEquals(TEST_USER, store.getState(TicketSyncService.KEY_LAST_SYNC_USER));
        assertNotNull(store.getState(TicketSyncService.KEY_WATERMARK));
    }

    @Test
    void 状态快照包含最近日志与运行标志() throws Exception {
        TicketSyncService service = newService(fakeClient(new AtomicInteger(), new AtomicInteger()));
        saveUserCookie(TEST_USER);
        service.startSync("manual", TEST_USER);
        awaitSync(service);

        Map<String, Object> status = service.statusSnapshot();
        assertEquals(false, status.get("running"));
        assertNotNull(status.get("last_success_at"));
        assertNotNull(status.get("recent_logs"));
        assertEquals(1, ((List<?>) status.get("recent_logs")).size());
    }

    /**
     * 经验提炼开关全局化（三期改造）：全局 insightAutoEnabled 显式 true/false 直接生效；
     * 全局未设置（null）时回退查任一用户的个人开关（存量兼容）。
     */
    @Test
    void 经验提炼开关全局优先_未设置回退个人存量开关() throws Exception {
        // 全局显式 false：即使个人开关开着也不提炼（全局为准）
        org.odyssey.model.GlobalConfig off = globalConfigStore.get();
        off.setInsightAutoEnabled(false);
        globalConfigStore.save(off);
        UserConfig withSwitch = new UserConfig();
        withSwitch.setOnesCookie("ones-uid=test;");
        withSwitch.setInsightAutoEnabled(true);
        configStore.save(TEST_USER, withSwitch);
        TicketSyncService service = newService(fakeClient(new AtomicInteger(), new AtomicInteger()));
        service.startSync("manual", TEST_USER);
        awaitSync(service);
        Thread.sleep(200);
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM task WHERE type = 'insight_batch'", Integer.class),
                "全局显式 false 应以全局为准，不触发经验提炼");

        // 全局显式 true：触发提炼联动任务（个人开关无关）
        org.odyssey.model.GlobalConfig on = globalConfigStore.get();
        on.setInsightAutoEnabled(true);
        globalConfigStore.save(on);
        service.startSync("manual", TEST_USER);
        awaitSync(service);
        assertTrue(awaitTaskRow("insight_batch"), "全局 true 应触发经验提炼联动任务");

        // 全局未设置（null）：回退个人存量开关——个人开启仍生效
        org.odyssey.model.GlobalConfig unset = globalConfigStore.get();
        unset.setInsightAutoEnabled(null);
        globalConfigStore.save(unset);
        service.startSync("manual", TEST_USER);
        awaitSync(service);
        assertTrue(awaitTaskRow("insight_batch"), "全局未设置时应回退个人存量开关");

        // 清理全局配置（本类共享同一 @TempDir/config.yaml，防开关泄入其他用例）
        globalConfigStore.save(new org.odyssey.model.GlobalConfig());
        jdbc.update("DELETE FROM task WHERE type = 'insight_batch'");
    }

    /** 轮询等待指定类型的后台任务行出现（最多 3 秒） */
    private boolean awaitTaskRow(String type) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            Integer n = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM task WHERE type = ?", Integer.class, type);
            if (n != null && n > 0) {
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }

    @Test
    void 预修复单自动开关开启时_同步后对新工单生成_已有记录的跳过() throws Exception {
        org.odyssey.model.GlobalConfig g = globalConfigStore.get();
        g.setPreRepairAutoEnabled(true);
        globalConfigStore.save(g);
        TicketSyncService service = newService(fakeClient(new AtomicInteger(), new AtomicInteger()));
        saveUserCookie(TEST_USER);

        // 全量同步拉到 t1（新增）→ 自动生成一条预修复单记录
        service.startSync("manual", TEST_USER);
        awaitSync(service);

        // 生成是异步任务体，等它落终态（GitLab 未配置很快 failed）
        awaitPreRepairDone();

        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pre_repair WHERE ticket_uuid = 't1'", Integer.class));
        assertEquals(TEST_USER, jdbc.queryForObject(
                "SELECT created_by FROM pre_repair WHERE ticket_uuid = 't1'", String.class));
        // GitLab 未配置（测试目录无 GitLab 配置）→ 状态 failed，但生成动作确实发生了
        assertEquals("failed", jdbc.queryForObject(
                "SELECT status FROM pre_repair WHERE ticket_uuid = 't1'", String.class));

        // 幂等：再同步一次同一工单（增量再拉到 t2 时 t1 不重复生成）
        service.startSync("manual", TEST_USER);
        awaitSync(service);
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pre_repair WHERE ticket_uuid = 't1'", Integer.class),
                "已有预修复单记录的工单不得重复生成");
    }

    @Test
    void 预修复单自动开关关闭时_同步后不产生生成记录() throws Exception {
        TicketSyncService service = newService(fakeClient(new AtomicInteger(), new AtomicInteger()));
        saveUserCookie(TEST_USER);

        service.startSync("manual", TEST_USER);
        awaitSync(service);

        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pre_repair", Integer.class),
                "开关关闭（默认）不得产生任何自动生成记录");
    }
}
