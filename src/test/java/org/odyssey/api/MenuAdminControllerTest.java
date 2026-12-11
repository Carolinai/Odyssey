package org.odyssey.api;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.config.AuthedMockMvcConfig;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.context.annotation.Import;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 全局菜单配置接口测试：初始未配置、保存后读回并落盘 menus.yaml、
 * 结构校验（缺地址 400）、删除恢复内置默认。
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(AuthedMockMvcConfig.class)
class MenuAdminControllerTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private MockMvc mvc;

    @AfterEach
    void cleanMenuFile() throws Exception {
        // 各用例独立：删掉上一用例落盘的 menus.yaml
        Files.deleteIfExists(tempDir.resolve("menus.yaml"));
    }

    @Test
    void 初始未配置_items为null() throws Exception {
        mvc.perform(get("/api/menus"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").value(nullValue()));
    }

    @Test
    void 保存后读回_并落盘menus_yaml() throws Exception {
        // 两级结构：组（children）+ 平铺项
        mvc.perform(put("/api/menus")
                        .contentType("application/json")
                        .content("{\"items\":["
                                + "{\"key\":\"group-ai\",\"label\":\"AI能力\",\"children\":["
                                + "{\"key\":\"support\",\"label\":\"智能支持\",\"url\":\"/support.html\"}]},"
                                + "{\"key\":\"feedback\",\"label\":\"建议反馈\",\"url\":\"/feedback.html\",\"visible\":false}"
                                + "]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(2)))
                .andExpect(jsonPath("$.items[0].label").value("AI能力"))
                .andExpect(jsonPath("$.items[0].children[0].url").value("/support.html"))
                // 附加字段（visible 等）原样保留
                .andExpect(jsonPath("$.items[1].visible").value(false));

        mvc.perform(get("/api/menus"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(2)))
                .andExpect(jsonPath("$.items[1].label").value("建议反馈"));

        assertTrue(Files.exists(tempDir.resolve("menus.yaml")), "菜单配置应落盘为 menus.yaml");
    }

    @Test
    void 校验失败_平铺项缺地址返回400() throws Exception {
        mvc.perform(put("/api/menus")
                        .contentType("application/json")
                        .content("{\"items\":[{\"label\":\"无地址菜单\"}]}"))
                .andExpect(status().isBadRequest());
        assertFalse(Files.exists(tempDir.resolve("menus.yaml")), "校验失败不应落盘");
    }

    @Test
    void 删除后回到未配置() throws Exception {
        mvc.perform(put("/api/menus")
                        .contentType("application/json")
                        .content("{\"items\":[{\"key\":\"feedback\",\"label\":\"建议反馈\",\"url\":\"/feedback.html\"}]}"))
                .andExpect(status().isOk());

        mvc.perform(delete("/api/menus"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").value(nullValue()));

        mvc.perform(get("/api/menus"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").value(nullValue()));
        assertFalse(Files.exists(tempDir.resolve("menus.yaml")), "删除后配置文件应不存在");
    }
}
