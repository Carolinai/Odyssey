package org.odyssey.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 智能支持 schema 冒烟测试：启动建表/迁移后，support_ask、playbook 两表可查询，
 * chat_session.kind 与 chat_message.attachments_json 两列可用。
 * 全量上下文加载（@SpringBootTest），由 TicketSchemaInitializer 在启动阶段建表迁移。
 */
@SpringBootTest
class SupportSchemaTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void support_ask表存在且可查询() {
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM support_ask", Integer.class));
    }

    @Test
    void playbook表存在且可查询() {
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM playbook", Integer.class));
    }

    @Test
    void chat_session有kind列() {
        assertDoesNotThrow(() -> jdbc.queryForList("SELECT kind FROM chat_session LIMIT 1"));
    }

    @Test
    void chat_message有attachments_json列() {
        assertDoesNotThrow(() -> jdbc.queryForList("SELECT attachments_json FROM chat_message LIMIT 1"));
    }
}
