package org.odyssey.store;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.model.PreRepair;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 预修复单存储测试：建表幂等 + 状态机流转（pending → running → done/failed）+ 列表。
 */
class PreRepairStoreTest {

    @TempDir
    Path tempDir;

    private JdbcTemplate jdbc;
    private PreRepairStore store;

    @BeforeEach
    void setUp() {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("odyssey.db"));
        jdbc = new JdbcTemplate(ds);
        new TicketSchemaInitializer(jdbc).run(null);
        store = new PreRepairStore(jdbc);
    }

    @Test
    void 新建默认pending并可查回() {
        long id = store.insert("MPMsadtYjJgE5C6A", 378800, "tester");

        PreRepair r = store.findById(id);
        assertNotNull(r);
        assertEquals("MPMsadtYjJgE5C6A", r.getTicketUuid());
        assertEquals(378800, r.getTicketNumber());
        assertEquals("pending", r.getStatus());
        assertEquals("tester", r.getCreatedBy());
        assertNotNull(r.getCreatedAt());
    }

    @Test
    void 状态机流转_done路径() {
        long id = store.insert("t1", 1, "tester");

        store.markRunning(id, "api", "/dev");
        PreRepair r = store.findById(id);
        assertEquals("running", r.getStatus());
        assertEquals("api", r.getCompareMode());
        assertEquals("/dev", r.getBaseBranch());

        store.markDone(id, "# 预修复单内容");
        r = store.findById(id);
        assertEquals("done", r.getStatus());
        assertEquals("# 预修复单内容", r.getContentMd());
        assertNotNull(r.getFinishedAt());
    }

    @Test
    void 状态机流转_失败路径与降级模式() {
        long id = store.insert("t2", 2, "tester");

        store.markRunning(id, "paste", "/dev");
        store.markFailed(id, "GitLab 不可达");

        PreRepair r = store.findById(id);
        assertEquals("failed", r.getStatus());
        assertEquals("paste", r.getCompareMode());
        assertEquals("GitLab 不可达", r.getError());
    }

    @Test
    void 列表_按时间倒序与按工单过滤() {
        long id1 = store.insert("t1", 1, "tester");
        store.markDone(id1, "内容1");
        long id2 = store.insert("t1", 1, "tester");
        store.markFailed(id2, "失败");
        store.insert("t2", 2, "tester");

        List<PreRepair> all = store.listRecent(10);
        assertEquals(3, all.size());
        assertEquals(id2, all.get(0).getId(), "新建的在前（倒序）");

        List<PreRepair> byTicket = store.listByTicket("t1");
        assertEquals(2, byTicket.size());
    }
}
