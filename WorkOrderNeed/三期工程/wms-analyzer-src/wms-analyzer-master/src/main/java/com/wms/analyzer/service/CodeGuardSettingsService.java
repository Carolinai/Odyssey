package com.wms.analyzer.service;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.wms.analyzer.domain.AppUser;
import com.wms.analyzer.domain.SysConfig;
import com.wms.analyzer.repository.SysConfigRepository;

/**
 * 「代码防套取」的参数：总开关、单次/每日代码额度、异常提取检测阈值、熔断时长。
 *
 * <p><b>为什么放库里而不是 application.yml</b>：这些是随项目和人员调整的安全策略，
 * 改一次不该要求重启服务；而且改的人应该是<b>系统管理员</b>（页面「代码防套取」），
 * 不是能登上服务器改配置文件的人。值存在现成的 {@code t_sys_config} 键值表里，改完立即生效。
 *
 * <p>首次启动会用下面的推荐值初始化；之后一律以库里的值为准。
 * 额度/阈值填 {@code 0} 表示该项不限制（总开关关掉则两层都不生效）。
 */
@Service
public class CodeGuardSettingsService {

    private static final Logger log = LoggerFactory.getLogger(CodeGuardSettingsService.class);

    private static final String K_ENABLED = "code-guard.enabled";
    private static final String K_LINES_PER_ASK = "code-guard.lines-per-ask";
    private static final String K_LINES_PER_DAY = "code-guard.lines-per-day";
    private static final String K_ASKS_PER_10MIN = "code-guard.asks-per-10-min";
    private static final String K_FILES_PER_10MIN = "code-guard.files-per-10-min";
    private static final String K_BLOCK_MINUTES = "code-guard.block-minutes";
    private static final String K_UPDATED_BY = "code-guard.updated-by";
    private static final String K_UPDATED_AT = "code-guard.updated-at";

    private static final String REMARK = "代码防套取配置，由系统管理员在「代码防套取」页维护";

    /** 推荐值：首次启动写入，也是页面上「恢复推荐值」用的那一套。 */
    public static final boolean DEFAULT_ENABLED = true;
    public static final int DEFAULT_LINES_PER_ASK = 300;
    public static final int DEFAULT_LINES_PER_DAY = 3000;
    public static final int DEFAULT_ASKS_PER_10MIN = 20;
    public static final int DEFAULT_FILES_PER_10MIN = 60;
    public static final int DEFAULT_BLOCK_MINUTES = 30;

    /** 各字段的上限：防止填成天文数字等于关掉限制（上限本身也够宽松）。 */
    public static final int MAX_LINES_PER_ASK = 5000;
    public static final int MAX_LINES_PER_DAY = 100000;
    public static final int MAX_ASKS_PER_10MIN = 2000;
    public static final int MAX_FILES_PER_10MIN = 10000;
    public static final int MAX_BLOCK_MINUTES = 1440;

    private final SysConfigRepository repository;
    private final AuditService auditService;
    private final Object lock = new Object();

    /** 缓存当前生效值：判断额度/阈值的地方每次提问都会读到，不能每次都查库。 */
    private volatile Settings cache;

    public CodeGuardSettingsService(SysConfigRepository repository, AuditService auditService) {
        this.repository = repository;
        this.auditService = auditService;
    }

    /** 当前生效的配置（第一次访问时从库里读，缺的键用推荐值补上）。 */
    public Settings current() {
        Settings s = cache;
        if (s == null) {
            synchronized (lock) {
                if (cache == null) {
                    cache = load();
                }
                s = cache;
            }
        }
        return s;
    }

    /** 推荐值（页面上「恢复推荐值」用）。 */
    public Settings defaults() {
        return new Settings(DEFAULT_ENABLED, DEFAULT_LINES_PER_ASK, DEFAULT_LINES_PER_DAY,
                DEFAULT_ASKS_PER_10MIN, DEFAULT_FILES_PER_10MIN, DEFAULT_BLOCK_MINUTES);
    }

    /** 上限（页面上作为输入框的 max，服务端保存时也会再校验一次）。 */
    public Map<String, Object> limits() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("linesPerAsk", MAX_LINES_PER_ASK);
        m.put("linesPerDay", MAX_LINES_PER_DAY);
        m.put("asksPer10Min", MAX_ASKS_PER_10MIN);
        m.put("filesPer10Min", MAX_FILES_PER_10MIN);
        m.put("blockMinutes", MAX_BLOCK_MINUTES);
        return m;
    }

    /**
     * 保存配置（只应由系统管理员的接口调用）。
     *
     * <p>先整体校验再落库，避免存进一半；成功后刷新缓存并往审计里记一条变更摘要。
     *
     * @param who 改配置的人，用于审计留痕
     */
    public Settings save(boolean enabled, int linesPerAsk, int linesPerDay, int asksPer10Min,
                         int filesPer10Min, int blockMinutes, AppUser who) {
        checkRange("单次回答的代码行数上限", linesPerAsk, MAX_LINES_PER_ASK);
        checkRange("每天的代码行数额度", linesPerDay, MAX_LINES_PER_DAY);
        checkRange("10 分钟提问次数阈值", asksPer10Min, MAX_ASKS_PER_10MIN);
        checkRange("10 分钟精读文件数阈值", filesPer10Min, MAX_FILES_PER_10MIN);
        checkRange("熔断时长", blockMinutes, MAX_BLOCK_MINUTES);

        Settings next = new Settings(enabled, linesPerAsk, linesPerDay, asksPer10Min, filesPer10Min, blockMinutes);
        Settings old = current();
        synchronized (lock) {
            write(K_ENABLED, String.valueOf(enabled));
            write(K_LINES_PER_ASK, String.valueOf(linesPerAsk));
            write(K_LINES_PER_DAY, String.valueOf(linesPerDay));
            write(K_ASKS_PER_10MIN, String.valueOf(asksPer10Min));
            write(K_FILES_PER_10MIN, String.valueOf(filesPer10Min));
            write(K_BLOCK_MINUTES, String.valueOf(blockMinutes));
            write(K_UPDATED_BY, who == null ? "" : who.getDisplayName());
            write(K_UPDATED_AT, new SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date()));
            cache = next;
        }

        String detail = diff(old, next);
        log.info("代码防套取配置已更新：{}", detail);
        if (who != null) {
            auditService.recordSetting(who.getDisplayName(), who.getId(), detail, "安全配置变更");
        }
        return next;
    }

    /** 上次改动的人和时间，页面上显示一行；权威记录在「操作审计」里。 */
    public String lastChangeText() {
        String who = readText(K_UPDATED_BY);
        String at = readText(K_UPDATED_AT);
        if (who == null && at == null) {
            return "当前是首次启动写入的推荐值，还没有人改过";
        }
        return "上次修改：" + (who == null ? "（未知）" : who) + " " + (at == null ? "" : at);
    }

    private Settings load() {
        Settings s = new Settings(
                readBool(K_ENABLED, DEFAULT_ENABLED),
                readInt(K_LINES_PER_ASK, DEFAULT_LINES_PER_ASK, MAX_LINES_PER_ASK),
                readInt(K_LINES_PER_DAY, DEFAULT_LINES_PER_DAY, MAX_LINES_PER_DAY),
                readInt(K_ASKS_PER_10MIN, DEFAULT_ASKS_PER_10MIN, MAX_ASKS_PER_10MIN),
                readInt(K_FILES_PER_10MIN, DEFAULT_FILES_PER_10MIN, MAX_FILES_PER_10MIN),
                readInt(K_BLOCK_MINUTES, DEFAULT_BLOCK_MINUTES, MAX_BLOCK_MINUTES));
        log.info("代码防套取配置：总开关={}，单次上限={} 行，每日额度={} 行，10 分钟阈值={} 次提问 / {} 个文件，熔断={} 分钟",
                s.isEnabled(), s.getLinesPerAsk(), s.getLinesPerDay(), s.getAsksPer10Min(),
                s.getFilesPer10Min(), s.getBlockMinutes());
        return s;
    }

    /** 读一个文本键；没有或空串都算 null。 */
    private String readText(String key) {
        Optional<SysConfig> row = repository.findByConfigKey(key);
        if (!row.isPresent()) {
            return null;
        }
        String v = row.get().getConfigValue();
        if (v == null) {
            return null;
        }
        v = v.trim();
        return v.isEmpty() ? null : v;
    }

    private boolean readBool(String key, boolean def) {
        Optional<SysConfig> row = repository.findByConfigKey(key);
        if (!row.isPresent()) {
            write(key, String.valueOf(def));
            return def;
        }
        String v = row.get().getConfigValue();
        return v == null ? def : "true".equalsIgnoreCase(v.trim());
    }

    private int readInt(String key, int def, int max) {
        Optional<SysConfig> row = repository.findByConfigKey(key);
        if (!row.isPresent()) {
            write(key, String.valueOf(def));
            return def;
        }
        int v;
        try {
            v = Integer.parseInt(row.get().getConfigValue().trim());
        } catch (RuntimeException e) {
            log.warn("代码防套取配置 {} 的值不是整数，按推荐值 {} 处理", key, def);
            return def;
        }
        if (v < 0 || v > max) {
            log.warn("代码防套取配置 {} 的值 {} 超出 0~{}，按推荐值 {} 处理", key, v, max, def);
            return def;
        }
        return v;
    }

    /** 键不存在就写一条，让页面上看到的配置和库里的记录一致。 */
    private void write(String key, String value) {
        SysConfig row = repository.findByConfigKey(key).orElseGet(SysConfig::new);
        row.setConfigKey(key);
        row.setConfigValue(value);
        row.setRemark(REMARK);
        repository.save(row);
    }

    private void checkRange(String name, int value, int max) {
        if (value < 0 || value > max) {
            throw new IllegalArgumentException(name + "要在 0 ~ " + max + " 之间（0 表示不限制），当前填的是 " + value);
        }
    }

    /** 拼一句人话的变更摘要，进审计和日志。 */
    private String diff(Settings a, Settings b) {
        List<String> parts = new ArrayList<String>();
        if (a.isEnabled() != b.isEnabled()) {
            parts.add("总开关 " + (a.isEnabled() ? "开" : "关") + " → " + (b.isEnabled() ? "开" : "关"));
        }
        if (a.getLinesPerAsk() != b.getLinesPerAsk()) {
            parts.add("单次上限 " + a.getLinesPerAsk() + " → " + b.getLinesPerAsk() + " 行");
        }
        if (a.getLinesPerDay() != b.getLinesPerDay()) {
            parts.add("每日额度 " + a.getLinesPerDay() + " → " + b.getLinesPerDay() + " 行");
        }
        if (a.getAsksPer10Min() != b.getAsksPer10Min()) {
            parts.add("10 分钟提问阈值 " + a.getAsksPer10Min() + " → " + b.getAsksPer10Min() + " 次");
        }
        if (a.getFilesPer10Min() != b.getFilesPer10Min()) {
            parts.add("10 分钟文件阈值 " + a.getFilesPer10Min() + " → " + b.getFilesPer10Min() + " 个");
        }
        if (a.getBlockMinutes() != b.getBlockMinutes()) {
            parts.add("熔断时长 " + a.getBlockMinutes() + " → " + b.getBlockMinutes() + " 分钟");
        }
        if (parts.isEmpty()) {
            return "代码防套取配置：原值提交，没有变化";
        }
        return "修改代码防套取配置：" + join(parts);
    }

    private static String join(List<String> parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (sb.length() > 0) {
                sb.append("；");
            }
            sb.append(p);
        }
        return sb.toString();
    }

    /** 一份不可变的配置快照。 */
    public static class Settings {

        private final boolean enabled;
        private final int linesPerAsk;
        private final int linesPerDay;
        private final int asksPer10Min;
        private final int filesPer10Min;
        private final int blockMinutes;

        Settings(boolean enabled, int linesPerAsk, int linesPerDay,
                 int asksPer10Min, int filesPer10Min, int blockMinutes) {
            this.enabled = enabled;
            this.linesPerAsk = linesPerAsk;
            this.linesPerDay = linesPerDay;
            this.asksPer10Min = asksPer10Min;
            this.filesPer10Min = filesPer10Min;
            this.blockMinutes = blockMinutes;
        }

        /** 总开关：关掉后代码额度与异常检测两层都不生效。 */
        public boolean isEnabled() {
            return enabled;
        }

        /** 单次回答最多展示的代码行数；0 = 不限。 */
        public int getLinesPerAsk() {
            return linesPerAsk;
        }

        /** 每个账号每天最多展示的代码行数；0 = 不限。 */
        public int getLinesPerDay() {
            return linesPerDay;
        }

        /** 10 分钟内提问次数告警阈值；0 = 关闭该规则。 */
        public int getAsksPer10Min() {
            return asksPer10Min;
        }

        /** 10 分钟内精读不同文件数告警阈值；0 = 关闭该规则。 */
        public int getFilesPer10Min() {
            return filesPer10Min;
        }

        /** 触发熔断时暂停提问的分钟数；0 = 只告警不停用。 */
        public int getBlockMinutes() {
            return blockMinutes;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("enabled", Boolean.valueOf(enabled));
            m.put("linesPerAsk", Integer.valueOf(linesPerAsk));
            m.put("linesPerDay", Integer.valueOf(linesPerDay));
            m.put("asksPer10Min", Integer.valueOf(asksPer10Min));
            m.put("filesPer10Min", Integer.valueOf(filesPer10Min));
            m.put("blockMinutes", Integer.valueOf(blockMinutes));
            return m;
        }
    }
}
