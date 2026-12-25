package org.odyssey.store.kb;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 知识库问答会话/消息/使用记录存储测试（AI 知识库 B2 Task 11）：
 * TempDir 真实 SQLite（参照 KbStoreTest 模式）。
 * 覆盖：会话默认值与软删语义、列表排序（置顶区 pinned_at 倒序在前 + 未置顶区
 * last_ask_at 倒序在后 + 软删排除）、touch/setTitle、消息批量追加与正序、
 * 引用 JSON 还原、反馈回写（含 note）、usage 幂等去重、跨表共存冒烟。
 */
class KbChatStoreTest {

    @TempDir
    Path tempDir;

    private KbConversationStore convStore;
    private KbMessageStore msgStore;
    private KbUsageLogStore usageStore;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("odyssey.db"));
        jdbc = new JdbcTemplate(ds);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        convStore = new KbConversationStore(jdbc);
        msgStore = new KbMessageStore(jdbc, tx);
        usageStore = new KbUsageLogStore(jdbc);
    }

    /** 建一个归属 tester 的会话，返回 conversationId */
    private String conv(String scopeFolderId) {
        return convStore.create("tester", scopeFolderId);
    }

    /** 直接改库写入指定的 last_ask_at（真实写入粒度是分钟，测试造数据需要可控时间） */
    private void setLastAskAt(String conversationId, String time) {
        jdbc.update("UPDATE kb_conversation SET last_ask_at = ? WHERE conversation_id = ?",
                time, conversationId);
    }

    /** 置顶并写入指定的 pinned_at（同上，造数据需要可控时间） */
    private void pinAt(String conversationId, String time) {
        convStore.setPinned(conversationId, true);
        jdbc.update("UPDATE kb_conversation SET pinned_at = ? WHERE conversation_id = ?",
                time, conversationId);
    }

    /** 当前时间字符串（与 Store 的写入格式一致，touch 断言用） */
    private static String nowMinute() {
        return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").format(LocalDateTime.now());
    }

    // ========== 会话 ==========

    @Test
    void 建会话_默认值正确且get可查() {
        String id = conv(null);

        Map<String, Object> c = convStore.get(id);
        assertNotNull(c, "建后可按 id 定位");
        assertEquals("tester", c.get("ownerId"));
        assertNull(c.get("scopeFolderId"), "scope 为空 = 全部知识库模式");
        assertNull(c.get("title"), "title 由首轮提问后 setTitle 落库，默认空");
        assertEquals(0, ((Number) c.get("isPinned")).intValue(), "默认未置顶");
        assertNull(c.get("pinnedAt"));
        assertNull(c.get("deletedAt"), "默认未软删");
        assertNotNull(c.get("lastAskAt"), "会话因提问而生，last_ask_at 随创建落值");
        assertNotNull(c.get("createdAt"));

        // 指定 scope 文件夹：原样落库
        String scoped = conv("fld_abc");
        assertEquals("fld_abc", convStore.get(scoped).get("scopeFolderId"));

        // 归属人缺失 → 拒绝
        assertThrows(IllegalArgumentException.class, () -> convStore.create(null, null));
        assertThrows(IllegalArgumentException.class, () -> convStore.create("  ", "fld_abc"));
    }

    @Test
    void title_取首条提问前30字符_deriveTitle口径与setTitle落库() {
        // deriveTitle 截取口径：≤30 字全取、超 30 截前 30、空提问为 null
        assertEquals("怎么导出报表", KbConversationStore.deriveTitle("怎么导出报表"));
        String longQuestion = "请帮我分析一下这个环境配置异常的具体原因并且给出后续的修复建议和规避措施";
        assertTrue(longQuestion.length() > 30);
        String title = KbConversationStore.deriveTitle(longQuestion);
        assertEquals(30, title.length(), "超长提问只取前 30 字符");
        assertEquals(longQuestion.substring(0, 30), title);
        assertNull(KbConversationStore.deriveTitle(null));
        assertNull(KbConversationStore.deriveTitle("   "));

        // 落库：首轮提问后由调用方 deriveTitle + setTitle
        String id = conv(null);
        convStore.setTitle(id, title);
        assertEquals(title, convStore.get(id).get("title"));

        // 会话不存在 → 拒绝
        assertThrows(IllegalArgumentException.class,
                () -> convStore.setTitle("conv_none", "标题"));
        assertThrows(IllegalArgumentException.class, () -> convStore.touch("conv_none"));
    }

    @Test
    void listByOwner排序_置顶区pinned_at倒序在前_未置顶last_ask_at倒序在后_软删排除() {
        String c1 = conv(null);
        String c2 = conv(null);
        String c3 = conv(null);
        String c4 = conv(null); // 将被软删

        // 造数据：last_ask_at 各不相同（真实写入是分钟粒度，测试直接可控时间）
        setLastAskAt(c1, "2026-12-24 10:00");
        setLastAskAt(c2, "2026-12-24 11:00");
        setLastAskAt(c3, "2026-12-24 09:00");

        // 置顶 c1 与 c3：c3 的 pinned_at 更晚 → 置顶区排第一
        pinAt(c1, "2026-12-24 08:00");
        pinAt(c3, "2026-12-24 09:00");

        // 软删 c4（其 last_ask_at 设为最新，验证软删后仍被列表排除）
        setLastAskAt(c4, "2026-12-24 23:00");
        convStore.delete(c4);

        List<String> ids = new java.util.ArrayList<>();
        for (Map<String, Object> c : convStore.listByOwner("tester")) {
            ids.add((String) c.get("conversationId"));
        }
        // 置顶区 pinned_at 倒序：c3(09:00) → c1(08:00)；未置顶区 last_ask_at 倒序：c2(11:00)；c4 软删排除
        assertEquals(Arrays.asList(c3, c1, c2), ids, "置顶区在前按 pinned_at 倒序，未置顶按 last_ask_at 倒序，软删排除");

        // 取消置顶后回落到未置顶区按 last_ask_at 排序
        convStore.setPinned(c3, false);
        Map<String, Object> c3After = convStore.get(c3);
        assertEquals(0, ((Number) c3After.get("isPinned")).intValue());
        assertNull(c3After.get("pinnedAt"), "取消置顶清空 pinned_at");
        ids.clear();
        for (Map<String, Object> c : convStore.listByOwner("tester")) {
            ids.add((String) c.get("conversationId"));
        }
        assertEquals(Arrays.asList(c1, c2, c3), ids, "c1 仍置顶在前（08:00），未置顶区按 last_ask_at 倒序：c2(11:00) → c3(09:00)");

        // 其他归属人的会话不出现
        convStore.create("other_user", null);
        for (Map<String, Object> c : convStore.listByOwner("tester")) {
            assertEquals("tester", c.get("ownerId"), "列表只含本人会话");
        }
    }

    @Test
    void touch更新last_ask_at_软删后get仍可查但列表排除_重复软删幂等() {
        String id = conv(null);
        setLastAskAt(id, "2026-12-01 08:00");

        convStore.touch(id);
        assertEquals(nowMinute(), convStore.get(id).get("lastAskAt"), "touch 后 last_ask_at 更新为当前时间");

        // 软删：get 仍可查（B6 下钻语义预留），列表排除
        convStore.delete(id);
        Map<String, Object> after = convStore.get(id);
        assertNotNull(after, "软删后按 id 直查仍可见");
        assertNotNull(after.get("deletedAt"), "软删后 deleted_at 落值");

        assertEquals(0, convStore.listByOwner("tester").size(), "软删会话从列表排除");

        // 重复软删幂等（不抛错，保持首次删除时间）
        convStore.delete(id);
        assertEquals(after.get("deletedAt"), convStore.get(id).get("deletedAt"), "重复软删不覆盖首次删除时间");

        // 不存在的会话删除 → 拒绝
        assertThrows(IllegalArgumentException.class, () -> convStore.delete("conv_none"));
    }

    // ========== 消息 ==========

    @Test
    void 消息批量append_按插入顺序落库_listByConversation正序_引用JSON还原() {
        String id = conv(null);

        // 第一轮：user 提问 + assistant 回答（同批两条，同一分钟内靠自增 id 保序）
        msgStore.append(id, Arrays.asList(
                new KbChatMessage(KbChatMessage.ROLE_USER, "打印机的耗材怎么更换？"),
                new KbChatMessage(KbChatMessage.ROLE_ASSISTANT, "请先打开前盖……",
                        Collections.singletonList((Object) new LinkedHashMap<String, Object>() {{
                            put("docId", "doc_001");
                            put("locator", "第 3 页");
                            put("textSnippet", "更换耗材步骤：……");
                        }}))));
        // 第二轮
        msgStore.append(id, Arrays.asList(
                new KbChatMessage(KbChatMessage.ROLE_USER, "那报错 E02 呢？"),
                new KbChatMessage(KbChatMessage.ROLE_ASSISTANT, "E02 是卡纸……")));

        List<Map<String, Object>> messages = msgStore.listByConversation(id);
        assertEquals(4, messages.size());
        // created_at 同分钟内按 message_id 自增序，即插入顺序（正序）
        assertEquals("打印机的耗材怎么更换？", messages.get(0).get("content"));
        assertEquals("请先打开前盖……", messages.get(1).get("content"));
        assertEquals("那报错 E02 呢？", messages.get(2).get("content"));
        assertEquals("E02 是卡纸……", messages.get(3).get("content"));
        assertEquals(KbChatMessage.ROLE_USER, messages.get(0).get("role"));
        assertEquals(KbChatMessage.ROLE_ASSISTANT, messages.get(1).get("role"));
        // 自增 message_id 递增
        assertTrue(((Number) messages.get(1).get("messageId")).longValue()
                > ((Number) messages.get(0).get("messageId")).longValue(), "同分钟内按插入顺序递增");
        // 引用出处 JSON 还原为 List；user 消息恒得空数组
        assertEquals(1, ((List<?>) messages.get(1).get("citations")).size(), "assistant 引用还原为集合");
        Map<?, ?> citation = (Map<?, ?>) ((List<?>) messages.get(1).get("citations")).get(0);
        assertEquals("doc_001", citation.get("docId"));
        assertEquals(0, ((List<?>) messages.get(0).get("citations")).size(), "user 消息引用为空数组");
        assertEquals(0, ((List<?>) messages.get(0).get("images")).size(), "images 未启用恒为空数组");
        assertNull(messages.get(0).get("feedback"), "默认无反馈");

        // 校验：会话不存在 / 角色非法 / 空列表 → 拒绝
        assertThrows(IllegalArgumentException.class,
                () -> msgStore.append("conv_none", Arrays.asList(
                        new KbChatMessage(KbChatMessage.ROLE_USER, "x"))));
        String badRole = id;
        assertThrows(IllegalArgumentException.class,
                () -> msgStore.append(badRole, Arrays.asList(new KbChatMessage("system", "x"))));
        assertThrows(IllegalArgumentException.class, () -> msgStore.append(id, null));
        assertThrows(IllegalArgumentException.class,
                () -> msgStore.append(id, Collections.<KbChatMessage>emptyList()));
    }

    @Test
    void setFeedback_回写含note_清空与非法值和不存在消息拒绝() {
        String id = conv(null);
        msgStore.append(id, Arrays.asList(
                new KbChatMessage(KbChatMessage.ROLE_USER, "问"),
                new KbChatMessage(KbChatMessage.ROLE_ASSISTANT, "答")));
        long messageId = ((Number) msgStore.listByConversation(id).get(1)
                .get("messageId")).longValue();

        // 「无用」+ 补充文字反馈一并回写
        msgStore.setFeedback(messageId, "无用", "引用的文档版本太旧");
        Map<String, Object> msg = msgStore.listByConversation(id).get(1);
        assertEquals("无用", msg.get("feedback"));
        assertEquals("引用的文档版本太旧", msg.get("feedbackNote"));

        // 改「有用」且不带 note：note 清空
        msgStore.setFeedback(messageId, KbMessageStore.FEEDBACK_USEFUL, null);
        msg = msgStore.listByConversation(id).get(1);
        assertEquals("有用", msg.get("feedback"));
        assertNull(msg.get("feedbackNote"));

        // 传 null/空串 = 清空反馈
        msgStore.setFeedback(messageId, null, null);
        msg = msgStore.listByConversation(id).get(1);
        assertNull(msg.get("feedback"));
        assertNull(msg.get("feedbackNote"));

        // 非法取值 → 拒绝；消息不存在 → 拒绝
        assertThrows(IllegalArgumentException.class,
                () -> msgStore.setFeedback(messageId, "还行", null));
        assertThrows(IllegalArgumentException.class, () -> msgStore.setFeedback(99999, "有用", null));
    }

    // ========== 使用记录 ==========

    @Test
    void usage_append_幂等_同log_id二次append返回false且不重复计数() {
        KbUsageLog logRow = new KbUsageLog();
        String logId = UUID.randomUUID().toString();
        logRow.setLogId(logId);
        logRow.setUserId("tester");
        logRow.setAskAt("2026-12-24 15:30");
        logRow.setStatDate("2026-12-24");
        logRow.setConversationId("conv_x");
        logRow.setNewConversation(true);
        logRow.setScopeFolderId("fld_abc");
        logRow.setResultType(KbUsageLog.RESULT_ANSWERED);
        logRow.setCitedDocIds(Arrays.asList("doc_001", "doc_002"));
        logRow.setModelUsed("gpt-6.3-astra");
        logRow.setHasImage(false);
        logRow.setSkillUsed(true);
        logRow.setDurationMs(3520);

        assertTrue(usageStore.append(logRow), "首次写入返回 true");
        assertEquals(1, countLogs(logId), "落库一条");
        // 字段落库核对（含 JSON 数组与布尔转 0/1）
        Map<String, Object> row = jdbc.queryForList(
                "SELECT log_id, user_id, ask_at, stat_date, conversation_id, is_new_conversation,"
                        + " scope_folder_id, result_type, cited_doc_ids, model_used, has_image,"
                        + " skill_used, duration_ms FROM kb_usage_log WHERE log_id = ?", logId).get(0);
        assertEquals("tester", row.get("user_id"));
        assertEquals("2026-12-24 15:30", row.get("ask_at"));
        assertEquals("2026-12-24", row.get("stat_date"));
        assertEquals("conv_x", row.get("conversation_id"));
        assertEquals(1, ((Number) row.get("is_new_conversation")).intValue());
        assertEquals("fld_abc", row.get("scope_folder_id"));
        assertEquals("answered", row.get("result_type"));
        assertEquals("[\"doc_001\",\"doc_002\"]", row.get("cited_doc_ids"), "命中文档 id 集合以 JSON 落库");
        assertEquals("gpt-6.3-astra", row.get("model_used"));
        assertEquals(0, ((Number) row.get("has_image")).intValue());
        assertEquals(1, ((Number) row.get("skill_used")).intValue());
        assertEquals(3520L, ((Number) row.get("duration_ms")).longValue());

        // 同一 log_id 重放：跳过返回 false，不重复计数
        logRow.setDurationMs(99999); // 内容变化也不影响幂等判定
        assertFalse(usageStore.append(logRow), "同 log_id 重复 append 返回 false");
        assertEquals(1, countLogs(logId), "幂等去重不重复计数");

        // 不同 log_id → 正常写入
        logRow.setLogId(UUID.randomUUID().toString());
        assertTrue(usageStore.append(logRow));
        assertEquals(1, countLogs(logRow.getLogId()));

        // 校验：log_id 缺失 / result_type 非法 → 拒绝
        KbUsageLog noId = new KbUsageLog();
        noId.setResultType(KbUsageLog.RESULT_REFUSED);
        assertThrows(IllegalArgumentException.class, () -> usageStore.append(noId));
        KbUsageLog badType = new KbUsageLog();
        badType.setLogId(UUID.randomUUID().toString());
        badType.setResultType("成功");
        assertThrows(IllegalArgumentException.class, () -> usageStore.append(badType));
    }

    /** 按 log_id 统计使用记录条数 */
    private int countLogs(String logId) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM kb_usage_log WHERE log_id = ?", Integer.class, logId);
    }

    // ========== 跨表冒烟 ==========

    @Test
    void 同一会话的消息与使用记录共存_查询互不干扰() {
        String id = conv("fld_abc");
        msgStore.append(id, Arrays.asList(
                new KbChatMessage(KbChatMessage.ROLE_USER, "第一轮提问"),
                new KbChatMessage(KbChatMessage.ROLE_ASSISTANT, "第一轮回答")));

        // 与问答同链路的使用记录（PRD：与问答请求同事务，此处验证共存）
        KbUsageLog logRow = new KbUsageLog();
        logRow.setLogId(UUID.randomUUID().toString());
        logRow.setUserId("tester");
        logRow.setAskAt(nowMinute());
        logRow.setStatDate("2026-12-24");
        logRow.setConversationId(id);
        logRow.setNewConversation(true);
        logRow.setScopeFolderId("fld_abc");
        logRow.setResultType(KbUsageLog.RESULT_ANSWERED);
        assertTrue(usageStore.append(logRow));

        // 第二轮消息照常追加，消息查询不受 usage 影响
        msgStore.append(id, Arrays.asList(
                new KbChatMessage(KbChatMessage.ROLE_USER, "第二轮提问"),
                new KbChatMessage(KbChatMessage.ROLE_ASSISTANT, "第二轮回答")));
        assertEquals(4, msgStore.listByConversation(id).size(), "消息查询不受 usage 写入干扰");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM kb_usage_log WHERE conversation_id = ?", Integer.class, id)
                .intValue(), "按会话定位使用记录仍在");
        assertEquals(0, ((Number) convStore.get(id).get("isPinned")).intValue(),
                "三表互不串写：会话字段不受消息/usage 影响");
    }

    // ========== 建表幂等 ==========

    @Test
    void 建表初始化_重复执行幂等() {
        // 先造三表数据，再重跑 initializer 验证不抛异常、数据不丢
        String id = conv(null);
        msgStore.append(id, Arrays.asList(
                new KbChatMessage(KbChatMessage.ROLE_USER, "问"),
                new KbChatMessage(KbChatMessage.ROLE_ASSISTANT, "答")));
        KbUsageLog logRow = new KbUsageLog();
        logRow.setLogId(UUID.randomUUID().toString());
        logRow.setUserId("tester");
        logRow.setAskAt(nowMinute());
        logRow.setStatDate("2026-12-24");
        logRow.setConversationId(id);
        logRow.setResultType(KbUsageLog.RESULT_REFUSED);
        assertTrue(usageStore.append(logRow));

        // 三个 Store 构造器已各跑一次 ensureTables，再跑一遍不抛异常、数据不丢
        new KbChatSchemaInitializer(jdbc).ensureTables();
        assertEquals(1, convStore.listByOwner("tester").size(), "幂等建表不丢会话数据");
        assertEquals(2, msgStore.listByConversation(id).size(), "幂等建表不丢消息数据");
        assertEquals(1, countLogs(logRow.getLogId()), "幂等建表不丢使用记录数据");
        assertFalse(usageStore.append(logRow), "幂等重建后 log_id 去重依然生效");
    }
}
