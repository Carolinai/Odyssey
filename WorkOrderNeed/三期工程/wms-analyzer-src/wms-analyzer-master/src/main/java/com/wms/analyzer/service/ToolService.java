package com.wms.analyzer.service;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wms.analyzer.ai.AiToolDef;
import com.wms.analyzer.config.AppProperties;
import com.wms.analyzer.domain.Attachment;
import com.wms.analyzer.util.FileTextUtil;
import com.wms.analyzer.util.TextUtil;

/**
 * 暴露给 AI 的<strong>只读</strong>工具集。
 *
 * <p>安全设计（对应需求 6：不允许改代码、提交代码、打包下载）：
 * <ol>
 *   <li>工具清单是白名单，全部只有“读”语义，没有任何写文件 / 执行命令 / 打包 / 提交的能力；</li>
 *   <li>所有路径参数都要经过 {@link #resolve} 做规范化 + 前缀校验，无法跳出工作副本；</li>
 *   <li>不接受绝对路径、盘符、UNC 路径，也不跟随符号链接跳出根目录；</li>
 *   <li>单次调用输出有字符上限，避免把上下文撑爆，也避免被诱导 dump 整个仓库；</li>
 *   <li>模型只能拿到这些工具的返回文本，不存在“模型执行代码”的通道。</li>
 * </ol>
 */
@Service
public class ToolService {

    private static final Logger log = LoggerFactory.getLogger(ToolService.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 这些目录不参与检索（依赖包、构建产物、IDE 元数据等）。 */
    private static final Set<String> SKIP_DIRS = new HashSet<String>(Arrays.asList(
            ".git", ".svn", ".hg", "node_modules", "target", "build", "dist", "out", "output",
            ".idea", ".vscode", ".settings", ".gradle", "bin", "obj", "coverage", ".next", ".nuxt",
            "__pycache__", "venv", ".venv", "vendor", ".mvn", "logs"));

    /** 参与检索的文本类扩展名。 */
    private static final Set<String> TEXT_EXT = new HashSet<String>(Arrays.asList(
            "java", "kt", "groovy", "scala", "xml", "yml", "yaml", "properties", "sql", "json",
            "js", "jsx", "ts", "tsx", "vue", "html", "htm", "css", "scss", "less", "md", "txt",
            "sh", "bat", "cmd", "py", "go", "rs", "c", "cpp", "h", "cs", "php", "rb", "gradle",
            "jsp", "ftl", "vm", "thymeleaf", "conf", "config", "ini", "env", "gitignore", "log"));

    /**
     * 全文检索（{@code search_code}）单个文件的最大体积，超过就跳过它的内容、只在结果里报个数。
     *
     * <p>这不是"AI 能读多少"的限制：{@code read_file} 照样能整份读（上限见 {@link #MAX_READ_BYTES}）。
     * 区别在于检索是**每个文件都要读一遍**的操作 —— 几 MB 的升级 SQL 脚本会把一次搜索从几百毫秒
     * 拖到几秒，而它们几乎不会回答"这段 Java 逻辑在哪"。
     */
    private static final long MAX_SEARCH_FILE_BYTES = 2L * 1024L * 1024L;

    /** 单次检索允许扫描的文本总量：防跑飞的护栏，正常仓库一次检索远达不到。 */
    private static final long MAX_SEARCH_SCAN_BYTES = 2048L * 1024L * 1024L;

    /** 单次检索 / 查文件最多遍历多少个文件。 */
    private static final int MAX_WALK_FILES = 200000;

    /** 目录树一次最多列多少行、最深能递归几层（读取不设安全上限，这里只是结果的体量护栏）。 */
    private static final int MAX_TREE_LINES = 4000;
    private static final int MAX_DIR_DEPTH = 10;

    /** 一次工具调用最多回报的匹配条数上限。 */
    private static final int MAX_RESULTS_CAP = 1000;

    /**
     * 命中行如果是「块」的开头（MyBatis 的 select/insert/update/delete/sql/resultMap、Java 类或方法），
     * 就把整块展开到结尾，最多这么多行。
     *
     * <p>起因是一次真实提问：模型搜 {@code calcTotalRecQty} 只看到
     * {@code <select id="calcTotalRecQty" ...>} 和 {@code select tr.doc_line_id as line_id,} 两行，
     * 而真正的过滤条件 {@code tr.tr_type = 'REC' and tr.tr_status = 99} 在下面第 5 行 ——
     * 默认"前后各 1 行"的片段让模型以为"读到这里就没了"，于是给不出 SQL、只能含糊收尾。
     * SQL / XML 这类块的关键信息本来就不在开头那一行，必须整块给。
     */
    private static final int MAX_BLOCK_LINES = 60;

    /** 一次检索里所有块展开加起来最多多少行：防止展开把结果顶到单次输出字符上限，反而把后面的文件挤掉。 */
    private static final int MAX_BLOCK_LINES_TOTAL = 320;

    /** 能被整块展开的 MyBatis / XML 标签。 */
    private static final String[] BLOCK_TAGS = { "select", "insert", "update", "delete", "sql", "resultMap" };

    /**
     * 单次 {@code read_file} / {@code read_log} 能读的行数上限。
     *
     * <p>刻意放到几乎等于"没有上限"：**代码安全策略管的是输出侧**（回答里能展示多少行，
     * 见 {@link AnswerCodeGuard}），不是读取侧。多读几行代码不是套取，读得多不该被拦。
     *
     * <p>真正会约束"一次拿回多少行"的是 {@code app.ai.max-tool-output-chars} 的字符预算，
     * 那是模型上下文窗口的物理约束；超了会明确告诉模型用 {@code startLine} 接着读，
     * 所以多读几轮就能读完整个文件。
     */
    private static final int MAX_READ_LINES = 20000;

    /** 单个文件超过该大小直接拒读（内存保护，不是安全策略）。 */
    private static final long MAX_READ_BYTES = 16L * 1024L * 1024L;

    /** 视为敏感（可能含密钥/凭据）的文件扩展名，一律不读取、不检索、不列出。 */
    private static final Set<String> SENSITIVE_EXT = new HashSet<String>(Arrays.asList(
            ".pem", ".key", ".p12", ".pfx", ".jks", ".keystore", ".p8", ".ppk", ".asc"));

    /** 文件名（精确或前缀）命中即视为敏感。 */
    private static final Set<String> SENSITIVE_NAMES = new HashSet<String>(Arrays.asList(
            ".env", ".netrc", ".pgpass", "git-credentials", ".git-credentials",
            "credentials", "credentials.json"));

    private final AppProperties props;
    private final AttachmentService attachmentService;

    /**
     * "git grep 回退到内置扫描"这件事有没有记过 WARN。
     *
     * <p>部署机上没装 git 时，每一次 {@code search_code} 都会回退 —— 实测一天 897 行一模一样的
     * WARN，把真正要看的行全淹了。首次记 WARN 是必要的（"这台机器上没有可用的 git"得一眼可见），
     * 之后每一次都是同一个原因，记 DEBUG 就够；真有人把 git 装上、某次调用成功之后又失败，
     * 那是一次新情况，标志复位后还会再记一次 WARN。
     */
    private final java.util.concurrent.atomic.AtomicBoolean gitGrepFallbackLogged =
            new java.util.concurrent.atomic.AtomicBoolean();

    public ToolService(AppProperties props, AttachmentService attachmentService) {
        this.props = props;
        this.attachmentService = attachmentService;
    }

    // ------------------------------------------------------------ 工具定义

    public List<AiToolDef> definitions() {
        List<AiToolDef> defs = new ArrayList<AiToolDef>();
        defs.add(new AiToolDef("list_projects", "列出当前可分析的项目（后端/PC/PDA）、各自的分支与最新提交，"
                + "以及各项目的顶层目录结构。这份信息已经写在系统提示词里；只有在需要重新确认时才调用它。", obj(new String[]{})));
        defs.add(new AiToolDef("list_dir", "列出某个项目下指定目录的内容（支持递归若干层）。",
                obj(new String[]{"project"}, props("project", "string", "项目标识：backend / pc / pda，或 all 表示全部"),
                        props("path", "string", "相对项目根目录的路径，例如 src/main/java/com/x，留空表示根目录"),
                        props("depth", "integer", "递归层数，1-" + MAX_DIR_DEPTH + "，默认 2"))));
        defs.add(new AiToolDef("find_files", "按文件名/路径关键字查找文件，用于定位某个类、配置或页面的位置。",
                obj(new String[]{"project"}, props("project", "string", "项目标识：backend / pc / pda，或 all"),
                        props("pattern", "string", "文件名或路径的关键字，例如 OrderService、*.xml、mapper"),
                        props("maxResults", "integer", "最多返回条数，默认 40"))));
        defs.add(new AiToolDef("search_code", "在代码里全文检索关键字，返回命中文件的路径、行号与该行内容（带上下文）。"
                + "命中行如果是 MyBatis 语句（<select>/<insert>/<update>/<delete>/<sql>/<resultMap>）或 Java 类/方法的开头，"
                + "会**自动把整块展开**，所以 SQL 的 where 条件、方法体通常都在返回里；"
                + "每段片段末尾还会给出「读完整实现该用哪个 startLine」。"
                + "排查问题时优先用异常类名、接口路径、SQL 片段、消息文案等作为关键字。",
                obj(new String[]{"project", "keyword"}, props("project", "string", "项目标识：backend / pc / pda，或 all"),
                        props("keyword", "string", "要搜索的关键字（大小写不敏感）"),
                        props("filePattern", "string", "可选，限定文件名包含该字符串，例如 .java 或 *Mapper.xml"),
                        props("maxResults", "integer", "最多返回条数，默认 40，上限 " + MAX_RESULTS_CAP),
                        props("contextLines", "integer", "每条命中附带的前后行数，0-5，默认 1；块开头（SQL/类）会整块展开，不受这个值限制"))));
        defs.add(new AiToolDef("read_file", "读取某个文件的指定行区间，返回带行号的代码。用于精读命中位置附近的实现。"
                + "要看的是一段 SQL 或某个方法时，用 search_code 返回里的行号直接 startLine 打开，"
                + "不要从头逐段读整个大文件。"
                + "不传 maxLines 表示尽量多读（一次最多 " + MAX_READ_LINES + " 行），"
                + "返回值受单次字符预算限制，被截断时会告诉你从哪一行用 startLine 接着读。",
                obj(new String[]{"project", "path"}, props("project", "string", "项目标识：backend / pc / pda"),
                        props("path", "string", "相对项目根目录的文件路径"),
                        props("startLine", "integer", "起始行号，从 1 开始，默认 1"),
                        props("maxLines", "integer", "读取行数；不传 = 尽量多读（上限 " + MAX_READ_LINES + " 行）"))));
        defs.add(new AiToolDef("list_logs", "列出本次提问上传的日志文件。",
                obj(new String[]{})));
        defs.add(new AiToolDef("search_log", "在上传的日志里检索关键字，返回行号与该行内容（带上下文）。",
                obj(new String[]{"keyword"}, props("keyword", "string", "关键字，例如订单号、异常类名、traceId"),
                        props("logName", "string", "可选，指定某个日志文件名；不填则在全部日志里搜"),
                        props("maxResults", "integer", "最多返回条数，默认 60"),
                        props("contextLines", "integer", "上下文行数，0-5，默认 1"))));
        defs.add(new AiToolDef("read_log", "读取某个日志文件的指定行区间。不传 maxLines 表示尽量多读（一次最多 "
                + MAX_READ_LINES + " 行）。",
                obj(new String[]{"logName"}, props("logName", "string", "日志文件名（来自 list_logs）"),
                        props("startLine", "integer", "起始行号，默认 1"),
                        props("maxLines", "integer", "读取行数；不传 = 尽量多读（上限 " + MAX_READ_LINES + " 行）"))));
        return defs;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> obj(String[] required, Map<String, Object>... propsArr) {
        Map<String, Object> schema = new LinkedHashMap<String, Object>();
        schema.put("type", "object");
        Map<String, Object> properties = new LinkedHashMap<String, Object>();
        for (Map<String, Object> p : propsArr) {
            Object name = p.remove("__name");
            properties.put(String.valueOf(name), p);
        }
        schema.put("properties", properties);
        schema.put("required", new ArrayList<String>(Arrays.asList(required)));
        return schema;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> props(String name, String type, String desc) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("__name", name);
        m.put("type", type);
        m.put("description", desc);
        return m;
    }

    // ------------------------------------------------------------ 工具执行

    /** 给前端展示的调用摘要，例如 {@code read_file(backend, src/main/java/X.java)}。 */
    public String describe(String name, String argumentsJson) {
        try {
            JsonNode args = MAPPER.readTree(argumentsJson == null ? "{}" : argumentsJson);
            StringBuilder sb = new StringBuilder(name).append("(");
            boolean first = true;
            java.util.Iterator<String> it = args.fieldNames();
            while (it.hasNext()) {
                String f = it.next();
                if (!first) {
                    sb.append(", ");
                }
                first = false;
                sb.append(f).append("=").append(TextUtil.oneLine(args.get(f).asText(), 60));
            }
            return sb.append(")").toString();
        } catch (Exception e) {
            return name + "(...)";
        }
    }

    /**
     * 取一次工具调用"精读"的目标（目前只有 {@code read_file}），用于异常提取行为检测：
     * 短时间内按目录一个个读文件，是批量搬代码的典型特征。
     *
     * @return {@code 项目/路径}；不是精读调用或参数不全时返回 null
     */
    public String readFileTarget(String name, String argumentsJson) {
        if (!"read_file".equals(name)) {
            return null;
        }
        try {
            JsonNode args = MAPPER.readTree(argumentsJson == null || argumentsJson.trim().isEmpty()
                    ? "{}" : argumentsJson);
            String project = args.hasNonNull("project") ? args.get("project").asText() : "";
            String path = args.hasNonNull("path") ? args.get("path").asText() : "";
            if (path == null || path.trim().isEmpty()) {
                return null;
            }
            return (project == null || project.trim().isEmpty() ? "?" : project.trim()) + "/" + path.trim();
        } catch (Exception e) {
            return null;
        }
    }

    /** 执行一次工具调用，返回给模型的文本结果。任何异常都被转成可读文本，不中断 Agent 循环。 */
    public String execute(String name, String argumentsJson, ToolContext ctx) {
        try {
            JsonNode args = MAPPER.readTree(argumentsJson == null || argumentsJson.trim().isEmpty()
                    ? "{}" : argumentsJson);
            String out;
            if ("list_projects".equals(name)) {
                out = listProjects(ctx);
            } else if ("list_dir".equals(name)) {
                out = listDir(ctx, args);
            } else if ("find_files".equals(name)) {
                out = findFiles(ctx, args);
            } else if ("search_code".equals(name)) {
                out = searchCode(ctx, args);
            } else if ("read_file".equals(name)) {
                out = readFile(ctx, args);
            } else if ("list_logs".equals(name)) {
                out = listLogs(ctx);
            } else if ("search_log".equals(name)) {
                out = searchLog(ctx, args);
            } else if ("read_log".equals(name)) {
                out = readLog(ctx, args);
            } else {
                out = "错误：不存在名为 " + name + " 的工具。可用工具：" + availableNames();
            }
            return cap(name, out);
        } catch (IllegalArgumentException e) {
            return "错误：" + e.getMessage();
        } catch (Exception e) {
            log.warn("工具 {} 执行失败: {}", name, e.getMessage());
            return "错误：工具 " + name + " 执行失败 - " + GitService.rootMessage(e);
        }
    }

    private String availableNames() {
        StringBuilder sb = new StringBuilder();
        for (AiToolDef d : definitions()) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(d.getName());
        }
        return sb.toString();
    }

    /**
     * 单次工具返回的字符预算兜底。
     *
     * <p>这是**模型上下文窗口的物理约束，不是代码安全策略**：读取侧不设上限，读多轮就能读完。
     * 所以对 {@code read_file} / {@code read_log} 截断时必须说清楚"读到第几行了、从哪接着读"，
     * 否则模型只看到半截内容、又拿不到续读指引，就会停在半路凭猜下结论。
     *
     * <p>{@code app.ai.max-tool-output-chars} 配成 0 表示不限制。
     */
    private String cap(String toolName, String text) {
        int max = props.getAi().getMaxToolOutputChars();
        if (text == null) {
            return "";
        }
        if (max <= 0 || text.length() <= max) {
            return text;
        }
        String head = text.substring(0, max);
        if (isLineRangeTool(toolName)) {
            int cut = head.lastIndexOf('\n');
            if (cut > max / 2) {
                head = head.substring(0, cut);
            }
            int last = lastNumberedLine(head);
            return head + "\n...[单次返回已达上限（" + max + " 字符），本次读到第 " + last
                    + " 行。**不要据此下结论**：请用 startLine=" + (last + 1)
                    + " 继续读取，直到把相关区间读完]\n";
        }
        return head + "\n...[输出过长已截断，共 " + text.length()
                + " 字符。请缩小检索范围，例如加上 filePattern 或改用更精确的关键字]\n";
    }

    private static boolean isLineRangeTool(String toolName) {
        return "read_file".equals(toolName) || "read_log".equals(toolName);
    }

    /** 从 "   123| 代码" 这种带行号的输出里取最后一行的行号；取不到返回 0。 */
    private static int lastNumberedLine(String text) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\s*(\\d+)\\|").matcher(text);
        int last = 0;
        while (m.find()) {
            try {
                last = Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignore) {
                // 行号解析不了就沿用上一个
            }
        }
        return last;
    }

    /**
     * 命中行如果是「块」的开头，返回这一块的结束行号（0 基）；否则返回 {@code hit} 本身。
     *
     * <p>覆盖两类：MyBatis/XML 的 {@code <select>…</select>} 这类语句标签，
     * 以及 {@code public … {} / class … {} / interface … {}} 这类 Java 声明 ——
     * 它们的共同点是"命中那一行几乎没有信息量，内容在下面几行"。
     * 找不到结尾就按 {@code maxLines} 截断，交给 read_file 继续读。
     */
    private static int blockEndOf(List<String> lines, int hit, int maxLines) {
        String t = lines.get(hit).trim();
        int limit = Math.min(lines.size() - 1, hit + maxLines);
        for (String tag : BLOCK_TAGS) {
            if (t.startsWith("<" + tag + " ") || t.startsWith("<" + tag + ">")) {
                String close = "</" + tag + ">";
                for (int i = hit + 1; i <= limit; i++) {
                    if (lines.get(i).contains(close)) {
                        return i;
                    }
                }
                return limit;
            }
        }
        boolean javaDecl = (t.startsWith("public ") || t.startsWith("protected ") || t.startsWith("private ")
                || t.startsWith("class ") || t.startsWith("interface ") || t.startsWith("abstract ")
                || t.startsWith("final ") || t.startsWith("static ")) && t.endsWith("{");
        if (javaDecl) {
            for (int i = hit + 1; i <= limit; i++) {
                if ("}".equals(lines.get(i).trim())) {
                    return i;
                }
            }
            return limit;
        }
        return hit;
    }

    // ------------------------------------------------------------ 路径沙箱

    /**
     * 把模型给的相对路径解析到工作副本内。
     *
     * <p>这是“不许乱跑”的关键：拒绝绝对路径、盘符、UNC、以及任何规范化后跳出根目录的路径。
     */
    private Path resolve(ToolContext.ProjectView pv, String relative) {
        String rel = relative == null ? "" : relative.trim().replace('\\', '/');
        if (rel.startsWith("/") || rel.startsWith("~")) {
            throw new IllegalArgumentException("只允许工作副本内的相对路径，收到: " + relative);
        }
        if (rel.length() > 1 && rel.charAt(1) == ':') {
            throw new IllegalArgumentException("不允许使用盘符路径: " + relative);
        }
        if (rel.startsWith("//")) {
            throw new IllegalArgumentException("不允许使用 UNC 路径: " + relative);
        }
        Path root = pv.getRoot().toAbsolutePath().normalize();
        Path target = rel.isEmpty() ? root : root.resolve(rel).normalize();
        if (!target.equals(root) && !target.startsWith(root)) {
            throw new IllegalArgumentException("路径越界，只允许访问项目工作副本内部: " + relative);
        }
        return target;
    }

    private String relOf(ToolContext.ProjectView pv, Path p) {
        Path root = pv.getRoot().toAbsolutePath().normalize();
        Path abs = p.toAbsolutePath().normalize();
        if (abs.equals(root)) {
            return ".";
        }
        return root.relativize(abs).toString().replace('\\', '/');
    }

    private boolean isTextFile(Path p) {
        String name = p.getFileName().toString();
        int dot = name.lastIndexOf('.');
        if (dot < 0) {
            // Dockerfile / Makefile / Jenkinsfile 这类无扩展名的文本文件
            return !name.isEmpty();
        }
        return TEXT_EXT.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    /**
     * 文件名看起来像密钥/凭据的，一律不读、不检索、不列出。
     * 防止有人借“分析代码”的名义让 AI 把仓库里的私钥、.env、service-account 等内容带出来。
     */
    private boolean isSensitiveFile(Path p) {
        String name = p.getFileName() == null ? "" : p.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.isEmpty()) {
            return false;
        }
        for (String ext : SENSITIVE_EXT) {
            if (name.endsWith(ext)) {
                return true;
            }
        }
        for (String n : SENSITIVE_NAMES) {
            if (name.equals(n) || name.startsWith(n + ".") || name.startsWith(n + "-")
                    || name.startsWith(n + "_")) {
                return true;
            }
        }
        // SSH 私钥：id_rsa / id_ed25519 及其变体
        if (name.startsWith("id_rsa") || name.startsWith("id_dsa")
                || name.startsWith("id_ecdsa") || name.startsWith("id_ed25519")) {
            return true;
        }
        // GCP/AWS 服务账号类凭据文件
        return name.contains("serviceaccount") || name.contains("service_account");
    }

    /**
     * 列出该项目工作副本里的所有文件（跳过 {@link #SKIP_DIRS} 与敏感文件）。
     *
     * <p>结果缓存在 {@link ToolContext.ProjectView} 上，**一次提问只遍历一遍**：
     * 一次提问可能有几十次 {@code search_code} / {@code find_files}，每次都从根目录重走一遍
     * 整个工作副本，是这个平台上最容易被放大的固定开销（{@code project=all} 还要 ×3）。
     * 整个提问期间持有项目锁、不会再同步代码，所以一次提问内这份清单是稳定的。
     */
    private List<Path> walkFiles(final ToolContext.ProjectView pv, final int maxFiles) {
        // 缓存是按 MAX_WALK_FILES 建的：调用方要的上限更小就自己走一遍，别拿截断的清单当全量
        boolean cacheable = maxFiles >= MAX_WALK_FILES;
        List<Path> cached = cacheable ? pv.getFileListing() : null;
        if (cached != null) {
            return cached;
        }
        List<Path> out = new ArrayList<Path>();
        if (!Files.isDirectory(pv.getRoot())) {
            return out;
        }
        try {
            Files.walkFileTree(pv.getRoot(), new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (out.size() >= maxFiles) {
                        return FileVisitResult.TERMINATE;
                    }
                    String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                    if (SKIP_DIRS.contains(name)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (out.size() >= maxFiles) {
                        return FileVisitResult.TERMINATE;
                    }
                    // 不再按大小过滤：find_files 只回报路径，不该因为文件大就查不到它。
                    // 内容检索由 search_code 自己按 MAX_SEARCH_FILE_BYTES 跳过超大文件，read_file 则整份可读。
                    if (attrs.isRegularFile() && !isSensitiveFile(file)) {
                        out.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.warn("遍历目录失败 {}: {}", pv.getRoot(), e.getMessage());
        }
        if (cacheable) {
            pv.setFileListing(out);
        }
        return out;
    }

    // ------------------------------------------------------------ 具体工具

    /**
     * 项目总览（项目、分支、最新提交、顶层目录）。
     *
     * <p>它会被预置进系统提示词，这样模型不必先花一轮调用 {@code list_projects}；
     * 工具仍然保留，供模型想重新确认时主动调用。
     */
    public String overview(ToolContext ctx) {
        return listProjects(ctx);
    }

    private String listProjects(ToolContext ctx) {
        StringBuilder sb = new StringBuilder();
        sb.append("当前可分析的项目（分支为提问时选定的分支；列出的是这一轮实际读到的代码版本）：\n");
        for (ToolContext.ProjectView pv : ctx.all()) {
            sb.append("\n### ").append(pv.getKey()).append("  (").append(pv.getDisplayName()).append(")\n");
            sb.append("- 分支: ").append(pv.getBranch()).append("\n");
            if (pv.getHeadCommit() != null) {
                sb.append("- 代码版本: ").append(pv.getHeadCommit()).append("\n");
            }
            if (pv.isStale()) {
                sb.append("- 注意: 本地工作副本落后于远端 ").append(pv.getRemoteHead())
                        .append("，本轮结论可能基于旧代码；若结论与近期改动有关，请明确说明这一点\n");
            }
            Path root = pv.getRoot();
            if (!Files.isDirectory(root)) {
                sb.append("- 状态: 目录不存在（可能尚未同步）\n");
                continue;
            }
            sb.append("- 顶层内容: ");
            List<String> names = new ArrayList<String>();
            try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
                for (Path child : stream) {
                    String n = child.getFileName().toString();
                    if (SKIP_DIRS.contains(n)) {
                        continue;
                    }
                    if (!Files.isDirectory(child) && isSensitiveFile(child)) {
                        continue;
                    }
                    names.add(n + (Files.isDirectory(child) ? "/" : ""));
                    if (names.size() >= 30) {
                        names.add("...");
                        break;
                    }
                }
            } catch (IOException ignore) {
                // ignore
            }
            Collections.sort(names);
            sb.append(join(names, ", ")).append("\n");
        }
        return sb.toString();
    }

    private String listDir(ToolContext ctx, JsonNode args) {
        List<ToolContext.ProjectView> targets = targets(ctx, args, "project");
        String rel = textOf(args, "path");
        int depth = Math.max(1, Math.min(MAX_DIR_DEPTH, intOf(args, "depth", 2)));
        StringBuilder sb = new StringBuilder();
        for (ToolContext.ProjectView pv : targets) {
            Path dir = resolve(pv, rel);
            if (!Files.exists(dir)) {
                sb.append("[").append(pv.getKey()).append("] 路径不存在: ").append(rel).append("\n");
                continue;
            }
            if (!Files.isDirectory(dir)) {
                sb.append("[").append(pv.getKey()).append("] 这是一个文件，请用 read_file: ").append(rel).append("\n");
                continue;
            }
            sb.append("[").append(pv.getKey()).append("] ").append(relOf(pv, dir)).append("/\n");
            List<String> lines = new ArrayList<String>();
            renderTree(pv, dir, 0, depth, lines);
            for (String l : lines) {
                sb.append(l).append("\n");
            }
        }
        return sb.toString();
    }

    private void renderTree(ToolContext.ProjectView pv, Path dir, int level, int maxDepth, List<String> out) {
        if (level >= maxDepth || out.size() > MAX_TREE_LINES) {
            return;
        }
        List<Path> children = new ArrayList<Path>();
        try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path c : stream) {
                String n = c.getFileName().toString();
                if (SKIP_DIRS.contains(n)) {
                    continue;
                }
                if (!Files.isDirectory(c) && isSensitiveFile(c)) {
                    continue; // 敏感文件不列出
                }
                children.add(c);
            }
        } catch (IOException e) {
            return;
        }
        Collections.sort(children);
        for (Path c : children) {
            if (out.size() > MAX_TREE_LINES) {
                out.add(indent(level + 1) + "... (内容过多已截断)");
                return;
            }
            StringBuilder sb = new StringBuilder(indent(level + 1));
            sb.append(c.getFileName());
            if (Files.isDirectory(c)) {
                sb.append("/");
                out.add(sb.toString());
                renderTree(pv, c, level + 1, maxDepth, out);
            } else {
                try {
                    sb.append("  (").append(TextUtil.humanSize(Files.size(c))).append(")");
                } catch (IOException ignore) {
                    // ignore
                }
                out.add(sb.toString());
            }
        }
    }

    private String indent(int level) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < level; i++) {
            sb.append("  ");
        }
        return sb.toString();
    }

    private String findFiles(ToolContext ctx, JsonNode args) {
        List<ToolContext.ProjectView> targets = targets(ctx, args, "project");
        String pattern = textOf(args, "pattern");
        if (TextUtil.isBlank(pattern)) {
            throw new IllegalArgumentException("pattern 不能为空");
        }
        int max = clamp(intOf(args, "maxResults", 40), 1, MAX_RESULTS_CAP);
        String needle = pattern.toLowerCase(Locale.ROOT).replace("*", "");
        StringBuilder sb = new StringBuilder();
        for (ToolContext.ProjectView pv : targets) {
            sb.append("[").append(pv.getKey()).append("] 匹配 \"").append(pattern).append("\":\n");
            int count = 0;
            for (Path f : walkFiles(pv, MAX_WALK_FILES)) {
                String rel = relOf(pv, f).toLowerCase(Locale.ROOT);
                String name = f.getFileName().toString().toLowerCase(Locale.ROOT);
                if (rel.contains(needle) || name.contains(needle)) {
                    long size = 0L;
                    try {
                        size = Files.size(f);
                    } catch (IOException ignore) {
                        // ignore
                    }
                    sb.append("  ").append(relOf(pv, f)).append("  (").append(TextUtil.humanSize(size)).append(")\n");
                    if (++count >= max) {
                        sb.append("  ... 已达上限 ").append(max).append("\n");
                        break;
                    }
                }
            }
            if (count == 0) {
                sb.append("  (无匹配)\n");
            }
        }
        return sb.toString();
    }

    /** git grep 单次调用的超时（秒）与输出上限：防跑飞的护栏，正常检索远达不到。 */
    private static final int GIT_GREP_TIMEOUT_SECONDS = 20;
    private static final int GIT_GREP_MAX_BYTES = 4 * 1024 * 1024;

    /**
     * 检索候选文件：有 git 就先用 {@code git grep -l} 只列出"确实含这个关键字"的文件（毫秒级），
     * 没有 git、命令失败或超时则退化为遍历整个工作副本。
     *
     * <p>两条路径给出的是同一批文件，区别只在速度：遍历要把每个文件都读一遍（几 MB 的 SQL
     * 脚本尤其贵），而 git 直接在自己的索引上匹配。git grep 只认已跟踪文件，而工作副本是我们
     * 克隆出来的，不存在未跟踪的业务代码，所以这个差别不影响结论。
     */
    private List<Path> searchCandidates(ToolContext.ProjectView pv, String keyword, String filePattern) {
        List<Path> viaGit = gitGrepFiles(pv, keyword, filePattern);
        return viaGit != null ? viaGit : walkFiles(pv, MAX_WALK_FILES);
    }

    /** {@code git grep -l} 列出命中的文件；任何不可用 / 失败 / 超时都返回 null，由调用方回退。 */
    private List<Path> gitGrepFiles(ToolContext.ProjectView pv, String keyword, String filePattern) {
        List<String> cmd = new ArrayList<String>();
        cmd.add("git");
        // 非 ASCII 路径默认会被转义成 \\345\\244 这种八进制，关掉才能直接当路径用
        cmd.add("-c");
        cmd.add("core.quotepath=false");
        cmd.add("-C");
        cmd.add(pv.getRoot().toString());
        cmd.add("grep");
        cmd.add("-l");
        cmd.add("-I");
        cmd.add("-i");
        cmd.add("-F");
        cmd.add("-e");
        cmd.add(keyword);
        if (!TextUtil.isBlank(filePattern)) {
            cmd.add("--");
            cmd.add("*" + filePattern.replace("*", "") + "*");
        }
        Process proc = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            proc = pb.start();
            proc.getOutputStream().close();
            byte[] out = readStreamBytes(proc.getInputStream(), GIT_GREP_MAX_BYTES);
            boolean overCap = out.length >= GIT_GREP_MAX_BYTES;
            if (overCap || !proc.waitFor(GIT_GREP_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)) {
                proc.destroyForcibly();
            }
            int code = overCap ? 0 : proc.exitValue();
            if (code != 0 && code != 1) { // 1 = 没有任何命中，属于正常结果
                logGitGrepFallback("退出码 " + code + "："
                        + TextUtil.truncate(new String(out, "UTF-8"), 200));
                return null;
            }
            List<Path> files = new ArrayList<Path>();
            for (String line : new String(out, "UTF-8").split("\\r?\\n")) {
                String rel = line.trim();
                if (rel.isEmpty()) {
                    continue;
                }
                Path f = pv.getRoot().resolve(rel).normalize();
                if (f.startsWith(pv.getRoot()) && Files.isRegularFile(f)) {
                    files.add(f);
                }
            }
            // 这次走通了：把"记过警告"的标志复位，日后再失败仍会记一条 WARN（那是新情况）
            gitGrepFallbackLogged.set(false);
            return files;
        } catch (Exception e) {
            logGitGrepFallback(e.getMessage());
            return null;
        } finally {
            if (proc != null) {
                proc.destroy();
            }
        }
    }

    /**
     * git grep 走不通、回退到内置扫描时的日志：<b>首次 WARN，之后同类只记 DEBUG</b>。
     *
     * <p>理由见 {@link #gitGrepFallbackLogged}：部署机上没装 git 会把这个警告刷成一天近千行。
     * 这里只降噪，不改行为 —— 回退本身、返回的候选文件、耗时都不变。
     */
    private void logGitGrepFallback(String why) {
        if (gitGrepFallbackLogged.compareAndSet(false, true)) {
            log.warn("git grep 不可用（{}），回退到内置扫描；后续同样的回退只记 DEBUG"
                    + "（在部署机上装 Git 或把 git.exe 加进服务进程的 PATH 即可恢复）", why);
        } else {
            log.debug("git grep 回退到内置扫描：{}", why);
        }
    }

    private static byte[] readStreamBytes(java.io.InputStream in, int maxBytes) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while (bos.size() < maxBytes && (n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private String searchCode(ToolContext ctx, JsonNode args) {
        List<ToolContext.ProjectView> targets = targets(ctx, args, "project");
        String keyword = textOf(args, "keyword");
        if (TextUtil.isBlank(keyword)) {
            throw new IllegalArgumentException("keyword 不能为空");
        }
        String filePattern = textOf(args, "filePattern");
        int max = clamp(intOf(args, "maxResults", 40), 1, MAX_RESULTS_CAP);
        int context = clamp(intOf(args, "contextLines", 1), 0, 5);
        String lowerKey = keyword.toLowerCase(Locale.ROOT);

        StringBuilder sb = new StringBuilder();
        sb.append("搜索关键字 \"").append(keyword).append("\"");
        if (!TextUtil.isBlank(filePattern)) {
            sb.append("（限定文件名含 \"").append(filePattern).append("\"）");
        }
        sb.append("\n");

        int total = 0;
        long scannedBytes = 0L;
        int skippedBig = 0;
        // 块展开预算必须是"一次检索共用"，不能写在下面的文件循环里：写进去就等于每个文件各给
        // 320 行，一次检索必然打满返回上限，把后面的命中全挤掉（还白白撑大后续每一轮的上下文）。
        int blockBudget = MAX_BLOCK_LINES_TOTAL;
        outer:
        for (ToolContext.ProjectView pv : targets) {
            for (Path f : searchCandidates(pv, keyword, filePattern)) {
                if (!isTextFile(f)) {
                    continue;
                }
                String name = f.getFileName().toString();
                if (!TextUtil.isBlank(filePattern)) {
                    String fp = filePattern.replace("*", "").toLowerCase(Locale.ROOT);
                    if (!name.toLowerCase(Locale.ROOT).contains(fp)) {
                        continue;
                    }
                }
                long size;
                try {
                    size = Files.size(f);
                } catch (IOException e) {
                    continue;
                }
                // 大文件不参与内容检索（几 MB 的 SQL 脚本最贵、最不可能含有答案），
                // 但要如实告诉模型跳过了几个，别让它以为"搜不到 = 不存在"。
                if (size > MAX_SEARCH_FILE_BYTES) {
                    skippedBig++;
                    continue;
                }
                if (scannedBytes > MAX_SEARCH_SCAN_BYTES) {
                    sb.append("\n[已达到本次检索扫描上限，结果可能不完整，请缩小范围或换更精确的关键字]\n");
                    break outer;
                }
                scannedBytes += size;
                String text;
                try {
                    text = FileTextUtil.read(f);
                } catch (IOException e) {
                    continue;
                }
                // 先整份比一次：绝大多数文件不命中，这样就不用拆行、也不用逐行做小写转换
                if (!text.toLowerCase(Locale.ROOT).contains(lowerKey)) {
                    continue;
                }
                List<String> lines = TextUtil.splitLines(text);
                List<Integer> hits = new ArrayList<Integer>();
                for (int i = 0; i < lines.size(); i++) {
                    if (lines.get(i).toLowerCase(Locale.ROOT).contains(lowerKey)) {
                        hits.add(i);
                        // 收集到够打印的量就停：打印阶段本来就会在 total 到 max 时中断，
                        // 命中特别密的文件（整篇中文注释）不必为此造出十万个 Integer
                        if (hits.size() >= max) {
                            break;
                        }
                    }
                }
                if (hits.isEmpty()) {
                    continue;
                }
                sb.append("\n--- ").append(pv.getKey()).append(":").append(relOf(pv, f)).append("\n");
                int printedUpTo = -1;   // 已经打印到第几行（0 基），同一条 SQL 不重复展开
                boolean hitLimit = false;
                for (Integer h : hits) {
                    int from = Math.max(0, h - context);
                    int to = Math.min(lines.size() - 1, h + context);
                    int blockEnd = blockEndOf(lines, h, MAX_BLOCK_LINES);
                    int cutAt = -1;
                    if (blockEnd > to) {
                        int want = blockEnd - to;
                        if (blockBudget > 0) {
                            int extra = Math.min(want, blockBudget);
                            to += extra;
                            blockBudget -= extra;
                            if (extra < want) {
                                cutAt = to;
                            }
                        } else {
                            cutAt = to;
                        }
                    }
                    if (h <= printedUpTo) {
                        continue;   // 命中行已经在上面的片段里显示过（同一条 SQL 里的后续命中）
                    }
                    if (from <= printedUpTo) {
                        from = printedUpTo + 1;
                    }
                    if (from > to) {
                        continue;
                    }
                    for (int i = from; i <= to; i++) {
                        sb.append(String.format("%6d| %s%n", i + 1, TextUtil.truncate(lines.get(i), 400)));
                    }
                    printedUpTo = Math.max(printedUpTo, to);
                    if (context > 0 || to > h + context) {
                        sb.append("        |\n");
                    }
                    if (cutAt >= 0) {
                        // 被片段预算切断时要说清楚，否则"切在这里"又会被当成"SQL 就到这里"
                        sb.append("        |（这一块还有内容没展开，从第 ").append(cutAt + 2)
                                .append(" 行继续读：read_file(project=").append(pv.getKey())
                                .append(", path=").append(relOf(pv, f))
                                .append(", startLine=").append(cutAt + 2).append(")）\n");
                    }
                    if (++total >= max) {
                        hitLimit = true;
                        break;
                    }
                }
                // 片段终究只是片段：把"想看完整实现/完整 SQL 该怎么调"直接写出来，
                // 否则模型容易把"片段到头了"当成"内容就这么多"。（大文件从头读很费轮次，
                // 按命中行号精确打开才是对的用法）
                sb.append("        (以上是命中行附近片段；要读完整实现或完整 SQL：read_file(project=")
                        .append(pv.getKey()).append(", path=").append(relOf(pv, f))
                        .append(", startLine=").append(hits.get(0) + 1).append("))\n");
                if (hitLimit) {
                    sb.append("\n[已达最大命中数 ").append(max).append("，如需更多请缩小范围]\n");
                    break outer;
                }
            }
        }
        if (skippedBig > 0) {
            sb.append("\n[另有 ").append(skippedBig).append(" 个大于 ")
                    .append(TextUtil.humanSize(MAX_SEARCH_FILE_BYTES))
                    .append(" 的文件未参与内容检索；如果怀疑答案在它们里面，用 read_file 直接读]\n");
        }
        if (total == 0) {
            sb.append("(没有命中。可以换同义词，或先用 find_files 确认类名/文件名是否存在)\n");
        }
        return sb.toString();
    }

    private String readFile(ToolContext ctx, JsonNode args) {
        List<ToolContext.ProjectView> targets = targets(ctx, args, "project");
        String rel = textOf(args, "path");
        if (TextUtil.isBlank(rel)) {
            throw new IllegalArgumentException("path 不能为空");
        }
        int start = Math.max(1, intOf(args, "startLine", 1));
        // 不传 maxLines 就尽量多读：默认值不该成为"只读了前 200 行"这种半截结论的来源。
        // 真正的兜底在返回侧——单次字符预算 + 行级截断提示（告诉模型从哪一行接着读）。
        int maxLines = clamp(intOf(args, "maxLines", MAX_READ_LINES), 1, MAX_READ_LINES);

        StringBuilder sb = new StringBuilder();
        for (ToolContext.ProjectView pv : targets) {
            Path file = resolve(pv, rel);
            if (!Files.isRegularFile(file)) {
                sb.append("[").append(pv.getKey()).append("] 文件不存在: ").append(rel).append("\n");
                continue;
            }
            if (isSensitiveFile(file)) {
                sb.append("[").append(pv.getKey()).append("] 该文件可能包含密钥等敏感信息，已拒绝读取: ")
                        .append(rel).append("\n");
                continue;
            }
            long size;
            try {
                size = Files.size(file);
            } catch (IOException e) {
                size = 0;
            }
            if (size > MAX_READ_BYTES) {
                sb.append("[").append(pv.getKey()).append("] 文件过大（").append(TextUtil.humanSize(size))
                        .append("），请用 search_code 精确定位后再读取\n");
                continue;
            }
            List<String> lines;
            try {
                lines = TextUtil.splitLines(FileTextUtil.read(file));
            } catch (IOException e) {
                sb.append("[").append(pv.getKey()).append("] 读取失败: ").append(e.getMessage()).append("\n");
                continue;
            }
            sb.append("[").append(pv.getKey()).append("] ").append(relOf(pv, file))
                    .append("  (共 ").append(lines.size()).append(" 行)\n");
            int end = Math.min(lines.size(), start - 1 + maxLines);
            for (int i = start - 1; i < end; i++) {
                sb.append(String.format("%6d| %s%n", i + 1, TextUtil.truncate(lines.get(i), 600)));
            }
            if (end < lines.size()) {
                sb.append("... 还有 ").append(lines.size() - end).append(" 行未显示，"
                        + "可用 startLine=").append(end + 1).append(" 继续读取\n");
            }
        }
        return sb.toString();
    }

    private String listLogs(ToolContext ctx) {
        List<Attachment> list = attachmentService.listBySession(ctx.getSessionId());
        if (list.isEmpty()) {
            return "本次提问没有上传任何日志文件。";
        }
        StringBuilder sb = new StringBuilder("本次提问上传的日志文件：\n");
        for (Attachment a : list) {
            sb.append("- ").append(a.getFileName())
                    .append("  (").append(TextUtil.humanSize(a.getSizeBytes() == null ? 0L : a.getSizeBytes()))
                    .append(", ").append(a.getChars() == null ? 0L : a.getChars()).append(" 字符)\n");
        }
        return sb.toString();
    }

    private String searchLog(ToolContext ctx, JsonNode args) {
        String keyword = textOf(args, "keyword");
        if (TextUtil.isBlank(keyword)) {
            throw new IllegalArgumentException("keyword 不能为空");
        }
        String logName = textOf(args, "logName");
        int max = clamp(intOf(args, "maxResults", 60), 1, MAX_RESULTS_CAP);
        int context = clamp(intOf(args, "contextLines", 1), 0, 5);
        String lowerKey = keyword.toLowerCase(Locale.ROOT);

        List<Attachment> list = attachmentService.listBySession(ctx.getSessionId());
        if (list.isEmpty()) {
            return "本次提问没有上传任何日志文件，无法检索。";
        }
        StringBuilder sb = new StringBuilder();
        final int[] total = {0};
        for (Attachment a : list) {
            if (!TextUtil.isBlank(logName) && !a.getFileName().equalsIgnoreCase(logName.trim())) {
                continue;
            }
            // 大日志（>512KB）按行流式扫，内存恒定；小日志走下面那条"整份读 + LRU 缓存"的老路。
            if (searchLogStreamed(a, lowerKey, max, context, sb, total)) {
                if (total[0] >= max) {
                    return sb.toString();
                }
                continue;
            }
            List<String> lines = TextUtil.splitLines(attachmentService.readText(a));
            sb.append("\n--- ").append(a.getFileName()).append(" (").append(lines.size()).append(" 行)\n");
            int hitInFile = 0;
            for (int i = 0; i < lines.size(); i++) {
                if (!lines.get(i).toLowerCase(Locale.ROOT).contains(lowerKey)) {
                    continue;
                }
                int from = Math.max(0, i - context);
                int to = Math.min(lines.size() - 1, i + context);
                for (int j = from; j <= to; j++) {
                    sb.append(String.format("%6d| %s%n", j + 1, TextUtil.truncate(lines.get(j), 600)));
                }
                if (context > 0) {
                    sb.append("        |\n");
                }
                hitInFile++;
                if (++total[0] >= max) {
                    sb.append("[已达最大命中数 ").append(max).append("]\n");
                    return sb.toString();
                }
            }
            if (hitInFile == 0) {
                sb.append("(无命中)\n");
            }
        }
        if (total[0] == 0) {
            sb.append("\n全部日志中都没有命中 \"").append(keyword).append("\"，可以换关键字再试。\n");
        }
        return sb.toString();
    }

    /**
     * 大日志的检索：先扫一遍收集命中行号，再扫一遍把命中行附近的片段打出来。
     *
     * <p>两遍都是顺序 IO、内存恒定 —— 不平铺整份文本是因为 100MB 的日志解出来是上亿个 char，
     * 而一次提问里这个工具会被调很多次。
     *
     * @return false 表示这份附件不适合流式扫（调用方退回整份读，此时本方法没有写入任何输出）
     */
    private boolean searchLogStreamed(Attachment a, final String lowerKey, final int max, final int context,
                                      StringBuilder sb, int[] total) {
        final int remaining = Math.max(1, max - total[0]);
        final List<Long> hits = new ArrayList<Long>();
        final long[] scannedTo = {0L};
        boolean streamed = attachmentService.forEachLine(a, new FileTextUtil.LineVisitor() {
            @Override
            public boolean line(long no, String text) {
                scannedTo[0] = no;
                if (text.toLowerCase(Locale.ROOT).contains(lowerKey)) {
                    hits.add(no);
                    if (hits.size() >= remaining) {
                        return false;   // 够上限了，先停：总行数会标成"至少"
                    }
                }
                return true;
            }
        });
        if (!streamed) {
            return false;
        }
        final boolean capped = hits.size() >= remaining;
        final StringBuilder body = new StringBuilder();
        final long[] lastLine = {0L};
        if (!hits.isEmpty()) {
            final int[] idx = {0};
            final long[] printedUpTo = {0L};
            attachmentService.forEachLine(a, new FileTextUtil.LineVisitor() {
                @Override
                public boolean line(long no, String text) {
                    lastLine[0] = no;
                    while (idx[0] < hits.size() && hits.get(idx[0]) + context < no) {
                        idx[0]++;
                    }
                    if (idx[0] >= hits.size()) {
                        return false;   // 后面的命中都打完了，不必再扫
                    }
                    long hit = hits.get(idx[0]);
                    long from = Math.max(1L, hit - context);
                    long to = hit + context;
                    if (no < from || no > to || no <= printedUpTo[0]) {
                        return true;
                    }
                    body.append(String.format("%6d| %s%n", no, TextUtil.truncate(text, 600)));
                    printedUpTo[0] = no;
                    if (context > 0 && no == to) {
                        body.append("        |\n");
                    }
                    return true;
                }
            });
        }
        long linesSeen = Math.max(scannedTo[0], lastLine[0]);
        sb.append("\n--- ").append(a.getFileName()).append(" (")
                .append(capped ? "至少 " : "共 ").append(linesSeen).append(" 行)\n")
                .append(body);
        if (hits.isEmpty()) {
            sb.append("(无命中)\n");
        } else {
            total[0] += hits.size();
            if (capped) {
                sb.append("[已达最大命中数 ").append(max).append("]\n");
            }
        }
        return true;
    }

    private String readLog(ToolContext ctx, JsonNode args) {
        String logName = textOf(args, "logName");
        if (TextUtil.isBlank(logName)) {
            throw new IllegalArgumentException("logName 不能为空，先用 list_logs 查看有哪些日志");
        }
        int start = Math.max(1, intOf(args, "startLine", 1));
        // 同上：不传就尽量多读，截断时由返回里的 startLine 提示接着读
        int maxLines = clamp(intOf(args, "maxLines", MAX_READ_LINES), 1, MAX_READ_LINES);
        Attachment a = attachmentService.findByName(ctx.getSessionId(), logName.trim());
        if (a == null) {
            return "找不到日志文件 \"" + logName + "\"。可用日志："
                    + join(attachmentService.namesOf(ctx.getSessionId()), ", ");
        }
        // 大日志按行流式取窗口：100MB 的日志整份读一次就是几百 MB 的临时对象，只要一个窗口不值得
        String streamed = readLogStreamed(a, start, maxLines);
        if (streamed != null) {
            return streamed;
        }
        List<String> lines = TextUtil.splitLines(attachmentService.readText(a));
        StringBuilder sb = new StringBuilder();
        sb.append(a.getFileName()).append("  (共 ").append(lines.size()).append(" 行)\n");
        int end = Math.min(lines.size(), start - 1 + maxLines);
        for (int i = start - 1; i < end; i++) {
            sb.append(String.format("%6d| %s%n", i + 1, TextUtil.truncate(lines.get(i), 600)));
        }
        if (end < lines.size()) {
            sb.append("... 还有 ").append(lines.size() - end)
                    .append(" 行未显示，可用 startLine=").append(end + 1).append(" 继续读取\n");
        }
        return sb.toString();
    }

    /**
     * 大日志按行流式取一个窗口（{@code startLine} 起、最多 {@code maxLines} 行）。
     *
     * <p>行号、输出格式与整份读那条路保持一致；"共 N 行"用的是流式扫出来的真实行数。
     *
     * @return null 表示这份附件不适合流式（调用方退回整份读）
     */
    private String readLogStreamed(Attachment a, final int start, final int maxLines) {
        final long from = start;
        final long to = (long) start + (long) maxLines - 1L;
        final long[] total = {0L};
        final StringBuilder body = new StringBuilder();
        boolean streamed = attachmentService.forEachLine(a, new FileTextUtil.LineVisitor() {
            @Override
            public boolean line(long no, String text) {
                total[0] = no;
                if (no >= from && no <= to) {
                    body.append(String.format("%6d| %s%n", no, TextUtil.truncate(text, 600)));
                }
                return true;
            }
        });
        if (!streamed) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(a.getFileName()).append("  (共 ").append(total[0]).append(" 行)\n").append(body);
        long end = Math.min(total[0], to);
        if (end < total[0]) {
            sb.append("... 还有 ").append(total[0] - end)
                    .append(" 行未显示，可用 startLine=").append(end + 1).append(" 继续读取\n");
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ 小工具

    private List<ToolContext.ProjectView> targets(ToolContext ctx, JsonNode args, String field) {
        String project = args != null && args.hasNonNull(field) ? args.get(field).asText() : null;
        List<ToolContext.ProjectView> list = ctx.resolve(project);
        if (list.isEmpty()) {
            throw new IllegalArgumentException("project 参数无效：\"" + project + "\"，可用值为 " + ctx.keysJoined() + " 或 all");
        }
        return list;
    }

    private static String textOf(JsonNode args, String field) {
        if (args == null || !args.hasNonNull(field)) {
            return null;
        }
        JsonNode n = args.get(field);
        return n.isNull() ? null : n.asText();
    }

    private static int intOf(JsonNode args, String field, int def) {
        if (args == null || !args.hasNonNull(field)) {
            return def;
        }
        JsonNode n = args.get(field);
        if (n.isNumber()) {
            return n.asInt();
        }
        try {
            return Integer.parseInt(n.asText().trim());
        } catch (Exception e) {
            return def;
        }
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static String join(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        for (String s : list) {
            if (sb.length() > 0) {
                sb.append(sep);
            }
            sb.append(s);
        }
        return sb.toString();
    }
}
