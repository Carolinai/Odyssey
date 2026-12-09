package org.odyssey.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.odyssey.config.OdysseyProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.odyssey.service.AiGatewayClient;
import org.odyssey.service.AuditService;
import org.odyssey.service.AuthService;
import org.odyssey.service.SseHub;
import org.odyssey.service.SupportAgentService;
import org.odyssey.service.SupportAttachmentService;
import org.odyssey.service.SupportKnowledgeService;
import org.odyssey.service.SupportPrompts;
import org.odyssey.model.Environment;
import org.odyssey.store.ChatStore;
import org.odyssey.store.EnvironmentStore;
import org.odyssey.store.SupportAskStore;
import org.odyssey.store.TicketStore;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import javax.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 智能支持接口（spec-smart-support-m1 Task 12）：会话按登录用户隔离（防泄露 404 照 QaController）。
 * - GET    /api/support/sessions                 会话列表（本人，kind=support）
 * - POST   /api/support/sessions                 新建会话
 * - DELETE /api/support/sessions/{id}            删除会话（级联删消息与附件目录）
 * - GET    /api/support/sessions/{id}/messages   会话消息（attachments 解析自 attachments_json；
 *                                                assistant 消息附 askId，mark 按 askId 精确关联）
 * - POST   /api/support/sessions/{id}/ask        提问（AI 未配置提前拦截；user 消息先落库再交 agent 循环）
 * - GET    /api/support/asks/{askId}/events      提问事件 SSE 流（SseHub 断线回放）
 * - POST   /api/support/asks/{askId}/mark        标记问答结果（resolved/unresolved/not_issue 三档）
 * - POST   /api/support/asks/{askId}/answer      反问作答（M2 Task 5：投递给挂起中的 agent 循环）
 * 智能支持二期（M2）新增——会话状态机与双角色：
 * - POST   /api/support/sessions/{id}/escalate   转研发（仅创建人、仅 open 态）→ escalated
 * - GET    /api/support/claim-pool               待认领池（escalated 会话列表，任何登录用户可看）
 * - POST   /api/support/sessions/{id}/claim      认领（仅非创建人；原子 UPDATE，被抢 409）→ claimed
 * - POST   /api/support/sessions/{id}/resolve    标记解决（创建人或认领人）→ resolved；
 *                                                终态知识沉淀联动 T3（AI 失败不阻断，附 knowledgeError）
 * - POST   /api/support/sessions/{id}/draft      组装工单草稿（纯拼装不调 AI，M2 Task 4）
 * - POST   /api/support/sessions/{id}/link-ticket 回填关联工单号（校验存在 + 审计，M2 Task 4）；
 *                                                messages 响应附 linkedTicket（本地 ticket 表快照）
 * 归属判定统一为 canParticipate（创建人或认领人）；open 态 claimed_by 为 null，天然退化为仅创建人。
 */
@RestController
@RequestMapping("/api/support")
public class SupportController {

    private static final Logger log = LoggerFactory.getLogger(SupportController.class);

    /** mark 合法取值（三档） */
    private static final List<String> MARK_VALUES = Arrays.asList("resolved", "unresolved", "not_issue");

    /** /api/images 落盘图片名白名单（与 ImageController 同款，防路径穿越/任意文件读取） */
    private static final Pattern IMAGE_NAME_PATTERN =
            Pattern.compile("[0-9a-fA-F-]{36}\\.(jpg|jpeg|png|webp|gif)");

    /** 单次提问图片上限（防 token 爆炸），超出截断并在附件清单注明 */
    private static final int MAX_IMAGES_PER_ASK = 6;

    /** 会话标题最大长度（照 QaService.TITLE_MAX） */
    private static final int TITLE_MAX = 30;

    /** 图片扩展名 → Anthropic image 块 media_type（Java 8 无 Map.of，用静态表） */
    private static final Map<String, String> IMAGE_MEDIA_TYPES;
    static {
        Map<String, String> m = new HashMap<>();
        m.put("jpg", "image/jpeg");
        m.put("jpeg", "image/jpeg");
        m.put("png", "image/png");
        m.put("gif", "image/gif");
        m.put("webp", "image/webp");
        m.put("bmp", "image/bmp");
        m.put("svg", "image/svg+xml");
        m.put("ico", "image/x-icon");
        IMAGE_MEDIA_TYPES = m;
    }

    private final ChatStore chatStore;
    private final SupportAskStore askStore;
    private final SupportAttachmentService attachmentService;
    private final SupportAgentService agentService;
    private final SupportKnowledgeService knowledgeService;
    private final SseHub sseHub;
    private final AiGatewayClient ai;
    private final SupportPrompts supportPrompts;
    private final EnvironmentStore environmentStore;
    private final TicketStore ticketStore;
    private final AuthService authService;
    private final OdysseyProperties properties;
    private final AuditService auditService;
    private final ObjectMapper mapper = new ObjectMapper();

    public SupportController(ChatStore chatStore, SupportAskStore askStore,
                             SupportAttachmentService attachmentService,
                             SupportAgentService agentService, SseHub sseHub,
                             AiGatewayClient ai, SupportPrompts supportPrompts,
                             EnvironmentStore environmentStore, TicketStore ticketStore,
                             AuthService authService, OdysseyProperties properties,
                             AuditService auditService,
                             SupportKnowledgeService knowledgeService) {
        this.chatStore = chatStore;
        this.askStore = askStore;
        this.attachmentService = attachmentService;
        this.agentService = agentService;
        this.knowledgeService = knowledgeService;
        this.sseHub = sseHub;
        this.ai = ai;
        this.supportPrompts = supportPrompts;
        this.environmentStore = environmentStore;
        this.ticketStore = ticketStore;
        this.authService = authService;
        this.properties = properties;
        this.auditService = auditService;
    }

    @GetMapping("/sessions")
    public Map<String, Object> listSessions(HttpServletRequest request) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessions", chatStore.listSessions(authService.currentUser(request), "support"));
        return result;
    }

    @PostMapping("/sessions")
    public Map<String, Object> createSession(@RequestBody(required = false) Map<String, Object> body,
                                             HttpServletRequest request) {
        String user = authService.currentUser(request);
        String title = body == null || body.get("title") == null
                ? null : String.valueOf(body.get("title"));
        long id = chatStore.createSession(user, title == null || title.trim().isEmpty()
                ? null : title.trim(), "support");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        return result;
    }

    @DeleteMapping("/sessions/{id}")
    public Map<String, Object> deleteSession(@PathVariable long id, HttpServletRequest request) {
        requireOwnSession(id, request);
        chatStore.deleteSession(id);
        // 附件目录删除尽力而为：失败（文件占用等）不影响会话删除结果
        try {
            attachmentService.deleteAll(id);
        } catch (Exception ignored) {
            // 清理失败不回滚会话删除
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deleted", true);
        return result;
    }

    @GetMapping("/sessions/{id}/messages")
    public Map<String, Object> messages(@PathVariable long id, HttpServletRequest request) {
        Map<String, Object> session = requireParticipateSession(id, request);
        // mark 按 chat_message.ask_id 精确关联（m2 根治 M1 按序映射错位问题）：
        // agent 收口落 assistant 消息时带 ask_id，这里建 askId→mark 映射后逐条精确取；
        // 失败/旧数据（无 ask_id 或 ask 无对应 assistant 消息）的关联为空，mark 置 null
        Map<Long, String> markByAskId = new LinkedHashMap<>();
        for (Map<String, Object> ask : askStore.bySession(id)) {
            Object v = ask.get("mark");
            markByAskId.put(((Number) ask.get("id")).longValue(),
                    v == null ? null : String.valueOf(v));
        }
        List<Map<String, Object>> messages = new ArrayList<>();
        for (Map<String, Object> m : chatStore.messages(id)) {
            Map<String, Object> out = new LinkedHashMap<>(m);
            out.remove("session_id");
            out.remove("attachments_json");
            Object rawAskId = out.remove("ask_id");
            out.put("attachments", parseAttachments(m.get("attachments_json")));
            if ("assistant".equals(String.valueOf(m.get("role")))) {
                Long askId = rawAskId == null ? null : ((Number) rawAskId).longValue();
                if (askId != null && askId > 0) {
                    // 按本次提问的 askId 精确关联（该 ask 无 mark 时取到 null）
                    out.put("askId", askId);
                    out.put("mark", markByAskId.containsKey(askId) ? markByAskId.get(askId) : null);
                } else {
                    // 无 ask_id 的旧 assistant 消息：不参与任何 ask 的映射
                    out.put("mark", null);
                }
            }
            messages.add(out);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("messages", messages);
        // 会话级回填关联工单快照（M2 Task 4）：未关联或工单已删为 null
        result.put("linkedTicket", linkedTicket(session));
        return result;
    }

    /**
     * 提问：AI 未配置提前拦截（不白落消息）；否则附件按 uuid 找回
     * （图片转 image 块、其余列进附件清单文本），user 消息先落库，再交 agent 循环异步执行。
     */
    @PostMapping("/sessions/{id}/ask")
    public Map<String, Object> ask(@PathVariable long id,
                                   @RequestBody Map<String, Object> body,
                                   HttpServletRequest request) throws IOException {
        String user = authService.currentUser(request);
        requireParticipateSession(id, request);

        Map<String, Object> result = new LinkedHashMap<>();
        String question = body.get("question") == null ? "" : String.valueOf(body.get("question"));
        if (question.trim().isEmpty()) {
            result.put("answered", false);
            result.put("message", "提问内容不能为空");
            return result;
        }
        if (!ai.isConfigured()) {
            result.put("answered", false);
            result.put("need_ai_config", true);
            result.put("message", "系统还没有配置 AI：请联系管理员在「系统管理 → 全局配置」中填写 AI 配置（服务器专用 Key，全站共用）");
            return result;
        }

        // 附件找回：图片转 base64 image 块；office/文本/归档列进附件清单文本（AI 用 read_attachment 读）
        List<Map<String, Object>> imageBlocks = new ArrayList<>();
        List<Map<String, Object>> attachmentMetas = new ArrayList<>();
        List<String> attachmentNames = new ArrayList<>();
        StringBuilder manifest = new StringBuilder();
        Object ids = body.get("attachmentIds");
        if (ids instanceof List) {
            for (Object idObj : (List<?>) ids) {
                Map<String, Object> att = attachmentService.lookup(id, String.valueOf(idObj));
                attachmentMetas.add(att);
                attachmentNames.add(String.valueOf(att.get("name")));
                if (SupportAttachmentService.KIND_IMAGE.equals(att.get("kind"))) {
                    // 会话附件目录图片（未来若放开上传，优先于 /api/images 来源）
                    imageBlocks.add(imageBlock(id, att));
                } else {
                    appendManifest(manifest, att);
                }
            }
        }
        // /api/images 来源的截图（imageNames），追加在会话附件目录图片之后
        appendImageNames(body, imageBlocks, attachmentMetas, attachmentNames, manifest);

        // 首问生成会话标题（照 QaService 模式，去空白截 30 字）：
        // 修冒烟暴露问题——此前所有智能支持会话标题为 None，认领池不可分辨
        if (chatStore.messageCount(id) == 0) {
            chatStore.setTitle(id, truncateTitle(question.replaceAll("\\s+", " ").trim(), TITLE_MAX));
        }

        // user 消息先落库：content_md = 提问文本 + 附件名清单；attachments_json = 附件元数据数组
        StringBuilder contentMd = new StringBuilder(question);
        if (!attachmentNames.isEmpty()) {
            contentMd.append('\n').append("[附件] ").append(String.join("、", attachmentNames));
        }
        String attachmentsJson = attachmentMetas.isEmpty()
                ? null : mapper.writeValueAsString(attachmentMetas);
        chatStore.insertMessage(id, "user", contentMd.toString(), null, attachmentsJson);

        // 系统提示词：按提问文本命中的客户环境/产品线组装排查套路
        String systemPrompt = supportPrompts.systemPrompt(
                extractCustomer(question), extractProducts(question));

        long askId = agentService.ask(user, authService.currentUserName(request),
                credential(request), id, question,
                imageBlocks.isEmpty() ? null : imageBlocks,
                manifest.length() == 0 ? null : manifest.toString(),
                systemPrompt);
        result.put("asked", true);
        result.put("askId", askId);
        return result;
    }

    /** 提问事件流：SseHub 回放 seq &gt; since 的缓冲事件并保持在线订阅 */
    @GetMapping(value = "/asks/{askId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable long askId,
                             @RequestParam(defaultValue = "0") long since,
                             HttpServletRequest request) {
        requireOwnAsk(askId, request);
        return sseHub.subscribe(String.valueOf(askId), since);
    }

    /**
     * 标记问答结果：mark 三档枚举校验（非法 400）。
     * 归属校验（m2 放宽为会话参与人）：创建人或认领人均可标注本会话内的问答结果
     * （认领人协作排查后同样可以标注，含创建人留下的历史回答）；
     * 非参与人/不存在的提问 404 防泄露（照 canParticipate 口径，与 messages 一致）。
     */
    @PostMapping("/asks/{askId}/mark")
    public Map<String, Object> mark(@PathVariable long askId,
                                    @RequestBody Map<String, Object> body,
                                    HttpServletRequest request) {
        Map<String, Object> row = askStore.get(askId);
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "提问记录不存在");
        }
        requireParticipateSession(((Number) row.get("session_id")).longValue(), request);
        String mark = body.get("mark") == null ? "" : String.valueOf(body.get("mark"));
        if (!MARK_VALUES.contains(mark)) {
            throw new IllegalArgumentException("mark 取值非法（仅支持 resolved / unresolved / not_issue）");
        }
        askStore.mark(askId, mark);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("marked", true);
        return result;
    }

    /**
     * 反问作答（M2 Task 5）：把回答投递给挂起中的 agent 循环（SupportAgentService.answerAsk）。
     * 仅提问本人可作答（requireOwnAsk，他人 404 防泄露）；无挂起/挂起已超时 → 400。
     * 投递成功后向该 askId 总线发 question_answered 事件，前端据此收起反问卡片。
     */
    @PostMapping("/asks/{askId}/answer")
    public Map<String, Object> answer(@PathVariable long askId,
                                      @RequestBody Map<String, Object> body,
                                      HttpServletRequest request) {
        requireOwnAsk(askId, request);
        String answer = body.get("answer") == null
                ? "" : String.valueOf(body.get("answer")).trim();
        if (answer.isEmpty()) {
            throw new IllegalArgumentException("回答内容不能为空");
        }
        agentService.answerAsk(askId, answer);
        sseHub.publish(String.valueOf(askId), "question_answered", answer);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("answered", true);
        return result;
    }

    // ------------------------------------------------------------------
    // 会话状态机（智能支持 M2）：open → escalated → claimed → resolved
    // ------------------------------------------------------------------

    /**
     * 转研发：仅会话创建人、且仅 open 态可转（否则 400）；成功进入 escalated 待认领态。
     */
    @PostMapping("/sessions/{id}/escalate")
    public Map<String, Object> escalate(@PathVariable long id, HttpServletRequest request) {
        String user = authService.currentUser(request);
        Map<String, Object> session = requireSession(id);
        if (!String.valueOf(session.get("created_by")).equals(user)) {
            throw new IllegalArgumentException("仅会话创建人可转研发");
        }
        if (!"open".equals(String.valueOf(session.get("status")))) {
            throw new IllegalArgumentException("当前状态不可转研发");
        }
        chatStore.setStatus(id, "escalated");
        auditService.record(user, authService.currentUserName(request),
                "智能支持", AuditService.EVENT_UPDATE, "#" + id, "支持会话", "会话转研发，进入待认领池");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "escalated");
        return result;
    }

    /** 待认领池：全部 escalated 态的支持会话（任何登录用户可看，字段照会话列表形态） */
    @GetMapping("/claim-pool")
    public Map<String, Object> claimPool(HttpServletRequest request) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessions", chatStore.listByStatus("escalated"));
        return result;
    }

    /**
     * 认领：仅非创建人的登录用户可认领；setClaimedBy 为原子 UPDATE（仅 escalated 态命中），
     * 0 行说明状态已不是 escalated（已被他人认领/非待认领态）→ 409。
     */
    @PostMapping("/sessions/{id}/claim")
    public Map<String, Object> claim(@PathVariable long id, HttpServletRequest request) {
        String user = authService.currentUser(request);
        Map<String, Object> session = requireSession(id);
        if (String.valueOf(session.get("created_by")).equals(user)) {
            throw new IllegalArgumentException("会话创建人不能认领自己的会话");
        }
        if (chatStore.setClaimedBy(id, user) == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "已被他人认领");
        }
        auditService.record(user, authService.currentUserName(request),
                "智能支持", AuditService.EVENT_UPDATE, "#" + id, "支持会话", "认领会话，进入协作者角色");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "claimed");
        return result;
    }

    /**
     * 标记解决：创建人或认领人均可（canParticipate）；任意状态置为 resolved 终态。
     * 终态知识沉淀联动（T3）：resolved 后触发 AI 提炼（防重复，已有条目直接返回既有）；
     * AI 失败不阻断 resolve（Review Focus 4）——响应仍为 resolved，附 knowledgeError 供前端提示。
     */
    @PostMapping("/sessions/{id}/resolve")
    public Map<String, Object> resolve(@PathVariable long id, HttpServletRequest request) {
        requireParticipateSession(id, request);
        String user = authService.currentUser(request);
        chatStore.setStatus(id, "resolved");
        auditService.record(user, authService.currentUserName(request),
                "智能支持", AuditService.EVENT_UPDATE, "#" + id, "支持会话", "标记会话已解决");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "resolved");
        try {
            Map<String, Object> knowledge = knowledgeService.distill(user, id);
            result.put("knowledgeId", knowledge.get("id"));
        } catch (Exception e) {
            // 提炼失败不影响 resolve 结果，错误信息透给前端提示「请手动编辑知识条目」
            log.warn("会话 {} 知识提炼失败：{}", id, e.getMessage());
            result.put("knowledgeError", e.getMessage());
        }
        return result;
    }

    // ------------------------------------------------------------------
    // 工单草稿组装与回填关联（智能支持 M2 Task 4）
    // ------------------------------------------------------------------

    /**
     * 组装工单草稿（纯拼装不调 AI）：标题（首条 user 消息首行截 60 字）/
     * 问题描述（首条 user 消息原文）/附件清单（首条 user 消息 attachments_json 文件名列表，
     * 无附件写「无」）/AI 已排查结论（最后一条 assistant 消息全文，无则兜底文案）/
     * 备注（含会话 id，指引回 Odyssey 查看排查过程）。
     */
    @PostMapping("/sessions/{id}/draft")
    public Map<String, Object> draft(@PathVariable long id, HttpServletRequest request) {
        requireParticipateSession(id, request);
        String firstUser = null;
        String lastAssistant = null;
        List<String> attachmentNames = new ArrayList<>();
        for (Map<String, Object> m : chatStore.messages(id)) {
            String role = String.valueOf(m.get("role"));
            if ("user".equals(role)) {
                if (firstUser == null) {
                    // 首条 user 消息：原文作问题描述，attachments_json 提供附件清单
                    firstUser = String.valueOf(m.get("content_md"));
                    for (Map<String, Object> att : parseAttachments(m.get("attachments_json"))) {
                        Object name = att.get("name");
                        if (name != null && !String.valueOf(name).trim().isEmpty()) {
                            attachmentNames.add(String.valueOf(name));
                        }
                    }
                }
            } else if ("assistant".equals(role)) {
                lastAssistant = String.valueOf(m.get("content_md"));
            }
        }
        StringBuilder draft = new StringBuilder();
        draft.append("## 工单信息\n");
        draft.append("标题：").append(draftTitle(firstUser)).append("\n\n");
        draft.append("## 问题描述\n");
        draft.append(firstUser == null || firstUser.trim().isEmpty() ? "待补充" : firstUser)
                .append("\n\n");
        draft.append("## 附件清单\n");
        if (attachmentNames.isEmpty()) {
            draft.append("无\n\n");
        } else {
            for (String name : attachmentNames) {
                draft.append("- ").append(name).append('\n');
            }
            draft.append('\n');
        }
        draft.append("## AI 已排查结论\n");
        draft.append(lastAssistant == null || lastAssistant.trim().isEmpty()
                ? "（AI 未产出结论）" : lastAssistant).append("\n\n");
        draft.append("## 备注\n");
        draft.append("本工单由智能支持会话 #").append(id)
                .append(" 生成，排查过程可在 Odyssey 智能支持查看。\n");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("draft", draft.toString());
        return result;
    }

    /**
     * 回填关联工单号：工单号 parseInt 校验（非数字 400）；findByNumber 校验存在
     * （不存在 400）；写入 chat_session.ticket_number 并审计。
     * 工单转 done 后 InsightService 既有自动增量会产出解决经验（回流链路复用既有机制）。
     */
    @PostMapping("/sessions/{id}/link-ticket")
    public Map<String, Object> linkTicket(@PathVariable long id,
                                          @RequestBody Map<String, Object> body,
                                          HttpServletRequest request) {
        requireParticipateSession(id, request);
        String raw = body.get("ticketNumber") == null
                ? "" : String.valueOf(body.get("ticketNumber")).trim();
        int number;
        try {
            number = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("工单号无效");
        }
        Map<String, Object> ticket = ticketStore.findByNumber(number);
        if (ticket == null) {
            throw new IllegalArgumentException("工单 #" + number + " 不存在");
        }
        chatStore.setTicketNumber(id, String.valueOf(number));
        String user = authService.currentUser(request);
        auditService.record(user, authService.currentUserName(request),
                "智能支持", AuditService.EVENT_UPDATE, "#" + id, "支持会话",
                "回填关联工单 #" + number);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("linked", number);
        return result;
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    /**
     * 草稿标题：取首条 user 消息首行（提问原文，[附件] 清单行不算标题），
     * 超 60 字截断加省略号；无首问写「待补充」。
     */
    private static String draftTitle(String firstUser) {
        if (firstUser == null || firstUser.trim().isEmpty()) {
            return "待补充";
        }
        String firstLine = firstUser.split("\n", 2)[0].trim();
        if (firstLine.length() <= 60) {
            return firstLine;
        }
        return firstLine.substring(0, 60) + "…";
    }

    /**
     * 会话回填关联的工单快照（M2 Task 4）：读本地 ticket 表快照透出
     * number/name/status_name/customer_name；ticket_number 为空或工单已删返回 null。
     */
    private Map<String, Object> linkedTicket(Map<String, Object> session) {
        Object raw = session.get("ticket_number");
        if (raw == null) {
            return null;
        }
        String text = String.valueOf(raw).trim();
        if (text.isEmpty()) {
            return null;
        }
        int number;
        try {
            number = Integer.parseInt(text);
        } catch (NumberFormatException e) {
            // ticket_number 为历史脏数据（非数字）时按未关联处理
            return null;
        }
        Map<String, Object> ticket = ticketStore.findByNumber(number);
        if (ticket == null) {
            // 本地快照中已无该工单（未同步/已删）按未关联处理
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("number", number);
        out.put("name", ticket.get("name"));
        out.put("status_name", ticket.get("status_name"));
        out.put("customer_name", ticket.get("customer_name"));
        return out;
    }

    /** 取会话行，不存在 404（不泄露他人会话的存在性） */
    private Map<String, Object> requireSession(long id) {
        Map<String, Object> session = chatStore.findSession(id);
        if (session == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在");
        }
        return session;
    }

    /**
     * 会话归属判定（M2 双角色）：创建人或认领人均视为可参与；
     * open 态 claimed_by 为 null，user.equals(null) 恒为 false，表达式天然退化为仅创建人。
     */
    private static boolean canParticipate(Map<String, Object> session, String user) {
        return String.valueOf(session.get("created_by")).equals(user)
                || user.equals(session.get("claimed_by"));
    }

    /** 会话存在且当前用户可参与（创建人或认领人），否则 404（防泄露） */
    private Map<String, Object> requireParticipateSession(long id, HttpServletRequest request) {
        Map<String, Object> session = requireSession(id);
        if (!canParticipate(session, authService.currentUser(request))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在");
        }
        return session;
    }

    /** 会话存在且属于当前用户（仅创建人，删除会话专用），否则 404（不泄露他人会话的存在性） */
    private void requireOwnSession(long id, HttpServletRequest request) {
        Map<String, Object> session = requireSession(id);
        String user = authService.currentUser(request);
        if (!String.valueOf(session.get("created_by")).equals(user)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在");
        }
    }

    /** 提问记录存在且属于当前用户，否则 404（不泄露他人提问的存在性） */
    private void requireOwnAsk(long askId, HttpServletRequest request) {
        Map<String, Object> row = askStore.get(askId);
        String user = authService.currentUser(request);
        if (row == null || !String.valueOf(row.get("user")).equals(user)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "提问记录不存在");
        }
    }

    /** 当前请求登录用户的 Jenkins 凭据（jenkins 类工具专用） */
    private String credential(HttpServletRequest request) {
        AuthService.AuthSession session = authService.resolve(request);
        return session == null ? null : session.getCredential();
    }

    /** 图片附件 → Anthropic image 块：读原始文件 → base64，media_type 按扩展名 */
    private Map<String, Object> imageBlock(long sessionId, Map<String, Object> att) throws IOException {
        String name = String.valueOf(att.get("name"));
        String ext = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        String mediaType = IMAGE_MEDIA_TYPES.getOrDefault(ext, "application/octet-stream");
        String relPath = att.get("relPath") + "/" + name;
        byte[] bytes = attachmentService.readFile(sessionId, relPath);
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("type", "base64");
        source.put("media_type", mediaType);
        source.put("data", Base64.getEncoder().encodeToString(bytes));
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "image");
        block.put("source", source);
        return block;
    }

    /**
     * /api/images 来源的截图处理（body.imageNames）：合法名读字节转 base64 image 块追加给 agent。
     * - 名字不符合 ImageController 落盘命名白名单的（含 ../ 等）直接忽略，不抛 500；
     * - 单次提问图片总数（含会话附件目录图片）超 {@link #MAX_IMAGES_PER_ASK} 截断并在清单注明；
     * - 文件读不到的跳过并在清单注明「图片 xxx 缺失」；
     * - 全部合法名记入 attachments_json（source=images），前端消息流可回显。
     */
    private void appendImageNames(Map<String, Object> body,
                                  List<Map<String, Object>> imageBlocks,
                                  List<Map<String, Object>> attachmentMetas,
                                  List<String> attachmentNames,
                                  StringBuilder manifest) {
        Object names = body.get("imageNames");
        if (!(names instanceof List)) {
            return;
        }
        List<String> truncated = new ArrayList<>();
        for (Object o : (List<?>) names) {
            String name = o == null ? "" : String.valueOf(o).trim();
            // 非法名直接忽略（防路径穿越/任意文件读取），不让提问失败
            if (name.isEmpty() || !IMAGE_NAME_PATTERN.matcher(name).matches()) {
                continue;
            }
            // 元数据与附件名清单：回显用（与是否真的送入 AI 无关）
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("name", name);
            meta.put("kind", SupportAttachmentService.KIND_IMAGE);
            meta.put("source", "images");
            attachmentMetas.add(meta);
            attachmentNames.add(name);

            if (imageBlocks.size() >= MAX_IMAGES_PER_ASK) {
                truncated.add(name);
                continue;
            }
            Path file = Paths.get(properties.getDataDir(), "data", "images", name);
            try {
                if (!Files.isRegularFile(file)) {
                    if (manifest.length() > 0) {
                        manifest.append('\n');
                    }
                    manifest.append("- 图片 ").append(name).append(" 缺失");
                    continue;
                }
                String ext = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
                String mediaType = IMAGE_MEDIA_TYPES.getOrDefault(ext, "image/png");
                Map<String, Object> source = new LinkedHashMap<>();
                source.put("type", "base64");
                source.put("media_type", mediaType);
                source.put("data", Base64.getEncoder().encodeToString(Files.readAllBytes(file)));
                Map<String, Object> block = new LinkedHashMap<>();
                block.put("type", "image");
                block.put("source", source);
                imageBlocks.add(block);
            } catch (IOException e) {
                // 读取失败同缺失处理，不阻断提问
                if (manifest.length() > 0) {
                    manifest.append('\n');
                }
                manifest.append("- 图片 ").append(name).append(" 缺失");
            }
        }
        if (!truncated.isEmpty()) {
            if (manifest.length() > 0) {
                manifest.append('\n');
            }
            manifest.append("- 图片超出 ").append(MAX_IMAGES_PER_ASK)
                    .append(" 张上限已截断：").append(String.join("、", truncated));
        }
    }

    /** 非图片附件的清单文本：列出可读文件相对路径，AI 用 read_attachment 工具读取 */
    private void appendManifest(StringBuilder manifest, Map<String, Object> att) {
        if (manifest.length() > 0) {
            manifest.append('\n');
        }
        manifest.append("- ").append(att.get("name"))
                .append("（").append(att.get("kind")).append("）可读文件：");
        Object files = att.get("files");
        if (files instanceof List && !((List<?>) files).isEmpty()) {
            for (Object f : (List<?>) files) {
                // archive/office 的派生产物路径（已带 {uuid} 前缀，与会话附件根相对路径一致）
                manifest.append('\n').append("  - ").append(att.get("relPath")).append('/').append(f);
            }
        } else {
            // 纯文本：原始文件本身即可读
            manifest.append('\n').append("  - ").append(att.get("relPath")).append('/').append(att.get("name"));
        }
    }

    /** 客户环境提取：环境名/别名出现在提问文本中（取首个命中，无命中返回 null） */
    private String extractCustomer(String question) {
        try {
            for (Environment env : environmentStore.list()) {
                if (env.getName() != null && !env.getName().trim().isEmpty()
                        && question.contains(env.getName())) {
                    return env.getName();
                }
                if (env.getAlias() != null) {
                    for (String alias : env.getAlias()) {
                        String key = alias == null ? null : alias.trim();
                        if (key != null && !key.isEmpty() && question.contains(key)) {
                            // 别名命中也返回环境主键名（SupportPrompts 客户段按 scope_key 精确匹配客户名）
                            return env.getName();
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            // 环境读取失败（UncheckedIOException 等）不影响提问主流程，只是少注入客户段套路
            return null;
        }
        return null;
    }

    /** 产品线提取：库中出现过的产品线名出现在提问文本中的全部命中 */
    private List<String> extractProducts(String question) {
        List<String> hits = new ArrayList<>();
        try {
            for (String product : ticketStore.listProductNames()) {
                if (product != null && !product.isEmpty() && question.contains(product)) {
                    hits.add(product);
                }
            }
        } catch (Exception e) {
            // 产品线查询失败不影响提问主流程
        }
        return hits;
    }

    /** 标题截断（照 QaService）：超长截断加省略号 */
    private static String truncateTitle(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    /** attachments_json → 附件元数据对象列表（解析失败返回空列表） */
    private List<Map<String, Object>> parseAttachments(Object attachmentsJson) {
        if (attachmentsJson == null || String.valueOf(attachmentsJson).isEmpty()) {
            return new ArrayList<>();
        }
        try {
            return mapper.readValue(String.valueOf(attachmentsJson),
                    mapper.getTypeFactory().constructCollectionType(List.class, Map.class));
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }
}
