package org.odyssey.store;

import org.odyssey.service.BuildInfoService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 构建信息扫描历史存储层（spec 增补 §3）：SQLite 双表——主记录 + 明细行。
 * 每次扫描自动入库；明细含「未响应」行（2026-11-21 增量调整，配合前端按状态过滤；
 * 全端口模式未响应行在服务层已被剔除，不会入库）。全员共享，删除为物理删除（主+明细一并删，不记审计——非客户数据）。
 */
public class BuildInfoScanStore {

    private final JdbcTemplate jdbc;

    public BuildInfoScanStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        jdbc.execute("CREATE TABLE IF NOT EXISTS build_info_scan ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "scan_time INTEGER NOT NULL,"       // Unix 毫秒
                + "ips TEXT NOT NULL,"                 // 逗号分隔
                + "ports_desc TEXT NOT NULL,"          // 端口描述原文（全端口为「1-65535」）
                + "full_scan INTEGER NOT NULL DEFAULT 0,"
                + "timeout INTEGER,"
                + "concurrency INTEGER,"
                + "ok_count INTEGER NOT NULL,"
                + "no_info_count INTEGER NOT NULL,"
                + "no_resp_count INTEGER NOT NULL,"
                + "total_probes INTEGER NOT NULL)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS build_info_scan_row ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "scan_id INTEGER NOT NULL,"
                + "ip TEXT NOT NULL,"
                + "port INTEGER NOT NULL,"
                + "status TEXT NOT NULL,"
                + "app TEXT, branch TEXT, version TEXT,"
                + "commit_id TEXT, build_time TEXT, commit_time TEXT, dirty TEXT)"); // commit 是 SQLite 保留字，列名用 commit_id
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_build_info_scan_row_scan"
                + " ON build_info_scan_row(scan_id)");
    }

    /**
     * 入库一次扫描：主记录 + 有响应明细行，返回扫描 id。
     * @param portsDesc 端口描述原文（前端展示用），全端口传 "1-65535"
     * @param rows 全量结果行（未响应行也入库；全端口模式服务层已剔除）
     */
    public long insert(String ips, String portsDesc, boolean fullScan, Integer timeout, Integer concurrency,
                       List<BuildInfoService.ScanRow> rows, int okCount, int noInfoCount, int noRespCount) {
        long now = System.currentTimeMillis();
        // KeyHolder 在同一连接上取自增 id：SQLiteDataSource 每次 jdbc 调用开新连接，
        // 分开查 last_insert_rowid() 会拿到别的连接的 0
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO build_info_scan(scan_time, ips, ports_desc, full_scan, timeout, concurrency,"
                            + " ok_count, no_info_count, no_resp_count, total_probes) VALUES (?,?,?,?,?,?,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, now);
            ps.setString(2, ips);
            ps.setString(3, portsDesc);
            ps.setInt(4, fullScan ? 1 : 0);
            ps.setObject(5, timeout);
            ps.setObject(6, concurrency);
            ps.setInt(7, okCount);
            ps.setInt(8, noInfoCount);
            ps.setInt(9, noRespCount);
            ps.setInt(10, okCount + noInfoCount + noRespCount);
            return ps;
        }, keyHolder);
        long id = keyHolder.getKey().longValue();
        // 未响应行也入库（2026-11-21 增量：配合前端「查看全部状态」过滤）；
        // 全端口模式服务端本就不返回未响应行，此处自然不会存到
        for (BuildInfoService.ScanRow r : rows) {
            jdbc.update("INSERT INTO build_info_scan_row(scan_id, ip, port, status, app, branch, version,"
                            + " commit_id, build_time, commit_time, dirty) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                    id, r.getIp(), r.getPort(), r.getStatus(), r.getApp(), r.getBranch(), r.getVersion(),
                    r.getCommit(), r.getBuildTime(), r.getCommitTime(), r.getDirty());
        }
        return id;
    }

    /** 扫描记录列表（不含明细），默认时间倒序，最新在前 */
    public List<ScanRecord> history(int limit) {
        return jdbc.query("SELECT id, scan_time, ips, ports_desc, full_scan, timeout, concurrency,"
                        + " ok_count, no_info_count, no_resp_count, total_probes FROM build_info_scan"
                        + " ORDER BY scan_time DESC LIMIT ?",
                (rs, i) -> mapRecord(rs.getLong("id"), rs.getLong("scan_time"), rs.getString("ips"),
                        rs.getString("ports_desc"), rs.getInt("full_scan"), rs.getInt("timeout"),
                        rs.getInt("concurrency"), rs.getInt("ok_count"), rs.getInt("no_info_count"),
                        rs.getInt("no_resp_count"), rs.getInt("total_probes")),
                limit);
    }

    /** 单条主记录；不存在返回 null */
    public ScanRecord getScan(long id) {
        List<ScanRecord> list = jdbc.query("SELECT id, scan_time, ips, ports_desc, full_scan, timeout, concurrency,"
                        + " ok_count, no_info_count, no_resp_count, total_probes FROM build_info_scan WHERE id = ?",
                (rs, i) -> mapRecord(rs.getLong("id"), rs.getLong("scan_time"), rs.getString("ips"),
                        rs.getString("ports_desc"), rs.getInt("full_scan"), rs.getInt("timeout"),
                        rs.getInt("concurrency"), rs.getInt("ok_count"), rs.getInt("no_info_count"),
                        rs.getInt("no_resp_count"), rs.getInt("total_probes")),
                id);
        return list.isEmpty() ? null : list.get(0);
    }

    /** 某次扫描的有响应明细行，按 ip、port 升序 */
    public List<BuildInfoService.ScanRow> rows(long id) {
        return jdbc.query("SELECT ip, port, status, app, branch, version, commit_id, build_time, commit_time, dirty"
                        + " FROM build_info_scan_row WHERE scan_id = ? ORDER BY ip, port",
                (rs, i) -> {
                    BuildInfoService.ScanRow r = new BuildInfoService.ScanRow();
                    r.setIp(rs.getString("ip"));
                    r.setPort(rs.getInt("port"));
                    r.setStatus(rs.getString("status"));
                    r.setApp(rs.getString("app"));
                    r.setBranch(rs.getString("branch"));
                    r.setVersion(rs.getString("version"));
                    r.setCommit(rs.getString("commit_id"));
                    r.setBuildTime(rs.getString("build_time"));
                    r.setCommitTime(rs.getString("commit_time"));
                    r.setDirty(rs.getString("dirty"));
                    return r;
                },
                id);
    }

    /** 物理删除主记录与明细；目标不存在返回 false */
    public boolean delete(long id) {
        jdbc.update("DELETE FROM build_info_scan_row WHERE scan_id = ?", id);
        return jdbc.update("DELETE FROM build_info_scan WHERE id = ?", id) > 0;
    }

    private static ScanRecord mapRecord(long id, long scanTime, String ips, String portsDesc, int fullScan,
                                        int timeout, int concurrency, int okCount, int noInfoCount,
                                        int noRespCount, int totalProbes) {
        ScanRecord rec = new ScanRecord();
        rec.setId(id);
        rec.setScanTime(scanTime);
        rec.setIps(ips);
        rec.setPortsDesc(portsDesc);
        rec.setFullScan(fullScan != 0);
        rec.setTimeout(timeout);
        rec.setConcurrency(concurrency);
        rec.setOkCount(okCount);
        rec.setNoInfoCount(noInfoCount);
        rec.setNoRespCount(noRespCount);
        rec.setTotalProbes(totalProbes);
        return rec;
    }

    /** 扫描主记录（不含明细行） */
    public static class ScanRecord {
        private long id;
        private long scanTime;
        private String ips;
        private String portsDesc;
        private boolean fullScan;
        private int timeout;
        private int concurrency;
        private int okCount;
        private int noInfoCount;
        private int noRespCount;
        private int totalProbes;

        public long getId() { return id; }
        public void setId(long id) { this.id = id; }
        public long getScanTime() { return scanTime; }
        public void setScanTime(long scanTime) { this.scanTime = scanTime; }
        public String getIps() { return ips; }
        public void setIps(String ips) { this.ips = ips; }
        public String getPortsDesc() { return portsDesc; }
        public void setPortsDesc(String portsDesc) { this.portsDesc = portsDesc; }
        public boolean isFullScan() { return fullScan; }
        public void setFullScan(boolean fullScan) { this.fullScan = fullScan; }
        public int getTimeout() { return timeout; }
        public void setTimeout(int timeout) { this.timeout = timeout; }
        public int getConcurrency() { return concurrency; }
        public void setConcurrency(int concurrency) { this.concurrency = concurrency; }
        public int getOkCount() { return okCount; }
        public void setOkCount(int okCount) { this.okCount = okCount; }
        public int getNoInfoCount() { return noInfoCount; }
        public void setNoInfoCount(int noInfoCount) { this.noInfoCount = noInfoCount; }
        public int getNoRespCount() { return noRespCount; }
        public void setNoRespCount(int noRespCount) { this.noRespCount = noRespCount; }
        public int getTotalProbes() { return totalProbes; }
        public void setTotalProbes(int totalProbes) { this.totalProbes = totalProbes; }
    }
}
