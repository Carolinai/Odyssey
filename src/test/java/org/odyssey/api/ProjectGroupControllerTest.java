package org.odyssey.api;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 项目组管理接口测试（智能支持优化轮 Task 2 controller 400 用例）：
 * 建组/重名 400/空白名 400、组不存在成员操作 400、加成员 + 设优先接收人往返、列表含成员。
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AuthedMockMvcConfig.class)
class ProjectGroupControllerTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private MockMvc mvc;

    private final ObjectMapper mapper = new ObjectMapper();

    /** 建组并返回 id */
    private long createGroup(String name) throws Exception {
        MvcResult result = mvc.perform(post("/api/project-groups")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return mapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("id").asLong();
    }

    @Test
    void 建组_重名与空白名400() throws Exception {
        createGroup("控制器测试组");

        // 重名 → 400
        mvc.perform(post("/api/project-groups")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"控制器测试组\"}"))
                .andExpect(status().isBadRequest());

        // 空白名 → 400
        mvc.perform(post("/api/project-groups")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"   \"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void 组不存在_成员操作与删除400() throws Exception {
        mvc.perform(post("/api/project-groups/99999/members")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"user\":\"zhang\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(delete("/api/project-groups/99999/members/zhang"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/project-groups/99999/priority/zhang"))
                .andExpect(status().isBadRequest());
        mvc.perform(delete("/api/project-groups/99999"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void 加成员_设优先与列表往返() throws Exception {
        long id = createGroup("往返测试组");

        // 加两名成员，第二名以优先身份加入
        mvc.perform(post("/api/project-groups/" + id + "/members")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"user\":\"zhang\",\"isPriority\":false}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/project-groups/" + id + "/members")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"user\":\"li\",\"isPriority\":true}"))
                .andExpect(status().isOk());

        // 列表含成员与优先标记
        MvcResult result = mvc.perform(get("/api/project-groups"))
                .andExpect(status().isOk())
                .andReturn();
        Map<String, Object> body = mapper.readValue(
                result.getResponse().getContentAsString(StandardCharsets.UTF_8), Map.class);
        java.util.List<java.util.Map<String, Object>> groups =
                (java.util.List<java.util.Map<String, Object>>) body.get("groups");
        java.util.Map<String, Object> target = null;
        for (java.util.Map<String, Object> g : groups) {
            if (((Number) g.get("id")).longValue() == id) {
                target = g;
                break;
            }
        }
        assertNotNull(target, "列表应包含新建组");
        java.util.List<java.util.Map<String, Object>> members =
                (java.util.List<java.util.Map<String, Object>>) target.get("members");
        assertEquals(2, members.size());
        assertTrue((Integer) findByUser(members, "li").get("isPriority") == 1, "li 应为优先接收人");
        assertTrue((Integer) findByUser(members, "zhang").get("isPriority") == 0, "zhang 应为普通成员");

        // 重复加成员 → 400
        mvc.perform(post("/api/project-groups/" + id + "/members")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"user\":\"zhang\"}"))
                .andExpect(status().isBadRequest());

        // 设 zhang 为优先 → li 被挤成普通
        mvc.perform(put("/api/project-groups/" + id + "/priority/zhang"))
                .andExpect(status().isOk());
        result = mvc.perform(get("/api/project-groups")).andExpect(status().isOk()).andReturn();
        body = mapper.readValue(result.getResponse().getContentAsString(StandardCharsets.UTF_8), Map.class);
        groups = (java.util.List<java.util.Map<String, Object>>) body.get("groups");
        for (java.util.Map<String, Object> g : groups) {
            if (((Number) g.get("id")).longValue() == id) {
                members = (java.util.List<java.util.Map<String, Object>>) g.get("members");
            }
        }
        assertTrue((Integer) findByUser(members, "zhang").get("isPriority") == 1, "zhang 应接管优先");
        assertTrue((Integer) findByUser(members, "li").get("isPriority") == 0, "li 应回落为普通成员");

        // 改组名 + 删组
        mvc.perform(put("/api/project-groups/" + id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"往返测试组（改名）\"}"))
                .andExpect(status().isOk());
        mvc.perform(delete("/api/project-groups/" + id))
                .andExpect(status().isOk());
        mvc.perform(delete("/api/project-groups/" + id))
                .andExpect(status().isBadRequest()); // 重复删除应 400
    }

    /** 成员列表中找指定账号的行 */
    private java.util.Map<String, Object> findByUser(
            java.util.List<java.util.Map<String, Object>> members, String user) {
        for (java.util.Map<String, Object> m : members) {
            if (user.equals(m.get("user"))) {
                return m;
            }
        }
        return null;
    }
}
