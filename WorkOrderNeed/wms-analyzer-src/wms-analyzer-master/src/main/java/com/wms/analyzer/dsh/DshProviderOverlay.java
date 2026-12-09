package com.wms.analyzer.dsh;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.wms.analyzer.config.AppProperties;
import com.wms.analyzer.domain.AiModelConfig;
import com.wms.analyzer.domain.ApiFormat;
import com.wms.analyzer.domain.ThinkingLevel;
import com.wms.analyzer.repository.AiModelConfigRepository;
import com.wms.analyzer.util.CryptoUtil;
import com.wms.analyzer.util.TextUtil;

/**
 * 把「模型配置」页里的 {@code t_ai_model} 翻译成 DSH 内核的 provider 覆盖补丁。
 *
 * <p><b>为什么需要它。</b>内核发请求，所以 URL / 模型清单 / 密钥得让内核知道。ACP 的
 * {@code session/set_config_option} 只能在**内核已注册的路由**里挑一个，没法凭空塞一个新提供方；
 * 而内核的多提供方适配器 `llm-pi-ai` 恰好是一个普通的 patch 行 —— 它的 {@code config.providers}
 * 就是 {@code {baseURL, api, apiKeyEnv, models[]}}。既然补丁行可以被 {@code --patch} 覆盖，平台就能
 * 自己生成一层补丁，把页面上的配置送进去。于是"管理员在页面上配模型"这件事完全不变。
 *
 * <p><b>密钥怎么走。</b>补丁里**只写引用不写密钥**（{@code apiKeyEnv: WMS_AI_KEY_<id>}），
 * 真钥匙由本类解密后放进内核子进程的**环境变量**。内核的凭据解析顺序是
 * 「继承的环境变量 &gt; 托管的 {@code .credentials.yaml} &gt; 项目/用户 {@code .env}」，
 * 所以环境变量优先级最高、且密钥不落任何 DSH 自己的文件。
 * 代价是环境变量在子进程启动时固定：**改了 APIKey 要重启内核进程**，做不到即时生效
 * （指纹变化时由 {@link DshAcpClient} 在空闲时自动重启）。
 *
 * <p><b>写到哪。</b>只写 {@code app.dsh.working-dir}（默认 {@code ./data/dsh}）下的一个文件，
 * 和平台自己的运行期状态待在一起。**不碰被分析的仓库**，只读边界不动。
 *
 * <p><b>协议映射。</b>内核的多提供方适配器认三种传输协议，平台的 {@link ApiFormat} 有五种，
 * 能对上的三种直接映射；Gemini 与 Ollama 的原生协议没有对应，会在保存/提问时**明确报错并给出改法**，
 * 而不是悄悄拼一个必然失败的配置。
 */
@Component
public class DshProviderOverlay {

    private static final Logger log = LoggerFactory.getLogger(DshProviderOverlay.class);

    /** 生成文件的文件名。 */
    private static final String FILE_NAME = "wms-providers.patch.yml";
    /** 路由与环境变量名都按配置 id 生成，ASCII、稳定、唯一。 */
    private static final String ROUTE_PREFIX = "wms-";
    private static final String KEY_ENV_PREFIX = "WMS_AI_KEY_";

    private final AppProperties props;
    private final AiModelConfigRepository repository;

    public DshProviderOverlay(AppProperties props, AiModelConfigRepository repository) {
        this.props = props;
        this.repository = repository;
    }

    /** 一次准备好的一层补丁：文件路径 + 要注入的环境变量 + 指纹 + 默认路由。 */
    public static final class Prepared {
        private final Path patchFile;
        private final Map<String, String> env;
        private final String fingerprint;
        private final String defaultProvider;
        private final String defaultModel;

        Prepared(Path patchFile, Map<String, String> env, String fingerprint,
                 String defaultProvider, String defaultModel) {
            this.patchFile = patchFile;
            this.env = env;
            this.fingerprint = fingerprint;
            this.defaultProvider = defaultProvider;
            this.defaultModel = defaultModel;
        }

        public Path getPatchFile() {
            return patchFile;
        }

        /** 传给内核子进程的环境变量（含解密后的密钥）；只在内存里流转。 */
        public Map<String, String> getEnv() {
            return env;
        }

        /** 内容指纹：与内核进程当前用的一致就不用重启它。 */
        public String getFingerprint() {
            return fingerprint;
        }

        public String getDefaultProvider() {
            return defaultProvider;
        }

        public String getDefaultModel() {
            return defaultModel;
        }
    }

    /**
     * 按当前库里的配置生成补丁文件与环境变量。
     *
     * <p>每次内核启动前都要重新生成一遍：管理员可能刚在页面上改过。
     */
    public Prepared prepare() {
        List<AiModelConfig> enabled = new ArrayList<AiModelConfig>();
        for (AiModelConfig c : repository.findAllByOrderByIdAsc()) {
            if (c.getEnabled() == null || Boolean.TRUE.equals(c.getEnabled())) {
                enabled.add(c);
            }
        }
        if (enabled.isEmpty()) {
            throw new DshException("还没有启用的 AI 模型配置，内核没有可用的模型路由。"
                    + "请先到「模型配置」页面添加一个并勾选「启用」。");
        }

        AiModelConfig fallback = null;
        for (AiModelConfig c : enabled) {
            if (Boolean.TRUE.equals(c.getIsDefault())) {
                fallback = c;
                break;
            }
        }
        if (fallback == null) {
            fallback = enabled.get(0);
        }

        String secret = props.getSecurity().getSecret();
        Map<String, String> env = new LinkedHashMap<String, String>();
        StringBuilder yaml = new StringBuilder();
        yaml.append("# 由 wms-analyzer 自动生成，每次内核启动前重写 —— 请不要手改这个文件。\n");
        yaml.append("# 来源：「模型配置」页面（t_ai_model）。改配置请改页面，不要改这里。\n");
        yaml.append("# 注意：这个文件里**没有密钥**，只有密钥的环境变量名；\n");
        yaml.append("# 真钥匙由平台解密后放进内核子进程的环境变量（见 DshProviderOverlay）。\n");
        yaml.append("- id: llm-pi-ai\n");
        yaml.append("  name: \"@deepseek-ai/dsh-llm-pi-ai\"\n");
        yaml.append("  config:\n");
        yaml.append("    providers:\n");

        for (AiModelConfig c : enabled) {
            String route = routeFor(c);
            String api = apiFor(c.getApiFormat());
            String keyEnv = keyEnvFor(c);
            String key = CryptoUtil.decrypt(secret, c.getApiKeyEnc());
            if (TextUtil.isBlank(key)) {
                throw new DshException("模型配置「" + safeName(c) + "」还没有填 APIKey，"
                        + "内核无法用它发请求。请到「模型配置」页面补上。");
            }
            env.put(keyEnv, key);

            yaml.append("      ").append(route).append(":\n");
            yaml.append("        displayName: '").append(sq(safeName(c))).append("'\n");
            yaml.append("        api: ").append(api).append('\n');
            yaml.append("        baseURL: '").append(sq(baseUrlOf(c))).append("'\n");
            yaml.append("        apiKeyEnv: ").append(keyEnv).append('\n');
            yaml.append("        thinkingBudgets:\n");
            // 平台的「思考级别」本来就是"每轮想多久"的旋钮，这里原样搬过去：
            // 内核的 thinkingBudgets 收 minimal/low/medium/high 四个 token 预算
            yaml.append("          minimal: ").append(ThinkingLevel.LOW.getBudgetTokens()).append('\n');
            yaml.append("          low: ").append(ThinkingLevel.LOW.getBudgetTokens()).append('\n');
            yaml.append("          medium: ").append(ThinkingLevel.MEDIUM.getBudgetTokens()).append('\n');
            yaml.append("          high: ").append(ThinkingLevel.HIGH.getBudgetTokens()).append('\n');
            yaml.append("        models:\n");
            yaml.append("          - id: '").append(sq(modelNameOf(c))).append("'\n");
            yaml.append("            name: '").append(sq(modelNameOf(c))).append("'\n");
            Integer maxTokens = c.getMaxTokens();
            if (maxTokens != null && maxTokens > 0) {
                yaml.append("            maxTokens: ").append(maxTokens).append('\n');
            }
            // 只声明三档：OFF 落到 low，AUTO 不下发（用提供方默认），见 DshAgentEngine 的档位偏好表
            yaml.append("            reasoningEfforts:\n");
            yaml.append("              low: low\n");
            yaml.append("              medium: medium\n");
            yaml.append("              high: high\n");
        }

        yaml.append("- id: agent-default-model\n");
        yaml.append("  name: \"@deepseek-ai/dsh-agent-default-model\"\n");
        yaml.append("  config:\n");
        yaml.append("    provider: ").append(routeFor(fallback)).append('\n');
        yaml.append("    model: '").append(sq(modelNameOf(fallback))).append("'\n");
        yaml.append("    reasoningEffort: medium\n");

        String text = yaml.toString();
        Path dir = resolveWorkingDir();
        Path file = dir.resolve(FILE_NAME);
        try {
            Files.createDirectories(dir);
            Files.write(file, text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new DshException("写不出内核的 provider 补丁（" + file + "）：" + e.getMessage());
        }
        String fingerprint = sha256(text + "\u0000" + env.keySet() + "\u0000" + env.values());
        log.info("内核 provider 补丁已生成：{} 个路由，默认 {} / {}",
                enabled.size(), routeFor(fallback), modelNameOf(fallback));
        return new Prepared(file, env, fingerprint, routeFor(fallback), modelNameOf(fallback));
    }

    /** 这次会话要在内核里选哪条路由：返回 {@code [provider, model]} 的 JSON 串。 */
    public String routeValueFor(AiModelConfig config) {
        if (config == null) {
            return null;
        }
        apiFor(config.getApiFormat());   // 先校验协议能不能被内核服务，不支持就在这里明确报错
        return "[\"" + routeFor(config) + "\",\"" + jsonEscape(modelNameOf(config)) + "\"]";
    }

    /**
     * 平台的协议格式 → 内核的传输协议。
     *
     * <p>内核的多提供方适配器只挂三种协议（{@code openai-completions} / {@code openai-responses} /
     * {@code anthropic-messages}）。Gemini 与 Ollama 的原生协议不在其中 —— 但两家都提供 OpenAI 兼容端点，
     * 所以这里不是"不支持就完了"，而是告诉用户改填哪个地址。
     */
    public static String apiFor(ApiFormat format) {
        ApiFormat f = format == null ? ApiFormat.OPENAI : format;
        switch (f) {
            case OPENAI:
                return "openai-completions";
            case OPENAI_RESPONSE:
                return "openai-responses";
            case ANTHROPIC:
                return "anthropic-messages";
            case GEMINI:
                throw new DshException("内核不支持 Gemini 的原生协议（generateContent）。"
                        + "请把「服务地址」改成 Gemini 的 OpenAI 兼容端点，"
                        + "并把「API 格式」选成「OpenAI 兼容 (chat/completions)」。");
            case OLLAMA:
                throw new DshException("内核不支持 Ollama 的原生协议（/api/chat）。"
                        + "Ollama 自带 OpenAI 兼容端点，请把「服务地址」改成 http://<主机>:11434/v1 ，"
                        + "并把「API 格式」选成「OpenAI 兼容 (chat/completions)」。");
            default:
                throw new DshException("内核不认识这种 API 格式：" + f);
        }
    }

    /** 该协议能否被内核服务；给「模型配置」页做提示用。 */
    public static boolean supported(ApiFormat format) {
        try {
            apiFor(format);
            return true;
        } catch (DshException e) {
            return false;
        }
    }

    /** 内核侧的路由 id：用配置 id 而不是名字，避免中文/空格/重名带来的问题。 */
    public static String routeFor(AiModelConfig c) {
        return ROUTE_PREFIX + c.getId();
    }

    private static String keyEnvFor(AiModelConfig c) {
        return KEY_ENV_PREFIX + c.getId();
    }

    private Path resolveWorkingDir() {
        String dir = props.getDsh().getWorkingDir();
        return Paths.get(TextUtil.isBlank(dir) ? "./data/dsh" : dir.trim()).toAbsolutePath().normalize();
    }

    private static String safeName(AiModelConfig c) {
        String n = TextUtil.trimToNull(c.getName());
        return n == null ? ("模型 " + c.getId()) : n;
    }

    /**
     * 把页面上填的服务地址归一化成内核要的 <b>baseURL</b>。
     *
     * <p><b>这里必须转换，不能原样写进去。</b>平台历来允许三种填法（只填域名 / 填到 {@code /v1} /
     * 直接填完整端点），旧的自研客户端会自己把路径补全 —— 那层代码删掉之后，
     * "原样写"就会让"只填域名"的老配置打到 {@code https://api.deepseek.com/chat/completions} 上（404）。
     *
     * <p>内核用的是各家官方 SDK，补全规则与旧实现不同：
     * <ul>
     *   <li>OpenAI 系 SDK 只在 baseURL 后面接端点名，<b>自己不会补 {@code /v1}</b> ——
     *       所以 baseURL 得含 {@code /v1}；</li>
     *   <li>Anthropic 系 SDK 接的是 {@code /v1/messages}，即 baseURL 就是<b>根</b>，不该带 {@code /v1}。</li>
     * </ul>
     * 依据是内核自己的 provider 目录：{@code openai.js} 的默认 baseUrl 是
     * {@code https://api.openai.com/v1}，而 {@code anthropic.js} 的是 {@code https://api.anthropic.com}。
     */
    private String baseUrlOf(AiModelConfig c) {
        String base = trimSlashes(TextUtil.trimToNull(c.getBaseUrl()));
        if (base == null || base.isEmpty()) {
            throw new DshException("模型配置「" + safeName(c) + "」没有填服务地址。");
        }
        if (c.getApiFormat() == ApiFormat.ANTHROPIC) {
            // 根 / …/v1 / …/v1/messages 三种填法都收（旧实现用 /v1/messages）
            if (base.endsWith("/v1/messages")) {
                base = base.substring(0, base.length() - "/v1/messages".length());
            } else if (base.endsWith("/messages")) {
                base = base.substring(0, base.length() - "/messages".length());
            }
            if (base.endsWith("/v1")) {
                base = base.substring(0, base.length() - "/v1".length());
            }
            return trimSlashes(base);
        }
        // OpenAI 两种协议：先剥掉可能已经写上的完整端点，再把根补到内核要的样子
        String endpoint = c.getApiFormat() == ApiFormat.OPENAI_RESPONSE ? "/responses" : "/chat/completions";
        if (base.endsWith(endpoint)) {
            return base.substring(0, base.length() - endpoint.length());
        }
        // 末段已经是版本号（v1 / v1beta）或网关的习惯写法时，它本身就是根
        String last = base.substring(base.lastIndexOf('/') + 1);
        boolean isRootAlready = last.matches("v\\d+([a-zA-Z]+)?")
                || "openai".equals(last) || "compatible-mode".equals(last);
        return isRootAlready ? base : base + "/v1";
    }

    /** 去掉结尾的斜杠；空串与 null 都返回 null。 */
    private static String trimSlashes(String url) {
        if (url == null) {
            return null;
        }
        String u = url.trim();
        while (u.endsWith("/") && u.length() > 0) {
            u = u.substring(0, u.length() - 1);
        }
        return u;
    }

    private static String modelNameOf(AiModelConfig c) {
        String m = TextUtil.trimToNull(c.getModelName());
        if (m == null) {
            throw new DshException("模型配置「" + safeName(c) + "」没有填模型名。");
        }
        return m;
    }

    /**
     * YAML 单引号标量：只需把 {@code '} 写成 {@code ''}，其余字符（含反斜杠、冒号）都是字面量。
     *
     * <p>但换行与制表符要先压成空格：单引号标量里的换行会被 YAML 折叠、还会把缩进串味，
     * 一个名字里混进换行就能让整份补丁解析失败、内核起不来 —— 而这是管理员随手填的字段。
     */
    private static String sq(String s) {
        return s == null ? "" : flatten(s).replace("'", "''");
    }

    private static String jsonEscape(String s) {
        if (s == null) {
            return "";
        }
        return flatten(s).replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /** 把换行/制表符压成空格：这些字符在这两种标量里都是"会改变结构"的。 */
    private static String flatten(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            sb.append(ch == '\r' || ch == '\n' || ch == '\t' ? ' ' : ch);
        }
        return sb.toString();
    }

    private static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            // 拿不到摘要不该拦住一次提问：退化成内容本身当指纹（比较用，不需要密码学强度）
            return Integer.toHexString(text.hashCode());
        }
    }
}
