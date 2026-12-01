package org.odyssey.service;

import java.io.IOException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.odyssey.model.AccessEntry;
import org.odyssey.model.AdminAccount;
import org.odyssey.model.ClientInfo;
import org.odyssey.model.CodeEntry;
import org.odyssey.model.EnvBlock;
import org.odyssey.model.Environment;
import org.odyssey.model.GitCompare;
import org.odyssey.model.GitCommit;
import org.odyssey.model.GitFileDiff;
import org.odyssey.model.GitLabProject;
import org.odyssey.model.PreRepair;
import org.odyssey.store.EnvironmentStore;
import org.odyssey.store.PreRepairStore;
import org.odyssey.store.TicketStore;
import org.odyssey.store.UserConfigStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 预修复单生成服务（spec-phase2 §3.3/§3.4）：
 * 工单 + 基准分支 → 客户环境块 code 分支 vs 基准分支的 commit 差异 → AI 解读生成
 * 「缺失修复分析 + 代码解读 + 排查步骤清单」Markdown 落 pre_repair 表。
 *
 * 链路：工单客户 → 环境数据（EnvironmentStore，按客户名/别名）→ 环境块 → EnvBlock.code。
 * 降级（P13）：GitLab 未配置/不可达抛 {@link GitLabClient.GitLabNotConfiguredException} → 任务 failed，
 * 错误信息提示改用 paste 模式；paste 模式由用户手动粘贴 commit 列表，AI 照常解读。
 * 纯图工单（描述只有 [image] 占位）：拉取 ONES 描述截图走多模态（issue 15 缓存链路）。
 */
@Service
public class PreRepairService {

    private static final Logger log = LoggerFactory.getLogger(PreRepairService.class);

    /** 基准分支缺省值（spec §3.3：默认与 dev 对比，可指定） */
    public static final String DEFAULT_BASE_BRANCH = "dev";
    /** 孤儿 pending 判定时限：生成实际耗时远低于 30 分钟，超龄即认定任务行创建被打断 */
    private static final long PENDING_STALE_MS = 30 * 60 * 1000L;

    /** 单次 AI 调用 max_tokens（预修复单正文较长） */
    private static final int CHAT_MAX_TOKENS = 4096;
    /** 单个 project 进语料的缺失 commit 上限（超出截断，AI 提示以工单号相关为先） */
    private static final int MAX_COMMITS_PER_PROJECT = 100;
    /** 纯图工单进语料的截图上限（防 token 爆炸） */
    private static final int MAX_IMAGES = 8;
    /** 描述进语料的截断长度 */
    private static final int DESC_MAX = 1500;
    /** 单条评论进语料的截断长度 */
    private static final int COMMENT_MAX = 300;
    /** 两遍式定位（issue 26）：REPOWIKI 进语料的截断行数（覆盖全文 2052 行含数据库设计章节）/ 拉取文件上限 / 单文件行数上限 */
    private static final int WIKI_MAX_LINES = 2100;
    private static final int LOCATE_MAX_FILES = 15;
    private static final int FILE_MAX_LINES = 400;
    /** 定位 JSON 解析失败的重试次数（仍失败降级单遍模式） */
    private static final int LOCATE_RETRY_MAX = 1;
    /** ★commit 变更文件清单的拉取上限（每个 project） */
    private static final int RELATED_DIFF_MAX = 2;

    /** 第一遍定位提示词：REPOWIKI + 工单语料 → 相关源码文件清单（JSON） */
    private static final String LOCATE_PROMPT =
            "你是工单代码定位助手。输入是工单信息与分支对比语料、产品架构文档 REPOWIKI。"
                    + "请结合 REPOWIKI 的模块清单与 Related Source Files，挑选与本工单问题最相关的源码文件"
                    + "（优先 Controller 与 Service 实现类）。"
                    + "注意：REPOWIKI 里 Related Source Files 的路径以仓库名开头（相对 GitLab group），"
                    + "输出 files 时必须去掉首段仓库名、只保留仓库内相对路径"
                    + "（如 mdzy-qdt-service-qdtms/qms/qms-server/src/... 应写为 qms/qms-server/src/...）。"
                    + "只输出一个 JSON 对象，格式：{\"modules\":[\"涉及模块\"],\"files\":[\"路径1\",\"路径2\"]}，"
                    + "files 最多 " + LOCATE_MAX_FILES + " 个，不要编造文档中不存在的路径；不要输出其它内容。";

    private static final String SYSTEM_PROMPT =
            "你是质量部门工单助手的代码分析专家。输入是一张客户工单的完整信息、客户环境的代码分支对比结果"
                    + "（客户分支相对基准分支缺失的 commit）与环境连接信息，"
                    + "可能还有 REPOWIKI 架构文档与定点拉取的真实源码（若包含则优先依据）。"
                    + "输出为简体中文 Markdown 预修复单，固定四个小节：\n"
                    + "「## 工单概述」一段话概括问题与影响；\n"
                    + "「## 缺失修复分析」逐条分析缺失 commit，标题含本工单号（如 #378800）的优先深挖，"
                    + "指出哪些修复该客户环境尚未覆盖、与工单问题的关联；有定点源码时结合代码说明改动影响；没有相关 commit 时明确说明；\n"
                    + "「## 排查步骤」结合环境连接信息（到达路径/服务器/管理员账号/备注）给出可执行的排查步骤清单："
                    + "日志检查给出具体服务与 grep 命令，数据核对给出具体表名的 SQL（表名依据语料中 REPOWIKI 的数据库设计），"
                    + "主机/IP 取自环境信息；路径无法确定时标注（待确认），按先易后难排序，只生成指令不假设能自动执行；\n"
                    + "「## 建议方案」给出修复建议（升级版本/打补丁/配置调整等）。\n"
                    + "只依据输入内容分析，不要编造 commit 或代码细节；直接输出 Markdown 正文，"
                    + "不要代码块包裹，不要开场白。";

    private final PreRepairStore store;
    private final TicketStore ticketStore;
    private final EnvironmentStore environmentStore;
    private final GitLabClient gitLab;
    private final AiGatewayClient ai;
    private final UserConfigStore userConfigStore;
    private final TicketImageStore imageStore;
    private final OnesClient onesClient;
    private final TaskExecutor taskExecutor;
    private final ObjectMapper mapper = new ObjectMapper();

    public PreRepairService(PreRepairStore store, TicketStore ticketStore,
                            EnvironmentStore environmentStore, GitLabClient gitLab,
                            AiGatewayClient ai, UserConfigStore userConfigStore,
                            TicketImageStore imageStore, OnesClient onesClient,
                            TaskExecutor taskExecutor) {
        this.store = store;
        this.ticketStore = ticketStore;
        this.environmentStore = environmentStore;
        this.gitLab = gitLab;
        this.ai = ai;
        this.userConfigStore = userConfigStore;
        this.imageStore = imageStore;
        this.onesClient = onesClient;
        this.taskExecutor = taskExecutor;
    }

    /** 自动批量幂等过滤：剔除已有预修复单记录的工单（全量重跑不重复生成） */
    public List<String> filterPending(List<String> ticketUuids) {
        List<String> result = new ArrayList<>();
        for (String uuid : ticketUuids) {
            if (!store.hasByTicket(uuid)) {
                result.add(uuid);
            }
        }
        return result;
    }

    /**
     * 自动批量场景（issue 19，同步完成后调用）：同步执行单条生成（建记录 + run）。
     * run 内部已兜底所有异常（落 failed），单条失败不影响调用方继续处理下一张。
     * 幂等由调用方负责（{@link #filterPending} 先行剔除已有记录的工单）。
     */
    public long generateOne(TaskExecutor.TaskContext ctx, String user, String ticketUuid) {
        Map<String, Object> ticket = ticketStore.findByUuid(ticketUuid);
        if (ticket == null) {
            log.warn("预修复单自动生成：工单不存在或尚未同步，跳过：{}", ticketUuid);
            return -1;
        }
        Integer number = ticket.get("number") == null ? null : ((Number) ticket.get("number")).intValue();
        long id = store.insert(ticketUuid, number, user);
        run(ctx, user, id, null);
        return id;
    }

    /**
     * 手动触发（issue 18 页面调用）：创建 pending 记录并提交后台任务，返回预修复单 id。
     * @param pasteCommits 非 null/非空时走 paste 降级模式（用户手动粘贴的 commit 列表）
     */
    public long start(String user, String ticketUuid, String baseBranch, String pasteCommits) {
        failStalePending();
        Map<String, Object> ticket = ticketStore.findByUuid(ticketUuid);
        if (ticket == null) {
            throw new IllegalArgumentException("工单不存在或尚未同步：" + ticketUuid);
        }
        Integer number = ticket.get("number") == null ? null : ((Number) ticket.get("number")).intValue();
        long id = store.insert(ticketUuid, number, user);
        if (pasteCommits != null && !pasteCommits.trim().isEmpty()) {
            store.savePasteCommits(id, pasteCommits.trim());
        }
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        params.put("pre_repair_id", id);
        params.put("ticket_number", number);
        taskExecutor.submit("pre_repair", params, user, ctx -> run(ctx, user, id, baseBranch));
        return id;
    }

    /**
     * 孤儿 pending 兜底：start() 在插入记录后、任务行创建前被数据库锁超时打断时（生产实发），
     * 记录永远停在 pending、页面一直转圈。生成实际不会超过 30 分钟，超龄 pending 一律标 failed。
     * 列表展示与再次发起时都会触发清理。
     */
    public void failStalePending() {
        int n = store.failStalePending(System.currentTimeMillis() - PENDING_STALE_MS,
                "任务创建中断（数据库锁竞争超时），请重新生成");
        if (n > 0) {
            log.warn("已清理 {} 条超时 pending 的预修复单记录", n);
        }
    }

    /**
     * 生成任务体（TaskExecutor 串行调度）。任何失败落 failed（错误信息入库，页面可见）；
     * GitLab 未配置/不可达单独给出「改用粘贴模式」的指引。
     *
     * @param baseBranch 对比基准分支；空/null 用 {@link #DEFAULT_BASE_BRANCH}
     */
    public void run(TaskExecutor.TaskContext ctx, String user, long id, String baseBranch) {
        PreRepair pr = store.findById(id);
        Map<String, Object> ticket = ticketStore.findByUuid(pr.getTicketUuid());
        if (ticket == null) {
            store.markFailed(id, "工单不存在或尚未同步：" + pr.getTicketUuid());
            return;
        }
        boolean paste = pr.getPasteCommits() != null && !pr.getPasteCommits().trim().isEmpty();
        String base = baseBranch == null || baseBranch.trim().isEmpty()
                ? DEFAULT_BASE_BRANCH : baseBranch.trim();
        store.markRunning(id, paste ? "paste" : "api", base);
        try {
            ctx.progress(10, "收集工单信息与环境数据");
            StringBuilder corpus = new StringBuilder(buildTicketText(ticket));
            if (paste) {
                corpus.append("\n\n【代码分支对比（手动粘贴 commit 列表，客户分支相对基准分支 ")
                        .append(base).append(" 缺失的提交）】\n")
                        .append(pr.getPasteCommits());
            } else {
                corpus.append(buildCompareText(ctx, ticket, base));
                // 两遍式（issue 26）：REPOWIKI 定位 → GitLab 文件 API 定点拉源码进语料（失败逐项降级）
                appendLocatedCode(user, ticket, corpus);
            }

            ctx.progress(60, "调用 AI 生成预修复单");
            List<AiGatewayClient.AiImage> images =
                    loadDescriptionImages(user, pr.getTicketUuid(), ticket);
            // 生成调用同样套摘要模型覆盖：密集语料下 glm 系主模型易思考失控（正文为空），
            // 与空正文守卫的提示保持一致——用户配置摘要模型后重试须真实生效
            String md = ai.chat(user, SYSTEM_PROMPT, corpus.toString(), images, CHAT_MAX_TOKENS,
                    extraBodyFor(user));
            if (md == null || md.trim().isEmpty()) {
                // 思考失控（输出 token 全耗在思考上，正文为空）不应标 done 留空正文，明确提示换模型
                store.markFailed(id, "AI 返回空正文（疑似模型思考失控）。"
                        + "请到「个人中心 → 工单助手配置」把摘要模型设为 doubao-seed-2.1-lite 后重试，或更换主模型");
                return;
            }
            store.markDone(id, md);
            ctx.progress(100, "完成");
            log.info("预修复单生成完成：id={} 工单#{} 模式={} 图片={} 张",
                    id, ticket.get("number"), paste ? "paste" : "api", images.size());
        } catch (GitLabClient.GitLabNotConfiguredException e) {
            store.markFailed(id, e.getMessage() + "（GitLab 不可用时可在触发时改用「手动粘贴 commit」模式）");
        } catch (Exception e) {
            log.warn("预修复单生成失败：id={}：{}", id, e.getMessage());
            store.markFailed(id, e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    // ---- 语料构建 ----

    /** 工单语料：编号/标题/客户/产品线/状态/描述/评论（同经验提炼的口径，截断更长） */
    private String buildTicketText(Map<String, Object> t) {
        StringBuilder sb = new StringBuilder("【工单】#").append(t.get("number"))
                .append(' ').append(t.get("name")).append('\n');
        String products = ticketStore.products(String.valueOf(t.get("uuid")));
        sb.append("【客户】").append(orDash(t.get("customer_name")))
                .append("【产品线】").append(orDash(products))
                .append("【状态】").append(orDash(t.get("status_name"))).append('\n');
        String desc = t.get("description_text") == null ? "" : String.valueOf(t.get("description_text"));
        desc = desc.replaceAll("\\s+", " ").trim();
        if (desc.length() > DESC_MAX) {
            desc = desc.substring(0, DESC_MAX) + "…";
        }
        sb.append("【描述】").append(desc.isEmpty() ? "（无文字）" : desc).append('\n');
        List<Map<String, Object>> comments = ticketStore.comments(String.valueOf(t.get("uuid")));
        if (comments.isEmpty()) {
            sb.append("【评论】（无）");
        } else {
            sb.append("【评论记录】\n");
            for (Map<String, Object> c : comments) {
                String text = c.get("text") == null ? "" : String.valueOf(c.get("text"));
                text = text.replaceAll("\\s+", " ").trim();
                if (text.length() > COMMENT_MAX) {
                    text = text.substring(0, COMMENT_MAX) + "…";
                }
                sb.append("- ").append(orDash(c.get("from_name"))).append("：").append(text).append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * 分支对比语料（api 模式）：客户环境各环境块 code 分支 vs 基准分支的缺失 commit。
     * 客户无环境数据或 project 未匹配到仓库时在语料中说明（AI 照常输出其余部分）。
     */
    private String buildCompareText(TaskExecutor.TaskContext ctx, Map<String, Object> t, String base) {
        StringBuilder sb = new StringBuilder("\n【代码分支对比】（客户分支相对基准分支 ").append(base)
                .append(" 缺失的提交，即该客户环境尚未合入的修复）\n");
        String ticketNumber = String.valueOf(t.get("number"));
        String customer = orDash(t.get("customer_name"));
        Environment env = findEnvironment(customer);
        if (env == null) {
            sb.append("未找到客户「").append(customer)
                    .append("」的环境数据，无法做分支对比，请仅基于工单信息与排查常识输出。\n");
            return sb.toString();
        }

        String[] blockKeys = {"test", "validation", "prod"};
        String[] blockNames = {"测试环境", "验证环境", "生产环境"};
        boolean anyCode = false;
        for (int i = 0; i < blockKeys.length; i++) {
            EnvBlock block = env.getEnvironments() == null ? null : env.getEnvironments().get(blockKeys[i]);
            if (block == null || block.getCode() == null || block.getCode().isEmpty()) {
                continue;
            }
            anyCode = true;
            for (CodeEntry ce : block.getCode()) {
                sb.append(resolveAndCompare(ctx, ticketNumber, blockNames[i], ce, base));
            }
            sb.append(blockText(blockNames[i], block));
        }
        if (!anyCode) {
            sb.append("该客户的环境数据未填写代码分支信息，无法做分支对比。\n");
        }
        return sb.toString();
    }

    /** 单个 project 的仓库解析 + 对比；返回该段语料（含跳过说明） */
    private String resolveAndCompare(TaskExecutor.TaskContext ctx, String ticketNumber,
                                     String blockName, CodeEntry ce, String base) {
        StringBuilder sb = new StringBuilder();
        String project = ce.getProject() == null ? "" : ce.getProject().trim();
        Optional<GitLabProject> repo;
        try {
            repo = gitLab.resolveProject(project);
        } catch (GitLabClient.GitLabNotConfiguredException e) {
            throw e; // 配置类问题直接上抛，任务落 failed 并提示降级
        } catch (Exception e) {
            sb.append("- ").append(blockName).append(" project ").append(project)
                    .append("：GitLab 查询失败（").append(e.getMessage()).append("），跳过\n");
            return sb.toString();
        }
        if (!repo.isPresent()) {
            sb.append("- ").append(blockName).append(" project ").append(project)
                    .append("：未匹配到 GitLab 仓库，已跳过（可在全局配置中维护仓库映射）\n");
            return sb.toString();
        }

        GitCompare cmp;
        try {
            cmp = gitLab.compare(String.valueOf(repo.get().getId()), ce.getBranch(), base);
        } catch (Exception e) {
            sb.append("- ").append(blockName).append(" project ").append(project).append("（")
                    .append(repo.get().getPathWithNamespace()).append("）：分支对比失败（")
                    .append(e.getMessage()).append("），跳过\n");
            return sb.toString();
        }

        List<GitCommit> commits = cmp.getCommits();
        sb.append("- ").append(blockName).append(" project ").append(project).append("（")
                .append(repo.get().getPathWithNamespace()).append("）客户分支 ")
                .append(ce.getBranch()).append("：缺失 ").append(commits.size()).append(" 个提交\n");
        int limit = Math.min(commits.size(), MAX_COMMITS_PER_PROJECT);
        for (int i = 0; i < limit; i++) {
            GitCommit c = commits.get(i);
            boolean related = c.getTitle() != null && c.getTitle().contains("#" + ticketNumber);
            sb.append("  ").append(related ? "★" : "-").append(' ')
                    .append(c.getShortId()).append(' ').append(c.getTitle())
                    .append("（").append(orDash(c.getAuthorName())).append(' ')
                    .append(orDash(c.getCreatedAt())).append("）\n");
        }
        if (commits.size() > limit) {
            sb.append("  （其余 ").append(commits.size() - limit)
                    .append(" 条略，以标题含本工单号者优先）\n");
        }
        appendRelatedDiffFiles(sb, repo.get(), commits, ticketNumber);
        ctx.progress(30, "分支对比：" + project);
        return sb.toString();
    }

    /** ★commit（标题含工单号）追加变更文件清单，AI 判断修复涉及哪些模块（失败跳过不阻断） */
    private void appendRelatedDiffFiles(StringBuilder sb, GitLabProject repo,
                                        List<GitCommit> commits, String ticketNumber) {
        int fetched = 0;
        for (GitCommit c : commits) {
            if (fetched >= RELATED_DIFF_MAX) {
                break;
            }
            if (c.getTitle() == null || !c.getTitle().contains("#" + ticketNumber)) {
                continue;
            }
            fetched++;
            try {
                List<GitFileDiff> diffs = gitLab.commitDiff(String.valueOf(repo.getId()), c.getSha());
                sb.append("  ★commit ").append(c.getShortId()).append(" 变更文件：");
                int n = 0;
                for (GitFileDiff d : diffs) {
                    if (n >= 20) {
                        break;
                    }
                    sb.append(d.getNewPath()).append(' ');
                    n++;
                }
                sb.append('\n');
            } catch (Exception e) {
                sb.append("  ★commit ").append(c.getShortId())
                        .append(" 变更文件拉取失败（").append(e.getMessage()).append("）\n");
            }
        }
    }

    /** 环境块排查信息语料：到达路径/服务器/管理员账号/备注（排查步骤的依据，不含明文密码） */
    private String blockText(String blockName, EnvBlock block) {
        StringBuilder sb = new StringBuilder("  【").append(blockName).append("排查信息】\n");
        if (block.getAccess() != null) {
            for (AccessEntry a : block.getAccess()) {
                sb.append("  - 到达路径：").append(orDash(a.getMethod())).append(" → ")
                        .append(orDash(a.getTarget()))
                        .append(a.getVia() == null || a.getVia().isEmpty() ? "" : "（" + a.getVia() + "）")
                        .append(a.getAccount() == null ? "" : "，账号 " + orDash(a.getAccount().getUser()))
                        .append('\n');
            }
        }
        if (block.getClients() != null) {
            for (ClientInfo c : block.getClients()) {
                sb.append("  - 服务器：").append(orDash(c.getName())).append(' ')
                        .append(orDash(c.getIp()))
                        .append(c.getAccount() == null ? "" : "，账号 " + orDash(c.getAccount().getUser()))
                        .append('\n');
            }
        }
        AdminAccount admin = block.getAdminAccount();
        if (admin != null) {
            sb.append("  - 系统管理员账号：").append(orDash(admin.getUser())).append("（密码见环境数据）\n");
        }
        if (block.getQuirks() != null && !block.getQuirks().isEmpty()) {
            sb.append("  - 备注：").append(block.getQuirks()).append('\n');
        }
        return sb.toString();
    }

    /**
     * 两遍式第二准备（issue 26）：读内置 REPOWIKI.md（classpath，MDZY 平台架构文档）→ AI 定位相关源码文件 →
     * GitLab 文件 API 按客户分支拉取真实代码进语料。全程文件级 API、内存短暂持有不落盘。
     * 任一环节失败逐项跳过（无 wiki/解析失败/文件 404），不阻断主流程。
     */
    private void appendLocatedCode(String user, Map<String, Object> ticket, StringBuilder corpus) {
        // REPOWIKI 为平台级架构文档（随应用打包，不从客户仓库读取）；缺失则整体跳过定位
        String wiki = loadRepoWiki();
        if (wiki == null || wiki.trim().isEmpty()) {
            return;
        }
        Environment env = findEnvironment(orDash(ticket.get("customer_name")));
        if (env == null || env.getEnvironments() == null) {
            return;
        }
        // 去重收集已解析仓库及其客户分支（与 buildCompareText 同一来源）
        LinkedHashMap<GitLabProject, String> repos = new LinkedHashMap<>();
        for (String key : new String[]{"test", "validation", "prod"}) {
            EnvBlock block = env.getEnvironments().get(key);
            if (block == null || block.getCode() == null) {
                continue;
            }
            for (CodeEntry ce : block.getCode()) {
                try {
                    Optional<GitLabProject> repo = gitLab.resolveProject(ce.getProject());
                    if (repo.isPresent() && ce.getBranch() != null && !ce.getBranch().trim().isEmpty()) {
                        repos.putIfAbsent(repo.get(), ce.getBranch().trim());
                    }
                } catch (Exception e) {
                    // resolveProject 失败在 compare 阶段已标注，这里静默跳过
                }
            }
        }
        // 第一遍定位一次即可（REPOWIKI 是平台级文档，与仓库数量无关）
        List<String> paths = locateFiles(user, corpus.toString(), wiki);
        StringBuilder located = new StringBuilder();
        int total = 0;
        for (Map.Entry<GitLabProject, String> e : repos.entrySet()) {
            if (total >= LOCATE_MAX_FILES) {
                break;
            }
            String branch = e.getValue();
            String repoId = String.valueOf(e.getKey().getId());
            for (String path : paths) {
                if (total >= LOCATE_MAX_FILES) {
                    break;
                }
                try {
                    String content = gitLab.fetchFileRaw(repoId, stripRepoPrefix(e.getKey(), path), branch);
                    if (content == null) {
                        located.append("- 【文件：").append(path).append("】拉取失败：文件不存在\n");
                        continue;
                    }
                    located.append("【文件：").append(path).append("】\n")
                            .append(truncateLines(content, FILE_MAX_LINES)).append('\n');
                    total++;
                } catch (Exception ex) {
                    located.append("- 【文件：").append(path).append("】拉取失败：")
                            .append(ex.getMessage()).append('\n');
                }
            }
        }
        if (located.length() > 0) {
            corpus.append("\n\n【定点代码阅读】（经 REPOWIKI 定位后从客户分支拉取的源码，供结合分析）\n")
                    .append(located);
        }
    }

    /**
     * REPOWIKI 里 Related Source Files 的路径相对 GitLab group（以仓库名为首段），
     * 仓库内取文件需去掉该首段；模型漏改时此处确定性兜底。
     */
    private String stripRepoPrefix(GitLabProject repo, String path) {
        String ns = repo.getPathWithNamespace();
        if (ns != null && ns.lastIndexOf('/') >= 0) {
            String prefix = ns.substring(ns.lastIndexOf('/') + 1) + "/";
            if (path.startsWith(prefix)) {
                return path.substring(prefix.length());
            }
        }
        return path;
    }

    /**
     * 读取内置 REPOWIKI.md 架构文档（classpath 资源，随 jar 打包）；
     * 资源缺失或读取失败返回 null（定位降级）。包级可见便于测试注入。
     */
    String loadRepoWiki() {
        try (java.io.InputStream in = PreRepairService.class.getResourceAsStream("/REPOWIKI.md")) {
            if (in == null) {
                return null;
            }
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            byte[] tmp = new byte[8192];
            int n;
            while ((n = in.read(tmp)) > 0) {
                buf.write(tmp, 0, n);
            }
            return new String(buf.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /** 第一遍定位：语料 + REPOWIKI → 摘要模型（ai_summary_model，空回落主模型）输出文件清单 JSON；解析失败重试后降级（返回空） */
    private List<String> locateFiles(String user, String corpusSoFar, String wiki) {
        String text = "【语料】\n" + corpusSoFar
                + "\n\n【REPOWIKI 架构文档】（超长截断）\n" + truncateLines(wiki, WIKI_MAX_LINES);
        for (int attempt = 0; attempt <= LOCATE_RETRY_MAX; attempt++) {
            try {
                String out = ai.chat(user, LOCATE_PROMPT, text,
                        Collections.emptyList(), CHAT_MAX_TOKENS, extraBodyFor(user));
                return parseLocateJson(out); // 合法 JSON（含空 files）直接返回
            } catch (Exception e) {
                log.warn("预修复单定位解析失败（第 {} 次）：{}", attempt + 1, e.getMessage());
            }
        }
        return Collections.emptyList(); // 降级：跳过定点读代码，按单遍模式继续
    }

    /** 定位输出解析：容忍 markdown 代码块包裹；无 JSON 抛异常触发重试，files 空视为合法（无相关文件） */
    private List<String> parseLocateJson(String out) throws Exception {
        String s = out == null ? "" : out.trim();
        int l = s.indexOf('{');
        int r = s.lastIndexOf('}');
        if (l < 0 || r <= l) {
            throw new IllegalArgumentException("输出不含 JSON 对象");
        }
        JsonNode root = mapper.readTree(s.substring(l, r + 1));
        List<String> files = new ArrayList<>();
        for (JsonNode n : root.path("files")) {
            String p = n.asText("").trim();
            if (!p.isEmpty()) {
                files.add(p);
            }
        }
        return files;
    }

    /** 摘要模型覆盖请求体（与 TicketReportService.extraBodyFor 同款）：ai_summary_model 空则不覆盖 */
    private Map<String, Object> extraBodyFor(String user) {
        String m = userConfigStore.get(user).getAiSummaryModel();
        return (m == null || m.trim().isEmpty()) ? Collections.<String, Object>emptyMap()
                : Collections.<String, Object>singletonMap("model", m.trim());
    }

    /** 按行数截断（定点读代码/REPOWIKI 的体积保护） */
    private static String truncateLines(String s, int maxLines) {
        if (s == null) {
            return "";
        }
        String[] lines = s.split("\n", -1);
        if (lines.length <= maxLines) {
            return s;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < maxLines; i++) {
            sb.append(lines[i]).append('\n');
        }
        sb.append("（已截断，原文共 ").append(lines.length).append(" 行）");
        return sb.toString();
    }

    /**
     * 客户主线分支（列表展示用）：各环境块 code 分支去重拼接（测试→验证→生产顺序）。
     * 无环境数据或未填代码分支返回 null。
     */
    public String mainBranches(String customer) {
        Environment env = findEnvironment(customer);
        if (env == null || env.getEnvironments() == null) {
            return null;
        }
        LinkedHashSet<String> branches = new LinkedHashSet<>();
        for (String key : new String[]{"test", "validation", "prod"}) {
            EnvBlock block = env.getEnvironments().get(key);
            if (block == null || block.getCode() == null) {
                continue;
            }
            for (CodeEntry ce : block.getCode()) {
                if (ce.getBranch() != null && !ce.getBranch().trim().isEmpty()) {
                    branches.add(ce.getBranch().trim());
                }
            }
        }
        return branches.isEmpty() ? null : String.join(" / ", branches);
    }

    /** 按客户名找环境数据：主键精确匹配 → 别名包含匹配；找不到返回 null */
    private Environment findEnvironment(String customer) {
        if (customer == null || customer.isEmpty() || "-".equals(customer)) {
            return null;
        }
        for (Environment env : environmentStore.list()) {
            if (customer.equals(env.getName())) {
                return env;
            }
        }
        for (Environment env : environmentStore.list()) {
            if (env.getAlias() != null && env.getAlias().contains(customer)) {
                return env;
            }
        }
        return null;
    }

    // ---- 纯图工单多模态 ----

    /**
     * 纯图工单（描述只有 [image] 占位或空白）时拉取描述截图做多模态；
     * 截图下载/附件列表失败均降级为无图继续（单张失败跳过），不阻断生成。
     */
    private List<AiGatewayClient.AiImage> loadDescriptionImages(String user, String ticketUuid,
                                                                Map<String, Object> ticket) {
        String desc = ticket.get("description_text") == null
                ? "" : String.valueOf(ticket.get("description_text")).trim();
        // 纯图判定只针对「有 [image] 占位且无文字」的描述；纯空描述直接跳过（不是纯图工单），
        // 否则会对没有图的工单白白请求 ONES 附件接口
        if (desc.isEmpty() || !desc.replaceAll("\\[image\\]", "").replaceAll("\\s+", "").isEmpty()) {
            return Collections.emptyList();
        }
        String cookie = userConfigStore.get(user).getOnesCookie();
        if (cookie == null || cookie.trim().isEmpty()) {
            log.warn("纯图工单但触发者未配置 ONES Cookie，跳过图片分析：{}", ticketUuid);
            return Collections.emptyList();
        }
        try {
            List<OnesClient.OnesAttachment> atts = onesClient.fetchTaskAttachments(cookie, ticketUuid);
            List<OnesClient.OnesAttachment> images = new ArrayList<>();
            for (OnesClient.OnesAttachment a : atts) {
                if (isImageName(a.getName())) {
                    images.add(a);
                    if (images.size() >= MAX_IMAGES) {
                        break;
                    }
                }
            }
            List<AiGatewayClient.AiImage> result = new ArrayList<>();
            for (OnesClient.OnesAttachment a : images) {
                try {
                    byte[] bytes = imageStore.getImage(cookie, ticketUuid, a.getUuid());
                    result.add(new AiGatewayClient.AiImage(mediaTypeOf(a.getName()),
                            Base64.getEncoder().encodeToString(bytes)));
                } catch (Exception e) {
                    log.warn("工单截图下载失败，跳过：{} {}：{}", ticketUuid, a.getUuid(), e.getMessage());
                }
            }
            return result;
        } catch (Exception e) {
            log.warn("工单附件列表获取失败，跳过图片分析：{}：{}", ticketUuid, e.getMessage());
            return Collections.emptyList();
        }
    }

    private static boolean isImageName(String name) {
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".gif") || lower.endsWith(".webp") || lower.endsWith(".bmp");
    }

    private static String mediaTypeOf(String name) {
        if (name == null) {
            return "image/png";
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".gif")) {
            return "image/gif";
        }
        if (lower.endsWith(".webp")) {
            return "image/webp";
        }
        return "image/png";
    }

    private static String orDash(Object o) {
        return o == null || String.valueOf(o).trim().isEmpty() ? "-" : String.valueOf(o);
    }
}
