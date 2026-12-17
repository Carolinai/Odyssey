package org.odyssey.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.odyssey.config.OdysseyProperties;
import org.odyssey.security.SensitiveDataSanitizer;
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
import org.odyssey.model.GlobalConfig;
import org.odyssey.store.ChatStore;
import org.odyssey.store.EnvironmentStore;
import org.odyssey.store.GlobalConfigStore;
import org.odyssey.store.ProjectGroupStore;
import org.odyssey.store.SupportAskStore;
import org.odyssey.store.TicketStore;
import org.odyssey.store.UserNameStore;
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
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import javax.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 智能支持接口（spec-smart-support-m1 Task 12）。
 * 优化轮（委派转发取代认领模式）权限口径——单归属人模型，替代 M2 的 canParticipate 双角色：
 * - 写操作（ask/attachments/forward/resolve/rename/draft/link-ticket/mark/answer/delete）
 *   仅当前归属人 owner；非归属人的原创建人返回 400「当前由 xx 处理中」（创建人本就知道会话
 *   存在，无泄露面）；其余一律 404 防泄露。
 * - 读操作（messages/events/sessions 可见性）= owner + created_by（原提问人只读）+
 *   转派链历史参与人（session_forward_log 出现过的账号，三期 forward-trace Task 1：
 *   转回后原归属人仍可读）+ status='resolved' 后任何登录用户；其余 404 防泄露。
 * 状态机：open →(归属人转派)→ forwarded →(归属人标记解决)→ resolved（终态：不可再转派/
 * 提问/标注/作答/传附件，优化单 10「结束后所有人都只能查看」）。
 * 端点全景：
 * - GET    /api/support/sessions                 会话列表（owner=me 或 created_by=me，kind=support）
 * - POST   /api/support/sessions                 新建会话（创建即归属 owner=created_by；
 *                                                优化轮 Task 6 起必绑客户 customerName，
 *                                                AI 排查锁定该客户，存量会话为 null）
 * - DELETE /api/support/sessions/{id}            删除会话（仅归属人；级联删消息与附件目录）
 * - GET    /api/support/sessions/{id}/messages   会话消息（attachments 解析自 attachments_json；
 *                                                assistant 消息附 askId，mark 按 askId 精确关联；
 *                                                优化轮 Task 4 起另附本次使用的 model）
 * - POST   /api/support/sessions/{id}/ask        提问（仅归属人；AI 未配置提前拦截；user 消息先落库）
 * - GET    /api/support/asks/{askId}/events      提问事件 SSE 流（SseHub 断线回放，读口径）
 * - POST   /api/support/asks/{askId}/mark        标记问答结果（仅归属人，历史 ask 也由现归属人管理）
 * - POST   /api/support/asks/{askId}/answer      反问作答（仅归属人，投递给挂起中的 agent 循环）
 * - POST   /api/support/asks/{askId}/cancel      中断排查（优化轮 Task 3，仅归属人，幂等）；
 *                                                循环下一检查点收口，中间证据缓存待续问注入
 * - POST   /api/support/sessions/{id}/forward    转派：body {targetUser} 或 {groupId} 二选一；
 *                                                个人 → owner=targetUser；组 → ProjectGroupStore
 *                                                查优先接收人接管，会话记录 group_id（可连续转派）
 * - POST   /api/support/sessions/{id}/rename     会话改名（title ≤ 30 字，仅归属人）
 * - GET    /api/support/forwarded-count          红点计数（owner=me 且 status='forwarded'）
 * - POST   /api/support/sessions/{id}/resolve    标记解决（仅归属人）→ resolved；
 *                                                终态知识沉淀联动（AI 失败不阻断，附 knowledgeError）
 * - POST   /api/support/sessions/{id}/draft      组装工单草稿（纯拼装不调 AI，M2 Task 4）
 * - POST   /api/support/sessions/{id}/link-ticket 回填关联工单号（校验存在 + 审计，M2 Task 4）；
 *                                                messages 响应附 linkedTicket（本地 ticket 表快照）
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
    private final ProjectGroupStore projectGroupStore;
    private final GlobalConfigStore globalConfigStore;
    private final UserNameStore userNameStore;
    /** 编程式事务模板（StoreConfig 装配）：forward 三写原子封装（照 RoleStore 模式） */
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper mapper = new ObjectMapper();

    public SupportController(ChatStore chatStore, SupportAskStore askStore,
                             SupportAttachmentService attachmentService,
                             SupportAgentService agentService, SseHub sseHub,
                             AiGatewayClient ai, SupportPrompts supportPrompts,
                             EnvironmentStore environmentStore, TicketStore ticketStore,
                             AuthService authService, OdysseyProperties properties,
                             AuditService auditService,
                             SupportKnowledgeService knowledgeService,
                             ProjectGroupStore projectGroupStore,
                             GlobalConfigStore globalConfigStore,
                             UserNameStore userNameStore,
                             TransactionTemplate transactionTemplate) {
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
        this.projectGroupStore = projectGroupStore;
        this.globalConfigStore = globalConfigStore;
        this.userNameStore = userNameStore;
        this.transactionTemplate = transactionTemplate;
    }

    /**
     * 会话列表（owner=me 或 created_by=me，或本人出现在转派链 session_forward_log 中，
     * kind=support）。
     * 姓名映射旁注（优化轮 Task 5）：owner/created_by 旁附 ownerName/createdByName，
     * 映射缺失回显账号兜底。
     */
    @GetMapping("/sessions")
    public Map<String, Object> listSessions(HttpServletRequest request) {
        List<Map<String, Object>> sessions =
                chatStore.listSessions(authService.currentUser(request), "support");
        for (Map<String, Object> session : sessions) {
            session.put("ownerName", displayName(String.valueOf(session.get("owner"))));
            session.put("createdByName", displayName(String.valueOf(session.get("created_by"))));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessions", sessions);
        return result;
    }

    /**
     * 一次性全量账号→中文姓名映射（优化轮 Task 5，前端兜底渲染用）：
     * 映射缺失的账号不在表中，前端拿到后按账号回显兜底。
     */
    @GetMapping("/users/names")
    public Map<String, String> userNames() {
        return userNameStore.all();
    }

    /**
     * 每次提问可选模型清单（优化轮 Task 4/Task 7，前端切换器数据源）：
     * GlobalConfig.aiModelOptions 非空直接返回；为空回退 [全局 aiModel]；
     * 两者皆空返回空数组（前端据此隐藏切换器）。
     */
    @GetMapping("/model-options")
    public Map<String, Object> modelOptions() {
        GlobalConfig cfg = globalConfigStore.get();
        List<String> options = cfg.getAiModelOptions();
        List<String> result = new ArrayList<>();
        if (options != null && !options.isEmpty()) {
            for (String option : options) {
                if (option != null && !option.trim().isEmpty()) {
                    result.add(option.trim());
                }
            }
        }
        if (result.isEmpty() && cfg.getAiModel() != null && !cfg.getAiModel().trim().isEmpty()) {
            result.add(cfg.getAiModel().trim());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("options", result);
        return out;
    }

    /**
     * 新建支持会话（优化轮 Task 6 客户绑定）：body {title?, customerName}，
     * customerName 必填（缺/空 400「请先选择客户」），且必须是环境库中已有客户
     * （environmentStore.exists 不存在 400「客户不存在：xxx」）；绑定后 AI 排查锁定该客户，
     * 落 chat_session.customer_name 列。前端客户选择弹窗在 Task 7。
     */
    @PostMapping("/sessions")
    public Map<String, Object> createSession(@RequestBody(required = false) Map<String, Object> body,
                                             HttpServletRequest request) {
        String user = authService.currentUser(request);
        String title = body == null || body.get("title") == null
                ? null : String.valueOf(body.get("title"));
        String customerName = body == null || body.get("customerName") == null
                ? "" : String.valueOf(body.get("customerName")).trim();
        if (customerName.isEmpty()) {
            throw new IllegalArgumentException("请先选择客户");
        }
        if (!environmentStore.exists(customerName)) {
            throw new IllegalArgumentException("客户不存在：" + customerName);
        }
        long id = chatStore.createSession(user, title == null || title.trim().isEmpty()
                ? null : title.trim(), "support", customerName);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        result.put("customerName", customerName);
        return result;
    }

    @DeleteMapping("/sessions/{id}")
    public Map<String, Object> deleteSession(@PathVariable long id, HttpServletRequest request) {
        requireWriteSession(id, request);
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
        Map<String, Object> session = requireReadSession(id, request);
        // mark 按 chat_message.ask_id 精确关联（m2 根治 M1 按序映射错位问题）：
        // agent 收口落 assistant 消息时带 ask_id，这里建 askId→mark 映射后逐条精确取；
        // 失败/旧数据（无 ask_id 或 ask 无对应 assistant 消息）的关联为空，mark 置 null
        Map<Long, String> markByAskId = new LinkedHashMap<>();
        Map<Long, String> modelByAskId = new LinkedHashMap<>();
        // 优化轮 Task 7（优化单 8/1）：ask 行的耗时与提问人随 assistant 消息透出——
        // elapsedMs 供前端展示 AI「思考+回答」总耗时；askUser 供前端回填其前一条
        // user 消息的发送人姓名（chat_message 不落发送人，ask.user 是唯一可靠归属线索）
        Map<Long, String> userByAskId = new LinkedHashMap<>();
        Map<Long, Long> elapsedByAskId = new LinkedHashMap<>();
        for (Map<String, Object> ask : askStore.bySession(id)) {
            long askRowId = ((Number) ask.get("id")).longValue();
            Object v = ask.get("mark");
            markByAskId.put(askRowId, v == null ? null : String.valueOf(v));
            // 本次提问实际使用的模型名（优化轮 Task 4）：assistant 消息附 model 供前端标注
            Object mv = ask.get("model");
            modelByAskId.put(askRowId, mv == null ? null : String.valueOf(mv));
            Object uv = ask.get("user");
            userByAskId.put(askRowId, uv == null ? null : String.valueOf(uv));
            Object ev = ask.get("elapsed_ms");
            elapsedByAskId.put(askRowId, ev instanceof Number
                    ? Long.valueOf(((Number) ev).longValue()) : null);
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
                    // 本次提问使用的模型名（优化轮 Task 4；旧数据/未记录时为 null）
                    out.put("model", modelByAskId.containsKey(askId) ? modelByAskId.get(askId) : null);
                    // 提问人账号与耗时（优化轮 Task 7；旧数据/未记录时为 null）
                    out.put("askUser", userByAskId.containsKey(askId) ? userByAskId.get(askId) : null);
                    out.put("elapsedMs", elapsedByAskId.containsKey(askId) ? elapsedByAskId.get(askId) : null);
                } else {
                    // 无 ask_id 的旧 assistant 消息：不参与任何 ask 的映射
                    out.put("mark", null);
                }
            }
            messages.add(out);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("messages", messages);
        // 绑定客户透出（优化轮 Task 6）：新建会话必填，存量会话为 null（前端兜底显示）
        result.put("customerName", session.get("customer_name"));
        // 会话级回填关联工单快照（M2 Task 4）：未关联或工单已删为 null
        result.put("linkedTicket", linkedTicket(session));
        // 转派链时间线（三期 forward-trace Task 1）：姓名/组名旁注，无转派历史为空数组
        result.put("forwardLog", forwardLogView(id));
        return result;
    }

    /**
     * 提问：AI 未配置提前拦截（不白落消息）；否则附件按 uuid 找回
     * （图片转 image 块、其余列进附件清单文本），user 消息先落库，再交 agent 循环异步执行。
     * body.model 可选（优化轮 Task 4 per-ask 模型切换）：非空必须 ∈ GlobalConfig.aiModelOptions
     *（缺省空 = 仅全局 aiModel 可用），否则 400；透传给 agent 循环每轮覆盖请求体模型。
     */
    @PostMapping("/sessions/{id}/ask")
    public Map<String, Object> ask(@PathVariable long id,
                                   @RequestBody Map<String, Object> body,
                                   HttpServletRequest request) throws IOException {
        String user = authService.currentUser(request);
        Map<String, Object> session = requireWriteSession(id, request);
        // resolved 为终态：不可再提问（读操作对全员放开，写仍独占于归属人）
        if ("resolved".equals(String.valueOf(session.get("status")))) {
            throw new IllegalArgumentException("会话已解决，不能再提问");
        }

        Map<String, Object> result = new LinkedHashMap<>();
        String question = body.get("question") == null ? "" : String.valueOf(body.get("question"));
        if (question.trim().isEmpty()) {
            result.put("answered", false);
            result.put("message", "提问内容不能为空");
            return result;
        }
        // AI 语料脱敏（IT 整改）：提问可能粘贴含客户凭据的工单/日志文本——脱敏后再落库
        // 与交给 agent 循环（首条 user 消息），凭据值不进 AI 网关、不入库
        question = SensitiveDataSanitizer.redact(question);
        if (!ai.isConfigured()) {
            result.put("answered", false);
            result.put("need_ai_config", true);
            result.put("message", "系统还没有配置 AI：请联系管理员在「系统管理 → 全局配置」中填写 AI 配置（服务器专用 Key，全站共用）");
            return result;
        }

        // per-ask 模型切换（优化轮 Task 4）：body.model 可选；非空必须 ∈ GlobalConfig.aiModelOptions
        //（options 为 null/空时仅全局主模型 aiModel 可用），否则 400「不支持的模型」
        String model = body.get("model") == null
                ? "" : String.valueOf(body.get("model")).trim();
        if (!model.isEmpty()) {
            GlobalConfig cfg = globalConfigStore.get();
            List<String> options = cfg.getAiModelOptions();
            List<String> allowed = (options != null && !options.isEmpty())
                    ? options : Collections.singletonList(cfg.getAiModel());
            if (!allowed.contains(model)) {
                throw new IllegalArgumentException("不支持的模型：" + model);
            }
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

        // 首问生成会话标题（照 QaService 模式，去空白截 30 字）：仅当前标题为空才设——
        // 「新建会话→手动改名→首问」时用户改好的标题不被覆盖（优化单 4）
        if (chatStore.messageCount(id) == 0) {
            Object currentTitle = session.get("title");
            if (currentTitle == null || String.valueOf(currentTitle).trim().isEmpty()) {
                chatStore.setTitle(id, truncateTitle(question.replaceAll("\\s+", " ").trim(), TITLE_MAX));
            }
        }

        // user 消息先落库：content_md = 提问文本 + 附件名清单；attachments_json = 附件元数据数组
        StringBuilder contentMd = new StringBuilder(question);
        if (!attachmentNames.isEmpty()) {
            contentMd.append('\n').append("[附件] ").append(String.join("、", attachmentNames));
        }
        String attachmentsJson = attachmentMetas.isEmpty()
                ? null : mapper.writeValueAsString(attachmentMetas);
        chatStore.insertMessage(id, "user", contentMd.toString(), null, attachmentsJson);

        // 系统提示词客户参数（优化轮 Task 6 绑定优先）：会话已绑定客户时直接锁定
        //（绑定即排查口径，不再从提问文本提取）；存量会话 customer_name 为 NULL 时
        // 回退原文本提取逻辑。产品线仍按提问文本命中。
        Object boundRaw = session.get("customer_name");
        String boundCustomer = boundRaw == null ? "" : String.valueOf(boundRaw).trim();
        String customer = boundCustomer.isEmpty()
                ? extractCustomer(question) : boundCustomer;
        // 产品线命中只提取一次：既拼进系统提示词，也透传 agent 随 ask 行落库（M3 统计维度）
        List<String> products = extractProducts(question);
        String systemPrompt = supportPrompts.systemPrompt(customer, products);
        // 绑定条款显式追加（审查修复）：playbook 无该客户套路行时客户名也对 AI 可见，
        // 明示「绑定即锁定」，防止模型自行排查其他客户
        if (!boundCustomer.isEmpty()) {
            systemPrompt += "\n\n【会话绑定客户】本会话已绑定客户：" + boundCustomer
                    + "。所有排查围绕该客户展开，不要尝试排查其他客户的问题。";
        }

        long askId = agentService.ask(user, authService.currentUserName(request),
                credential(request), id, question,
                imageBlocks.isEmpty() ? null : imageBlocks,
                manifest.length() == 0 ? null : manifest.toString(),
                systemPrompt, model.isEmpty() ? null : model, customer, products);
        result.put("asked", true);
        result.put("askId", askId);
        return result;
    }

    /**
     * 提问事件流：SseHub 回放 seq &gt; since 的缓冲事件并保持在线订阅（读口径：会话可见者均可订阅）。
     * 合成 done（生产冒烟缺陷修复）：SSE 缓冲 2h TTL——用户超时回到会话时回放可能为空/缺
     * 终止事件，真实 done 永不再来，前端 pending「分析中…」永挂。该 ask 已不在活跃注册表
     * （收口/中断/异常兜底均已结束；服务重启后注册表丢失的历史行同口径）时，指示 SseHub
     * 在回放末尾无 done/error 时补发合成 done——ok 取 support_ask 行终态（终态三路径均落库，
     * 不会误导标注；行查不到/仍为 pending 视为成功，仅终止流不误导）。活跃中的 ask 不补发，
     * 真实 done/error 照常到达。
     */
    @GetMapping(value = "/asks/{askId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable long askId,
                             @RequestParam(defaultValue = "0") long since,
                             HttpServletRequest request) {
        requireAskRead(askId, request);
        Boolean syntheticDone = null;
        if (!agentService.isAskActive(askId)) {
            Map<String, Object> row = askStore.get(askId);
            Object okVal = row == null ? null : row.get("ok");
            // ok=0（失败/中断落库）→ 合成 done ok=false；ok=1 或行缺失/pending → true（仅终止流）
            syntheticDone = okVal instanceof Number && ((Number) okVal).intValue() == 0
                    ? Boolean.FALSE : Boolean.TRUE;
        }
        return sseHub.subscribe(String.valueOf(askId), since, syntheticDone);
    }

    /**
     * 标记问答结果：mark 三档枚举校验（非法 400）。
     * 归属校验（优化轮 10「归属人独占操作 AI 消息」）：仅会话当前归属人可标注，
     * ask.user 不再参与判定（历史 ask 也由现归属人管理）；非归属人的原创建人 400
     * 「当前由 xx 处理中」，其余 404 防泄露。
     * 终态拦截（优化单 10）：resolved 后所有人都只能查看，操作 AI 消息（含标注）一律 400。
     */
    @PostMapping("/asks/{askId}/mark")
    public Map<String, Object> mark(@PathVariable long askId,
                                    @RequestBody Map<String, Object> body,
                                    HttpServletRequest request) {
        Map<String, Object> row = askStore.get(askId);
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "提问记录不存在");
        }
        Map<String, Object> session = requireWriteSession(((Number) row.get("session_id")).longValue(), request);
        if ("resolved".equals(String.valueOf(session.get("status")))) {
            throw new IllegalArgumentException("会话已解决，不可再操作");
        }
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
     * 归属校验（优化轮）：仅会话当前归属人可作答（非归属人的原创建人 400，第三人 404 防泄露）；
     * 终态拦截（优化单 10）：resolved 后不可再作答 → 400；无挂起/挂起已超时 → 400。
     * 投递成功后向该 askId 总线发 question_answered 事件，前端据此收起反问卡片。
     */
    @PostMapping("/asks/{askId}/answer")
    public Map<String, Object> answer(@PathVariable long askId,
                                      @RequestBody Map<String, Object> body,
                                      HttpServletRequest request) {
        Map<String, Object> row = askStore.get(askId);
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "提问记录不存在");
        }
        Map<String, Object> session = requireWriteSession(((Number) row.get("session_id")).longValue(), request);
        if ("resolved".equals(String.valueOf(session.get("status")))) {
            throw new IllegalArgumentException("会话已解决，不可再操作");
        }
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

    /**
     * 中断排查（优化轮 Task 3）：仅会话当前归属人（owner 写口径，原提问人 400、第三人 404
     * 防泄露）。resolved 终态拦截（照 mark/answer 同款，T3 审查遗留补齐）——已解决会话
     * 不可再中断 → 400「会话已解决，不可再操作」。幂等——askId 不存在为 404；已收口/
     * 重复取消均按成功返回 cancelled=true（SupportAgentService.cancelAsk 对已结束的 ask
     * 置位无副作用）。实际中断由 agent 循环在下一个检查点（每轮开始/每个工具分派前）生效
     * 并落固定中断文案与中间证据缓存。
     */
    @PostMapping("/asks/{askId}/cancel")
    public Map<String, Object> cancel(@PathVariable long askId, HttpServletRequest request) {
        Map<String, Object> row = askStore.get(askId);
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "提问记录不存在");
        }
        long sessionId = ((Number) row.get("session_id")).longValue();
        Map<String, Object> session = requireWriteSession(sessionId, request);
        if ("resolved".equals(String.valueOf(session.get("status")))) {
            throw new IllegalArgumentException("会话已解决，不可再操作");
        }
        agentService.cancelAsk(askId);
        auditService.record(authService.currentUser(request), authService.currentUserName(request),
                "智能支持", AuditService.EVENT_UPDATE, "#" + sessionId, "支持会话",
                "中断排查 ask#" + askId + "，中间证据已暂存");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("cancelled", true);
        return result;
    }

    // ------------------------------------------------------------------
    // 附件文本预览（优化轮 Task 7，优化单 15：引用文件可在当前页弹窗预览）
    // ------------------------------------------------------------------

    /** 预览支持的纯文本扩展名白名单（与 SupportAttachmentService.TEXT_EXTS 的常用子集对齐） */
    private static final List<String> PREVIEW_TEXT_EXTS = Arrays.asList(
            "txt", "log", "md", "csv", "json", "xml", "yaml", "yml", "properties", "conf", "ini");

    /** 预览文件大小上限：200KB */
    private static final long PREVIEW_MAX_BYTES = 200L * 1024;

    /**
     * 附件文本预览：GET /sessions/{id}/attachments/preview?path=...
     * 读口径（归属人/原提问人，或 resolved 后全员）；仅纯文本类扩展名（不在白名单 400
     * 提示「请下载后查看」）；单文件 ≤200KB（超限 400）。path 为附件清单口径的
     * 会话附件根相对路径（'/' 分隔，如 {uuid}/app.log），resolveWithin 防路径越界。
     */
    @GetMapping("/sessions/{id}/attachments/preview")
    public Map<String, Object> previewAttachment(@PathVariable long id,
                                                 @RequestParam("path") String path,
                                                 HttpServletRequest request) throws IOException {
        requireReadSession(id, request);
        String rel = path == null ? "" : path.trim().replace('\\', '/');
        String ext = rel.lastIndexOf('.') >= 0
                ? rel.substring(rel.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT) : "";
        if (!PREVIEW_TEXT_EXTS.contains(ext)) {
            throw new IllegalArgumentException("该文件类型不支持预览，请下载后查看");
        }
        // 大小校验走附件清单（流式遍历元数据，不整读大文件）；清单里找不到视为文件不存在
        boolean found = false;
        for (Map<String, Object> item : attachmentService.manifest(id)) {
            if (rel.equals(String.valueOf(item.get("path")))) {
                Object size = item.get("sizeBytes");
                if (size instanceof Number && ((Number) size).longValue() > PREVIEW_MAX_BYTES) {
                    throw new IllegalArgumentException("文件超过 200KB，不支持预览，请下载后查看");
                }
                found = true;
                break;
            }
        }
        if (!found) {
            throw new IllegalArgumentException("文件不存在：" + rel);
        }
        String content = new String(attachmentService.readFile(id, rel), StandardCharsets.UTF_8);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("path", rel);
        out.put("content", content);
        return out;
    }

    // ------------------------------------------------------------------
    // 会话状态机（智能支持优化轮）：open →(归属人转派)→ forwarded →(归属人标记解决)→ resolved
    // ------------------------------------------------------------------

    /**
     * 转派（委派转发，替代 M2 认领模式）：仅当前归属人可发起，且仅 open/forwarded 态
     * （可连续转派；resolved 终态不可转派）。body {targetUser} 或 {groupId} 二选一
     * （都传/都不传 400）：
     * - 个人转派：owner = targetUser；
     * - 组转派：按 ProjectGroupStore 查组与成员，优先接收人（is_priority=1）直接成为 owner，
     *   会话记录 group_id；无组/无成员/无优先人 → 400。
     * 转派后状态统一归 forwarded（红点按 owner=me 且 forwarded 计数）。
     * 目标账号校验：非空且 ≠ 当前归属人（防自转派）；个人转派目标与组优先接收人均补
     * 存在性校验（T1 审查移交，优化轮 Task 5）：UserNameStore 无该账号映射（即从未登录过
     * Odyssey）→ 400「转派对象不存在」。
     */
    @PostMapping("/sessions/{id}/forward")
    public Map<String, Object> forward(@PathVariable long id,
                                       @RequestBody(required = false) Map<String, Object> body,
                                       HttpServletRequest request) {
        Map<String, Object> session = requireWriteSession(id, request);
        String status = String.valueOf(session.get("status"));
        if (!"open".equals(status) && !"forwarded".equals(status)) {
            throw new IllegalArgumentException("当前状态不可转派");
        }
        String targetUser = body != null && body.get("targetUser") != null
                ? String.valueOf(body.get("targetUser")).trim() : "";
        boolean hasUser = !targetUser.isEmpty();
        boolean hasGroup = body != null && body.get("groupId") != null;
        if (hasUser == hasGroup) {
            throw new IllegalArgumentException("targetUser 与 groupId 只能传其一");
        }

        String user = authService.currentUser(request);
        String owner;
        Long groupId = null;
        if (hasUser) {
            // 个人转派：不能转给自己（否则红点自转派、会话语义僵死）
            if (targetUser.equals(user)) {
                throw new IllegalArgumentException("不能转派给自己");
            }
            // 个人转派：目标账号必须已有姓名映射（即登录过 Odyssey，映射在登录成功处
            // upsert），否则视为不存在 → 400（T1 审查移交的存在性校验）
            if (userNameStore.nameOf(targetUser) == null) {
                throw new IllegalArgumentException("转派对象不存在：" + targetUser);
            }
            // 个人转派：目标账号直接成为归属人（组关联清除）
            owner = targetUser;
            chatStore.setGroupId(id, null);
        } else {
            // 组转派：组存在 → 有成员 → 有优先接收人，三道校验缺一 400
            long gid;
            Object raw = body.get("groupId");
            if (raw instanceof Number) {
                gid = ((Number) raw).longValue();
            } else {
                try {
                    gid = Long.parseLong(String.valueOf(raw).trim());
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("groupId 无效");
                }
            }
            Map<String, Object> group = projectGroupStore.getGroup(gid);
            if (group == null) {
                throw new IllegalArgumentException("项目组不存在：" + gid);
            }
            String groupName = String.valueOf(group.get("name"));
            List<Map<String, Object>> members = projectGroupStore.getMembers(gid);
            if (members.isEmpty()) {
                throw new IllegalArgumentException("项目组「" + groupName + "」没有成员，无法转派");
            }
            owner = null;
            for (Map<String, Object> m : members) {
                if (((Number) m.get("isPriority")).intValue() == 1) {
                    owner = String.valueOf(m.get("user"));
                }
            }
            if (owner == null) {
                throw new IllegalArgumentException("项目组「" + groupName + "」没有设置优先接收人，无法转派");
            }
            // 组转派同样防自转派：优先接收人就是当前归属人时，转派等于转给自己
            if (owner.equals(user)) {
                throw new IllegalArgumentException("不能转派给自己（当前归属人即该组优先接收人）");
            }
            // 组转派优先接收人存在性校验（与个人转派同口径）：映射缺失=从未登录过
            // Odyssey 的拼错账号 → 400，避免 owner 落到不存在账号、会话无人可写死锁
            if (userNameStore.nameOf(owner) == null) {
                throw new IllegalArgumentException("转派对象不存在：" + owner);
            }
            groupId = gid;
            chatStore.setGroupId(id, groupId);
        }
        // lambda 捕获收敛（校验分支中 owner/groupId 被重赋值，非有效最终变量）：
        // 校验全部通过后取 final 快照再进事务 lambda（照 lookup 的修法）
        final String fwdOwner = owner;
        final Long fwdGroupId = groupId;
        // 归属/状态/转派链日志三写原子化（终审收尾加固，照 RoleStore 的 TransactionTemplate
        // 模式，项目未启用 @EnableTransactionManagement 故用编程式事务）：中途失败整体回滚，
        // 防止中断时原归属人已失去 owner 却未入转派链、静默失去可见性（恰为本轮修复的缺陷形态）
        transactionTemplate.executeWithoutResult(tx -> {
            chatStore.setOwner(id, fwdOwner);
            chatStore.setStatus(id, "forwarded");
            // 转派链日志（三期 forward-trace Task 1）：每次成功转派落一条——组转派 to_user 记
            // 实际接管账号（优先接收人）且 to_group_id 同时存，二者都不缺；个人/转回只记 to_user
            chatStore.addForwardLog(id, user, fwdOwner, fwdGroupId);
        });
        auditService.record(user, authService.currentUserName(request),
                "智能支持", AuditService.EVENT_UPDATE, "#" + id, "支持会话",
                groupId == null
                        ? "会话转派给 " + owner
                        : "会话转派给项目组（组 id " + groupId + "），优先接收人 " + owner + " 接管");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "forwarded");
        result.put("owner", owner);
        // 姓名映射旁注（优化轮 Task 5）：新归属人账号旁附中文姓名，映射缺失回显账号
        result.put("ownerName", displayName(owner));
        result.put("groupId", groupId);
        return result;
    }

    /**
     * 会话改名（优化单 4）：仅当前归属人；标题去首尾空白后非空且 ≤ 30 字（照 QaService 口径）。
     */
    @PostMapping("/sessions/{id}/rename")
    public Map<String, Object> rename(@PathVariable long id,
                                      @RequestBody Map<String, Object> body,
                                      HttpServletRequest request) {
        requireWriteSession(id, request);
        String title = body.get("title") == null ? "" : String.valueOf(body.get("title")).trim();
        if (title.isEmpty()) {
            throw new IllegalArgumentException("标题不能为空");
        }
        if (title.length() > TITLE_MAX) {
            throw new IllegalArgumentException("标题不能超过 " + TITLE_MAX + " 字（当前 " + title.length() + " 字）");
        }
        chatStore.setTitle(id, title);
        String user = authService.currentUser(request);
        auditService.record(user, authService.currentUserName(request),
                "智能支持", AuditService.EVENT_UPDATE, "#" + id, "支持会话",
                "重命名会话为「" + title + "」");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("renamed", true);
        result.put("title", title);
        return result;
    }

    /** 红点计数（优化轮）：转派给我（owner=me）且处于 forwarded 态的会话数量 */
    @GetMapping("/forwarded-count")
    public Map<String, Object> forwardedCount(HttpServletRequest request) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("count", chatStore.listByStatusFor(authService.currentUser(request)).size());
        return result;
    }

    /**
     * 标记解决：仅当前归属人（优化轮）；resolved 为终态（重复 resolve 400）。
     * 终态知识沉淀联动：resolved 后触发 AI 提炼（防重复，已有条目直接返回既有）；
     * AI 失败不阻断 resolve——响应仍为 resolved，附 knowledgeError 供前端提示。
     */
    @PostMapping("/sessions/{id}/resolve")
    public Map<String, Object> resolve(@PathVariable long id, HttpServletRequest request) {
        Map<String, Object> session = requireWriteSession(id, request);
        if ("resolved".equals(String.valueOf(session.get("status")))) {
            throw new IllegalArgumentException("会话已解决");
        }
        String user = authService.currentUser(request);
        chatStore.setStatus(id, "resolved");
        auditService.record(user, authService.currentUserName(request),
                "智能支持", AuditService.EVENT_UPDATE, "#" + id, "支持会话", "标记会话已解决");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "resolved");
        // 姓名映射旁注（优化轮 Task 5）：归属人账号旁附中文姓名，映射缺失回显账号
        result.put("ownerName", displayName(String.valueOf(session.get("owner"))));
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
        requireWriteSession(id, request);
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
        requireWriteSession(id, request);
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
     * 账号 → 展示名（优化轮 Task 5 姓名映射口径）：查 UserNameStore 映射取中文姓名，
     * 映射缺失（从未登录过）回显账号兜底。
     */
    private String displayName(String user) {
        String name = userNameStore.nameOf(user);
        return name == null || name.trim().isEmpty() ? user : name;
    }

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

    /**
     * 转派链时间线视图（三期 forward-trace Task 1）：forwardLog 逐条组装为
     * {fromUser, fromName, toUser, toName, toGroupName, time}——账号旁注中文姓名
     * （UserNameStore 映射缺失回显账号兜底）；组名经 ProjectGroupStore 解析
     * （组已删除时 toGroupName 为 null）；to_user 为空（纯组转派记录）时
     * toUser=null、toName 兜底组名。时间正序，无转派历史返回空数组。
     */
    private List<Map<String, Object>> forwardLogView(long sessionId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : chatStore.forwardLog(sessionId)) {
            String fromUser = String.valueOf(row.get("from_user"));
            Object toRaw = row.get("to_user");
            String toUser = toRaw == null ? null : String.valueOf(toRaw);
            Object gidRaw = row.get("to_group_id");
            Long groupId = gidRaw instanceof Number ? ((Number) gidRaw).longValue() : null;
            String groupName = null;
            if (groupId != null) {
                Map<String, Object> group = projectGroupStore.getGroup(groupId);
                groupName = group == null ? null : String.valueOf(group.get("name"));
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("fromUser", fromUser);
            item.put("fromName", displayName(fromUser));
            item.put("toUser", toUser);
            // to_user 为空（纯组转派记录）时 toName 兜底组名；组也解析不到则为 null
            item.put("toName", toUser != null ? displayName(toUser) : groupName);
            item.put("toGroupName", groupName);
            item.put("time", row.get("created_at"));
            out.add(item);
        }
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
     * 读可见判定（优化轮 + 三期转派追踪扩展）：归属人（owner）或原提问人（created_by）
     * 可见；resolved 后任何登录用户可见（终态会话全员可查，沉淀知识供大家参考）；
     * 转派链历史参与人（session_forward_log 的 from_user/to_user 出现过，如转回提交者后
     * 的原归属人）也可读——只读保留可见，会话不再从其列表消失。
     * 性能：forwardParticipants 为带 idx_forward_log_session 索引的轻表单查，且命中
     * owner/created_by/resolved 的多数请求不触发该查询，canRead 高频调用可接受。
     */
    private boolean canRead(Map<String, Object> session, String user) {
        if (String.valueOf(session.get("owner")).equals(user)
                || String.valueOf(session.get("created_by")).equals(user)
                || "resolved".equals(String.valueOf(session.get("status")))) {
            return true;
        }
        return chatStore.forwardParticipants(((Number) session.get("id")).longValue())
                .contains(user);
    }

    /**
     * 会话存在且当前用户可读（归属人/原提问人，或已 resolved 对全员放开），
     * 否则 404 防泄露。读操作：messages/events。
     */
    private Map<String, Object> requireReadSession(long id, HttpServletRequest request) {
        Map<String, Object> session = requireSession(id);
        if (!canRead(session, authService.currentUser(request))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在");
        }
        return session;
    }

    /**
     * 会话存在且当前用户是归属人（全部写操作的统一口径），否则：
     * - 非归属人的原创建人 → 400「当前由 xx 处理中」（Q2：原提问人只读；创建人本就知道
     *   会话存在，无泄露面，故明示处理人便于联系）；
     * - 转派链历史参与人（forward-trace Task 1，如转回提交者后的原归属人）→ 同样 400
     *   「当前由 xx 处理中」（可读不可写；参与人本就知道会话存在，无泄露面）；
     * - 其余第三人 → 404（防泄露，不暴露会话与归属关系）。
     * 返回会话行供端点继续做状态机校验。
     */
    private Map<String, Object> requireWriteSession(long id, HttpServletRequest request) {
        Map<String, Object> session = requireSession(id);
        String user = authService.currentUser(request);
        if (String.valueOf(session.get("owner")).equals(user)) {
            return session;
        }
        if (String.valueOf(session.get("created_by")).equals(user)) {
            throw new IllegalArgumentException("当前由 " + session.get("owner") + " 处理中，原提问人只读");
        }
        // 转派链历史参与人：可读不可写，400 明示当前处理人（非 owner/created_by 时才查轻表）
        if (chatStore.forwardParticipants(id).contains(user)) {
            throw new IllegalArgumentException("当前由 " + session.get("owner") + " 处理中");
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在");
    }

    /**
     * 提问记录存在且其会话对当前用户可读（events 读口径），否则 404 防泄露。
     */
    private void requireAskRead(long askId, HttpServletRequest request) {
        Map<String, Object> row = askStore.get(askId);
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "提问记录不存在");
        }
        requireReadSession(((Number) row.get("session_id")).longValue(), request);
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
