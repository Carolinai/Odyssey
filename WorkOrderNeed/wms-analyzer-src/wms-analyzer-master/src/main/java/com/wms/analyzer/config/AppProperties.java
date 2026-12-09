package com.wms.analyzer.config;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 平台全部可调参数，对应 application.yml 中的 {@code app.*}。
 */
@ConfigurationProperties(prefix = "app")
public class AppProperties {

    private String dataDir = "./data";
    private Security security = new Security();
    private Git git = new Git();
    private Workspace workspace = new Workspace();
    private Ai ai = new Ai();
    private Dsh dsh = new Dsh();
    private Attachment attachment = new Attachment();

    public static class Security {
        /** 同事首次登录需要的访问口令，留空表示不校验。 */
        private String accessCode = "";
        /** 加密存储 GitLab 凭据 / APIKey 的密钥。 */
        private String secret = "change-me";
        /** 管理员用户名，逗号分隔。 */
        private String admins = "admin";
        /** 管理员登录密码（admins 名单内的账号登录时必须匹配）。 */
        private String adminPassword = "syd123456";
        /** 新建用户时下发的初始密码，本人首次登录必须改掉。 */
        private String initialPassword = "123456";
        /** 单个账号每分钟最多发起几次分析；0 表示不限制。防批量套取代码。 */
        private int askRateLimit = 10;
        // 说明：「代码防套取」的总开关、代码额度、异常检测阈值与熔断时长不在配置里，
        // 存在库中（t_sys_config），由系统管理员在页面「代码防套取」上维护 —— 见 CodeGuardSettingsService。
        /** 启动时把 extraCaDir 里的证书加入信任链（不替换 JDK 默认信任库，只是追加）。 */
        private boolean trustExtraCa = true;
        /** 额外信任证书所在目录，默认是服务目录下的 certs/（打包时会自动放进去）。 */
        private String extraCaDir = "./certs";

        public String getAccessCode() {
            return accessCode;
        }

        public void setAccessCode(String accessCode) {
            this.accessCode = accessCode;
        }

        public String getSecret() {
            return secret;
        }

        public void setSecret(String secret) {
            this.secret = secret;
        }

        public String getAdmins() {
            return admins;
        }

        public void setAdmins(String admins) {
            this.admins = admins;
        }

        public String getAdminPassword() {
            return adminPassword;
        }

        public void setAdminPassword(String adminPassword) {
            this.adminPassword = adminPassword;
        }

        public String getInitialPassword() {
            return initialPassword;
        }

        public void setInitialPassword(String initialPassword) {
            this.initialPassword = initialPassword;
        }

        public int getAskRateLimit() {
            return askRateLimit;
        }

        public void setAskRateLimit(int askRateLimit) {
            this.askRateLimit = askRateLimit;
        }

        public boolean isTrustExtraCa() {
            return trustExtraCa;
        }

        public void setTrustExtraCa(boolean trustExtraCa) {
            this.trustExtraCa = trustExtraCa;
        }

        public String getExtraCaDir() {
            return extraCaDir;
        }

        public void setExtraCaDir(String extraCaDir) {
            this.extraCaDir = extraCaDir;
        }
    }

    public static class Git {
        /** 所有项目统一使用的虚拟拉取账号。 */
        private String defaultUsername = "lihua";
        private int timeoutSeconds = 600;
        /**
         * 提问时的镜像保鲜期（秒）：同一个「仓库@分支」在窗口内不重复拉远端。
         *
         * <p>只影响提问这条自动同步路径；切分支、手动拉取这类显式动作永远强制拉新。
         */
        private int askSyncFreshnessSeconds = 60;

        public String getDefaultUsername() {
            return defaultUsername;
        }

        public void setDefaultUsername(String defaultUsername) {
            this.defaultUsername = defaultUsername;
        }

        public int getTimeoutSeconds() {
            return timeoutSeconds;
        }

        public int getAskSyncFreshnessSeconds() {
            return askSyncFreshnessSeconds;
        }

        public void setAskSyncFreshnessSeconds(int askSyncFreshnessSeconds) {
            this.askSyncFreshnessSeconds = askSyncFreshnessSeconds;
        }

        public void setTimeoutSeconds(int timeoutSeconds) {
            this.timeoutSeconds = timeoutSeconds;
        }
    }

    public static class Workspace {
        private int ttlDays = 7;
        /** 单个项目共享空间的磁盘配额（MB），超出后拒绝新的同步。 */
        private long projectQuotaMb = 4096L;
        private long totalQuotaMb = 40960L;
        private int maxCount = 60;
        private String cleanupCron = "0 10 3 * * ?";

        public int getTtlDays() {
            return ttlDays;
        }

        public void setTtlDays(int ttlDays) {
            this.ttlDays = ttlDays;
        }

        public long getProjectQuotaMb() {
            return projectQuotaMb;
        }

        public void setProjectQuotaMb(long projectQuotaMb) {
            this.projectQuotaMb = projectQuotaMb;
        }

        public long getTotalQuotaMb() {
            return totalQuotaMb;
        }

        public void setTotalQuotaMb(long totalQuotaMb) {
            this.totalQuotaMb = totalQuotaMb;
        }

        public int getMaxCount() {
            return maxCount;
        }

        public void setMaxCount(int maxCount) {
            this.maxCount = maxCount;
        }

        public String getCleanupCron() {
            return cleanupCron;
        }

        public void setCleanupCron(String cleanupCron) {
            this.cleanupCron = cleanupCron;
        }
    }

    public static class Ai {
        /**
         * 卡死兜底：一次提问最长跑多久（秒）。
         *
         * <p><b>本分支没有检索预算</b>：查几轮、查多久由模型自己判断（内核本来就没有轮数上限），
         * 所以"到点强制收口"那套判断已经拿掉了。留这一条不是产品判断，而是"卡死兜底" ——
         * 内核或上游网关卡住时总得有人把这一轮掐掉，否则这次提问、以及它占着的那个内核会话，
         * 会一直挂在那儿没人收。
         *
         * <p>到点后的行为与原来的预算到点一样：不再给工具、用已经读到的证据收口，并挂出「继续查」，
         * 点一下再给 {@link #continueTimeoutSeconds} 秒（本分支续的是时间，不是轮数）。
         */
        private int safetyTimeoutSeconds = 7200;
        /** 单次工具返回的字符预算；0 = 不限制。读取侧不设安全上限，这里只是上下文窗口的护栏。 */
        private int maxToolOutputChars = 40000;
        private int maxLogChars = 120000;
        private int historyRounds = 6;
        /**
         * 上下文瘦身高水位：重发给模型的历史工具结果保留多少字符原文，更早的压成一行占位。
         *
         * <p>每轮都要把之前的工具结果整份重发，读得越多第 N 轮越慢。这个预算把"工具结果"这块
         * 上下文封顶，同时最近的几条仍然原文可见。0 = 不瘦身。
         *
         * <p>超了才压、一次压到 60%（见 AnalysisService 的滞回逻辑）：改动历史会让上游的
         * 前缀缓存失效，所以宁可压狠一点、也要少压几次。取小一点每轮更快，代价是偶尔重读文件
         * —— 重读一次只要几毫秒，比多花一轮模型时间便宜得多。
         *
         * <p>注意与 {@code application.yml} 保持一致：随包发出的 yml 里这两个值是 40000 / 120000，
         * 这里只是"yml 没写时的兜底"，两边不一致会让"最小配置部署"的行为跟仓库里跑的不一样。
         */
        private int historyToolChars = 120000;
        /**
         * 点一次「继续查」再给多少秒。
         *
         * <p>到点后不是强制收口，而是"到此暂停"：用户看着答案觉得还差得远，就点一下续查，
         * 平台按这里加一份时间重跑同一个问题（已经读到的结论作为历史带过去）。
         */
        private int continueTimeoutSeconds = 3600;
        /**
         * 一条问题链最多续查几次。
         *
         * <p>续查是"人点一下才给"，所以上限防的是手滑连点，不是防模型跑飞；真要无限查下去，
         * 那是产品决策而不是配置项。超了这个次数按钮会变灰。
         */
        private int maxContinues = 5;
        /**
         * 页面连接断了之后，还给这次分析留多少秒把答案跑完（秒）。
         *
         * <p>断线以前是**立刻**中止（"答案没人看就别再查了"），代价是：网络抖一下、用户刷新一次，
         * 已经查了几分钟的这一轮就白跑，会话里连痕迹都没有。留一段宽限期更划算 ——
         * 断线后只是不再往那条连接写（{@code SseSession.send} 会静默丢掉），
         * 模型与工具照常跑，跑完的答案照常落库，用户重新打开会话就能看到。
         *
         * <p>取值：{@code 0} = 关掉宽限（恢复"断线即中止"的老行为）；正数 = 宽限这么多秒；
         * 负数 = 不因断线中止，一直跑到本轮预算用完（到点仍按"暂停 + 继续查"收口）。
         * 注意它**不延长**任何预算：SSE 兜底超时、卡死兜底、看门线程的到点判定都照旧。
         */
        private int disconnectGraceSeconds = 60;
        /**
         * 内核反问用户之后，最多等多久（秒）。
         *
         * <p>这一条是**独立于**卡死兜底的时限：反问期间内核那边挂着等答复，平台这侧没有工具在跑，
         * 所以"卡死兜底"那套（按工具调用准入判到点）根本不会触发 —— 实测过一次没人回答的反问
         * 把一轮提问干等了 32 分钟，直到页面那侧连接断开、宽限期过完才被看门线程中止，白占一个内核会话。
         *
         * <p>到点不是失败：把"别再查了"当成答复还给内核（{@code DshAskContext.unanswered}），
         * 模型据此用已经读到的证据收口，答案照常落库、照常挂「继续查」。
         * {@code 0} = 不等（挂上就按未作答答复）；负数 = 不设时限（回到"干等到有人来收口"的老行为）。
         */
        private int answerWaitSeconds = 600;
        /**
         * 一次提问的问题正文上限（字符）。
         *
         * <p>提问框里可以贴日志，但**不该整份贴**：内核那边一次请求的上下文窗口是 100 万 token 左右，
         * 曾经有人把 6.5 MB（651 万字符）的日志整份贴进来 —— 内核当场以
         * {@code Input exceeds the context limit (1048568 tokens)} 拒绝，这一轮白跑；更糟的是
         * 失败记录回写会话时又超了列宽，连"这次没有结论"都没留下。
         *
         * <p>两道用法共用这一个数：{@code AskController} 在受理时按它**拒收**（超出直接 400，
         * 提示改成附件上传），{@code AnalysisService.buildUserMessage} 按它**截断**落库内容（兜底，
         * 免得任何路径又塞一条超长消息进消息表）。
         */
        private int maxQuestionChars = 200000;

        public int getSafetyTimeoutSeconds() {
            return safetyTimeoutSeconds;
        }

        public void setSafetyTimeoutSeconds(int safetyTimeoutSeconds) {
            this.safetyTimeoutSeconds = safetyTimeoutSeconds;
        }

        public int getContinueTimeoutSeconds() {
            return continueTimeoutSeconds;
        }

        public void setContinueTimeoutSeconds(int continueTimeoutSeconds) {
            this.continueTimeoutSeconds = continueTimeoutSeconds;
        }

        public int getMaxContinues() {
            return maxContinues;
        }

        public void setMaxContinues(int maxContinues) {
            this.maxContinues = maxContinues;
        }

        public int getDisconnectGraceSeconds() {
            return disconnectGraceSeconds;
        }

        public void setDisconnectGraceSeconds(int disconnectGraceSeconds) {
            this.disconnectGraceSeconds = disconnectGraceSeconds;
        }

        public int getAnswerWaitSeconds() {
            return answerWaitSeconds;
        }

        public void setAnswerWaitSeconds(int answerWaitSeconds) {
            this.answerWaitSeconds = answerWaitSeconds;
        }

        public int getMaxQuestionChars() {
            return maxQuestionChars;
        }

        public void setMaxQuestionChars(int maxQuestionChars) {
            this.maxQuestionChars = maxQuestionChars;
        }

        /**
         * 续查次数以配置为准夹一道。
         *
         * <p>客户端传上来的数字只代表"用户点了几下"，能加多少由 {@code max-continues} 说了算。
         */
        public int clampResumes(int resumeCount) {
            return Math.max(0, Math.min(resumeCount, maxContinues));
        }

        /**
         * 一次提问实际能用的总时长（秒）= 卡死兜底 + 续查叠加。
         *
         * <p>算式收在这里是因为它有**两个**消费方：提问侧按它给内核那一轮设超时、SSE 那条连接按它
         * 设兜底超时（{@code AskController}）。两边各算一遍的话，续查那次会在跑完之前先被连接超时打断。
         *
         * <p>本分支没有"按思考级别给预算"这件事：这里唯一的时长就是 {@link #safetyTimeoutSeconds}。
         */
        public int totalTimeoutSeconds(int resumeCount) {
            return safetyTimeoutSeconds + clampResumes(resumeCount) * continueTimeoutSeconds;
        }

        public int getMaxToolOutputChars() {
            return maxToolOutputChars;
        }

        public void setMaxToolOutputChars(int maxToolOutputChars) {
            this.maxToolOutputChars = maxToolOutputChars;
        }

        public int getMaxLogChars() {
            return maxLogChars;
        }

        public void setMaxLogChars(int maxLogChars) {
            this.maxLogChars = maxLogChars;
        }

        public int getHistoryRounds() {
            return historyRounds;
        }

        public void setHistoryRounds(int historyRounds) {
            this.historyRounds = historyRounds;
        }

        public int getHistoryToolChars() {
            return historyToolChars;
        }

        public void setHistoryToolChars(int historyToolChars) {
            this.historyToolChars = historyToolChars;
        }
    }

    /**
     * DeepSeek Harness 内核的参数。
     *
     * <p>DSH 是 Node 写的，只能作为子进程运行：本服务起一个 {@code dsh --profile acp} 进程，
     * 用换行分帧的 JSON-RPC 2.0 经它的 stdin/stdout 驱动它，再把 8 个只读工具经 MCP 回授回去。
     * 这正是"把 harness 的 AI 分析内核装进 wms-analyzer"的落地形态，取舍见
     * {@code docs/adr/0006-dsh-agent-kernel.md}。
     */
    public static class Dsh {
        /** Node 可执行文件；留空表示直接用进程 PATH 里的 node。 */
        private String nodePath = "node";
        /**
         * dsh CLI 的入口脚本 {@code lib/bin.js} 的绝对路径（或任意能启动它的包装脚本）。
         *
         * <p>典型取值：装了 DSH Desktop 的机器上是
         * {@code <安装目录>\resources\app.asar.unpacked\node_modules\@deepseek-ai\dsh\lib\bin.js}；
         * 独立安装则在 npm/pnpm 装出 dsh 包的那个 {@code node_modules\@deepseek-ai\dsh\lib\bin.js}。
         * 必填 —— 没有它就起不了内核，第一次提问时会报错。
         */
        private String entry = "";
        /**
         * DSH_HOME（DSH 的数据根：profiles / sessions / storages 都在它下面）。
         *
         * <p>留空表示继承本服务进程的环境变量；两者都没有时 DSH 会退回 {@code ~/.dsh}。
         */
        private String home = "";
        /** 启动哪个 profile；随附的 {@code acp} 就是"仅自动化"的 ACP 服务器。 */
        private String profile = "acp";
        /**
         * 只读覆盖层（{@code --patch} 指向的 yml，最高优先级的一层补丁）。
         *
         * <p>它的作用是把这个内核里所有会写文件、会执行命令、会上网的工具行 disable 掉，
         * 使模型能看到的工具只剩经 MCP 回授的 8 个只读工具。相对路径按服务的工作目录解析。
         */
        private String overlay = "./dsh/dsh-readonly.patch.yml";
        /**
         * 内核进程的工作目录，默认 {@code ./data/dsh}（不存在会建）。
         *
         * <p>刻意不放在源码目录：内核会从自己的工作目录里找 {@code .dsh} 配置与会话数据，
         * 让它的 cwd 落在我们自己的数据目录里，既避免误读仓库里的配置，也让它和运行期状态待在一起
         * （{@code ./data/} 删掉等于恢复出厂设置，这条口径对内核对内核一样成立）。
         */
        private String workingDir = "./data/dsh";
        /**
         * 内核回调本服务的基址，必须是绝对 URL。
         *
         * <p>留空表示按 {@code server.port} 自动推断成 {@code http://127.0.0.1:<port>}。
         * 只在本机回环上通信，不要配成对外地址。
         *
         * <p>两个回调端点共用它：MCP 工具端点（{@code /mcp/ask/{token}}）与反问端点
         * （{@code /kernel/ask}，见 docs/adr/0007-ask-user-over-acp.md）。
         * 名字里带 mcp 是历史原因（先有工具端点），改配置项名字会打断现有部署，所以留着。
         */
        private String mcpBaseUrl = "";
        /** 等内核就绪（能应答 initialize）的上限秒数；首次启动要加载整棵插件树，别配太小。 */
        private int startupTimeoutSeconds = 90;
        /** 等一次 agent 轮次结束的额外上限秒数（在提问自身的时长预算之外再放宽一点）。 */
        private int turnGraceSeconds = 60;
        /** 内核对单次工具调用的超时（毫秒）。 */
        private long toolCallTimeoutMs = 120000L;
        /** 追加给子进程的环境变量（例如 DEEPSEEK_API_KEY）；同名时覆盖继承来的值。 */
        private Map<String, String> env = new LinkedHashMap<String, String>();
        /** 关闭服务时是否顺带停掉内核进程；留着可以让下次启动快一些。 */
        private boolean stopOnShutdown = true;

        public String getNodePath() {
            return nodePath;
        }

        public void setNodePath(String nodePath) {
            this.nodePath = nodePath;
        }

        public String getEntry() {
            return entry;
        }

        public void setEntry(String entry) {
            this.entry = entry;
        }

        public String getHome() {
            return home;
        }

        public void setHome(String home) {
            this.home = home;
        }

        public String getProfile() {
            return profile;
        }

        public void setProfile(String profile) {
            this.profile = profile;
        }

        public String getOverlay() {
            return overlay;
        }

        public void setOverlay(String overlay) {
            this.overlay = overlay;
        }

        public String getWorkingDir() {
            return workingDir;
        }

        public void setWorkingDir(String workingDir) {
            this.workingDir = workingDir;
        }

        public String getMcpBaseUrl() {
            return mcpBaseUrl;
        }
        public void setMcpBaseUrl(String mcpBaseUrl) {
            this.mcpBaseUrl = mcpBaseUrl;
        }

        public int getStartupTimeoutSeconds() {
            return startupTimeoutSeconds;
        }

        public void setStartupTimeoutSeconds(int startupTimeoutSeconds) {
            this.startupTimeoutSeconds = startupTimeoutSeconds;
        }

        public int getTurnGraceSeconds() {
            return turnGraceSeconds;
        }

        public void setTurnGraceSeconds(int turnGraceSeconds) {
            this.turnGraceSeconds = turnGraceSeconds;
        }

        public long getToolCallTimeoutMs() {
            return toolCallTimeoutMs;
        }

        public void setToolCallTimeoutMs(long toolCallTimeoutMs) {
            this.toolCallTimeoutMs = toolCallTimeoutMs;
        }

        public Map<String, String> getEnv() {
            return env;
        }

        public void setEnv(Map<String, String> env) {
            this.env = env;
        }

        public boolean isStopOnShutdown() {
            return stopOnShutdown;
        }

        public void setStopOnShutdown(boolean stopOnShutdown) {
            this.stopOnShutdown = stopOnShutdown;
        }
    }

    public static class Attachment {
        private int ttlDays = 7;

        public int getTtlDays() {
            return ttlDays;
        }

        public void setTtlDays(int ttlDays) {
            this.ttlDays = ttlDays;
        }
    }

    public String getDataDir() {
        return dataDir;
    }

    public void setDataDir(String dataDir) {
        this.dataDir = dataDir;
    }

    public Security getSecurity() {
        return security;
    }

    public void setSecurity(Security security) {
        this.security = security;
    }

    public Git getGit() {
        return git;
    }

    public void setGit(Git git) {
        this.git = git;
    }

    public Workspace getWorkspace() {
        return workspace;
    }

    public void setWorkspace(Workspace workspace) {
        this.workspace = workspace;
    }

    public Ai getAi() {
        return ai;
    }

    public void setAi(Ai ai) {
        this.ai = ai;
    }

    public Attachment getAttachment() {
        return attachment;
    }

    public void setAttachment(Attachment attachment) {
        this.attachment = attachment;
    }

    public Dsh getDsh() {
        return dsh;
    }

    public void setDsh(Dsh dsh) {
        this.dsh = dsh;
    }
}
