package org.odyssey.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 登录账号→姓名映射存储测试（智能支持优化轮 Task 5）：
 * upsert 插入与幂等覆盖（同账号更新而非新增行）、nameOf 缺失返回 null、
 * all() 全量映射、启动回填（SessionStore 存量会话 → user_name，幂等）。
 * 全量上下文加载（@SpringBootTest），user_name 表由
 * TicketSchemaInitializer 在启动阶段建表。
 */
@SpringBootTest
class UserNameStoreTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private UserNameStore userNameStore;

    @Autowired
    private SessionStore sessionStore;

    @Autowired
    private JdbcTemplate jdbc;

    /** upsert：首写插入，重复 upsert 同账号是覆盖更新（幂等，仍一行），updated_at 刷新 */
    @Test
    void upsert插入与幂等覆盖() {
        userNameStore.upsert("t5-zhang", "张三");
        assertEquals("张三", userNameStore.nameOf("t5-zhang"));

        // 重复 upsert：覆盖为新姓名而非新增行
        userNameStore.upsert("t5-zhang", "张三丰");
        assertEquals("张三丰", userNameStore.nameOf("t5-zhang"), "重复 upsert 应覆盖为新姓名");
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM user_name WHERE user = 't5-zhang'", Integer.class);
        assertEquals(1, count == null ? 0 : count.intValue(), "同账号应仍只有一行");

        // updated_at 随每次 upsert 刷新（非空即可，不锁具体时值）
        Map<String, Object> row = jdbc.queryForList(
                "SELECT name, updated_at FROM user_name WHERE user = 't5-zhang'").get(0);
        assertEquals("张三丰", row.get("name"));
        assertNotNull(row.get("updated_at"), "upsert 应写入 updated_at");
    }

    /** nameOf：无映射返回 null；映射存在但姓名为空也按缺失处理（null，调用方回显账号） */
    @Test
    void nameOf缺失返回null() {
        assertNull(userNameStore.nameOf("t5-nobody-" + System.nanoTime()), "无映射应返回 null");

        // 姓名列为 NULL / 空白的存量脏数据同样按缺失处理
        userNameStore.upsert("t5-empty", "  ");
        assertNull(userNameStore.nameOf("t5-empty"), "空白姓名应按缺失返回 null");
    }

    /** all：全量映射（user → name），包含此前用例写入的映射 */
    @Test
    void all全量映射() {
        userNameStore.upsert("t5-li", "李四");
        Map<String, String> all = userNameStore.all();
        assertEquals("李四", all.get("t5-li"), "all 应含新写入的映射");
        assertTrue(all.containsKey("t5-zhang"), "all 应含此前用例写入的映射");
        assertTrue(all.containsKey("t5-empty"), "all 应含姓名为空的账号（原样透出，兜底在调用方）");
    }

    /**
     * 启动回填（冷启动兜底）：长期令牌用户不再触发登录，映射表上线前登录过的账号
     * 从 SessionStore 存量会话（sessions.json）全量回填；姓名空白的跳过；幂等（重复执行不炸）。
     */
    @Test
    void 启动回填_fromSessionStore幂等() {
        // 造两条存量会话：一条有姓名、一条姓名空白（应跳过）
        sessionStore.create("t5-bf-a", "赵一", "cred-t5-bf-a");
        sessionStore.create("t5-bf-b", "  ", "cred-t5-bf-b");

        userNameStore.backfillFromSessions();
        assertEquals("赵一", userNameStore.nameOf("t5-bf-a"), "存量会话姓名应回填进映射表");
        assertNull(userNameStore.nameOf("t5-bf-b"), "姓名空白的存量会话应跳过不回填");

        // 幂等：重复执行不炸，结果一致
        userNameStore.backfillFromSessions();
        assertEquals("赵一", userNameStore.nameOf("t5-bf-a"), "重复回填应幂等");
    }
}
