package org.odyssey.service.tools;

import org.odyssey.service.SupportAttachmentService;
import org.odyssey.service.SupportTool;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 附件读取工具（spec-smart-support-m1 Task 10，name=read_attachment）：
 * 让模型能浏览/检索/分片读取本会话上传的附件（含归档解包产物与 office 提取文本）。
 * 三个子操作由 op 区分：
 *   list   —— 附件清单（每个文件 path/sizeBytes/前 200 字符预览）
 *   search —— 在指定附件内按关键词逐行搜索（最多 50 条「行号:行文本」）
 *   read   —— 按行号分片读取（单次 ≤2000 行），末尾给出续读提示
 */
@Service
public class AttachmentTool implements SupportTool {

    /** read 单次最大行数（收敛到 2000，防止输出超长） */
    private static final int MAX_READ_LINES = 2000;
    /** read 未传 maxLines 时的默认行数 */
    private static final int DEFAULT_READ_LINES = 500;
    /** search 默认命中上限 */
    private static final int DEFAULT_MAX_HITS = 50;

    private final SupportAttachmentService attachmentService;

    public AttachmentTool(SupportAttachmentService attachmentService) {
        this.attachmentService = attachmentService;
    }

    @Override
    public String name() {
        return "read_attachment";
    }

    @Override
    public String description() {
        return "浏览本会话用户上传的附件（含压缩包解包内容与 office 提取文本）。"
                + "op=list 列出全部附件及每个文件开头预览；"
                + "op=search 在指定附件内按关键词搜行（返回最多 50 条 行号:行文本）；"
                + "op=read 按行号分片读取指定附件（单次最多 2000 行），末尾提示续读位置。"
                + "path 一律使用 list 返回的相对路径。";
    }

    @Override
    public Map<String, Object> inputSchema() {
        Map<String, Object> op = new LinkedHashMap<>();
        op.put("type", "string");
        op.put("enum", new String[]{"list", "search", "read"});
        op.put("description", "操作类型：list=列出附件清单；search=关键词搜行；read=按行号读取切片");

        Map<String, Object> path = new LinkedHashMap<>();
        path.put("type", "string");
        path.put("description", "附件相对路径（来自 list 的 path 字段）；search/read 必填");

        Map<String, Object> keyword = new LinkedHashMap<>();
        keyword.put("type", "string");
        keyword.put("description", "搜索关键词；仅 op=search 必填");

        Map<String, Object> startLine = new LinkedHashMap<>();
        startLine.put("type", "integer");
        startLine.put("description", "read 起始行号（1-based，默认 1；续读传上次提示的 startLine）");

        Map<String, Object> maxLines = new LinkedHashMap<>();
        maxLines.put("type", "integer");
        maxLines.put("description", "read 读取行数（默认 500，最大 2000）");

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("op", op);
        properties.put("path", path);
        properties.put("keyword", keyword);
        properties.put("startLine", startLine);
        properties.put("maxLines", maxLines);

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", singletonList("op"));
        return schema;
    }

    @Override
    public String execute(String user, String credential, long sessionId, Map<String, Object> args) {
        try {
            String op = TicketSearchTool.strArg(args, "op");
            if (op == null) {
                return usage("缺少 op 参数");
            }
            // AI 可能给大写/带空白，统一小写再匹配
            op = op.trim().toLowerCase(java.util.Locale.ROOT);
            if ("list".equals(op)) {
                return doList(sessionId);
            }
            if ("search".equals(op)) {
                return doSearch(sessionId, args);
            }
            if ("read".equals(op)) {
                return doRead(sessionId, args);
            }
            return usage("op 必须为 list/search/read，收到：" + op);
        } catch (IllegalArgumentException e) {
            // 路径越界/缺参等业务校验错误：转参数提示文本
            return "参数错误：" + e.getMessage();
        } catch (Exception e) {
            // 工具异常不外抛，转文本交给模型处理
            return "工具执行失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // 三个子操作
    // ------------------------------------------------------------------

    /** op=list：附件清单全量输出，每行 path｜字节数｜开头预览 */
    private String doList(long sessionId) throws java.io.IOException {
        List<Map<String, Object>> manifest = attachmentService.manifest(sessionId);
        if (manifest.isEmpty()) {
            return "本会话暂无附件";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("共 ").append(manifest.size()).append(" 个文件：\n");
        for (Map<String, Object> f : manifest) {
            sb.append(f.get("path")).append("｜")
                    .append(f.get("sizeBytes")).append(" 字节｜预览：")
                    .append(f.get("head")).append('\n');
        }
        return sb.toString().trim();
    }

    /** op=search：在指定附件内按关键词搜行，输出「行号:行文本」列表 */
    private String doSearch(long sessionId, Map<String, Object> args) throws java.io.IOException {
        String path = TicketSearchTool.strArg(args, "path");
        String keyword = TicketSearchTool.strArg(args, "keyword");
        if (path == null || keyword == null) {
            return usage("op=search 需同时提供 path 与 keyword");
        }
        List<String> hits = attachmentService.search(sessionId, path, keyword, DEFAULT_MAX_HITS);
        if (hits.isEmpty()) {
            return "未命中关键词「" + keyword + "」";
        }
        StringBuilder sb = new StringBuilder();
        for (String hit : hits) {
            sb.append(hit).append('\n');
        }
        return sb.toString().trim();
    }

    /** op=read：按行号分片读取，末尾附续读提示 */
    private String doRead(long sessionId, Map<String, Object> args) throws java.io.IOException {
        String path = TicketSearchTool.strArg(args, "path");
        if (path == null) {
            return usage("op=read 需提供 path");
        }
        int startLine = intArg(args, "startLine", 1);
        int maxLines = intArg(args, "maxLines", DEFAULT_READ_LINES);
        // 单次最多 2000 行，超限收敛
        if (maxLines > MAX_READ_LINES) {
            maxLines = MAX_READ_LINES;
        }
        if (startLine < 1) {
            startLine = 1;
        }
        String content = attachmentService.read(sessionId, path, startLine, maxLines);
        if (content.isEmpty()) {
            return "没有更多内容（已到文件末尾）";
        }
        // 已读末行 = 起始行 + 本次实际读到的行数 - 1
        int lines = content.split("\n", -1).length - 1;
        long lastLine = (long) startLine + lines - 1;
        return content + "已读到第 " + lastLine + " 行，续读传 startLine=" + (lastLine + 1);
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /** 参数提示文本（op 非法/缺参时返回给模型，引导其修正入参） */
    private static String usage(String reason) {
        return "参数错误：" + reason
                + "。用法示例：{op:\"list\"}；{op:\"search\", path:\"a.log\", keyword:\"ERROR\"}；"
                + "{op:\"read\", path:\"a.log\", startLine:1, maxLines:500}";
    }

    /** 从工具入参取整数：AI 传 JSON 时可能是 Number 或字符串，统一容错解析，缺失/非法返回默认值 */
    private static int intArg(Map<String, Object> args, String key, int def) {
        if (args == null || !args.containsKey(key) || args.get(key) == null) {
            return def;
        }
        Object v = args.get(key);
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static List<String> singletonList(String v) {
        List<String> l = new ArrayList<>();
        l.add(v);
        return l;
    }
}
