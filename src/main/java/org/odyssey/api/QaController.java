package org.odyssey.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.odyssey.service.AiGatewayClient;
import org.odyssey.service.AuthService;
import org.odyssey.service.QaService;
import org.odyssey.store.ChatStore;
import org.odyssey.store.UserConfigStore;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import javax.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工单问答接口（spec-phase2 §4.1/§4.3）：会话按登录用户隔离。
 * - GET    /api/qa/sessions                    会话列表（本人，按更新时间倒序）
 * - POST   /api/qa/sessions                    新建会话（title 可选，首条提问后自动生成）
 * - DELETE /api/qa/sessions/{id}               删除会话（级联删消息）
 * - GET    /api/qa/sessions/{id}/messages      会话消息（refs 解析为工单 uuid 数组）
 * - POST   /api/qa/sessions/{id}/ask           提问（同步返回 assistant 消息；AI 未配置提前拦截）
 */
@RestController
@RequestMapping("/api/qa")
public class QaController {

    private final ChatStore chatStore;
    private final QaService qaService;
    private final UserConfigStore userConfigStore;
    private final org.odyssey.store.TicketStore ticketStore;
    private final AuthService authService;
    private final ObjectMapper mapper = new ObjectMapper();

    public QaController(ChatStore chatStore, QaService qaService,
                        UserConfigStore userConfigStore,
                        org.odyssey.store.TicketStore ticketStore, AuthService authService) {
        this.chatStore = chatStore;
        this.qaService = qaService;
        this.userConfigStore = userConfigStore;
        this.ticketStore = ticketStore;
        this.authService = authService;
    }

    @GetMapping("/sessions")
    public Map<String, Object> listSessions(HttpServletRequest request) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessions", chatStore.listSessions(authService.currentUser(request)));
        return result;
    }

    @PostMapping("/sessions")
    public Map<String, Object> createSession(@RequestBody(required = false) Map<String, Object> body,
                                             HttpServletRequest request) {
        String user = authService.currentUser(request);
        String title = body == null || body.get("title") == null
                ? null : String.valueOf(body.get("title"));
        long id = chatStore.createSession(user, title == null || title.trim().isEmpty()
                ? null : title.trim());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        return result;
    }

    @DeleteMapping("/sessions/{id}")
    public Map<String, Object> deleteSession(@PathVariable long id, HttpServletRequest request) {
        requireOwnSession(id, request);
        chatStore.deleteSession(id);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deleted", true);
        return result;
    }

    @GetMapping("/sessions/{id}/messages")
    public Map<String, Object> messages(@PathVariable long id, HttpServletRequest request) {
        requireOwnSession(id, request);
        List<Map<String, Object>> messages = new ArrayList<>();
        for (Map<String, Object> m : chatStore.messages(id)) {
            Map<String, Object> out = new LinkedHashMap<>(m);
            out.remove("session_id");
            List<String> refs = parseRefs(m.get("refs_json"));
            out.remove("refs_json");
            out.put("refs", refs);
            // 引用工单的展示信息（工单号/标题，页面渲染可点击的引用芯片）
            out.put("ref_tickets", buildRefTickets(refs));
            messages.add(out);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("messages", messages);
        return result;
    }

    /** 提问（同步返回回答消息）；AI 配置缺失提前拦截，避免白落一条失败回答 */
    @PostMapping("/sessions/{id}/ask")
    public Map<String, Object> ask(@PathVariable long id,
                                   @RequestBody Map<String, Object> body,
                                   HttpServletRequest request) throws Exception {
        String user = authService.currentUser(request);
        requireOwnSession(id, request);

        Map<String, Object> result = new LinkedHashMap<>();
        String question = body.get("question") == null ? "" : String.valueOf(body.get("question"));
        if (question.trim().isEmpty()) {
            result.put("answered", false);
            result.put("message", "提问内容不能为空");
            return result;
        }
        org.odyssey.model.UserConfig uc = userConfigStore.get(user);
        if (uc.getAiBaseUrl() == null || uc.getAiBaseUrl().trim().isEmpty()
                || uc.getAiApiKey() == null || uc.getAiApiKey().trim().isEmpty()
                || uc.getAiModel() == null || uc.getAiModel().trim().isEmpty()) {
            result.put("answered", false);
            result.put("need_ai_config", true);
            result.put("message", "您还没有配置 AI：请到「个人中心 → 工单助手配置」填写 AI Base URL、API Key 与模型名");
            return result;
        }
        result.put("answered", true);
        Map<String, Object> message = qaService.ask(user, id, question);
        // ask 同步响应与 messages 接口保持一致：带上引用工单的展示信息（可点击芯片）
        message.put("ref_tickets", buildRefTickets((List<String>) message.get("refs")));
        result.put("message", message);
        return result;
    }

    /** 会话存在且属于当前用户，否则 404（不泄露他人会话的存在性） */
    private void requireOwnSession(long id, HttpServletRequest request) {
        Map<String, Object> session = chatStore.findSession(id);
        String user = authService.currentUser(request);
        if (session == null || !String.valueOf(session.get("created_by")).equals(user)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在");
        }
    }

    /** 引用工单的展示信息：uuid → 工单号/标题（已删除的工单跳过） */
    private List<Map<String, Object>> buildRefTickets(List<String> refs) {
        List<Map<String, Object>> refTickets = new ArrayList<>();
        if (refs == null) {
            return refTickets;
        }
        for (String uuid : refs) {
            Map<String, Object> t = ticketStore.findByUuid(uuid);
            if (t != null) {
                Map<String, Object> ref = new LinkedHashMap<>();
                ref.put("uuid", uuid);
                ref.put("number", t.get("number"));
                ref.put("name", t.get("name"));
                refTickets.add(ref);
            }
        }
        return refTickets;
    }

    private List<String> parseRefs(Object refsJson) {
        if (refsJson == null || String.valueOf(refsJson).isEmpty()) {
            return new ArrayList<>();
        }
        try {
            return mapper.readValue(String.valueOf(refsJson),
                    mapper.getTypeFactory().constructCollectionType(List.class, String.class));
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }
}
