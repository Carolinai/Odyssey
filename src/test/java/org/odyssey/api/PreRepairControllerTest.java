package org.odyssey.api;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.odyssey.config.AuthedMockMvcConfig;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 预修复单接口测试：空列表、按工单号查工单、GitLab 状态、AI 未配置拦截、
 * 触发后落 pending 记录（异步任务体跑完再收尾，避免 SQLite 连接占用临时目录）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AuthedMockMvcConfig.class)
@org.junit.jupiter.api.TestMethodOrder(org.junit.jupiter.api.MethodOrderer.OrderAnnotation.class)
class PreRepairControllerTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Test
    @org.junit.jupiter.api.Order(1)
    void 空列表() throws Exception {
        mvc.perform(get("/api/tickets/prepair"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.prepairs").isEmpty());
    }

    @Test
    @org.junit.jupiter.api.Order(2)
    void 按工单号查工单() throws Exception {
        jdbc.update("INSERT INTO ticket(uuid, number, name, description_text, status_category,"
                        + " status_name, priority, customer_uuid, customer_name,"
                        + " create_time, server_update_stamp, synced_at)"
                        + " VALUES ('tk1', 378800, '记录申请不产生待打印任务', 'd', 'done', '已解决',"
                        + " '中', 'c-uuid', '正大天晴', 1, 1, 1)");

        mvc.perform(get("/api/tickets/prepair/lookup?number=378800"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.found").value(true))
                .andExpect(jsonPath("$.customer_name").value("正大天晴"));

        mvc.perform(get("/api/tickets/prepair/lookup?number=1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.found").value(false));
    }

    @Test
    @org.junit.jupiter.api.Order(3)
    void gitlab未配置时状态为false() throws Exception {
        mvc.perform(get("/api/tickets/prepair/gitlab-status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.configured").value(false));
    }

    @Test
    @org.junit.jupiter.api.Order(4)
    void AI未配置时触发被拦截() throws Exception {
        jdbc.update("INSERT INTO ticket(uuid, number, name, description_text, status_category,"
                        + " status_name, priority, customer_uuid, customer_name,"
                        + " create_time, server_update_stamp, synced_at)"
                        + " VALUES ('tk2', 378801, '导出报错', 'd', 'done', '已解决',"
                        + " '中', 'c-uuid', '澳斯康', 1, 1, 1)");

        mvc.perform(post("/api/tickets/prepair")
                        .contentType("application/json")
                        .content("{\"ticket_uuid\":\"tk2\",\"base_branch\":\"dev\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.started").value(false))
                .andExpect(jsonPath("$.need_ai_config").value(true));
    }

    @Test
    @org.junit.jupiter.api.Order(5)
    void 触发后落pending记录并返回id() throws Exception {
        jdbc.update("INSERT INTO ticket(uuid, number, name, description_text, status_category,"
                        + " status_name, priority, customer_uuid, customer_name,"
                        + " create_time, server_update_stamp, synced_at)"
                        + " VALUES ('tk3', 378802, '打印格式错', 'd', 'done', '已解决',"
                        + " '中', 'c-uuid', '甘李', 1, 1, 1)");
        // 触发者（AuthedMockMvcConfig 预置账号 tester）配置 AI（指向不存在的地址，任务体结果不影响本断言）
        org.odyssey.model.UserConfig c = new org.odyssey.model.UserConfig();
        c.setAiBaseUrl("http://127.0.0.1:1/");
        c.setAiApiKey("k");
        c.setAiModel("m");
        c.setAiCallIntervalMs(0);
        c.setAiMaxRetries(1);
        org.odyssey.store.UserConfigStore userConfigStore = new org.odyssey.store.UserConfigStore(tempDir);
        userConfigStore.save("tester", c);

        MvcResult res = mvc.perform(post("/api/tickets/prepair")
                        .contentType("application/json")
                        .content("{\"ticket_uuid\":\"tk3\",\"base_branch\":\"dev\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.started").value(true))
                .andReturn();
        assertTrue(res.getResponse().getContentAsString().contains("\"id\":"));

        // pending 记录已落库（任务体异步执行，不在这里断言其结果）
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM pre_repair WHERE ticket_uuid = 'tk3'", Integer.class);
        assertTrue(count >= 1);

        // 等任务体跑完（AI 不可达很快落 failed）再收尾：SQLite 连接随任务结束释放，
        // 否则上下文关闭时临时目录删不掉（odyssey.db 被占用）
        for (int i = 0; i < 30; i++) {
            String status = jdbc.queryForObject(
                    "SELECT status FROM pre_repair WHERE ticket_uuid = 'tk3' LIMIT 1", String.class);
            if (!"pending".equals(status) && !"running".equals(status)) {
                break;
            }
            Thread.sleep(500);
        }
    }
}
