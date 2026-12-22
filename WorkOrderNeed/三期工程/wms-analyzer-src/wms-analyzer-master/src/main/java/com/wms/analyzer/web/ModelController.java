package com.wms.analyzer.web;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.wms.analyzer.config.AppProperties;
import com.wms.analyzer.domain.AiModelConfig;
import com.wms.analyzer.domain.ApiFormat;
import com.wms.analyzer.domain.AppUser;
import com.wms.analyzer.domain.ThinkingLevel;
import com.wms.analyzer.dsh.DshException;
import com.wms.analyzer.dsh.DshProviderOverlay;
import com.wms.analyzer.repository.AiModelConfigRepository;
import com.wms.analyzer.service.DshAgentEngine;
import com.wms.analyzer.util.CryptoUtil;
import com.wms.analyzer.util.TextUtil;

/**
 * AI 模型接入配置：URL / API 格式 / APIKey / 模型名。
 *
 * <p>这张表就是**内核对谁发请求**的唯一来源：保存了什么，内核的 provider 路由就由
 * {@link DshProviderOverlay} 按它生成（见 {@code docs/adr/0006-dsh-agent-kernel.md}）。
 * 所以"测试连接"也是真的走一次内核，而不是平台自己发一个 HTTP 请求。
 */
@RestController
@RequestMapping("/api/models")
public class ModelController {

    private static final Logger log = LoggerFactory.getLogger(ModelController.class);

    private final AiModelConfigRepository repository;
    private final DshAgentEngine agentEngine;
    private final AppProperties props;
    private final SessionSupport sessionSupport;

    public ModelController(AiModelConfigRepository repository,
                           DshAgentEngine agentEngine,
                           AppProperties props,
                           SessionSupport sessionSupport) {
        this.repository = repository;
        this.agentEngine = agentEngine;
        this.props = props;
        this.sessionSupport = sessionSupport;
    }

    /** 下拉框选项元数据。 */
    @GetMapping("/meta")
    public Map<String, Object> meta() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        List<Map<String, Object>> formats = new ArrayList<Map<String, Object>>();
        for (ApiFormat f : ApiFormat.values()) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("value", f.name());
            item.put("label", f.getLabel());
            // 内核只认三种传输协议，Gemini / Ollama 的原生协议不在其中（两家都有 OpenAI 兼容端点）。
            // 前端据此把不能用的那两项标灰，而不是让人填完再被拒。
            item.put("supported", Boolean.valueOf(DshProviderOverlay.supported(f)));
            formats.add(item);
        }
        m.put("apiFormats", formats);

        List<Map<String, Object>> levels = new ArrayList<Map<String, Object>>();
        for (ThinkingLevel l : ThinkingLevel.values()) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("value", l.name());
            item.put("label", l.getLabel());
            levels.add(item);
        }
        m.put("thinkingLevels", levels);

        return m;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (AiModelConfig c : repository.findAllByOrderByIdAsc()) {
            out.add(describe(c));
        }
        return out;
    }

    @PostMapping
    public Map<String, Object> save(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        Long id = body.get("id") == null ? null : Long.valueOf(String.valueOf(body.get("id")));
        boolean isNew = id == null;
        AiModelConfig c = id == null ? new AiModelConfig()
                : repository.findById(id).orElseThrow(() -> new IllegalArgumentException("模型配置不存在"));

        c.setName(required(str(body.get("name")), "名称不能为空"));
        c.setBaseUrl(required(str(body.get("baseUrl")), "服务地址不能为空"));
        c.setModelName(required(str(body.get("modelName")), "模型名不能为空"));
        ApiFormat format = parseEnum(ApiFormat.class, str(body.get("apiFormat")), ApiFormat.OPENAI);
        // 内核只认三种传输协议，不支持的在**保存这一步**就说清楚，别等到提问时才炸。
        // 转成 IllegalArgumentException 是为了走 GlobalExceptionHandler 的 400 分支，把原文带给用户。
        try {
            DshProviderOverlay.apiFor(format);
        } catch (DshException e) {
            // 保存被拒也要留痕：页面上只弹一条错误，事后查不出是谁想存哪种协议
            log.warn("管理员 {}「{}」保存模型配置被拒：ApiFormat={} 内核不支持该传输协议（{}）",
                    admin.getId(), admin.getUsername(), format, e.getMessage());
            throw new IllegalArgumentException(e.getMessage());
        }
        c.setApiFormat(format);
        // 留空 = 交给内核（存 null）。别改回"没填就保留旧值"：那样用户清空输入框也去不掉已存的数字。
        c.setMaxTokens(parseMaxTokens(body.get("maxTokens")));
        Boolean oldEnabled = c.getEnabled();
        if (body.get("enabled") != null) {
            c.setEnabled(Boolean.valueOf(String.valueOf(body.get("enabled"))));
        }
        String apiKey = TextUtil.trimToNull(str(body.get("apiKey")));
        if (apiKey != null) {
            c.setApiKeyEnc(CryptoUtil.encrypt(props.getSecurity().getSecret(), apiKey));
        }
        boolean makeDefault = body.get("isDefault") != null
                && Boolean.parseBoolean(String.valueOf(body.get("isDefault")));
        AiModelConfig saved = repository.save(c);
        if (makeDefault) {
            setDefault(saved.getId());
            saved.setIsDefault(Boolean.TRUE);
        } else if (saved.getIsDefault() == null) {
            saved.setIsDefault(Boolean.FALSE);
            saved = repository.save(saved);
        }
        // 这一页改的是所有人的提问用哪个模型，页面上看不出"谁在什么时候改了哪个配置"，所以逐一记下来。
        // 密钥只说"更新了/没变"，明文与掩码都不进日志。
        log.info("管理员 {}「{}」{}模型配置：id={} 名称={} ApiFormat={} baseUrl={} 模型名={} 启用={} {} 设为默认={}",
                admin.getId(), admin.getUsername(), isNew ? "新建" : "更新",
                saved.getId(), saved.getName(), saved.getApiFormat(), saved.getBaseUrl(), saved.getModelName(),
                saved.getEnabled(), apiKey == null ? "密钥未变" : "密钥已更新", makeDefault);
        if (!isNew && oldEnabled != null && !oldEnabled.equals(saved.getEnabled())) {
            log.info("管理员 {}「{}」把模型配置 {}「{}」的启用状态从 {} 改为 {}",
                    admin.getId(), admin.getUsername(), saved.getId(), saved.getName(),
                    oldEnabled, saved.getEnabled());
        }
        return describe(saved);
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable Long id, HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        // 先读一遍只为了把名字等信息写进日志（删完就查不到了）；读不影响删除本身的行为
        AiModelConfig c = repository.findById(id).orElse(null);
        repository.deleteById(id);
        log.info("管理员 {}「{}」删除模型配置：id={} 名称={} ApiFormat={} baseUrl={} 模型名={}",
                admin.getId(), admin.getUsername(), id,
                c == null ? "(库里没有这条记录)" : c.getName(),
                c == null ? "-" : c.getApiFormat(),
                c == null ? "-" : c.getBaseUrl(),
                c == null ? "-" : c.getModelName());
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        return m;
    }

    @PostMapping("/{id}/default")
    public Map<String, Object> makeDefault(@PathVariable Long id, HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        setDefault(id);
        AiModelConfig c = repository.findById(id).orElseThrow(() -> new IllegalArgumentException("模型配置不存在"));
        log.info("管理员 {}「{}」把模型配置设为默认：id={} 名称={} ApiFormat={} baseUrl={} 模型名={}",
                admin.getId(), admin.getUsername(), c.getId(), c.getName(),
                c.getApiFormat(), c.getBaseUrl(), c.getModelName());
        return describe(c);
    }

    /**
     * 连通性测试：真的让内核用这份配置说一句话。
     *
     * <p>比原来"平台自己发一次请求"更严格，也更有用：能被平台发出去不等于内核能用同一个
     * 地址与模型名发出去，而真正会去发请求的是内核。
     */
    @PostMapping("/{id}/test")
    public Map<String, Object> test(@PathVariable Long id,
                                    @RequestBody(required = false) Map<String, String> body,
                                    HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        AiModelConfig c = repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("模型配置不存在"));
        ThinkingLevel level = ThinkingLevel.parse(body == null ? null : body.get("thinkingLevel"));
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        long t0 = System.currentTimeMillis();
        // 测试连接会真的起一次内核会话，慢或失败都要能对上"谁测的哪份配置、端点在哪"
        log.info("管理员 {}「{}」开始测试模型连接：id={} 名称={} 模型名={} 端点={} 思考级别={}",
                admin.getId(), admin.getUsername(), c.getId(), c.getName(), c.getModelName(), c.getBaseUrl(), level);
        try {
            String reply = agentEngine.probe(c, level);
            c.setLastTestTime(new Date());
            c.setLastTestResult("成功: " + TextUtil.truncate(reply, 200));
            repository.save(c);
            m.put("success", Boolean.TRUE);
            m.put("reply", reply);
            long elapsed = System.currentTimeMillis() - t0;
            m.put("elapsedMs", elapsed);
            // 只记返回了多少字符：模型正文不进日志
            log.info("模型连接测试成功：id={} 名称={} 模型名={} 耗时 {} ms，返回 {} 字符",
                    c.getId(), c.getName(), c.getModelName(), elapsed, reply == null ? 0 : reply.length());
        } catch (Exception e) {
            String msg = TextUtil.truncate(String.valueOf(e.getMessage()), 600);
            c.setLastTestTime(new Date());
            c.setLastTestResult("失败: " + msg);
            repository.save(c);
            m.put("success", Boolean.FALSE);
            m.put("message", msg);
            long elapsed = System.currentTimeMillis() - t0;
            m.put("elapsedMs", elapsed);
            // 内核上还有提问在跑时会走到这里（换 provider 必须换进程，被明确拒绝）：原因原文照记，便于对账
            log.warn("模型连接测试失败：id={} 名称={} 模型名={} 端点={} 耗时 {} ms，原因：{}",
                    c.getId(), c.getName(), c.getModelName(), c.getBaseUrl(), elapsed, msg);
        }
        return m;
    }

    private void setDefault(Long id) {
        for (AiModelConfig c : repository.findAll()) {
            boolean shouldBeDefault = c.getId().equals(id);
            if (!Boolean.valueOf(shouldBeDefault).equals(c.getIsDefault())) {
                c.setIsDefault(shouldBeDefault);
                repository.save(c);
            }
        }
    }

    private Map<String, Object> describe(AiModelConfig c) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", c.getId());
        m.put("name", c.getName());
        m.put("baseUrl", c.getBaseUrl());
        m.put("apiFormat", c.getApiFormat() == null ? null : c.getApiFormat().name());
        m.put("apiFormatLabel", c.getApiFormat() == null ? null : c.getApiFormat().getLabel());
        m.put("modelName", c.getModelName());
        m.put("maxTokens", c.getMaxTokens());
        m.put("enabled", c.getEnabled());
        m.put("isDefault", c.getIsDefault());
        m.put("lastTestTime", c.getLastTestTime());
        m.put("lastTestResult", c.getLastTestResult());
        // 只回显掩码，绝不把明文 Key 发到浏览器
        String key = CryptoUtil.decrypt(props.getSecurity().getSecret(), c.getApiKeyEnc());
        m.put("apiKeyMasked", TextUtil.maskSecret(key));
        m.put("hasApiKey", !TextUtil.isBlank(c.getApiKeyEnc()));
        return m;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    /**
     * 最大输出 tokens：留空（或 0）表示"交给内核"，存 null —— 覆盖层只在 &gt; 0 时才写这个字段，
     * 不写时内核回退到适配器默认值（32,768，见 {@code dsh-llm-pi-ai} 的 DEFAULT_MAX_TOKENS）。
     *
     * <p>填了就必须校验：手抖填成 100 的后果很具体 —— 模型每次回答都在半句上被截断，
     * 而页面上看不出任何异常。上限取 131072，比内核自己的回退值宽一档，留给将来更大的模型。
     */
    private static Integer parseMaxTokens(Object raw) {
        String v = str(raw);
        if (TextUtil.isBlank(v)) {
            return null;
        }
        int n;
        try {
            n = Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("最大输出 tokens 需要填整数，留空表示交给内核");
        }
        if (n == 0) {
            return null;
        }
        if (n < 256 || n > 131072) {
            throw new IllegalArgumentException("最大输出 tokens 需要在 256 到 131072 之间，留空表示交给内核");
        }
        return n;
    }

    private static String required(String v, String message) {
        if (TextUtil.isBlank(v)) {
            throw new IllegalArgumentException(message);
        }
        return v.trim();
    }

    private static <E extends Enum<E>> E parseEnum(Class<E> type, String value, E def) {
        if (TextUtil.isBlank(value)) {
            return def;
        }
        try {
            return Enum.valueOf(type, value.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return def;
        }
    }
}
