package org.odyssey.api;

import org.odyssey.service.BuildInfoService;
import org.odyssey.store.BuildInfoScanStore;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 构建（部署）信息即时查询接口（spec：docs/superpowers/specs/2026-11-21-build-info-design.md）：
 * - POST /api/build-info/scan           并发探测指定 IP × 端口的 /actuator/info，完成后自动入库
 * - GET  /api/build-info/history        扫描历史列表（不含明细，时间倒序）
 * - GET  /api/build-info/history/{id}   单次扫描明细
 * - DELETE /api/build-info/history/{id} 删除一次扫描记录（主+明细）
 * 登录态由 /api/** 的 authInterceptor 统一覆盖，此处无需额外校验。
 */
@RestController
@RequestMapping("/api/build-info")
public class BuildInfoController {

    private final BuildInfoService buildInfoService;
    private final BuildInfoScanStore scanStore;

    public BuildInfoController(BuildInfoService buildInfoService, BuildInfoScanStore scanStore) {
        this.buildInfoService = buildInfoService;
        this.scanStore = scanStore;
    }

    @PostMapping("/scan")
    public BuildInfoService.ScanResult scan(@RequestBody BuildInfoService.ScanRequest req) {
        validate(req);
        return buildInfoService.scan(req);
    }

    /** 扫描历史列表（主记录，不含明细），默认最近 100 条、时间倒序 */
    @GetMapping("/history")
    public Map<String, Object> history() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scans", scanStore.history(100));
        return result;
    }

    /** 单次扫描明细：主记录 + 有响应行；不存在返回 404 */
    @GetMapping("/history/{id}")
    public Map<String, Object> detail(@PathVariable long id) {
        BuildInfoScanStore.ScanRecord rec = scanStore.getScan(id);
        if (rec == null) {
            throw new IllegalArgumentException("扫描记录不存在");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scan", rec);
        result.put("rows", scanStore.rows(id));
        return result;
    }

    /** 删除一次扫描记录（主 + 明细，物理删除） */
    @DeleteMapping("/history/{id}")
    public Map<String, Object> delete(@PathVariable long id) {
        if (!scanStore.delete(id)) {
            throw new IllegalArgumentException("扫描记录不存在");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deleted", true);
        return result;
    }

    /** 参数校验：ips trim 后全空白视为未填；非全端口模式要求填端口（全端口模式忽略 ports） */
    static void validate(BuildInfoService.ScanRequest req) {
        boolean noIps = req.getIps() == null
                || req.getIps().stream().noneMatch(ip -> ip != null && !ip.trim().isEmpty());
        if (noIps) {
            throw new IllegalArgumentException("请填写至少一个 IP");
        }
        boolean fullScan = Boolean.TRUE.equals(req.getFullScan());
        if (!fullScan && (req.getPorts() == null || req.getPorts().isEmpty())) {
            throw new IllegalArgumentException("请填写至少一个端口");
        }
    }
}
