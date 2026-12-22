package com.wms.analyzer.dsh;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import javax.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.wms.analyzer.config.AppProperties;

/**
 * DeepSeek Harness 内核进程，以及跑在它 stdin/stdout 上的 ACP 会话。
 *
 * <p><b>为什么是 ACP。</b>DSH 对外有三条可编程通道，只有 ACP 同时满足"按会话指定绝对工作目录、
 * 按会话挂载 MCP 服务器、能取消一轮提问"。SDK 那条明说自己没有取消（只能关进程），Web 那条
 * 与 GUI 组合强耦合且没有认证。协议依据见 {@code docs/adr/0006-dsh-agent-kernel.md}。
 *
 * <p><b>进程模型。</b>整个服务只起一个内核进程，一条连接上开多个会话，一次提问一个会话
 * （提问结束就关会话）。进程懒启动：第一次提问时才 fork 内核，只起服务不提问不会多出 Node 进程。
 *
 * <p><b>线格式。</b>ACP v1，换行分帧的 JSON-RPC 2.0，方法名与载荷形状对着
 * {@code @agentclientprotocol/sdk} 的 schema 与 {@code @deepseek-ai/dsh-acp} 的实现核过：
 * {@code initialize} / {@code session/new}（收 {@code cwd} 与 {@code mcpServers}，发布前校验）/
 * {@code session/set_config_option}（{@code configId} 是 {@code model} 或 {@code reasoning_effort}，
 * 模型值形如 {@code ["provider","model"]} 的 JSON 串）/ {@code session/prompt}（一轮结束才结算）/
 * 通知 {@code session/cancel} / {@code session/close}；反向通知 {@code session/update}、
 * 反向请求 {@code session/request_permission}。
 */
@Component
public class DshAcpClient {

    private static final Logger log = LoggerFactory.getLogger(DshAcpClient.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Charset UTF8 = Charset.forName("UTF-8");
    /** ACP 协议版本：{@code @agentclientprotocol/sdk} 的 PROTOCOL_VERSION。 */
    private static final int ACP_PROTOCOL_VERSION = 1;
    /** 保留多少行内核 stderr 用于报错时说明原因。 */
    private static final int STDERR_RING = 40;
    /**
     * dsh 包入口在 node_modules 里的相对路径。
     *
     * <p>自动探测一律落在 {@code lib/bin.js} 这个**文件**上，而不是"同名目录在不在"：
     * {@code $DSH_HOME/profiles/node_modules} 下就有一个 0 文件的空壳同名目录，
     * 照着它启动只会得到一个看不懂的报错。
     */
    private static final String DSH_ENTRY_REL = "node_modules/@deepseek-ai/dsh/lib/bin.js";

    /**
     * 内核侧回答方桥插件的目录名（与只读覆盖层同级，见 {@link #materializeAskBridge}）。
     *
     * <p>补丁文件里那行 {@code name: 'wms-ask-bridge'} 指向的就是这个名字。
     */
    private static final String ASK_BRIDGE_DIR = "wms-ask-bridge";

    /**
     * 插件在**类路径**里的位置：打包时由 Maven 从 {@code dsh/wms-ask-bridge/} 复制进来。
     *
     * <p>这条兜底是为了"部署时只拷了 jar"或"dsh/ 目录只补进了补丁文件"这种交付缺角：
     * 覆盖层里那行插件解析不到，内核会整个起不来，代价大得不成比例。
     */
    private static final String ASK_BRIDGE_CLASSPATH_DIR = "dsh/" + ASK_BRIDGE_DIR;

    /** 内核 import 的入口文件名：也当"这一份插件在不在"的探针。 */
    private static final String ASK_BRIDGE_ENTRY = "index.js";

    /**
     * 插件里的文件名清单，**只给类路径那份兜底副本用**。
     *
     * <p>类路径上没法可靠地"列目录"：Spring Boot 的 fat jar 里 {@code jar:} 用的是它自己的
     * URL handler，{@code getJarFile()} 返回的不是 {@code java.util.jar.JarFile}，
     * 按标准 API 枚举条目的写法在那条路上会踩空。所以兜底这条路按清单逐个取。
     * 覆盖层旁边那份走 {@link #copyTree}，整目录同步，不受这份清单约束。
     *
     * <p><b>往 {@code dsh/wms-ask-bridge/} 里加文件时，这里与 pom.xml 的
     * {@code copy-ask-bridge-into-classes} 要一起看</b>：漏了这里，只拷 jar 的部署会缺文件。
     * 磁盘上那份还在时，{@link #warnIfBackupCopyOutdated} 会替你在日志里点一句。
     */
    private static final String[] ASK_BRIDGE_FILES = { "package.json", ASK_BRIDGE_ENTRY };

    /**
     * 反问的接收路径。
     *
     * <p>命名两道约束都在这里体现：**不能落在 {@code /api/**}**（内核是独立进程，没有浏览器会话，
     * 而"必须登录"挂在那条前缀上），**不能命中 {@code ReadOnlyGuardFilter} 的禁用词**
     * （里面有 {@code /patch}、{@code /bundle}、{@code /packag} 等）。{@code /kernel/ask} 两条都符合。
     *
     * <p>公开成常量供 {@code KernelAskController} 映射用：路径写两份的话，改一边就是
     * "内核回调到一个 404"，而那种错只会在真有人提问时才暴露。
     */
    public static final String ASK_ENDPOINT_PATH = "/kernel/ask";

    private static final String M_INITIALIZE = "initialize";
    private static final String M_SESSION_NEW = "session/new";
    private static final String M_SESSION_SET_CONFIG = "session/set_config_option";
    private static final String M_SESSION_PROMPT = "session/prompt";
    private static final String M_SESSION_CANCEL = "session/cancel";
    private static final String M_SESSION_CLOSE = "session/close";
    private static final String M_SESSION_UPDATE = "session/update";
    private static final String M_REQUEST_PERMISSION = "session/request_permission";

    /** 一个会话的回调：内核推来的更新，以及"要不要允许这个工具调用"。 */
    public interface SessionListener {
        /** {@code session/update} 里的 {@code update} 对象。 */
        void onSessionUpdate(JsonNode update);

        /**
         * 内核在问某次工具调用要不要放行。
         *
         * @return 要选中的 {@code optionId}；返回 null 表示回"取消"。
         */
        String choosePermissionOption(JsonNode params);
    }

    private final AppProperties props;

    private final Environment environment;
    private final Object startLock = new Object();
    private final Map<String, SessionListener> listeners = new ConcurrentHashMap<String, SessionListener>();
    private final Deque<String> stderrRing = new ArrayDeque<String>();
    /** 还开着哪些会话：模型配置变了要不要能立刻换内核进程，靠它判断。 */
    private final Set<String> openSessions = ConcurrentHashMap.newKeySet();

    private volatile Process process;
    private volatile JsonRpcConnection conn;
    private volatile String kernelInfo = "";
    private volatile boolean shutdownRequested = false;
    /**
     * 被我们主动收掉的内核进程（换配置 / 服务关闭）。
     *
     * <p>退出看门线程据此决定日志级别：主动收掉是 INFO，意外死掉是 WARN。
     * 按**进程对象**记而不是一个布尔量：换配置时"收旧进程"和"起新进程"挨着发生，
     * 用布尔量的话旧进程的退出日志会被新进程的启动状态带偏。
     */
    private final Set<Process> expectedExits = ConcurrentHashMap.newKeySet();
    /** 当前这个内核进程是用哪份启动参数起来的；和要用的不一致就得换进程。 */
    private volatile String launchFingerprint = "";

    /**
     * 内核侧桥插件反问本服务时用的令牌；每个内核进程换一次。
     *
     * <p>留着它只为一件事：{@code KernelAskController} 要能判断"这个反问是不是我们自己的内核发的"。
     * 它和 MCP 那个一次性令牌是两回事 —— 后者按提问生成、随提问结束注销，这个按**内核进程**生成。
     */
    private volatile String bridgeToken = "";

    @Autowired
    public DshAcpClient(AppProperties props, Environment environment) {
        this.props = props;
        this.environment = environment;
    }

    /**
     * 一次提问要用到的内核启动参数里"会变的那部分"。
     *
     * <p>只读覆盖层是仓库里的静态文件、由 {@code app.dsh.overlay} 指定，不在这里；这里放的是
     * 由「模型配置」页派生出来的东西 —— provider 覆盖补丁与相关环境变量（含解密后的 APIKey），
     * 以及一份能判断"和当前内核用的一样不一样"的指纹。
     */
    public static final class LaunchSpec {

        private final Path providerPatch;
        private final Map<String, String> env;
        private final String fingerprint;

        public LaunchSpec(Path providerPatch, Map<String, String> env, String fingerprint) {
            this.providerPatch = providerPatch;
            this.env = env == null ? Collections.<String, String>emptyMap() : env;
            this.fingerprint = fingerprint == null ? "" : fingerprint;
        }

        /** 模型配置派生出来的补丁文件；没有就返回 null。 */
        public Path getProviderPatch() {
            return providerPatch;
        }

        /** 要注入内核进程的环境变量（含密钥，只在内存与子进程环境里流转）。 */
        public Map<String, String> getEnv() {
            return env;
        }

        public String getFingerprint() {
            return fingerprint;
        }
    }

    /** 内核是否已经起来并且握手过。 */
    public boolean isRunning() {
        JsonRpcConnection c = conn;
        return c != null && !c.isClosed();
    }

    /** 内核握手成功后报上的名字与版本，用于日志与"关于"信息。 */
    public String getKernelInfo() {
        return kernelInfo;
    }

    /** 内核侧桥插件反问本服务时用的令牌；还没起过内核时是空串（空串一律不认）。 */
    public String getBridgeToken() {
        return bridgeToken;
    }

    /**
     * 内核回调本服务的基地址：MCP 端点与反问端点共用这一份推导。
     *
     * <p>默认按 {@code server.port} 推断成回环地址 —— 内核与本服务同机，而这两个端点也都只认回环请求。
     * {@code app.dsh.mcp-base-url} 显式配了就以它为准（反向代理 / 映射端口场景）。
     *
     * <p>放在这里而不是各端点各算一遍：这两处算错的表现都是"内核回调不到、提问卡住"，
     * 同一份推导能让它们一起对或一起错，排查时只看一个地方。
     */
    public String localBaseUrl() {
        String base = props.getDsh() == null ? null : props.getDsh().getMcpBaseUrl();
        base = base == null ? null : base.trim();
        if (base == null || base.isEmpty()) {
            String port = environment == null ? "8088" : environment.getProperty("server.port", "8088");
            String contextPath = environment == null ? null
                    : environment.getProperty("server.servlet.context-path");
            contextPath = contextPath == null ? null : contextPath.trim();
            base = "http://127.0.0.1:" + port
                    + (contextPath == null || contextPath.isEmpty() ? "" : contextPath);
        }
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base;
    }

    // ------------------------------------------------------------------ 进程

    /** 确保有个内核在跑，且不改变它已经用的启动参数。 */
    public void ensureStarted() {
        ensureStarted(null);
    }

    /**
     * 确保内核按 {@code spec} 起着，必要时换一个进程。
     *
     * <p>{@code spec == null} 表示"别动启动参数，只要有个内核在跑就行" —— 建会话时走这条，
     * 免得把已经按模型配置起来的进程又换回没有 provider 配置的默认状态。
     *
     * <p>参数变了就得换进程：密钥是经**环境变量**注入的，而环境变量在子进程启动时固定。
     * 但换进程不能把正在提问的人从脚下抽走 —— 还有会话开着的时候明确报错让调用方稍后重试，
     * 而不是杀掉别人正在用的内核（那样一个人的改配置会变成另一个人的提问失败）。
     */
    public void ensureStarted(LaunchSpec spec) {
        String want = spec == null ? launchFingerprint : spec.getFingerprint();
        JsonRpcConnection c = conn;
        if (c != null && !c.isClosed() && want.equals(launchFingerprint)) {
            return;
        }
        synchronized (startLock) {
            c = conn;
            boolean running = c != null && !c.isClosed();
            if (running && want.equals(launchFingerprint)) {
                return;
            }
            if (running && openSessions.size() > 0) {
                log.warn("模型配置改过，但内核上还有 {} 个提问在跑，本次不换进程（提问方会看到明确报错）",
                        openSessions.size());
                throw new DshException("模型配置刚改过，而内核上还有 " + openSessions.size()
                        + " 个提问在跑。密钥是经环境变量交给内核的，换配置必须换进程 —— "
                        + "为了不打断别人，这一次没有换。请过几秒重试。");
            }
            if (running) {
                log.info("模型配置变了，重启内核以载入新的 provider 配置（{} → {}）",
                        shortFp(launchFingerprint), shortFp(want));
                stopKernel();
            }
            if (shutdownRequested) {
                throw new DshException("服务正在关闭，不再启动内核");
            }
            startKernel(spec);
        }
    }

    /** 收掉当前内核进程并清空与它绑定的状态；没起着就什么都不做。 */
    private void stopKernel() {
        JsonRpcConnection c = conn;
        conn = null;
        launchFingerprint = "";
        if (c != null) {
            try {
                c.close("replaced");
            } catch (RuntimeException e) {
                log.debug("关内核连接时出错（可以忽略）：{}", e.getMessage());
            }
        }
        Process p = process;
        process = null;
        if (p != null) {
            // 主动收掉：退出看门线程按 INFO 记，不当成"内核崩了"
            destroyQuietly(p);
        }
        listeners.clear();
        openSessions.clear();
    }

    private static String shortFp(String fp) {
        if (fp == null || fp.isEmpty()) {
            return "(无)";
        }
        return fp.length() <= 8 ? fp : fp.substring(0, 8);
    }

    private void startKernel(LaunchSpec spec) {
        AppProperties.Dsh cfg = props.getDsh();
        long startedAt = System.currentTimeMillis();
        File entryFile = resolveEntry(cfg);

        List<String> command = new ArrayList<String>();
        String nodePath = cfg.getNodePath() == null ? "" : cfg.getNodePath().trim();
        if (nodePath.isEmpty()) {
            nodePath = "node";
        }
        if (isWindowsBatch(nodePath)) {
            // Windows 上 ProcessBuilder 不能直接执行 .cmd/.bat，得经过 cmd.exe
            command.add("cmd.exe");
            command.add("/c");
        }
        command.add(nodePath);
        command.add(entryFile.getAbsolutePath());
        command.add("--profile");
        command.add(profileName(cfg));

        File overlay = resolveOverlay(cfg.getOverlay());
        if (overlay != null) {
            command.add("--patch");
            command.add(overlay.getAbsolutePath());
        }
        // 回答方桥插件必须在 fork 之前就位：补丁里那行写的是包名，内核只在 profile 的
        // node_modules 里找它 —— 找不到内核会起不来（宁可失败，也好过静默地少一个回答方）
        materializeAskBridge(cfg, overlay);
        // 第二层补丁：由「模型配置」页派生的 provider 定义。--patch 可重复，且优先级最高，
        // 所以它会盖住 profile 里原有的 providers —— 平台就是配置的唯一来源。
        if (spec != null && spec.getProviderPatch() != null) {
            File providerPatch = spec.getProviderPatch().toFile();
            if (!providerPatch.isFile()) {
                throw new DshException("模型配置派生出来的 provider 补丁不见了：" + providerPatch
                        + "（内核会因为缺 provider 而起不来）");
            }
            command.add("--patch");
            command.add(providerPatch.getAbsolutePath());
        }

        // 反问令牌按内核进程现生成：下面的环境变量与 KernelAskController 认的就是它
        bridgeToken = UUID.randomUUID().toString().replace("-", "");

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(false);
        File workDir = resolveWorkingDir(cfg.getWorkingDir());
        if (workDir != null) {
            pb.directory(workDir);
        }
        Map<String, String> env = pb.environment();
        String home = cfg.getHome() == null ? "" : cfg.getHome().trim();
        if (!home.isEmpty()) {
            env.put("DSH_HOME", new File(home).getAbsolutePath());
        }
        // 与只读覆盖层里的 sandbox-policy / approval 是同一个口径的两道写法：
        // 覆盖层是显式声明（可在仓库里审计），这个环境变量是上游自己认的开关。
        // 两者都指向 read-only，任何一个单独失效都还有另一个。
        env.put("DSH_PERMISSION_MODE", "read-only");
        if (cfg.getEnv() != null) {
            for (Map.Entry<String, String> e : cfg.getEnv().entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    env.put(e.getKey(), e.getValue());
                }
            }
        }
        // 派生出来的密钥最后放：这些键（WMS_AI_KEY_*）由平台自己生成，不该被配置里的同名项盖掉
        if (spec != null) {
            for (Map.Entry<String, String> e : spec.getEnv().entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    env.put(e.getKey(), e.getValue());
                }
            }
        }
        // 让内核别自作聪明去开浏览器/读终端；ACP 是纯标准流协议
        env.put("NO_COLOR", "1");
        // 内核侧回答方桥插件（ADR 0007）要用的两个值：反问往哪送、以及凭什么被认下来。
        // 令牌每个内核进程现生成：插件是在进程启动时读环境变量的，进程一换就必须换令牌 ——
        // 而换进程只发生在内核空闲（没有会话）时，所以不存在"新旧令牌同时在用"的窗口。
        env.put("WMS_ASK_ENDPOINT", localBaseUrl() + ASK_ENDPOINT_PATH);
        env.put("WMS_ASK_TOKEN", bridgeToken);
        // 插件那边的等待上限必须**高于平台自己最大的那一次提问预算**，否则"用户想了 11 分钟"
        // 会变成一次 HTTP 超时（模型看到工具报错），而平台本来的收口是温和的"按未作答继续"。
        // 平台这边真正的闸门是 DshAskContext 的兜底时长，插件的这个数只是"平台真挂了"的保险。
        env.put("WMS_ASK_TIMEOUT_MS",
                String.valueOf((props.getAi().totalTimeoutSeconds(props.getAi().getMaxContinues()) + 60L) * 1000L));

        log.info("启动 DeepSeek Harness 内核：{}", join(command));
        // 光有命令行还不够：DSH_HOME 与工作目录是"内核读的是哪份配置"的关键
        // （留空会退回开发者个人的 ~/.dsh，那是踩过的坑），一并记下来。密钥在环境变量里，绝不打印
        log.info("内核启动上下文：工作目录 {}、DSH_HOME {}、只读覆盖层 {}、provider 补丁 {}",
                workDir == null ? "(继承本进程)" : workDir.getAbsolutePath(),
                home.isEmpty() ? "(未设置)" : new File(home).getAbsolutePath(),
                overlay == null ? "(没有)" : overlay.getAbsolutePath(),
                spec != null && spec.getProviderPatch() != null ? spec.getProviderPatch() : "(没有)");
        Process p;
        try {
            p = pb.start();
        } catch (IOException e) {
            throw new DshException("起不了内核进程（" + e.getMessage() + "）。检查 app.dsh.node-path 与 app.dsh.entry，"
                    + "以及这台机器上有没有 Node。", e);
        }

        Process old = process;
        process = p;
        launchFingerprint = spec == null ? "" : spec.getFingerprint();
        if (old != null) {
            destroyQuietly(old);
        }

        pumpStderr(p);
        watchExit(p);

        JsonRpcConnection fresh = new JsonRpcConnection(p.getInputStream(), p.getOutputStream(), "acp");
        fresh.setNotificationHandler(new JsonRpcConnection.NotificationHandler() {
            @Override
            public void onNotification(String method, JsonNode params) {
                onKernelNotification(method, params);
            }
        });
        fresh.setRequestHandler(new JsonRpcConnection.RequestHandler() {
            @Override
            public JsonNode onRequest(String method, JsonNode params) {
                return onKernelRequest(method, params);
            }
        });
        fresh.start();

        try {
            handshake(fresh, startedAt);
        } catch (RuntimeException e) {
            fresh.close("handshake failed");
            // false：这不是"正常换进程/关服务"，是启动失败后的清理，
            // 配上内核 stderr 尾巴按意外退出记 WARN，比 INFO 更该被看见
            destroyQuietly(p, false);
            conn = null;
            process = null;
            launchFingerprint = "";
            throw e;
        }
        conn = fresh;
    }

    private void handshake(JsonRpcConnection c, long startedAt) {
        AppProperties.Dsh cfg = props.getDsh();
        long timeoutMs = Math.max(10, cfg.getStartupTimeoutSeconds()) * 1000L;

        ObjectNode params = MAPPER.createObjectNode();
        params.put("protocolVersion", ACP_PROTOCOL_VERSION);
        // 明确声明"客户端不做文件与终端操作"：与只读硬约束一致，也让内核别把这两条能力算进工具表
        ObjectNode caps = params.putObject("clientCapabilities");
        ObjectNode fs = caps.putObject("fs");
        fs.put("readTextFile", false);
        fs.put("writeTextFile", false);
        caps.put("terminal", false);

        JsonNode result;
        try {
            result = c.request(M_INITIALIZE, params, timeoutMs);
        } catch (DshException e) {
            // 启动失败是部署里最常见的一类问题（没装 Node / 入口错 / 补丁丢了 / 机器太慢），
            // 所以把"等了多久"也记下来：90 秒超时和 2 秒就挂，指向的原因完全不同
            log.warn("内核握手失败（已等 {} ms）：{}", System.currentTimeMillis() - startedAt, e.getMessage());
            throw new DshException("内核没能在 " + cfg.getStartupTimeoutSeconds() + " 秒内就绪：" + e.getMessage()
                    + diagnose(), e);
        }
        JsonNode info = result == null ? null : result.get("agentInfo");
        kernelInfo = info == null ? "deepseek-harness" : text(info, "name") + " " + text(info, "version");
        JsonNode proto = result == null ? null : result.get("protocolVersion");
        if (proto != null && proto.isNumber() && proto.asInt() != ACP_PROTOCOL_VERSION) {
            throw new DshException("内核报的是 ACP 协议版本 " + proto.asInt() + "，本服务说的是 " + ACP_PROTOCOL_VERSION
                    + "，不兼容");
        }

        // 只读自查：内核声明的 mcpCapabilities 必须支持 http，否则我们挂不上工具
        JsonNode mcpCaps = result == null ? null : result.path("agentCapabilities").path("mcpCapabilities");
        if (mcpCaps == null || mcpCaps.isMissingNode() || !mcpCaps.path("http").asBoolean(false)) {
            throw new DshException("这个内核不支持 HTTP 形式的 MCP 服务器，挂不上只读工具"
                    + "（agentCapabilities.mcpCapabilities.http 不为 true）");
        }
        log.info("DeepSeek Harness 内核就绪：{}（启动耗时 {} ms）", kernelInfo, System.currentTimeMillis() - startedAt);
    }

    /** 拼一段"内核最后说了什么"的诊断，用于启动失败时把原因讲清楚。 */
    private String diagnose() {
        Process p = process;
        StringBuilder sb = new StringBuilder();
        if (p != null) {
            try {
                if (!p.isAlive()) {
                    sb.append("；内核进程已退出，退出码 ").append(p.exitValue());
                }
            } catch (IllegalThreadStateException ignored) {
                // 还活着
            }
        }
        String tail = stderrTail();
        if (!tail.isEmpty()) {
            sb.append("；内核最后的输出：\n").append(tail);
        }
        return sb.toString();
    }

    private void pumpStderr(final Process p) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    InputStream err = p.getErrorStream();
                    java.io.BufferedReader r = new java.io.BufferedReader(
                            new java.io.InputStreamReader(err, UTF8));
                    String line;
                    while ((line = r.readLine()) != null) {
                        // 内核的 stderr 只能靠这个线程排空：不读的话管道写满，内核会卡死。
                        // 同时留一小段最近输出，启动失败时用来解释原因。
                        synchronized (stderrRing) {
                            stderrRing.addLast(line);
                            while (stderrRing.size() > STDERR_RING) {
                                stderrRing.removeFirst();
                            }
                        }
                        if (looksLikeError(line)) {
                            // 默认只把"像报错"的行提到 WARN：内核正常时 stderr 相当吵（进度、弃用警告），
                            // 全打到 INFO 会把日志淹掉；而真报错的那几行恰恰是排查最需要的
                            log.warn("[内核stderr] {}", line);
                        } else {
                            log.debug("[内核] {}", line);
                        }
                    }
                } catch (IOException e) {
                    // 进程结束时的正常现象
                }
            }
        }, "dsh-stderr");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 盯住内核进程的退出。
     *
     * <p>内核死掉时，连接那一侧只会报一句"stdout 已关闭"，看不出它是崩了、被杀、还是我们
     * 自己收掉的。退出码 + 它最后说的话才是能定位的东西。这里是守护线程，只记日志、不动状态：
     * 进程没了之后连接自然会被读线程发现并关闭，这里不抢那件事做。
     */
    private void watchExit(final Process p) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    int code = p.waitFor();
                    // 这是我们主动收掉的吗（换配置/关服务）：按进程对象记的，不会被"新进程已经起来了"带偏
                    boolean expected = expectedExits.remove(p) || shutdownRequested;
                    String tail = stderrTail();
                    String detail = tail.isEmpty() ? "（它最后没有输出）" : "它最后的输出：\n" + tail;
                    if (expected) {
                        log.info("内核进程已退出（这是我们主动收掉的）：退出码 {}。{}", code, detail);
                    } else {
                        // 意外退出：这一次提问（以及之后所有人）都会失败，必须显眼
                        log.warn("内核进程意外退出：退出码 {}。{}", code, detail);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "dsh-exit");
        t.setDaemon(true);
        t.start();
    }

    /** stderr 里像报错的行：这些提到 WARN，其余只在 DEBUG 下可见。 */
    private static boolean looksLikeError(String line) {
        if (line == null) {
            return false;
        }
        String s = line.toLowerCase(Locale.ROOT);
        return s.contains("error") || s.contains("exception") || s.contains("fatal")
                || s.contains("failed") || s.contains("failure") || s.contains("cannot")
                || s.contains("not found") || s.contains("enoent") || s.contains("eacces")
                || s.contains("denied") || s.contains("refused") || s.contains("unhandled");
    }

    private String stderrTail() {
        synchronized (stderrRing) {
            if (stderrRing.isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            for (Iterator<String> it = stderrRing.iterator(); it.hasNext();) {
                sb.append("  ").append(it.next()).append('\n');
            }
            return sb.toString();
        }
    }

    // ------------------------------------------------------------------ 会话

    /** 一次 ACP 会话：id 加上内核在创建时报的配置选项。 */
    public static final class Session {
        private final String sessionId;
        /**
         * 内核报的配置选项数组。
         *
         * <p><b>不是只读的</b>：选项表跟着当前模型走（推理档位就是当前模型公布的那些 efforts），
         * 所以每次 {@code session/set_config_option} 都要用返回的新表刷新它，见 {@link #refreshOptions}。
         */
        private JsonNode configOptions;

        Session(String sessionId, JsonNode configOptions) {
            this.sessionId = sessionId;
            this.configOptions = configOptions;
        }

        public String getSessionId() {
            return sessionId;
        }

        /** 内核报的配置选项数组（可能为空），每项含 {@code id} / {@code category} / {@code currentValue} / {@code options}。 */
        public JsonNode getConfigOptions() {
            return configOptions;
        }

        /** 按 {@code id} 找一项配置选项。 */
        public JsonNode option(String id) {
            if (configOptions == null || !configOptions.isArray()) {
                return null;
            }
            for (JsonNode o : configOptions) {
                if (id.equals(text(o, "id"))) {
                    return o;
                }
            }
            return null;
        }

        /**
         * 用 {@code session/set_config_option} 返回的完整选项表刷新本地快照。
         *
         * <p><b>换完模型必须刷新</b>：推理档位是跟着模型走的 —— ACP 的 {@code reasoning_effort} 选项值
         * 来自「当前模型公布的 efforts」，不同模型/提供方的档位名字并不一样。实测：内核默认模型
         * 公布的是 {@code ["off","low","high","max"]}，切换成平台自己的路由后公布的是
         * {@code ["","low","medium","high"]}。拿换模型之前那张表去挑值，就会挑出这个模型不认的档位
         * （例如 {@code off}），内核以 {@code unknown reasoning effort} 直接拒掉，<b>整轮提问失败</b>。
         */
        public void refreshOptions(JsonNode options) {
            if (options != null && options.isArray()) {
                this.configOptions = options;
            }
        }
    }

    /**
     * 开一个会话。
     *
     * @param cwd        工作目录，必须是绝对路径且存在；内核在发布会话前就会校验
     * @param mcpServers 这次会话能用的 MCP 服务器（{@link #httpMcpServer} 造）
     * @param listener   这个会话的更新与权限回调
     */
    public Session newSession(String cwd, List<ObjectNode> mcpServers, SessionListener listener) {
        ensureStarted();
        ObjectNode params = MAPPER.createObjectNode();
        params.put("cwd", cwd);
        ArrayNode servers = params.putArray("mcpServers");
        if (mcpServers != null) {
            for (ObjectNode s : mcpServers) {
                servers.add(s);
            }
        }
        long timeoutMs = Math.max(10, props.getDsh().getStartupTimeoutSeconds()) * 1000L;
        JsonNode result = conn.request(M_SESSION_NEW, params, timeoutMs);
        String sessionId = text(result, "sessionId");
        if (sessionId == null || sessionId.isEmpty()) {
            throw new DshException("内核没有返回 sessionId");
        }
        if (listener != null) {
            listeners.put(sessionId, listener);
        }
        openSessions.add(sessionId);
        return new Session(sessionId, result.get("configOptions"));
    }

    /**
     * 造一个 HTTP 形式的 MCP 服务器条目（ACP 的 {@code mcpServers} 项）。
     *
     * <p><b>{@code type} 与 {@code headers} 两个字段缺一不可，否则整条服务器会被静默丢掉。</b>
     * 这是实测出来的（对着 {@code @deepseek-ai/dsh-acp} 的 {@code resolveMcpConfigs} 逐形状跑过）：
     * <ul>
     *   <li>{@code {name, url}}：内核当成 stdio 条目（判别依据是"有没有 {@code type}"），要 {@code command}
     *       而拿不到 —— 结果是<b>既不报错也不挂载</b>，提问照常成功；</li>
     *   <li>{@code {name, type:"http", url}}：仍然被丢掉，必须有 {@code headers}；</li>
     *   <li>{@code {name, url, headers:[]}}：缺 {@code type}，同样丢掉；</li>
     *   <li>{@code {name, type:"http", url, headers:[]}}：唯一能让内核真的连上并取工具表的形状。</li>
     * </ul>
     * 代价是踩过才知道的：丢掉之后内核的工具表是空的，模型手里一个工具都没有，于是把工具调用当
     * 普通文本吐出来（DeepSeek 的 DSML 标记），页面上就是一段看不懂的东西，而且答案没有任何代码依据。
     * 所以这里 {@code headers} 一定要发出去（无 header 时发空数组），不要改回"有才发"。
     *
     * <p>{@code headers} 的形状是 ACP 的条目数组（{@code [{name, value}, …]}），不是对象。
     */
    public static ObjectNode httpMcpServer(String name, String url, Map<String, String> headers) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("name", name);
        node.put("type", "http");
        node.put("url", url);
        ArrayNode hs = node.putArray("headers");
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) {
                    continue;
                }
                ObjectNode h = hs.addObject();
                h.put("name", e.getKey());
                h.put("value", e.getValue());
            }
        }
        return node;
    }

    /**
     * 改一个会话的配置项，并返回内核给的**更新后的完整选项表**。
     *
     * <p>返回值不是可有可无的：换模型会连带换掉整张选项表（推理档位跟着模型走），
     * 调用方必须拿它刷新 {@link Session#refreshOptions}，否则后面按旧表挑出来的档位会被内核拒掉。
     *
     * @param configId {@code model} 或 {@code reasoning_effort}（ACP 的标准选项 id）
     * @param value    模型是 {@code ["provider","model"]} 的 JSON 串；推理强度是选项值或空串（提供方默认）
     * @return 更新后的 {@code configOptions} 数组；内核没给就返回 null（调用方按"没变"处理）
     */
    public JsonNode setConfigOption(String sessionId, String configId, String value) {
        if (value == null) {
            return null;
        }
        ObjectNode params = MAPPER.createObjectNode();
        params.put("sessionId", sessionId);
        params.put("configId", configId);
        params.put("value", value);
        JsonNode result = conn.request(M_SESSION_SET_CONFIG, params, 30000L);
        return result == null ? null : result.get("configOptions");
    }

    /**
     * 跑一轮提问。内核空闲且有序更新都交付完之后才结算，所以这是个阻塞调用。
     *
     * @return 停止原因（{@code end_turn} / {@code max_tokens} / {@code cancelled} …）
     */
    public String prompt(String sessionId, String text, long timeoutMs) {
        ObjectNode params = MAPPER.createObjectNode();
        params.put("sessionId", sessionId);
        ArrayNode blocks = params.putArray("prompt");
        ObjectNode block = blocks.addObject();
        block.put("type", "text");
        block.put("text", text == null ? "" : text);
        JsonNode result = conn.request(M_SESSION_PROMPT, params, timeoutMs);
        JsonNode stop = result == null ? null : result.get("stopReason");
        return stop == null ? "" : stop.asText();
    }

    /** 请求取消当前轮次（通知，不等应答）。 */
    public void cancel(String sessionId) {
        JsonRpcConnection c = conn;
        if (c == null || sessionId == null) {
            return;
        }
        ObjectNode params = MAPPER.createObjectNode();
        params.put("sessionId", sessionId);
        c.notify(M_SESSION_CANCEL, params);
    }

    /** 关掉会话并注销回调。已经关了或内核已经死了都不报错。 */
    public void closeSession(String sessionId) {
        if (sessionId == null) {
            return;
        }
        listeners.remove(sessionId);
        openSessions.remove(sessionId);
        JsonRpcConnection c = conn;
        if (c == null || c.isClosed()) {
            return;
        }
        ObjectNode params = MAPPER.createObjectNode();
        params.put("sessionId", sessionId);
        try {
            c.request(M_SESSION_CLOSE, params, 15000L);
        } catch (RuntimeException e) {
            log.debug("关会话 {} 失败（可以忽略）：{}", sessionId, e.getMessage());
        }
    }

    /** 等内核把已收到的通知都推完，避免"答案已收尾、工具事件才姗姗来迟"。 */
    public void flushNotifications() {
        JsonRpcConnection c = conn;
        if (c != null) {
            c.flushNotifications(5000L);
        }
    }

    // ------------------------------------------------------------------ 回调

    private void onKernelNotification(String method, JsonNode params) {
        if (!M_SESSION_UPDATE.equals(method)) {
            log.debug("收到不关心的内核通知：{}", method);
            return;
        }
        String sessionId = text(params, "sessionId");
        SessionListener listener = sessionId == null ? null : listeners.get(sessionId);
        if (listener == null) {
            return;
        }
        JsonNode update = params.get("update");
        if (update == null || !update.isObject()) {
            return;
        }
        try {
            listener.onSessionUpdate(update);
        } catch (RuntimeException e) {
            log.warn("处理会话更新失败（已忽略这一条）：{}", e.toString());
        }
    }

    private JsonNode onKernelRequest(String method, JsonNode params) {
        if (!M_REQUEST_PERMISSION.equals(method)) {
            throw new DshException("不支持的客户端方法：" + method);
        }
        String sessionId = text(params, "sessionId");
        SessionListener listener = sessionId == null ? null : listeners.get(sessionId);
        String optionId = null;
        if (listener != null) {
            optionId = listener.choosePermissionOption(params);
        }
        ObjectNode result = MAPPER.createObjectNode();
        ObjectNode outcome = result.putObject("outcome");
        if (optionId == null || optionId.isEmpty()) {
            outcome.put("outcome", "cancelled");
        } else {
            outcome.put("outcome", "selected");
            outcome.put("optionId", optionId);
        }
        return result;
    }

    // ------------------------------------------------------------------ 收尾

    @PreDestroy
    public void destroy() {
        shutdownRequested = true;
        JsonRpcConnection c = conn;
        if (c != null) {
            c.close("服务关闭");
            conn = null;
        }
        listeners.clear();
        openSessions.clear();
        launchFingerprint = "";
        Process p = process;
        process = null;
        if (p != null && props.getDsh().isStopOnShutdown()) {
            // 停服务时主动收掉：退出日志按 INFO 记
            destroyQuietly(p);
        }
    }

    /** 主动收掉进程（换配置、关服务、启动失败后清理都走它）。 */
    private void destroyQuietly(Process p) {
        destroyQuietly(p, true);
    }

    /**
     * @param expected true 表示这是我们主动收掉的（换配置/关服务）：退出日志记 INFO；
     *                 false 表示它是失败路径上的清理，按意外退出记 WARN 更显眼
     */
    private void destroyQuietly(Process p, boolean expected) {
        if (expected) {
            expectedExits.add(p);
        }
        try {
            p.destroy();
            if (!p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
        } catch (RuntimeException e) {
            log.debug("收内核进程失败（可以忽略）：{}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 杂项

    /** 内核进程的工作目录；配了但建不出来时报错（宁可起不来，也不要它落在源码目录里）。 */
    /**
     * 找内核入口：显式配了就用它，留空则按候选顺序探测第一个真实存在的 {@code lib/bin.js}。
     *
     * <p><b>为什么要探测。</b>开发态（{@code start.bat}）没有任何脚本帮忙传参，机器上的 dsh 装在哪儿
     * 只有这个进程自己找得到；打包态 {@code start-jar.bat} / {@code .sh} 会显式指定，
     * 走的是同一条路（先看显式配置）。依赖确实没装好时仍然**明确报错并列出找过的位置** ——
     * 不猜、不静默降级成"没有这个引擎"。
     */
    private File resolveEntry(AppProperties.Dsh cfg) {
        String configured = cfg.getEntry() == null ? "" : cfg.getEntry().trim();
        if (!configured.isEmpty()) {
            File f = new File(configured);
            if (!f.isAbsolute()) {
                f = new File(System.getProperty("user.dir", "."), configured);
            }
            if (!f.isFile()) {
                throw new DshException("app.dsh.entry 指向的文件不存在：" + f.getAbsolutePath());
            }
            return f;
        }
        List<String> tried = new ArrayList<String>();
        for (File c : entryCandidates(cfg)) {
            String path = c.getAbsolutePath();
            if (tried.contains(path)) {
                continue;
            }
            tried.add(path);
            if (c.isFile()) {
                log.info("app.dsh.entry 没配，自动探测到内核入口：{}", path);
                return c;
            }
        }
        throw new DshException("找不到 DeepSeek Harness 内核的入口。app.dsh.entry 留空时自动探测过这些位置："
                + join(tried) + "。请把它配成 dsh 包 lib/bin.js 的绝对路径 —— 装了 DSH Desktop 的机器上在"
                + " <安装目录>\\resources\\app.asar.unpacked\\node_modules\\@deepseek-ai\\dsh\\lib\\bin.js，"
                + "独立安装的话在 npm/pnpm 装出 dsh 包的那个 node_modules\\@deepseek-ai\\dsh\\lib\\bin.js。"
                + "注意 $DSH_HOME\\profiles\\node_modules 下的同名目录可能只是个空壳（0 个文件），别照着配。");
    }

    /** 自动探测的候选入口，按"最可能是我们自己的那份"到"最可能是别人的"排列。 */
    private List<File> entryCandidates(AppProperties.Dsh cfg) {
        List<File> out = new ArrayList<File>();
        File base = new File(System.getProperty("user.dir", "."));
        // 随包交付的便携内核（打包后落在 target/harness/，与 jar 同目录）
        out.add(new File(base, "harness/dsh/" + DSH_ENTRY_REL));
        // scripts/make-portable-harness.ps1 在开发态组装出来的那一份
        out.add(new File(base, "harness-dist/dsh/" + DSH_ENTRY_REL));
        // 就装在服务目录里的 dsh
        out.add(new File(base, DSH_ENTRY_REL));
        // 最后跟着 node 可执行文件逐级上溯：DSH Desktop 把 node 与 dsh 摆在同一个 node_modules 下，
        // npm/pnpm 的全局安装也是同一格局，所以这一条同时覆盖这两种"别人装的"。
        // 排在最后：我们自己带的那份比宿主环境里那份更可信（后者可能被桌面版改造过）。
        for (File dir : nodeExecDirs(cfg.getNodePath())) {
            File anc = dir;
            for (int up = 0; anc != null && up <= 5; up++, anc = anc.getParentFile()) {
                out.add(new File(anc, "@deepseek-ai/dsh/lib/bin.js"));
            }
        }
        return out;
    }

    /** node 可执行文件可能所在的目录：显式配的绝对路径优先，其余从 PATH 里找。 */
    private static List<File> nodeExecDirs(String nodePath) {
        List<File> out = new ArrayList<File>();
        String configured = nodePath == null ? "" : nodePath.trim();
        if (!configured.isEmpty() && !"node".equals(configured)) {
            File f = new File(configured);
            if (!f.isAbsolute()) {
                f = new File(System.getProperty("user.dir", "."), configured);
            }
            if (f.isFile() && f.getParentFile() != null) {
                out.add(f.getAbsoluteFile().getParentFile());
            }
        }
        String path = System.getenv("PATH");
        if (path != null) {
            for (String seg : path.split(File.pathSeparator)) {
                if (seg.trim().isEmpty()) {
                    continue;
                }
                File d = new File(seg.trim()).getAbsoluteFile();
                // 不判平台：两个名字都试，命中哪个算哪个
                if (new File(d, "node.exe").isFile() || new File(d, "node").isFile()) {
                    out.add(d);
                }
            }
        }
        return out;
    }

    private File resolveWorkingDir(String configured) {
        if (configured == null || configured.trim().isEmpty()) {
            return null;
        }
        File f = new File(configured.trim());
        if (!f.isAbsolute()) {
            f = new File(System.getProperty("user.dir", "."), configured.trim());
        }
        if (!f.isDirectory() && !f.mkdirs() && !f.isDirectory()) {
            throw new DshException("建不了内核的工作目录：" + f.getAbsolutePath()
                    + "（app.dsh.working-dir）");
        }
        return f;
    }

    private File resolveOverlay(String configured) {
        if (configured == null || configured.trim().isEmpty()) {
            return null;
        }
        File f = new File(configured.trim());
        if (!f.isAbsolute()) {
            f = new File(System.getProperty("user.dir", "."), configured.trim());
        }
        if (!f.isFile()) {
            // 覆盖层缺失是"只读保证缺了一层"，不能当没配就放过
            throw new DshException("只读覆盖层不存在：" + f.getAbsolutePath()
                    + "（app.dsh.overlay）。这一层负责关掉内核里所有会写、会执行、会上网的工具，不能省。");
        }
        return f;
    }

    /** 内核 profile 名（默认 {@code acp}）：命令行的 {@code --profile} 与插件落点必须用同一个值。 */
    private static String profileName(AppProperties.Dsh cfg) {
        String profile = cfg.getProfile() == null ? "" : cfg.getProfile().trim();
        return profile.isEmpty() ? "acp" : profile;
    }

    /**
     * 把内核侧的回答方桥插件放到 profile 找得到的位置（决策见 docs/adr/0007-ask-user-over-acp.md）。
     *
     * <p>覆盖层里那行 {@code name: 'wms-ask-bridge'} 是个包名，内核按"两锚点"解析：
     * 先 dsh 安装目录，再 profile 目录，其中 profile 自己的 {@code node_modules} 优先。
     * 所以插件要**先落盘、再 fork 内核**。
     *
     * <p><b>两份来源，覆盖层旁边那份优先：</b>
     * <ol>
     *   <li>{@code dsh/wms-ask-bridge/}（与只读覆盖层同一个目录）—— 源码交付与 target/dsh/ 都靠它，
     *       想现场改一版插件不用重新打包。认的是里面的 {@code index.js}：拷了一半、只剩个空目录
     *       这类缺角同样退回兜底，而不是"复制 0 个文件、然后内核起不来"；</li>
     *   <li>jar 内的 {@code dsh/wms-ask-bridge/} —— Maven 从同一个源目录复制进来的兜底副本。
     *       它的存在只为一件事：**交付缺角时内核照样能起来**（只拷了 jar、或 dsh/ 目录只补了
     *       补丁文件而没补插件目录；那正是把"第一次提问全废"变成"少一个反问能力"的差别）。</li>
     * </ol>
     * 两处都出自仓库里同一个目录，把插件整目录拷进来这件事仍然只有一份源。
     *
     * <p>另外三个刻意的选择：
     * <ul>
     *   <li><b>按内容比对，不无脑覆盖</b>：每次起内核都会走到这里（换模型配置也会换进程），
     *       无脑复制会一直改文件时间戳。</li>
     *   <li><b>放真实目录，不放符号链接</b>：内核启动时会清掉 profile 下指向
     *       {@code .dsh-module-fallback} 的链接，链接形态的插件可能正在被清的那一类里。</li>
     *   <li><b>{@code app.dsh.home} 留空时明确报错，不猜</b>：留空意味着内核去看进程环境里的
     *       DSH_HOME，而它通常不是系统级变量，于是退回<b>开发者个人</b>的 {@code ~/.dsh} ——
     *       往别人的个人目录里塞插件，比"起不来"糟得多（理由同 app.dsh.home 的注释）。</li>
     * </ul>
     */
    private void materializeAskBridge(AppProperties.Dsh cfg, File overlay) {
        if (overlay == null) {
            return;
        }
        File source = new File(overlay.getParentFile(), ASK_BRIDGE_DIR);
        // 认内核真正要 import 的那个文件，而不是"目录在不在"：拷了一半、只剩一个空目录这类缺角，
        // 按目录判断会走到"复制 0 个文件、然后内核起不来"，那是最难查的一种现场
        boolean fromDisk = new File(source, ASK_BRIDGE_ENTRY).isFile();
        if (!fromDisk && !hasClasspathAskBridge()) {
            throw new DshException("内核侧回答方插件找不到：" + source.getAbsolutePath()
                    + "（覆盖层旁边）与 jar 内的 " + ASK_BRIDGE_CLASSPATH_DIR + "/ 都没有。"
                    + "它必须与只读覆盖层（app.dsh.overlay）放在同一个目录里一起交付，"
                    + "否则覆盖层里 wms-ask-bridge 那一行会让内核起不来。");
        }
        if (!fromDisk && source.isDirectory()) {
            log.warn("回答方插件目录在，但里面没有 {}：这次用 jar 内的兜底副本（{}）", ASK_BRIDGE_ENTRY,
                    source.getAbsolutePath());
        }
        String home = cfg.getHome() == null ? "" : cfg.getHome().trim();
        if (home.isEmpty()) {
            throw new DshException("app.dsh.home 留空时没法装内核侧回答方插件：内核的 profile 在 $DSH_HOME 下，"
                    + "留空会退回开发者个人的 ~/.dsh。请把它配成本服务专用目录（默认 ./data/dsh/home）。");
        }
        File homeDir = new File(home);
        if (!homeDir.isAbsolute()) {
            homeDir = new File(System.getProperty("user.dir", "."), home);
        }
        File target = new File(new File(new File(homeDir, "profiles"), profileName(cfg)),
                "node_modules" + File.separator + ASK_BRIDGE_DIR);
        String from = fromDisk ? "覆盖层旁边 " + source.getAbsolutePath() : "jar 内的兜底副本";
        try {
            int copied = fromDisk
                    ? copyTree(source.toPath(), target.toPath())
                    : copyClasspathAskBridge(target.toPath());
            if (copied > 0) {
                log.info("内核侧回答方插件已就位：{}（{}，同步 {} 个文件）", target.getAbsolutePath(), from, copied);
            } else {
                log.debug("内核侧回答方插件已在位且内容一致：{}（{}）", target.getAbsolutePath(), from);
            }
        } catch (IOException e) {
            throw new DshException("装不了内核侧回答方插件（" + target.getAbsolutePath() + "）：" + e.getMessage(), e);
        }
        if (fromDisk) {
            warnIfBackupCopyOutdated(source);
        }
    }

    /** jar 内那份兜底副本在不在：认内核真正 import 的那个文件。 */
    private static boolean hasClasspathAskBridge() {
        return DshAcpClient.class.getClassLoader()
                .getResource(ASK_BRIDGE_CLASSPATH_DIR + "/" + ASK_BRIDGE_ENTRY) != null;
    }

    /** 把插件目录按内容同步到目标目录，只写缺失或内容不同的文件；返回实际写入的个数。 */
    private static int copyTree(Path source, Path target) throws IOException {
        Map<String, byte[]> files = new LinkedHashMap<String, byte[]>();
        DirectoryStream<Path> entries = Files.newDirectoryStream(source);
        try {
            for (Path file : entries) {
                if (Files.isRegularFile(file)) {
                    files.put(file.getFileName().toString(), Files.readAllBytes(file));
                }
            }
        } finally {
            entries.close();
        }
        return writeIfChanged(files, target);
    }

    /** 从类路径读那份兜底副本（清单见 {@link #ASK_BRIDGE_FILES}）并按内容同步到目标目录。 */
    private static int copyClasspathAskBridge(Path target) throws IOException {
        ClassLoader loader = DshAcpClient.class.getClassLoader();
        Map<String, byte[]> files = new LinkedHashMap<String, byte[]>();
        for (String name : ASK_BRIDGE_FILES) {
            InputStream in = loader.getResourceAsStream(ASK_BRIDGE_CLASSPATH_DIR + "/" + name);
            if (in == null) {
                throw new IOException("jar 里没有 " + ASK_BRIDGE_CLASSPATH_DIR + "/" + name
                        + "（打包时漏了？见 pom.xml 里 copy-ask-bridge-into-classes）");
            }
            try {
                files.put(name, readAll(in));
            } finally {
                in.close();
            }
        }
        return writeIfChanged(files, target);
    }

    /** 只写缺失或内容不同的文件；返回实际写入的个数（内容比对是为了不改没必要的文件时间戳）。 */
    private static int writeIfChanged(Map<String, byte[]> files, Path target) throws IOException {
        Files.createDirectories(target);
        int copied = 0;
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            Path dest = target.resolve(e.getKey());
            if (Files.isRegularFile(dest) && Arrays.equals(Files.readAllBytes(dest), e.getValue())) {
                continue;
            }
            Files.write(dest, e.getValue());
            copied++;
        }
        return copied;
    }

    /** Java 8 没有 {@code InputStream.readAllBytes()}，这里只读插件那几个小文件用。 */
    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /**
     * 磁盘那份插件里若多出 {@link #ASK_BRIDGE_FILES} 之外的文件，jar 里那份兜底副本就落后了。
     *
     * <p>只在日志里点一句 WARN，不改行为：这次用的仍是磁盘上那份（功能完整），
     * 受影响的是"哪天只拷 jar 部署"的场景 —— 那才是这条兜底存在的理由。
     */
    private static void warnIfBackupCopyOutdated(File source) {
        DirectoryStream<Path> entries = null;
        try {
            entries = Files.newDirectoryStream(source.toPath());
            for (Path file : entries) {
                String name = file.getFileName().toString();
                if (Files.isRegularFile(file) && !Arrays.asList(ASK_BRIDGE_FILES).contains(name)) {
                    log.warn("回答方插件目录里有清单之外的文件 {}：DshAcpClient.ASK_BRIDGE_FILES 没跟上，"
                            + "只拷 jar 的部署会缺这个文件（见 pom.xml 的 copy-ask-bridge-into-classes）", name);
                }
            }
        } catch (IOException e) {
            log.debug("列不了回答方插件目录 {}：{}", source.getAbsolutePath(), e.getMessage());
        } finally {
            if (entries != null) {
                try {
                    entries.close();
                } catch (IOException ignored) {
                    // 只读遍历，关不掉不影响任何事
                }
            }
        }
    }

    private static boolean isWindowsBatch(String path) {
        String p = path.toLowerCase(Locale.ROOT);
        return p.endsWith(".cmd") || p.endsWith(".bat");
    }

    private static String join(List<String> parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(p.indexOf(' ') >= 0 ? '"' + p + '"' : p);
        }
        return sb.toString();
    }

    static String text(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }
}
