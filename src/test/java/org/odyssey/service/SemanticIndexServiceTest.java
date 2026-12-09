package org.odyssey.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.store.EmbeddingStore;
import org.odyssey.store.GlobalConfigStore;
import org.odyssey.store.TicketSchemaInitializer;
import org.odyssey.store.TicketStore;
import org.odyssey.store.UserConfigStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 语义检索索引服务测试（issue 27）：真实 SQLite + 假 AI 网关，
 * 覆盖批量嵌入落库、幂等（已嵌入不重嵌）、单批失败跳过、AI 未配置 no-op、嵌入文本拼装。
 */
class SemanticIndexServiceTest {

    private static final String USER = "tester";
    private static final String MODEL = AiGatewayClient.EMBEDDING_MODEL;

    @TempDir
    Path tempDir;

    private JdbcTemplate jdbc;
    private UserConfigStore configStore;
    private EmbeddingStore embeddingStore;
    private FakeAi ai;
    private SemanticIndexService service;
    private GlobalConfigStore globalConfigStore;

    /** 捕获嵌入请求的假 AI 网关（每条文本返回可区分的向量 [i, 1]） */
    private static class FakeAi extends AiGatewayClient {
        final List<List<String>> batches = new ArrayList<>();
        RuntimeException fail = null;
        AiConfigException configFail = null;

        FakeAi(GlobalConfigStore globalConfigStore) {
            super(globalConfigStore);
        }

        @Override
        public float[][] embedBatch(String user, List<String> texts) {
            if (configFail != null) {
                throw configFail;
            }
            if (fail != null) {
                throw fail;
            }
            batches.add(texts);
            float[][] out = new float[texts.size()][];
            for (int i = 0; i < texts.size(); i++) {
                out[i] = new float[]{i, 1};
            }
            return out;
        }
    }

    @BeforeEach
    void setUp() {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("odyssey.db"));
        jdbc = new JdbcTemplate(ds);
        new TicketSchemaInitializer(jdbc).run(null);
        configStore = new UserConfigStore(tempDir);
        globalConfigStore = new GlobalConfigStore(tempDir);
        embeddingStore = new EmbeddingStore(jdbc);
        ai = new FakeAi(globalConfigStore);
        service = new SemanticIndexService(new TicketStore(jdbc), embeddingStore, ai);
    }

    /** 插入一张测试工单（可选评论） */
    private void insertTicket(String uuid, String name, String desc, String comment) {
        jdbc.update("INSERT INTO ticket(uuid, number, name, description_text, status_category,"
                        + " status_name, priority, customer_uuid, customer_name,"
                        + " create_time, server_update_stamp, synced_at)"
                        + " VALUES (?, 1, ?, ?, 'done', '已解决', '中', 'c', '客户', 1, 1, 1)",
                uuid, name, desc);
        if (comment != null) {
            jdbc.update("INSERT INTO ticket_comment(uuid, ticket_uuid, from_uuid, from_name,"
                    + " send_time, text) VALUES ('cmt-" + uuid + "', ?, 'u1', '张三', 1000, ?)",
                    uuid, comment);
        }
    }

    @Test
    void indexOutdated批量嵌入落库_已嵌入不重嵌() {
        insertTicket("t1", "飞书收不到通知", "重新安装飞书后恢复", "已解决");
        insertTicket("t2", "打印错位", "校准打印头", null);
        // outdatedUuids 按 create_time DESC 排序，错开使 t1 先嵌入（向量与批内位置一一对应）
        jdbc.update("UPDATE ticket SET create_time = 200 WHERE uuid = 't1'");
        jdbc.update("UPDATE ticket SET create_time = 100 WHERE uuid = 't2'");

        int done = service.indexOutdated(null, USER);

        assertEquals(2, done);
        assertEquals(1, ai.batches.size(), "两条一批发出");
        assertEquals(2, embeddingStore.count());
        assertArrayEquals(new float[]{0, 1}, embeddingStore.all().get("t1"));
        assertArrayEquals(new float[]{1, 1}, embeddingStore.all().get("t2"));

        // 幂等：全部已嵌入（embedded_at > server_update_stamp）→ 再跑返回 0 且不再调网关
        assertEquals(0, service.indexOutdated(null, USER));
        assertEquals(1, ai.batches.size());
    }

    @Test
    void 单批失败不抛出_返回零_下轮可重试() {
        insertTicket("t1", "标题", "描述", null);
        ai.fail = new RuntimeException("网关 500");

        assertEquals(0, service.indexOutdated(null, USER));
        assertEquals(0, embeddingStore.count(), "失败批次不应落库");
    }

    @Test
    void AI未配置时no_op() {
        insertTicket("t1", "标题", "描述", null);
        ai.configFail = new AiGatewayClient.AiConfigException("AI 配置不完整");

        assertEquals(0, service.indexOutdated(null, USER));
        assertEquals(0, embeddingStore.count());
    }

    @Test
    void textFor拼装标题描述评论并压缩空白() {
        StringBuilder longComment = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            longComment.append("评。");
        }
        insertTicket("t1", "飞书收不到通知", "重启后恢复\n换行", longComment.toString());

        String text = service.textFor("t1");

        assertTrue(text.startsWith("飞书收不到通知"), "标题在最前");
        assertTrue(text.contains("重启后恢复 换行"), "空白（含换行）压缩为单空格");
        // 评论 100 段「评。」共 200 字，未超 COMMENT_MAX → 全保留
        assertEquals(100, text.split("评。", -1).length - 1, "评论应完整拼入");
        assertTrue(text.length() <= SemanticIndexService.TEXT_MAX, "总长不超过 TEXT_MAX");
    }

    @Test
    void 无过期工单直接返回零() {
        assertEquals(0, service.indexOutdated(null, USER));
        assertTrue(ai.batches.isEmpty(), "空库不应调网关");
    }
}
