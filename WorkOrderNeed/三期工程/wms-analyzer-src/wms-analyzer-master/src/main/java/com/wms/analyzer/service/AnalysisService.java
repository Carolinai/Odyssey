package com.wms.analyzer.service;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import com.wms.analyzer.ai.AiMessage;
import com.wms.analyzer.config.AppProperties;
import com.wms.analyzer.domain.AiModelConfig;
import com.wms.analyzer.domain.AppUser;
import com.wms.analyzer.domain.AskMark;
import com.wms.analyzer.domain.Attachment;
import com.wms.analyzer.domain.BizProject;
import com.wms.analyzer.domain.ChatMessage;
import com.wms.analyzer.domain.ChatSession;
import com.wms.analyzer.domain.GitProject;
import com.wms.analyzer.domain.ProjectRepo;
import com.wms.analyzer.domain.ThinkingLevel;
import com.wms.analyzer.domain.Workspace;
import com.wms.analyzer.dsh.DshException;
import com.wms.analyzer.repository.AiModelConfigRepository;
import com.wms.analyzer.repository.ChatMessageRepository;
import com.wms.analyzer.repository.ChatSessionRepository;
import com.wms.analyzer.repository.GitProjectRepository;
import com.wms.analyzer.util.AskId;
import com.wms.analyzer.util.CryptoUtil;
import com.wms.analyzer.util.TextUtil;
import com.wms.analyzer.web.SseSession;
import com.wms.analyzer.web.dto.AskRequest;

/**
 * 提问分析编排：同步代码 → 组织提示词 → 多轮只读工具调用 → 输出结论。
 *
 * <p>整个过程对代码仓库<strong>只读</strong>：提问只读项目共享的工作副本，不会切换它的分支、
 * 也不会改动里面的文件（要换分支由用户在页面上显式操作）；工作副本的 git remote 指向本地镜像，
 * 物理上无法推送到 GitLab。
 */
@Service
public class AnalysisService {

    private static final Logger log = LoggerFactory.getLogger(AnalysisService.class);

    private final AppProperties props;
    private final AiModelConfigRepository modelRepository;
    private final GitProjectRepository projectRepository;
    private final ProjectService projectService;
    private final WorkspaceService workspaceService;
    private final GitService gitService;
    private final AttachmentService attachmentService;
    private final ToolService toolService;
    private final PromptFactory promptFactory;
    private final ChatSessionRepository sessionRepository;
    private final ChatMessageRepository messageRepository;
    private final AuditService auditService;
    private final AskStatsService askStatsService;
    private final AnswerCodeGuard answerCodeGuard;
    private final ExtractionWatch extractionWatch;
    private final DshAgentEngine dshAgentEngine;

    public AnalysisService(AppProperties props,
                           AiModelConfigRepository modelRepository,
                           GitProjectRepository projectRepository,
                           ProjectService projectService,
                           WorkspaceService workspaceService,
                           GitService gitService,
                           AttachmentService attachmentService,
                           ToolService toolService,
                           PromptFactory promptFactory,
                           ChatSessionRepository sessionRepository,
                           ChatMessageRepository messageRepository,
                           AuditService auditService,
                           AskStatsService askStatsService,
                           AnswerCodeGuard answerCodeGuard,
                           ExtractionWatch extractionWatch,
                           DshAgentEngine dshAgentEngine) {
        this.props = props;
        this.modelRepository = modelRepository;
        this.projectRepository = projectRepository;
        this.projectService = projectService;
        this.workspaceService = workspaceService;
        this.gitService = gitService;
        this.attachmentService = attachmentService;
        this.toolService = toolService;
        this.promptFactory = promptFactory;
        this.sessionRepository = sessionRepository;
        this.messageRepository = messageRepository;
        this.auditService = auditService;
        this.askStatsService = askStatsService;
        this.answerCodeGuard = answerCodeGuard;
        this.extractionWatch = extractionWatch;
        this.dshAgentEngine = dshAgentEngine;
    }

    // ------------------------------------------------------------ 入口

    public void run(AskRequest req, AppUser user, BizProject project, SseSession sse) {
        long start = System.currentTimeMillis();
        // 分析线程池的线程是复用的：绑定这次提问的关联 id，这一轮所有日志行都会带上它
        AskId.bind(sse.getAskId());
        Long projectId = project.getId();
        boolean markedActive = false;   // 是否真的登记过"这个项目正在被读"（决定 finally 里要不要撤销）
        String sessionKey = null;
        // 下面两个在 catch 里也要用（失败/中止时把这一问落进会话），所以提到 try 外面
        ChatSession session = null;
        boolean persisted = false;      // 这次回答是否已经落过库：落过就不再补失败说明，免得同一问出现两条
        String branches = null;
        // 这次提问实际读到的代码版本（repo=短sha，逗号分隔）：写进统计，事后能对上"读的是哪一版"
        String codeCommits = null;
        String modelName = null;
        int toolCalls = 0;
        String toolTrace = null;
        int answerChars = 0;
        boolean ok = false;
        // 空中止：用户叫停、模型还没写出干净回答。收尾的 sse.complete 也要用它，所以提到 try 外面
        boolean cancelled = false;
        String note = null;
        String levelName = null;   // 思考级别：finally 里的统计要用（level 变量在 try 内，作用域到不了 finally）
        int codeLines = 0;
        int codeLinesSeen = 0;
        boolean codeTruncated = false;
        String codeNote = null;
        // 这一轮用过的日志附件 id（审计行最后一个字段）：在 try 里赋值、在 finally 里落审计，
        // 所以提到外面。空串 = 这次没带日志，老记录也是空串
        String attachmentIds = "";
        // 这次回答的消息 id：页面上那排「已解决 / 未解决 / 不算问题」按它找回统计行（见 AskMarkService），
        // 所以在 try 里赋值、在 finally 的统计写入里带上
        Long answerMessageId = null;
        // 提问原文与回答原文：收尾时一并写进 t_ask_record 当永久快照（理由见 AskRecord#answerSnapshot ——
        // 会话消息 7 天就被清理，而"从审计里下载问答"要覆盖的是永久账）。
        // 题面取这一次提问自己的入参（题面不去会话消息里读第二遍的理由见 AskStatsService.record），
        // 答面取真正落库的那份干净回答（ChatMessage.answer）—— 不是另拼一遍
        String askTranscriptQuestion = null;
        String askTranscriptAnswer = null;
        try {
            extractionWatch.onAsk(user.getId());
            // 用哪个引擎跑，是这次提问的第一个分叉点（见 docs/adr/0006-dsh-agent-kernel.md）。
            // 模型配置是唯一的模型来源：它既是内核对谁发请求的依据（路由由平台按这张表生成），
            // 也是审计里记的那个名字。所以没有可用配置就是明确失败，而不是让内核用自己的默认路由 ——
            // 那样审计会记下一个平台根本没配过的模型。
            AiModelConfig model = resolveModel(req.getModelConfigId());
            if (model == null) {
                throw new IllegalStateException("还没有可用的 AI 模型配置，请先到「模型配置」页面添加一个。");
            }
            modelName = model.getName();
            ThinkingLevel level = ThinkingLevel.parse(req.getThinkingLevel());
            levelName = level.name();

            // 本分支没有检索预算：轮数不再由平台判断（内核本来就没有轮数上限，模型不再要工具就结束），
            // 这里只剩"卡死兜底"的时长。算式在 AppProperties —— AskController 给这条 SSE 连接设兜底超时
            // 用的是同一个，两边各算一遍的话，续查那次还没跑完就先被连接超时打断了。
            int resumeCount = props.getAi().clampResumes(req.getResumeCount());
            long budgetMs = props.getAi().totalTimeoutSeconds(resumeCount) * 1000L;
            if (resumeCount > 0) {
                log.info("第 {} 次续查：本次兜底时长 {} 秒", resumeCount, budgetMs / 1000L);
            }
            // 这一行是"这次提问到底用了什么配置跑的"的唯一现场记录：页面上选的模型有可能
            // 因为被停用/删掉而回落到默认模型，只有这里能把"界面上选的"和"实际用的"对上
            log.info("开始分析：账号 {}「{}」、项目 {}「{}」、模型 {}{}、思考级别 {}、续查 {} 次、兜底预算 {} 秒",
                    user.getId(), user.getDisplayName(), project.getProjectKey(), project.getDisplayName(),
                    model.getName(), model.getModelName() == null ? "" : "（" + model.getModelName() + "）",
                    level.getLabel(), resumeCount, budgetMs / 1000L);

            session = ensureSession(user, project, req, sse);
            sessionKey = session.getSessionKey();
            // 题面快照：现在就把提问这段字留一份，收尾写统计时用它当审计里的永久题面。
            // 取在这里而不是"收尾时回消息表读"：这段字此刻就在手上、之后不会再变；
            // 而按会话读"最近几条"在并发提问时会读到别人的那一轮（题面串台比少个前缀严重得多）
            askTranscriptQuestion = req == null ? null : req.getQuestion();
            // 隐式负反馈：同一人 1 小时内又在这个项目问，记一行日志（不自动改标注，见 AskStatsService）
            askStatsService.noteReAsk(user, project, req);
            List<Attachment> attachments = attachmentService.listBySession(session.getId());
            // 这些日志马上就要进模型上下文了，先把它们钉住（不参与清理、不随会话删除），
            // 再把 id 记进下面那行审计 —— 顺序反过来就会出现"审计记录指向一个已被清理的文件"。
            // 钉住写在 finally 之前、提问开始处：审计行是收尾时才写的，中间这一大段不能再丢文件了
            attachmentService.pin(attachments);
            attachmentIds = attachmentService.auditIds(attachments);

            // 以前这里是"整个提问期间独占这个项目"：同一个项目里第二个人要等满 2 分钟，然后失败。
            // 现在只在"会就地改写工作副本"的那一小段互斥（见 WorkspaceService.prepare）：
            // 同一分支上多个人可以同时提问；万一有人中途切了分支，下面的 driftCheck 会在下一轮
            // 开始时中止本次分析并说明原因，而不是让模型拿一半旧代码一半新代码硬答。
            sse.status("正在准备代码（同项目切分支时会短暂互斥）…");
            long syncStart = System.currentTimeMillis();
            ToolContext ctx = buildContext(project, session, req.getBranches());
            codeCommits = codeCommitsOf(ctx);
            long syncMs = System.currentTimeMillis() - syncStart;
            branches = session.getBranchSelection();
            log.info("代码同步与工作副本准备：{} ms", syncMs);

            // 登记"这个项目正在被读"：清理任务据此跳过，不会把正在分析的工作副本删掉
            workspaceService.markAskActive(projectId);
            markedActive = true;
            Supplier<String> driftCheck = driftChecker(project, ctx);

            List<AiMessage> messages = buildMessages(session, ctx, req, attachments, project);

            sse.status("正在分析…");
            AnswerCodeLimiter liveLimiter = answerCodeGuard.newLimiter(user.getId());
            // 多轮工具循环、上下文压缩、工具注册表都由内核负责；用户停止、工作副本漂移、
            // 卡死兜底三件事下移到工具层执行（见 DshAskContext），所以这里没有循环可写。
            AskRunContext runCtx = new AskRunContext(model, level, messages, ctx, sse,
                    liveLimiter, user.getId(), budgetMs, resumeCount, driftCheck);
            AgentResult result = dshAgentEngine.run(runCtx);
            // 耗时拆开记：模型、工具、代码同步三段分开，才看得出时间花在哪（审计里也会带一份摘要）
            log.info("一次提问完成：{} 轮，模型 {} ms，工具 {} ms，代码同步 {} ms，总计 {} ms",
                    result.rounds, result.modelMs, result.toolMs, syncMs, System.currentTimeMillis() - start);
            log.info("各轮模型耗时（ms）：{}", result.roundMs);

            // 落库的正文要再按同额度过一遍闸门：页面上被截断的代码，绝不能刷新会话就原样拿回来。
            // 流式那一遍和这一遍各自独立计数，两边都被同一个额度卡住，不存在"网上少、库里多"。
            AnswerCodeLimiter saveLimiter = answerCodeGuard.newLimiter(user.getId());
            result.content = filter(saveLimiter, result.content);
            result.reasoning = filter(saveLimiter, result.reasoning);
            // 过程 / 回答的分界放在额度过滤之后：过滤会插提示、丢代码行，切在它之前偏移就对不上了。
            // emptyOutput 时 content 是兜底文案，不算回答（见 AgentResult#emptyOutput）。
            AnswerSplit.Split split = AnswerSplit.of(result.content);
            result.narrative = split.narrative;
            result.finalAnswer = result.emptyOutput ? "" : split.answer;
            codeLines = saveLimiter.getAllowedLines();
            codeLinesSeen = saveLimiter.getSeenLines();
            codeTruncated = saveLimiter.isTruncated();
            answerCodeGuard.commit(user.getId(), codeLines);

            long elapsed = System.currentTimeMillis() - start;
            result.elapsedMs = elapsed;
            // 空中止（用户叫停、但模型还没写出任何结论）不是"用户中止后收了口"：
            // 它和失败一样没有回答，不能按默认值算成已解决（见 ADR 0020）。
            cancelled = result.abortedReason == null && result.stopped
                    && TextUtil.isBlank(result.finalAnswer);
            if (cancelled) {
                note = result.trace.isEmpty() ? "用户取消（未开始分析）" : "用户停止（未形成结论）";
            } else if (result.stopped) {
                note = "用户中止";
            }
            if (result.abortedReason != null) {
                // 工作副本被人切走 / 被清理：这次分析作废，审计里要写清楚不是模型的问题
                note = "工作副本变动中止：" + result.abortedReason;
            }
            answerMessageId = persist(session, req, model, level, ctx, result, attachments, cancelled);
            persisted = true;
            toolCalls = result.trace.size();
            toolTrace = joinTrace(result.trace);
            ChatMessage answerMessage = messageRepository.findById(answerMessageId).orElse(null);
            String storedAnswer = answerMessage == null ? null : answerMessage.getAnswer();
            answerChars = TextUtil.isBlank(storedAnswer) ? 0 : storedAnswer.length();
            // "有结论"只看干净回答：空中止、失败、只有兜底文案的那几种都不算。
            // 这也是 AskMark 默认值的判据 —— 它们不进三档、也不进解决率（ADR 0013 / 0020）。
            ok = result.abortedReason == null && answerChars > 0;
            if (!ok && result.abortedReason == null && !cancelled && TextUtil.isBlank(note)) {
                note = "未形成结论";
            }
            // 答面快照取干净回答（含"用户中止…"前缀），不是整段 content：
            // 审计里下载的问答应该直接是结论，不该带一屏过程叙述。
            askTranscriptAnswer = ok ? storedAnswer : null;
            sse.status("分析完成");

            // 异常提取行为检测：命中就写进审计的 note（管理员在「操作审计」里能直接看到）
            ExtractionWatch.Check check = extractionWatch.check(user.getId(), result.trace.size(), answerChars, codeLines);
            List<String> alarms = check.all();
            if (!check.hard.isEmpty() && extractionWatch.block(user.getId())) {
                alarms.add("已暂停该账号提问 " + extractionWatch.blockMinutes() + " 分钟");
            }
            if (!alarms.isEmpty()) {
                log.warn("代码防套取告警：账号 {}（{}）{}", user.getId(), user.getDisplayName(), alarms);
            }
            // 耗时三段放最前面：note 落审计文件和统计表时都有长度上限（AuditService / AskStatsService 里 300 字符），
            // 排在后面的内容会被切掉。工程里有几条代码安全告警时，告警正文很长，原来把耗时排在告警后面，
            // 结果「操作审计」和「提问统计」的耗时拆分就整段消失、只剩总耗时。现在耗时优先，告警标记也仍在头部范围内。
            codeNote = "模型 " + secs(result.modelMs) + "（" + result.rounds + " 轮）"
                    + " · 工具 " + secs(result.toolMs)
                    + " · 同步 " + secs(syncMs)
                    + " · 代码 " + codeLines + "/" + codeLinesSeen + " 行"
                    + (codeTruncated ? "（已截断）" : "")
                    + " · " + answerCodeGuard.describeToday(user.getId())
                    + (alarms.isEmpty() ? "" : " · [代码安全告警] " + joinTrace(alarms))
                    + " · 思考级别：" + level.getLabel() + (result.stopped ? "（用户中止）" : "")
                    + (result.paused ? "（到" + result.pausedReason + "上限暂停）" : "")
                    + (resumeCount > 0 ? "（续查 " + resumeCount + " 次）" : "")
                    + cacheHitNote(result);

            Map<String, Object> done = new LinkedHashMap<String, Object>();
            done.put("sessionKey", session.getSessionKey());
            done.put("elapsedMs", elapsed);
            done.put("rounds", result.rounds);
            done.put("toolCalls", result.trace.size());
            done.put("modelMs", result.modelMs);
            done.put("toolMs", result.toolMs);
            done.put("syncMs", syncMs);
            done.put("promptTokens", result.promptTokens);
            done.put("completionTokens", result.completionTokens);
            done.put("promptCacheHitTokens", result.promptCacheHitTokens);
            done.put("model", model.getName());
            done.put("thinkingLevel", level.getLabel());
            done.put("stopped", result.stopped);
            // 只给干净回答的长度：页面手上的流式正文已经包含它（answer 就是 content 的后缀），
            // 再发一遍整段回答会把一个很大的 JSON 事件多推一次。0 = 没有回答（空中止 / 失败）。
            // 用户中止但已写出结论的那次，落库的 answer 前面会多一行说明；流里没有这行，
            // 所以这里必须用 finalAnswer 的长度，别改成 storedAnswer.length()。
            done.put("answerChars", ok && result.finalAnswer != null ? result.finalAnswer.length() : 0);
            done.put("cancelled", cancelled);
            // 暂停与续查：前端据此在回答下面渲染「继续查」按钮
            // （到的是哪个上限、已经续查过几次、再点一次能加多少轮、一条链最多几次）
            done.put("paused", result.paused);
            done.put("pausedReason", result.pausedReason == null ? "" : result.pausedReason);
            done.put("resumeCount", resumeCount);
            // 本分支续查续的是时间、不是轮数，所以轮数一律 0 —— 前端据此把按钮写成「继续查（再查一次）」
            done.put("continueRounds", 0);
            done.put("maxContinues", props.getAi().getMaxContinues());
            done.put("codeLines", codeLines);
            done.put("codeLinesSeen", codeLinesSeen);
            done.put("codeTruncated", codeTruncated);
            done.put("codeUsedToday", answerCodeGuard.usedToday(user.getId()));
            // 解决标注：回答消息 id + 没人标过时算的那一档（有结论 = 已解决，没结论 = 未解决）。
            // 统计行要到下面的 finally 才落库，所以页面这时只画"默认选中的那颗"，用户点了才写库
            done.put("messageId", answerMessageId);
            done.put("markDefault", AskMark.defaultCode(ok));
            sse.done(done);

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            note = "任务被中断";
            log.warn("分析被中断（账号 {}、项目 {}、会话 {}、已耗时 {} ms）",
                    user.getId(), project.getProjectKey(), orPending(sessionKey), System.currentTimeMillis() - start);
            sse.error(note);
            if (!persisted) { answerMessageId = persistFailure(session, req, note); }
        } catch (DshException e) {
            // 内核那一侧的失败（启动失败、轮次超时、连接断开导致的中止……）：
            // 把账号/项目/会话/已耗时一起记下来，否则只凭一句话没法定位是哪次提问
            log.warn("分析失败（账号 {}、项目 {}、会话 {}、已耗时 {} ms）：{}",
                    user.getId(), project.getProjectKey(), orPending(sessionKey),
                    System.currentTimeMillis() - start, e.getMessage());
            note = e.getMessage();
            sse.error(note);
            if (!persisted) { answerMessageId = persistFailure(session, req, note); }
        } catch (Exception e) {
            log.error("分析失败（账号 {}、项目 {}、会话 {}、已耗时 {} ms）",
                    user.getId(), project.getProjectKey(), orPending(sessionKey),
                    System.currentTimeMillis() - start, e);
            note = GitService.rootMessage(e);
            sse.error("分析失败: " + note);
            if (!persisted) { answerMessageId = persistFailure(session, req, note); }
        } finally {
            // 收尾这一段自己再兜一层 try/finally：审计/统计/清理里的意外不能把 askId 留在
            // 复用线程的 MDC 上（留下会把下一次提问的日志染成错的 id）
            try {
                long elapsed = System.currentTimeMillis() - start;
                // 页面断了但在宽限期内跑完的那一次：结果与别的一样落库，但备注里要说清楚 ——
                // 用户那边没有实时输出（看到的是"连接中断了"），事后翻审计/统计时这两件事必须能对上
                if (ok && (note == null || note.isEmpty()) && sse.wasDroppedByClient()) {
                    note = "页面已断开，宽限期内跑完（答案已落库）";
                }
                // 一次提问的收尾小结：成功失败都记一行。失败时审计里也有一条，但那条是"记录"，
                // 这行是"现场"—— 带着 askId，能和上面的开始/工具/中止日志排在一起看
                log.info("一次提问结束：结果={}、耗时 {} ms、工具调用 {} 次、答案 {} 字{}",
                        ok ? "成功" : "失败", elapsed, toolCalls, answerChars,
                        note == null || note.isEmpty() ? "" : "、备注：" + note);
                // 审计：谁、什么时候、在哪个项目、问了什么、让 AI 检索/读取过哪些代码，全部留痕
                String auditNote = codeNote;
                if (note != null && !note.isEmpty()) {
                    auditNote = auditNote == null ? note : auditNote + " · " + note;
                }
                auditService.recordAsk(user.getDisplayName(), user.getId(), project.getProjectKey(), sessionKey,
                        req.getQuestion(), branches, modelName, toolCalls, toolTrace, answerChars,
                        elapsed, ok, auditNote, attachmentIds);
                // 登记撤销：清理任务从这一刻起可以正常淘汰这个空间了
                if (markedActive) {
                    workspaceService.markAskIdle(projectId);
                }
                // 收尾原因进 SseSession：页面断了 / 连接超时 / 正常结束，在排查时要一眼分清
                sse.complete(ok ? "分析正常结束"
                        : cancelled ? "用户取消（未形成结论）" : "分析异常结束");
                // 统计落库放在 sse.complete() 之后：H2 只有一个写者，管理员点「从审计日志导入」时握着当天批量写事务，
                // 这次 insert 可能一直等到锁超时 —— 放在这里，用户看到"回答结束"就不再被统计写入拖住（写失败也只记日志）。
                askStatsService.record(user, project, req, sessionKey, modelName,
                        levelName, branches, toolCalls, answerChars, elapsed, ok, auditNote, answerMessageId,
                        new AskTranscript(askTranscriptQuestion, askTranscriptAnswer), codeCommits);
            } finally {
                AskId.clear();
            }
        }
    }

    /** 日志里占位用：失败可能发生在会话建立之前，别把 "null" 打进日志。 */
    private static String orPending(String sessionKey) {
        return sessionKey == null || sessionKey.isEmpty() ? "(未建立)" : sessionKey;
    }

    // ------------------------------------------------------------ 会话与模型

    private AiModelConfig resolveModel(Long id) {
        if (id != null) {
            AiModelConfig c = modelRepository.findById(id).orElse(null);
            if (c != null && Boolean.TRUE.equals(c.getEnabled())) {
                return c;
            }
        }
        AiModelConfig def = modelRepository.findFirstByIsDefaultTrueAndEnabledTrue().orElse(null);
        if (def != null) {
            return def;
        }
        List<AiModelConfig> enabled = modelRepository.findByEnabledTrueOrderByIdAsc();
        return enabled.isEmpty() ? null : enabled.get(0);
    }

    private ChatSession ensureSession(AppUser user, BizProject project, AskRequest req, SseSession sse) {
        ChatSession session = null;
        if (!TextUtil.isBlank(req.getSessionKey())) {
            session = sessionRepository.findBySessionKey(req.getSessionKey().trim()).orElse(null);
            if (session != null && !session.getUserId().equals(user.getId())) {
                throw new IllegalStateException("会话不属于当前账号");
            }
            if (session != null && session.getProjectId() != null
                    && !session.getProjectId().equals(project.getId())) {
                // 页面上带的那个会话属于别的项目。最常见的来路：同一个浏览器里另一个标签页切了项目，
                // 而「当前项目」存在服务端 HTTP 会话里（每个浏览器一份，不是每个标签页一份），
                // 这一页并不知道，于是同一句话被反复提交、每次都在这里被拒（实测连败 4 次，
                // 用户看到的是"这个会话属于另一个项目，请在本项目里新建会话"，除了重问别无他法）。
                // 现在不拒了：不碰那个会话（它的历史属于那个项目，改 projectId 会把两边的记录串掉），
                // 在当前项目里另起一个把这一问跑完 —— 新会话 key 由 done 事件带回去，页面跟着换。
                List<Attachment> orphan = attachmentService.listBySession(session.getId());
                log.info("提问带的会话 {} 属于项目 {}，当前项目 {}：另起一个新会话继续这一问"
                                + "（旧会话上的附件 {} 个不会跟过来）",
                        session.getSessionKey(), session.getProjectId(), project.getId(), orphan.size());
                String note = "注意：这次提问带的会话属于另一个项目（多半是在别的标签页里切过项目），"
                        + "已经在当前项目里新建了一个会话继续这一问。";
                if (!orphan.isEmpty()) {
                    note += "旧会话上的 " + orphan.size() + " 个附件不会跟过来，需要重新上传。";
                }
                if (sse != null) {
                    sse.status(note);
                }
                session = null;
            }
        }
        if (session == null) {
            session = new ChatSession();
            session.setSessionKey(UUID.randomUUID().toString().replace("-", ""));
            session.setUserId(user.getId());
            session.setCreatedAt(new Date());
        }
        session.setProjectId(project.getId());
        session.setBranchSelection(toJsonBranches(req.getBranches()));
        session.setModelConfigId(req.getModelConfigId());
        session.setThinkingLevel(ThinkingLevel.parse(req.getThinkingLevel()).name());
        session.setUpdatedAt(new Date());
        // 会话名用第一次提问的内容生成，让人在左侧列表里能认出来；
        // 已经手动改过名的（不是占位名）就不动它。
        if (TextUtil.isPlaceholderTitle(session.getTitle())) {
            String q = TextUtil.trimToNull(req.getQuestion());
            String title = q == null ? "" : TextUtil.sessionTitle(q, 36);
            session.setTitle(title.isEmpty() ? "未命名咨询" : title);
        }
        return sessionRepository.save(session);
    }

    private String toJsonBranches(Map<String, String> branches) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, String> e : branches.entrySet()) {
            if (!first) {
                sb.append(",");
            }
            first = false;
            sb.append("\"").append(e.getKey()).append("\":\"").append(e.getValue()).append("\"");
        }
        return sb.append("}").toString();
    }

    /** 这次提问读的代码版本，形如 {@code backend=abc1234,pc=def5678}（统计留痕用）。 */
    private String codeCommitsOf(ToolContext ctx) {
        StringBuilder sb = new StringBuilder();
        for (ToolContext.ProjectView pv : ctx.all()) {
            if (sb.length() > 0) {
                sb.append(",");
            }
            sb.append(pv.getKey()).append("=").append(pv.getHeadId() == null ? "?" : pv.getHeadId());
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    // ------------------------------------------------------------ 代码快照

    /**
     * 按「项目绑定的仓库 + 每个仓库允许的分支」准备代码快照。
     *
     * <p>分支只能从项目绑定里选：请求里带了没被允许的分支会直接拒绝，
     * 免得有人拿一个和本次问题无关的分支去问，得出对不上号的结论。
     */
    private ToolContext buildContext(BizProject project, ChatSession session, Map<String, String> requested)
            throws Exception {
        ToolContext ctx = new ToolContext(session.getId());
        Map<String, String> branches = new LinkedHashMap<String, String>();
        Map<String, String> wanted = requested == null ? new LinkedHashMap<String, String>() : requested;

        List<ProjectRepo> bound = projectService.reposOf(project.getId());
        if (bound.isEmpty()) {
            throw new IllegalStateException("项目 [" + project.getDisplayName()
                    + "] 还没有绑定任何仓库与分支，请让系统管理员在「项目与分支」里配置。");
        }

        for (ProjectRepo binding : bound) {
            GitProject repo = projectRepository.findByProjectKey(binding.getRepoKey()).orElse(null);
            if (repo == null) {
                throw new IllegalStateException("项目绑定的仓库 [" + binding.getRepoKey() + "] 在仓库注册表里不存在了。");
            }
            if (!Boolean.TRUE.equals(repo.getEnabled())) {
                continue;
            }
            String key = repo.getProjectKey();
            List<String> allowed = ProjectService.parseBranches(binding.getAllowedBranches());
            String branch = TextUtil.trimToNull(wanted.get(key));
            if (branch == null) {
                branch = TextUtil.trimToNull(binding.getDefaultBranch());
            }
            if (branch == null) {
                branch = allowed.isEmpty() ? null : allowed.get(0);
            }
            if (branch == null) {
                throw new IllegalStateException("仓库 [" + repo.getDisplayName() + "] 在本项目里没有绑定任何分支。");
            }
            if (!allowed.contains(branch)) {
                throw new IllegalStateException("分支「" + branch + "」不在项目 [" + project.getDisplayName()
                        + "] 允许的范围内，请重新选择分支。");
            }
            if (TextUtil.isBlank(repo.getRepoUrl())) {
                throw new IllegalStateException("仓库 [" + repo.getDisplayName() + "] 还没有配置 GitLab 地址。");
            }
            // 每次提问都把镜像拉新，保证“当前一定是最新代码”。
            // 只取本次要分析的分支：全量会把远端所有分支的增量都下载一遍，纯属白花时间。
            long mirrorStart = System.currentTimeMillis();
            boolean mirrorOk = true;
            try {
                // 提问走保鲜期：同一个「仓库@分支」60 秒内不重复拉远端；切分支/手动拉取仍强制拉新。
                gitService.syncMirrorIfStale(repo, branch, props.getGit().getAskSyncFreshnessSeconds());
            } catch (Exception e) {
                mirrorOk = false;
                log.warn("同步镜像 {} 失败，将使用本地已有代码: {}", key, GitService.rootMessage(e));
            }
            long mirrorMs = System.currentTimeMillis() - mirrorStart;
            // 提问前尝试对齐工作副本（ADR 0018）：只在「没有别人在读、立刻拿得到写锁」时做；
            // 不满足就跳过、本轮继续用现有副本。镜像同步失败时也照样尝试 —— 镜像里可能已经有更新的提交
            long alignStart = System.currentTimeMillis();
            boolean aligned = workspaceService.alignForAsk(project, repo, branch);
            long alignMs = System.currentTimeMillis() - alignStart;
            // 提问专用入口：只复用已有副本，**不会**把共享副本切到别的分支（要换分支请用户显式点）
            long wsStart = System.currentTimeMillis();
            Workspace ws = workspaceService.prepareForAsk(project, repo, branch);
            long wsMs = System.currentTimeMillis() - wsStart;
            Path root = Paths.get(ws.getPath()).toAbsolutePath().normalize();
            String head = gitService.headCommitInfo(root);
            String localId = gitService.headCommitId(root);
            String remoteId = gitService.mirrorBranchCommitId(repo, branch);
            boolean stale = localId != null && remoteId != null && !remoteId.equals(localId);
            ctx.add(new ToolContext.ProjectView(key, repo.getDisplayName(), root, branch, head,
                    GitService.shortId(localId), stale, GitService.shortId(remoteId)));
            branches.put(key, branch);
            // 提问慢经常就慢在这一段（拉镜像 / 建或对齐工作副本），所以按仓库把两段分开记：
            // 只看总耗时的话，判断不出该优化网络还是该优化磁盘
            log.info("代码就绪：仓库 {} @ {}、镜像同步 {} ms{}、提问前对齐 {}（{} ms）、工作副本 {} ms、HEAD {}{}",
                    key, branch, mirrorMs, mirrorOk ? "" : "（失败，用本地已有代码）",
                    aligned ? "已更新" : "未动", alignMs, wsMs,
                    TextUtil.truncate(head == null ? "(未知)" : head, 120),
                    stale ? "（落后于远端 " + GitService.shortId(remoteId) + "）" : "");
        }
        if (ctx.all().isEmpty()) {
            throw new IllegalStateException("项目 [" + project.getDisplayName()
                    + "] 绑定的仓库都不可用，请让系统管理员检查「仓库注册」与「项目与分支」。");
        }
        session.setBranchSelection(toJsonBranches(branches));
        sessionRepository.save(session);
        return ctx;
    }

    // ------------------------------------------------------------ 消息组装

    private List<AiMessage> buildMessages(ChatSession session, ToolContext ctx, AskRequest req,
                                          List<Attachment> attachments,
                                          BizProject project) {
        List<AiMessage> messages = new ArrayList<AiMessage>();
        // 项目说明（管理员填的「本项目套路」）注入系统提示词：
        // 让它先照现成路径查证，而不是每次提问都从零摸索 —— 轮数才是这里最大的成本
        String projectHint = project == null ? null : project.getDescription();
        messages.add(AiMessage.system(promptFactory.systemPrompt(ctx, projectHint)));

        // 带上最近几轮历史，让追问能接上上下文。
        // 倒序只取需要的条数：这张表是库里最大的（content 上限 400 万字符），
        // 以前是把整个会话读出来再丢掉 90%，会话越长越慢。
        int maxHistory = Math.max(2, props.getAi().getHistoryRounds() * 2);
        List<ChatMessage> recent = messageRepository.findBySessionIdOrderByIdDesc(
                session.getId(), PageRequest.of(0, maxHistory));
        List<ChatMessage> history = new ArrayList<ChatMessage>(recent);
        Collections.reverse(history);
        for (ChatMessage h : history) {
            if ("user".equals(h.getRole())) {
                messages.add(AiMessage.user(TextUtil.truncate(h.getContent(), 4000)));
            } else {
                // 历史里只带干净回答：过程叙述（"我先查了…"）对接着查没有帮助，还会挤占上下文。
                // 老消息没有 answer 列，退回整段 content（改造前唯一的正文）。
                String prev = TextUtil.isBlank(h.getAnswer()) ? h.getContent() : h.getAnswer();
                messages.add(AiMessage.assistant(TextUtil.truncate(prev, 6000)));
            }
        }

        Map<String, String> branches = new LinkedHashMap<String, String>();
        for (ToolContext.ProjectView pv : ctx.all()) {
            branches.put(pv.getKey(), pv.getBranch());
        }
        String question = req.getQuestion();
        if (req.getResumeCount() > 0) {
            // 续查：上一次是到预算上限被暂停的。明说一句，否则模型会把已经查过的位置从头再查一遍，
            // 加的这十几轮就白花了 —— 上一轮的部分结论就在历史里，让它从那儿接着往下查。
            question = question + "\n\n（继续查：上一次检索到预算上限被暂停了，上面的结论是已经查到的部分。"
                    + "请接着往下查，不要重复已经查过的位置，只补还没查清的部分。）";
        }
        messages.add(AiMessage.user(promptFactory.userPrompt(question, branches, attachments)));
        return messages;
    }

    // ------------------------------------------------------------ Agent 循环

    /**
     * 校验「工作副本还是不是我们开始时读的那一份」。
     *
     * <p>AI 阶段不再独占项目锁（这样同一分支上多个人才能同时提问），代价就是别人可能在这期间
     * 切分支、强制对齐、或者清理掉这个空间。这里用工作副本**实际检出**的分支做比对：一旦发现被换掉
     * 就中止并说明原因 —— 让模型拿一半旧代码一半新代码硬答，比失败更糟。
     *
     * <p>返回非 null 表示要中止，字符串就是给用户看的原因。
     *
     * <p>内核不提供轮次边界，所以它被交给工具层：每次工具调用前查一次（见 DshAskContext）。
     */
    private Supplier<String> driftChecker(final BizProject project, final ToolContext ctx) {
        final List<ToolContext.ProjectView> views = ctx.all();
        return new Supplier<String>() {
            @Override
            public String get() {
                for (ToolContext.ProjectView v : views) {
                    String now = workspaceService.liveBranch(project, v.getKey());
                    if (now == null) {
                        // 读不到分支有两种：目录真被清理了（必须中止，后面每个工具都会失败），
                        // 或 .git 一时被占用/正在被切换（Windows 文件锁）。后者不该误废一次正常分析 ——
                        // 真被切走的话，下一轮的校验读到的就是新分支名，照样会中止。
                        if (!java.nio.file.Files.exists(v.getRoot().resolve(".git"))) {
                            return "工作副本（" + v.getKey() + "）已被清理";
                        }
                        log.warn("工作副本 {} 的分支暂时读不到，本轮跳过一致性校验", v.getKey());
                        continue;
                    }
                    if (!now.equals(v.getBranch())) {
                        return "工作副本（" + v.getKey() + "）已被切到分支 " + now
                                + "，而本次分析读的是 " + v.getBranch();
                    }
                }
                return null;
            }
        };
    }


    /**
     * 审计里的前缀缓存命中率（没有该字段的模型返回空串）。
     *
     * <p>它是"这一问为什么变慢"最直接的线索：命中率高说明每轮只是把新内容接在后面；
     * 命中率低说明上游把整个 prompt 重新 prefill 了一遍，通常是我们自己改动了历史。
     */
    private static String cacheHitNote(AgentResult result) {
        if (result.promptCacheHitTokens == null || result.promptTokens == null || result.promptTokens <= 0) {
            return "";
        }
        return " · 缓存命中 " + (result.promptCacheHitTokens * 100 / result.promptTokens) + "%";
    }

    /** 毫秒 → "12.3s"，日志与审计里的耗时展示。 */
    private static String secs(long ms) {
        return (ms / 1000) + "." + ((ms % 1000) / 100) + "s";
    }

    /** 把一整段文本过一遍闸门（流式那一遍之外，落库前再算一遍）。 */
    private static String filter(AnswerCodeLimiter limiter, String text) {
        if (text == null) {
            return null;
        }
        return limiter.accept(text) + limiter.finish();
    }

    // ------------------------------------------------------------ 落库

    /**
     * 把这次提问落进会话（用户消息 + 回答）。
     *
     * @return 那条**回答**消息的 id —— 页面上的解决标注按它找回这次提问的统计行
     */
    private Long persist(ChatSession session, AskRequest req, AiModelConfig model, ThinkingLevel level,
                         ToolContext ctx, AgentResult result, List<Attachment> attachments,
                         boolean cancelled) {
        Date now = new Date();
        ChatMessage um = buildUserMessage(session, req, attachments, now);
        um.setModelConfigId(model.getId());
        um.setModelName(model.getModelName());
        um.setThinkingLevel(level.name());
        messageRepository.save(um);

        ChatMessage am = new ChatMessage();
        am.setSessionId(session.getId());
        am.setRole("assistant");
        String answer = TextUtil.isBlank(result.finalAnswer) ? "" : result.finalAnswer;
        String narrative = result.narrative == null ? "" : result.narrative;
        String body;
        if (result.abortedReason != null) {
            // 中止原因要落库：刷新会话后还得看得到"为什么这次没有结论"
            body = "（本次分析已中止：" + result.abortedReason + "）\n\n请确认分支后重新提问。";
            answer = "";
        } else if (cancelled) {
            // 空中止：只写"叫停在哪儿、为什么没有结论"，下一页刷新也认得出来它不是回答
            body = stopNote(result);
        } else if (result.stopped) {
            // 停得早、但已经写出了结论：前缀跟着回答走，页面与导出里都看得见"这是中止后收的口"
            answer = "（用户中止：以下是按已获得的证据收口的结论）\n\n" + answer;
            body = narrative + answer;
        } else if (answer.isEmpty()) {
            // 模型一个字都没写出来（兜底文案不是回答）：正文照旧留一份说明，带上过程（如果有）
            body = result.content == null ? "(模型没有返回内容)" : result.content;
        } else {
            // 正常收口：过程叙述 + 回答；没有标题时 narrative 为空，回答就是全文
            body = narrative + answer;
        }
        am.setContent(body);
        am.setAnswer(answer.isEmpty() ? null : answer);
        am.setCancelled(cancelled);
        am.setReasoning(result.reasoning);
        am.setToolTrace(toJsonArray(result.trace));
        am.setBranchSelection(session.getBranchSelection());
        am.setModelConfigId(model.getId());
        am.setModelName(model.getModelName());
        am.setThinkingLevel(level.name());
        // 落库：刷新会话之后这条回答下面还要能点「继续查」
        am.setPausedReason(result.pausedReason);
        am.setPromptTokens(result.promptTokens);
        am.setCompletionTokens(result.completionTokens);
        am.setElapsedMs(result.elapsedMs);
        am.setCreatedAt(now);
        messageRepository.save(am);

        // 下一轮的历史取干净回答：过程叙述对"接着查"没有帮助，还会挤占上下文
        session.setLastAnswer(TextUtil.truncate(answer.isEmpty() ? am.getContent() : answer, 4000));
        session.setModelConfigId(model.getId());
        session.setThinkingLevel(level.name());
        session.setUpdatedAt(now);
        sessionRepository.save(session);
        return am.getId();
    }

    /**
     * 空中止的那行说明：说清是"还没开始"还是"查了一半"，别让它看起来像一次失败。
     *
     * <p>"已查 X 次"取的是只读工具调用次数：它比"跑了多久"更能说明这一轮到底拿到了多少现场。
     */
    private static String stopNote(AgentResult result) {
        if (result.trace.isEmpty()) {
            return "（已取消：还没开始分析，这次没有形成结论）";
        }
        String last = result.trace.get(result.trace.size() - 1);
        if (last.length() > 60) {
            last = last.substring(0, 60) + "…";
        }
        return "（已停止：已查 " + result.trace.size() + " 次，最近 " + last + "，未形成结论）";
    }

    /**
     * 用户消息的统一落库形状：成功路径与失败路径共用这一份，
     * 免得"继续查"前缀与"[附件] 尾巴"在两处各写一遍、日后走偏（前端 app.js 里是同一套字面量）。
     *
     * <p>模型那几格由调用方补：失败路径上未必知道用户当时选的是哪套配置。
     */
    private ChatMessage buildUserMessage(ChatSession session, AskRequest req,
                                         List<Attachment> attachments, Date now) {
        ChatMessage um = new ChatMessage();
        um.setSessionId(session.getId());
        um.setRole("user");
        StringBuilder q = new StringBuilder();
        if (req.getResumeCount() > 0) {
            // 落库和页面上用同一个前缀：刷新会话后能一眼看出这条是"接着上次查"，而不是又问了同一句。
            // 前端 app.js 里是同一个字面量，改这里要一起改。
            q.append("（继续查）");
        }
        q.append(TextUtil.isBlank(req.getQuestion()) ? "" : req.getQuestion().trim());
        if (attachments != null && !attachments.isEmpty()) {
            q.append("\n\n[附件] ");
            for (Attachment a : attachments) {
                q.append(a.getFileName()).append(" ");
            }
        }
        um.setContent(clipQuestion(q.toString().trim()));
        um.setBranchSelection(session.getBranchSelection());
        um.setCreatedAt(now);
        return um;
    }

    /**
     * 落库前给问题正文夹一道长度（与受理时的拒收共用同一个 {@code app.ai.max-question-chars}）。
     *
     * <p>受理那道闸门拦的是"从提问接口进来的"，这里是**兜底**：任何路径塞一条超长消息进来，
     * 都不该让整条记录写不进库。6.5 MB 那次就是这样 —— 用户消息超了 {@code t_chat_message.content}
     * 的列宽，异常被 catch 掉，会话里连"这次提问没有结论"都没留下，只能去审计里翻。
     * 宁可截断留痕，也不要什么都不留。
     */
    private String clipQuestion(String text) {
        int limit = props.getAi().getMaxQuestionChars();
        if (text == null || limit <= 0 || text.length() <= limit) {
            return text;
        }
        log.info("问题正文 {} 字，落库时截到 {} 字", text.length(), limit);
        return text.substring(0, limit) + "\n\n（这一问太长，落库时只保留了前 " + limit + " 字。）";
    }

    /**
     * 失败 / 中止也把这一问落进会话：一条用户消息 + 一条说明"为什么没有结论"的说明消息。
     *
     * <p>以前只有成功路径才落库，于是"页面连接已关闭，分析中止"这类中止在会话里**一点痕迹都不留**：
     * 用户刷新会话看不到自己问过什么、也看不到为什么没有结论，只能由管理员去「操作审计」里翻备注
     * （这正是使用者反馈过的那一幕）。口径与既有的"工作副本变动中止"一致 —— 那种中止本来就有一条带原因的说明。
     *
     * <p>这一轮没有可用的结论，所以只写说明、不写正文；<b>写失败只记日志</b>：
     * 收尾那段（审计 / 统计 / 清理）必须照常走完，不能因为补一条记录又添一个失败。
     */
    private Long persistFailure(ChatSession session, AskRequest req, String note) {
        if (session == null) {
            return null;
        }
        try {
            Date now = new Date();
            ChatMessage um = buildUserMessage(session, req, attachmentService.listBySession(session.getId()), now);
            um.setModelConfigId(session.getModelConfigId());
            um.setThinkingLevel(session.getThinkingLevel());
            messageRepository.save(um);

            ChatMessage am = new ChatMessage();
            am.setSessionId(session.getId());
            am.setRole("assistant");
            am.setContent("（本次没有结论：" + (TextUtil.isBlank(note) ? "分析未完成" : note) + "）\n\n"
                    + "可以直接重新提问。若反复出现，把这一条的时间点告诉管理员 —— "
                    + "服务端日志里记着这次连接是怎么断的。");
            am.setBranchSelection(session.getBranchSelection());
            am.setModelConfigId(session.getModelConfigId());
            am.setThinkingLevel(session.getThinkingLevel());
            am.setCreatedAt(now);
            messageRepository.save(am);
            log.info("这次提问没有结论，已落进会话（会话 {}）：{}", session.getSessionKey(), note);
            return am.getId();
        } catch (Exception e) {
            log.warn("失败记录落库失败（会话 {}）：{}", session.getSessionKey(), GitService.rootMessage(e));
            // 落库失败就没有消息可挂，这次提问在页面上标不了（报表里它也没有默认档：没结论的提问
            // 不进解决情况、也不进解决率），只能看审计里的失败记录
            return null;
        }
    }

    /** 把工具调用轨迹拼成一行，供审计记录"这次让 AI 读过哪些文件"。 */
    private String joinTrace(List<String> items) {
        StringBuilder sb = new StringBuilder();
        for (String s : items) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(s);
        }
        return sb.toString();
    }

    private String toJsonArray(List<String> items) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                sb.append(",");
            }
            sb.append("\"").append(items.get(i).replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")).append("\"");
        }
        return sb.append("]").toString();
    }

    /** 解析密钥，供配置页面回显掩码。 */
    public String decryptKey(AiModelConfig config) {
        return CryptoUtil.decrypt(props.getSecurity().getSecret(), config.getApiKeyEnc());
    }
}
