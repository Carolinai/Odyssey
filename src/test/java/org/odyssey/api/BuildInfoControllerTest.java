package org.odyssey.api;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.config.AuthedMockMvcConfig;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Path;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 构建信息扫描接口测试：参数校验（空 IP / 空端口 → 400）与本地拒绝端口的「未响应」行。
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AuthedMockMvcConfig.class)
class BuildInfoControllerTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private MockMvc mvc;

    @Test
    void ips为空时返回400带提示() throws Exception {
        mvc.perform(post("/api/build-info/scan")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("IP")));
    }

    @Test
    void ports为空时返回400带提示() throws Exception {
        mvc.perform(post("/api/build-info/scan")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ips\":[\"127.0.0.1\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("端口")));
    }

    // ---------- validate 纯逻辑（全端口模式，增量 B） ----------

    @Test
    void 全端口模式不要求填端口() {
        org.odyssey.service.BuildInfoService.ScanRequest req = new org.odyssey.service.BuildInfoService.ScanRequest();
        req.setIps(java.util.List.of("127.0.0.1"));
        req.setFullScan(true);
        BuildInfoController.validate(req); // 不抛即通过
    }

    @Test
    void 非全端口模式缺端口仍拒绝() {
        org.odyssey.service.BuildInfoService.ScanRequest req = new org.odyssey.service.BuildInfoService.ScanRequest();
        req.setIps(java.util.List.of("127.0.0.1"));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> BuildInfoController.validate(req));
    }

    @Test
    void ips全空白时返回400带提示() throws Exception {
        mvc.perform(post("/api/build-info/scan")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ips\":[\" \", \"\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("IP")));
    }

    @Test
    void 扫描本地拒绝端口返回未响应行() throws Exception {
        mvc.perform(post("/api/build-info/scan")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ips\":[\"127.0.0.1\"],\"ports\":[\"1\"],\"timeout\":1,\"concurrency\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows[0].status").value("未响应"))
                .andExpect(jsonPath("$.noRespCount").value(1));
    }

    // ---------- 扫描历史（增量 C） ----------

    @Test
    void 扫描历史入库查询与删除流程() throws Exception {
        // 1. 扫描（拒绝端口也会自动入库，scanId 随响应返回）
        org.springframework.test.web.servlet.MvcResult scanResp = mvc.perform(post("/api/build-info/scan")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ips\":[\"127.0.0.1\"],\"ports\":[\"1\"],\"timeout\":1,\"concurrency\":1}"))
                .andExpect(status().isOk())
                .andReturn();
        com.fasterxml.jackson.databind.JsonNode body = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(scanResp.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        long scanId = body.path("scanId").asLong();
        org.junit.jupiter.api.Assertions.assertTrue(scanId > 0);

        // 2. 历史列表含该记录，最新在前
        mvc.perform(get("/api/build-info/history"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scans[0].id").value((int) scanId))
                .andExpect(jsonPath("$.scans[0].ips").value("127.0.0.1"))
                .andExpect(jsonPath("$.scans[0].noRespCount").value(1));

        // 3. 明细：主记录 + 行（未响应行也入库，2026-11-21 增量调整）
        mvc.perform(get("/api/build-info/history/" + scanId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scan.id").value((int) scanId))
                .andExpect(jsonPath("$.rows[0].status").value("未响应"))
                .andExpect(jsonPath("$.rows[0].port").value(1));

        // 4. 删除后：明细 400、列表为空
        mvc.perform(delete("/api/build-info/history/" + scanId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deleted").value(true));
        mvc.perform(get("/api/build-info/history/" + scanId))
                .andExpect(status().isBadRequest());
        mvc.perform(delete("/api/build-info/history/" + scanId))
                .andExpect(status().isBadRequest());
    }

    @Test
    void 明细不存在时返回400带提示() throws Exception {
        mvc.perform(get("/api/build-info/history/999999"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("不存在")));
    }
}
