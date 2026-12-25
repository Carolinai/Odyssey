package org.odyssey.service.kb;

import org.junit.jupiter.api.Test;
import org.odyssey.service.AiGatewayClient;
import org.odyssey.store.kb.KbChatMessage;
import org.odyssey.store.kb.KbUsageLog;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 知识库问答编排服务测试（打桩 Searcher/ChatStreamer/ConversationDao/MessageDao/UsageDao）：
 * 覆盖无命中拒答（零生成调用）、有命中提示词与引用回填（citations 来自检索结果、
 * snake_case 键）、多轮历史裁剪（片段原文不入历史、最近 6 轮）、模型异常转 error、
 * 非本人会话拒绝且零调用、"ALL" 范围原样传给检索。
 */
class KbChatServiceTest {

    private static final String USER = "chouhp";
    private static final String CONV = "conv_0001";

    /** 检索桩：记录入参，返回预设结果 */
    private static class StubSearcher implements KbChatService.Searcher {
        final List<KbSearchService.SearchResult> script = new ArrayList<>();
        final List<String> questions = new ArrayList<>();
        final List<String> scopes = new ArrayList<>();
        int cursor = 0;

        @Override
        public KbSearchService.SearchResult search(String question, String scopeFolderId) {
            questions.add(question);
            scopes.add(scopeFolderId);
            if (cursor >= script.size()) {
                return new KbSearchService.SearchResult(new ArrayList<>());
            }
            return script.get(cursor++);
        }
    }

    /** 流式生成桩：记录入参，逐 delta 回调后返回拼接正文；可预设抛异常 */
    private static class StubStreamer implements KbChatService.ChatStreamer {
        final List<String> deltas = new ArrayList<>();
        final List<String> answers = new ArrayList<>();
        AiGatewayClient.AiCallException failure;
        final List<String> models = new ArrayList<>();
        final List<String> systems = new ArrayList<>();
        final List<String> userTexts = new ArrayList<>();
        final List<Integer> maxTokensList = new ArrayList<>();
        int calls = 0;

        @Override
        public String streamChat(String model, String system, String userText,
                                 List<AiGatewayClient.AiImage> images, int maxTokens,
                                 BiConsumer<String, String> onDelta) {
            calls++;
            models.add(model);
            systems.add(system);
            userTexts.add(userText);
            maxTokensList.add(maxTokens);
            if (failure != null) {
                throw failure;
            }
            for (String d : deltas) {
                onDelta.accept("text", d);
            }
            return String.join("", answers);
        }
    }

    /** 会话桩：固定一个本人会话，记录 touch 次数 */
    private static class StubConversationDao implements KbChatService.ConversationDao {
        final Map<String, Object> conversation = convMap();
        int touchCalls = 0;
        boolean exists = true;

        static Map<String, Object> convMap() {
            Map<String, Object> m = new HashMap<>();
            m.put("conversationId", CONV);
            m.put("ownerId", USER);
            m.put("scopeFolderId", "ALL");
            return m;
        }

        @Override
        public Map<String, Object> get(String conversationId) {
            return exists ? conversation : null;
        }

        @Override
        public void touch(String conversationId) {
            touchCalls++;
        }
    }

    /** 消息桩：记录落库批次，可预设历史消息与落库故障 */
    private static class StubMessageDao implements KbChatService.MessageDao {
        final List<List<KbChatMessage>> appended = new ArrayList<>();
        List<Map<String, Object>> history = new ArrayList<>();
        /** 置 true 模拟 append 落库失败（审查 I2 场景） */
        boolean failAppend = false;

        @Override
        public void append(String conversationId, List<KbChatMessage> messages) {
            if (failAppend) {
                throw new IllegalStateException("模拟消息落库失败");
            }
            appended.add(new ArrayList<>(messages));
        }

        @Override
        public List<Map<String, Object>> listByConversation(String conversationId) {
            return history;
        }
    }

    /** 使用记录桩：记录全部落库行 */
    private static class StubUsageDao implements KbChatService.UsageDao {
        final List<KbUsageLog> logs = new ArrayList<>();

        @Override
        public boolean append(KbUsageLog logRow) {
            logs.add(logRow);
            return true;
        }
    }

    /** 组装一个检索命中 */
    private static KbSearchService.Hit hit(String docId, String fileName, String locator,
                                           String text, double score) {
        KbSearchService.Hit h = new KbSearchService.Hit();
        h.pointId = "pt-" + docId;
        h.docId = docId;
        h.folderId = "fld1";
        h.seq = 0;
        h.text = text;
        h.locator = locator;
        h.score = score;
        h.fileName = fileName;
        return h;
    }

    /** 一条历史消息 Map（role/content，与 KbMessageStore.listByConversation 一致） */
    private static Map<String, Object> historyMsg(String role, String content) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content);
        return m;
    }

    private static KbChatService newService(StubSearcher searcher, StubStreamer streamer,
                                            StubConversationDao convDao, StubMessageDao msgDao,
                                            StubUsageDao usageDao) {
        return new KbChatService(searcher, streamer, convDao, msgDao, usageDao, "gpt-6.3-astra");
    }

    private static KbChatService.ChatContext ctx(String scope, String question) {
        return new KbChatService.ChatContext(USER, CONV, scope, question);
    }

    @Test
    void 无命中时拒答且回调拒答文案与零生成调用() {
        StubSearcher searcher = new StubSearcher(); // 空脚本 → 空 hits
        StubStreamer streamer = new StubStreamer();
        StubConversationDao convDao = new StubConversationDao();
        StubMessageDao msgDao = new StubMessageDao();
        StubUsageDao usageDao = new StubUsageDao();
        List<String> deltas = new ArrayList<>();
        KbChatService.ChatResult result =
                newService(searcher, streamer, convDao, msgDao, usageDao)
                        .chatStream(ctx("fld1", "不存在的主题"), deltas::add);

        assertEquals(KbChatService.REFUSE_TEXT, result.answer, "拒答应返回固定文案");
        assertEquals(KbUsageLog.RESULT_REFUSED, result.resultType, "result_type 应为 refused");
        assertEquals(Collections.singletonList(KbChatService.REFUSE_TEXT), deltas,
                "onDelta 应回调拒答文案");
        assertEquals(0, streamer.calls, "拒答不得调用生成模型");
        assertEquals(1, usageDao.logs.size());
        assertEquals(KbUsageLog.RESULT_REFUSED, usageDao.logs.get(0).getResultType(),
                "usage 应为 refused");
        assertTrue(usageDao.logs.get(0).getCitedDocIds().isEmpty(), "拒答无引用文档");
        assertTrue(result.citations.isEmpty(), "拒答 citations 为空");
        // 消息落库：user 问题 + assistant 拒答文案（citations 空）
        assertEquals(1, msgDao.appended.size());
        assertEquals(2, msgDao.appended.get(0).size());
        assertEquals(KbChatMessage.ROLE_USER, msgDao.appended.get(0).get(0).getRole());
        assertEquals(KbChatMessage.ROLE_ASSISTANT, msgDao.appended.get(0).get(1).getRole());
        assertEquals(KbChatService.REFUSE_TEXT, msgDao.appended.get(0).get(1).getContent());
        assertTrue(msgDao.appended.get(0).get(1).getCitations().isEmpty());
    }

    @Test
    void 有命中时提示词含片段与问题且引用来自检索结果() {
        StubSearcher searcher = new StubSearcher();
        searcher.script.add(new KbSearchService.SearchResult(Arrays.asList(
                hit("doc1", "部署手册.pdf", "第 3 页", "重启命令为 restart-all", 0.9),
                hit("doc2", "网络配置.docx", "第 7 页", "端口为 8787", 0.8))));
        StubStreamer streamer = new StubStreamer();
        streamer.deltas.add("根据片段，");
        streamer.deltas.add("重启命令是 restart-all。");
        streamer.answers.add("根据片段，重启命令是 restart-all。");
        StubConversationDao convDao = new StubConversationDao();
        StubMessageDao msgDao = new StubMessageDao();
        StubUsageDao usageDao = new StubUsageDao();
        List<String> deltas = new ArrayList<>();
        KbChatService.ChatResult result =
                newService(searcher, streamer, convDao, msgDao, usageDao)
                        .chatStream(ctx("ALL", "怎么重启服务"), deltas::add);

        // 提示词：system 硬约束 + user 含片段与问题
        assertEquals(1, streamer.calls);
        assertEquals("gpt-6.3-astra", streamer.models.get(0), "模型取配置 chatModel");
        assertTrue(streamer.systems.get(0).contains("资料中未提及"), "system 应含拒答硬约束");
        assertTrue(streamer.userTexts.get(0).contains("【片段1】"), "user 应含片段标记");
        assertTrue(streamer.userTexts.get(0).contains("重启命令为 restart-all"), "user 应含片段正文");
        assertTrue(streamer.userTexts.get(0).contains("第 3 页"), "user 应含位置 locator");
        assertTrue(streamer.userTexts.get(0).contains("怎么重启服务"), "user 应含本次问题");
        // delta 透传序列
        assertEquals(Arrays.asList("根据片段，", "重启命令是 restart-all。"), deltas, "delta 应逐条透传");
        // 引用：来自检索结果，snake_case 键
        assertEquals(2, result.citations.size());
        @SuppressWarnings("unchecked")
        Map<String, Object> c1 = (Map<String, Object>) result.citations.get(0);
        assertEquals("doc1", c1.get("doc_id"));
        assertEquals("部署手册.pdf", c1.get("file_name"));
        assertEquals("第 3 页", c1.get("locator"));
        assertEquals("重启命令为 restart-all", c1.get("text_snippet"));
        assertEquals("document", c1.get("source_kind"));
        // usage：answered + cited_doc_ids 去重
        assertEquals(1, usageDao.logs.size());
        KbUsageLog usage = usageDao.logs.get(0);
        assertEquals(KbUsageLog.RESULT_ANSWERED, usage.getResultType());
        assertEquals(Arrays.asList("doc1", "doc2"), usage.getCitedDocIds(),
                "cited_doc_ids 应为 hits docId 去重（保持命中顺序）");
        assertEquals("gpt-6.3-astra", usage.getModelUsed());
        assertTrue(usage.getDurationMs() >= 0);
        assertNotNull(usage.getLogId());
        assertTrue(usage.isNewConversation(), "无历史应为会话首轮");
        // 消息落库：2 条，assistant citations 非空
        assertEquals(1, msgDao.appended.size());
        List<KbChatMessage> messages = msgDao.appended.get(0);
        assertEquals(2, messages.size());
        assertEquals("怎么重启服务", messages.get(0).getContent());
        assertEquals("根据片段，重启命令是 restart-all。", messages.get(1).getContent());
        assertEquals(2, messages.get(1).getCitations().size(), "assistant 消息应带 citations");
        // 触达会话
        assertEquals(1, convDao.touchCalls);
    }

    @Test
    void 多轮历史裁剪到最近六轮且片段原文不入提示词() {
        StubSearcher searcher = new StubSearcher();
        searcher.script.add(new KbSearchService.SearchResult(Collections.singletonList(
                hit("doc1", "部署手册.pdf", "第 1 页", "重启步骤：先停应用再停数据库", 0.9))));
        StubStreamer streamer = new StubStreamer();
        streamer.answers.add("好的。");
        StubConversationDao convDao = new StubConversationDao();
        StubMessageDao msgDao = new StubMessageDao();
        // 预置 8 轮历史（16 条）：第 1/2 轮将被裁掉；assistant 正文带片段原文标记
        List<Map<String, Object>> history = new ArrayList<>();
        for (int round = 1; round <= 8; round++) {
            history.add(historyMsg(KbChatMessage.ROLE_USER, "历史问题" + round));
            history.add(historyMsg(KbChatMessage.ROLE_ASSISTANT,
                    round <= 2 ? "历史答案" + round + "（含[片段原文]标记）" : "历史答案" + round));
        }
        msgDao.history = history;
        StubUsageDao usageDao = new StubUsageDao();
        newService(searcher, streamer, convDao, msgDao, usageDao)
                .chatStream(ctx("ALL", "本次问题"), null);

        String prompt = streamer.userTexts.get(0);
        assertTrue(prompt.contains("历史问题3"), "应保留第 3 轮起的历史问题");
        assertTrue(prompt.contains("历史问题8"), "应保留最近一轮历史问题");
        assertTrue(prompt.contains("历史答案8"), "应保留最近一轮历史答案");
        assertFalse(prompt.contains("历史问题1"), "超出 6 轮的早期问题应被裁掉");
        assertFalse(prompt.contains("历史问题2"), "超出 6 轮的早期问题应被裁掉");
        assertFalse(prompt.contains("历史答案1"), "早期答案应被裁掉");
        assertFalse(prompt.contains("[片段原文]"), "片段原文不得进入历史提示词");
        assertFalse(usageDao.logs.get(0).isNewConversation(), "有历史应为非首轮");
    }

    @Test
    void 模型异常时回调错误文案并落error使用记录() {
        StubSearcher searcher = new StubSearcher();
        searcher.script.add(new KbSearchService.SearchResult(Collections.singletonList(
                hit("doc1", "部署手册.pdf", "第 1 页", "内容", 0.9))));
        StubStreamer streamer = new StubStreamer();
        streamer.failure = new AiGatewayClient.AiCallException("HTTP 500 网关异常");
        StubConversationDao convDao = new StubConversationDao();
        StubMessageDao msgDao = new StubMessageDao();
        StubUsageDao usageDao = new StubUsageDao();
        List<String> deltas = new ArrayList<>();
        KbChatService.ChatResult result =
                newService(searcher, streamer, convDao, msgDao, usageDao)
                        .chatStream(ctx("ALL", "问题"), deltas::add);

        assertEquals(KbChatService.ERROR_TEXT, result.answer, "异常应返回错误文案");
        assertEquals(Collections.singletonList(KbChatService.ERROR_TEXT), deltas,
                "onDelta 应回调错误文案");
        assertEquals(1, streamer.calls, "生成模型异常不做流式重试");
        assertEquals(1, usageDao.logs.size());
        assertEquals(KbUsageLog.RESULT_ERROR, usageDao.logs.get(0).getResultType());
        assertTrue(usageDao.logs.get(0).getCitedDocIds().isEmpty(), "error 路径无引用文档");
        assertTrue(msgDao.appended.isEmpty(), "error 路径不落消息（避免半截对话）");
        assertTrue(usageDao.logs.get(0).isNewConversation(),
                "首条提问即模型失败，usage 应记新会话（审查 I1）");
    }

    @Test
    void 有历史时模型失败usage记非新会话() {
        StubSearcher searcher = new StubSearcher();
        searcher.script.add(new KbSearchService.SearchResult(Collections.singletonList(
                hit("doc1", "部署手册.pdf", "第 1 页", "内容", 0.9))));
        StubStreamer streamer = new StubStreamer();
        streamer.failure = new AiGatewayClient.AiCallException("HTTP 500 网关异常");
        StubConversationDao convDao = new StubConversationDao();
        StubMessageDao msgDao = new StubMessageDao();
        msgDao.history = Arrays.asList(
                historyMsg(KbChatMessage.ROLE_USER, "上一个问题"),
                historyMsg(KbChatMessage.ROLE_ASSISTANT, "上一个答案"));
        StubUsageDao usageDao = new StubUsageDao();
        newService(searcher, streamer, convDao, msgDao, usageDao)
                .chatStream(ctx("ALL", "本次问题"), null);
        assertEquals(1, usageDao.logs.size());
        assertEquals(KbUsageLog.RESULT_ERROR, usageDao.logs.get(0).getResultType());
        assertFalse(usageDao.logs.get(0).isNewConversation(),
                "有历史时 error 路径应记非新会话（审查 I1）");
    }

    @Test
    void 消息落库失败不影响回答且不补落error使用记录() {
        StubSearcher searcher = new StubSearcher();
        searcher.script.add(new KbSearchService.SearchResult(Collections.singletonList(
                hit("doc1", "部署手册.pdf", "第 1 页", "内容", 0.9))));
        StubStreamer streamer = new StubStreamer();
        streamer.answers.add("正常回答。");
        StubConversationDao convDao = new StubConversationDao();
        StubMessageDao msgDao = new StubMessageDao();
        msgDao.failAppend = true; // 模拟 append 落库失败（审查 I2 场景）
        StubUsageDao usageDao = new StubUsageDao();
        KbChatService.ChatResult result =
                newService(searcher, streamer, convDao, msgDao, usageDao)
                        .chatStream(ctx("ALL", "问题"), null);
        assertEquals("正常回答。", result.answer, "落库失败不影响已产生的回答");
        assertEquals(KbUsageLog.RESULT_ANSWERED, result.resultType);
        assertEquals(1, usageDao.logs.size(), "只落一条 usage，不得补落 error 双条");
        assertEquals(KbUsageLog.RESULT_ANSWERED, usageDao.logs.get(0).getResultType());
        assertTrue(msgDao.appended.isEmpty(), "失败的消息未落库（只记日志）");
    }

    @Test
    void 非本人会话直接拒绝且零调用() {
        StubSearcher searcher = new StubSearcher();
        StubStreamer streamer = new StubStreamer();
        StubConversationDao convDao = new StubConversationDao();
        convDao.conversation.put("ownerId", "other_user");
        StubMessageDao msgDao = new StubMessageDao();
        StubUsageDao usageDao = new StubUsageDao();
        KbChatService.AccessDeniedException e = assertThrows(
                KbChatService.AccessDeniedException.class,
                () -> newService(searcher, streamer, convDao, msgDao, usageDao)
                        .chatStream(ctx("ALL", "问题"), null));
        assertNotNull(e.getMessage());
        assertEquals(0, searcher.questions.size(), "归属校验失败不得发起检索");
        assertEquals(0, streamer.calls, "归属校验失败不得调用生成模型");
        assertEquals(0, usageDao.logs.size(), "归属校验失败不落使用记录");
        assertEquals(0, convDao.touchCalls, "归属校验失败不触达会话");
    }

    @Test
    void 会话不存在时抛出且零调用() {
        StubConversationDao convDao = new StubConversationDao();
        convDao.exists = false;
        StubSearcher searcher = new StubSearcher();
        StubStreamer streamer = new StubStreamer();
        StubMessageDao msgDao = new StubMessageDao();
        StubUsageDao usageDao = new StubUsageDao();
        assertThrows(IllegalArgumentException.class,
                () -> newService(searcher, streamer, convDao, msgDao, usageDao)
                        .chatStream(ctx("ALL", "问题"), null));
        assertEquals(0, searcher.questions.size());
        assertEquals(0, streamer.calls);
    }

    @Test
    void ALL范围原样传给检索且普通范围透传() {
        StubSearcher searcher = new StubSearcher();
        StubStreamer streamer = new StubStreamer();
        streamer.answers.add("答");
        StubConversationDao convDao = new StubConversationDao();
        StubMessageDao msgDao = new StubMessageDao();
        StubUsageDao usageDao = new StubUsageDao();
        KbChatService service = newService(searcher, streamer, convDao, msgDao, usageDao);
        service.chatStream(ctx("ALL", "问题一"), null);
        assertEquals(Collections.singletonList("ALL"), searcher.scopes,
                "chat 层把 scope 原样传给检索（ALL→null 的转换在 KbSearchService 内）");
        service.chatStream(ctx("fld9", "问题二"), null);
        assertEquals(Arrays.asList("ALL", "fld9"), searcher.scopes, "普通范围原样透传");
        // usage_log 的 scope 也按原样落库（"ALL" 固定标识口径）
        assertEquals("ALL", usageDao.logs.get(0).getScopeFolderId());
        assertEquals("fld9", usageDao.logs.get(1).getScopeFolderId());
    }
}
