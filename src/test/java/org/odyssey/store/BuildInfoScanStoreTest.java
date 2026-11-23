package org.odyssey.store;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.service.BuildInfoService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 构建信息扫描历史存储层测试：真实 SQLite，覆盖插入回读、未响应行入库、倒序与删除。
 */
class BuildInfoScanStoreTest {

    @TempDir
    Path tempDir;

    private BuildInfoScanStore store;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("odyssey.db"));
        jdbc = new JdbcTemplate(ds);
        store = new BuildInfoScanStore(jdbc); // 构造时建表
    }

    /** 构造一列扫描行：1 个 OK、1 个 HTTP 404、1 个未响应 */
    private List<BuildInfoService.ScanRow> sampleRows() {
        BuildInfoService.ScanRow ok = new BuildInfoService.ScanRow();
        ok.setIp("10.0.106.110");
        ok.setPort(9001);
        ok.setStatus("OK");
        ok.setApp("gateway");
        ok.setBranch("dev");
        ok.setVersion("dev-SNAPSHOT");
        ok.setCommit("91a40d3d");
        ok.setBuildTime("2026-11-20 23:16:10");
        ok.setCommitTime("2026-11-20 22:46:28");
        ok.setDirty("false");

        BuildInfoService.ScanRow nf = new BuildInfoService.ScanRow();
        nf.setIp("10.0.106.110");
        nf.setPort(8080);
        nf.setStatus("HTTP 404");

        BuildInfoService.ScanRow dead = new BuildInfoService.ScanRow();
        dead.setIp("10.0.106.110");
        dead.setPort(1);
        dead.setStatus("未响应");

        return Arrays.asList(ok, nf, dead);
    }

    private long insertSample() {
        return store.insert("10.0.106.110", "8080, 9000-9100", false, 2, 20,
                sampleRows(), 1, 1, 1);
    }

    @Test
    void 插入后主记录与有响应明细可回读() {
        long id = insertSample();
        BuildInfoScanStore.ScanRecord rec = store.getScan(id);
        assertEquals("10.0.106.110", rec.getIps());
        assertEquals("8080, 9000-9100", rec.getPortsDesc());
        assertFalse(rec.isFullScan());
        assertEquals(2, rec.getTimeout());
        assertEquals(20, rec.getConcurrency());
        assertEquals(1, rec.getOkCount());
        assertEquals(1, rec.getNoInfoCount());
        assertEquals(1, rec.getNoRespCount());
        assertEquals(3, rec.getTotalProbes());

        List<BuildInfoService.ScanRow> rows = store.rows(id);
        // 未响应行也入库（2026-11-21 增量：配合前端「查看全部状态」过滤，历史明细需含未响应行）；
        // rows 按 ip、port 升序（1 < 8080 < 9001）
        assertEquals(3, rows.size());
        assertEquals("未响应", rows.get(0).getStatus());
        assertEquals(1, rows.get(0).getPort());
        assertEquals("HTTP 404", rows.get(1).getStatus());
        assertEquals(8080, rows.get(1).getPort());
        assertEquals("OK", rows.get(2).getStatus());
        assertEquals(9001, rows.get(2).getPort());
        assertEquals("gateway", rows.get(2).getApp());
    }

    @Test
    void history默认按时间倒序() {
        insertSample();
        try {
            Thread.sleep(5); // 保证 scan_time 不同
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        long second = store.insert("127.0.0.1", "9001", false, 2, 20, sampleRows(), 1, 1, 1);
        List<BuildInfoScanStore.ScanRecord> list = store.history(50);
        assertEquals(2, list.size());
        assertEquals(second, list.get(0).getId()); // 最新在前
    }

    @Test
    void history_limit生效() {
        for (int i = 0; i < 3; i++) {
            insertSample();
        }
        assertEquals(2, store.history(2).size());
    }

    @Test
    void delete删除主记录与明细() {
        long id = insertSample();
        assertTrue(store.delete(id));
        assertNull(store.getScan(id));
        assertTrue(store.rows(id).isEmpty());
        assertFalse(store.delete(id)); // 再删一次：不存在返回 false
    }

    @Test
    void getScan不存在时返回null() {
        assertNull(store.getScan(999));
    }
}
