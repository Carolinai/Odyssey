package com.wms.analyzer.util;

import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 极简 xlsx（Excel 2007+）生成器：只写"一张表 + 一行表头 + 若干行文本"这一种形状。
 *
 * <p><b>为什么不引 Apache POI</b>：本工程只需要"把一堆字符串写成一张表"，
 * 而 POI 会带进 xmlbeans 等一长串传递依赖（打包体积、首次构建要联网拉一堆 jar、
 * 与"内网离线构建"这条现实冲突）。xlsx 本身就是个 zip + 几个 XML，这里用 JDK 的
 * {@link ZipOutputStream} 现拼，整个类零依赖。取舍见
 * {@code docs/adr/0014-transcript-export-xlsx.md}。**别为了"顺便支持样式 / 公式 / 多 sheet"
 * 在这里加功能** —— 真需要那些能力时应当重新讨论"要不要引 POI"，而不是把这个类养成半个 POI。
 *
 * <p>写出来的东西刻意保持最小可用：<b>一个 sheet、表头加粗并冻结、正文自动换行且顶端对齐、
 * 表头带筛选下拉</b>。单元格一律用 inlineStr（不建 sharedStrings 表：问答正文没有重复，
 * 共享字符串只会多一层索引）。
 *
 * <p>几条 Excel 的硬限制在这里兜住，调用方不必自己记：
 * <ul>
 *   <li><b>单格最多 32767 个字符</b>（{@link #MAX_CELL_CHARS} 留了余量），超了这里直接截断 ——
 *       不截断的话整个文件 Excel 都会拒绝打开。调用方想给"被截断了"加一句说明，自己先截到
 *       {@link #MAX_CELL_CHARS} 以内再传进来。</li>
 *   <li><b>XML 1.0 不允许的控制字符</b>（{@code \u0000}-{@code \u001F} 里除 {@code \t \n} 之外的那些）
 *       一律丢掉：日志与模型回答里真会出现它们，原样写进去 Excel 会报"文件已损坏"。</li>
 *   <li>{@code _x0041_} 这种形状（大小写 {@code x} 都算）在 OOXML 里是字符引用的写法，
 *       正文里出现时要按规范转义（{@code _x005F_}），否则读回来会变成另一个字。</li>
 * </ul>
 *
 * <p><b>整张表逐行写进 zip 流，不在堆里再拼一份整表 XML</b>：几千条长回答时，那一份副本
 * 是导出进程里最大的一块内存（见 {@link #writeTo(OutputStream)}）。
 *
 * <p>非线程安全：一个实例就是"一次导出"，拼完调一次 {@link #toBytes()}。
 */
public final class SimpleXlsx {

    /**
     * 单元格字符上限。
     *
     * <p>Excel 的硬上限是 32767，这里留一点余量；调用方若要自己补一句"已截断"的说明，
     * 按这个常量算长度即可（见 {@code TranscriptService.cellText}）。
     */
    public static final int MAX_CELL_CHARS = 32000;

    private static final String XML_DECL = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>";

    /** 正文列的宽度：提问窄一点、回答宽一点，只是初始观感，用户自己会拖。 */
    private static final int HEAD_QUESTION_WIDTH = 50;
    private static final int HEAD_ANSWER_WIDTH = 100;

    private final String sheetName;
    private final String[] headers;
    private final List<String[]> rows = new ArrayList<String[]>();
    private final int[] widths;

    /**
     * @param sheetName 工作表名（Excel 的规矩：不超过 31 个字符，且不能含 {@code []:*?/\}）
     * @param headers   表头，同时决定列数；只写文本，不做类型推断
     */
    public SimpleXlsx(String sheetName, String... headers) {
        if (headers == null || headers.length == 0) {
            throw new IllegalArgumentException("至少要有一列表头");
        }
        this.sheetName = sheetName;
        this.headers = headers.clone();
        this.widths = new int[headers.length];
        for (int i = 0; i < widths.length; i++) {
            this.widths[i] = i == 0 ? HEAD_QUESTION_WIDTH : HEAD_ANSWER_WIDTH;
        }
    }

    /** 覆盖某一列的宽度（字符数），只是初始观感。 */
    public SimpleXlsx width(int column, int chars) {
        if (column >= 0 && column < widths.length && chars > 0) {
            widths[column] = chars;
        }
        return this;
    }

    /** 追加一行；给得比表头少的列留空，多的忽略。 */
    public void row(String... cells) {
        String[] row = new String[headers.length];
        for (int i = 0; i < headers.length; i++) {
            row[i] = cells != null && i < cells.length ? cells[i] : null;
        }
        rows.add(row);
    }

    public int rowCount() {
        return rows.size();
    }

    /**
     * 拼出整个 xlsx 的字节。拼完再调一次只是重新拼一遍（内容不变）。
     *
     * <p>内存里留下的是**压缩后的那份**（xlsx 是 zip，几 MB 量级），整表 XML 由
     * {@link #writeTo(OutputStream)} 边拼边写、不整份落地。
     */
    public byte[] toBytes() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(64 * 1024);
        try {
            writeTo(buf);
        } catch (IOException e) {
            // 写进内存流不该失败；真失败说明堆出了问题，交给上层报错
            throw new IllegalStateException("生成 Excel 失败: " + e.getMessage(), e);
        }
        return buf.toByteArray();
    }

    /**
     * 把整份 xlsx 写进调用方给的流。
     *
     * <p>工作表是**逐行写**的：内容只需在内存里过一遍就落进压缩流，于是"一次导出多少条"
     * 不再受"能不能把整张表拼成一个 String"限制（几千条长回答时那份副本能有上百 MB）。
     *
     * <p>**不关传进来的流**，收尾只 flush：调用方可能还要接着用（比如包一层缓冲再用）。
     */
    public void writeTo(OutputStream out) throws IOException {
        ZipOutputStream zip = new ZipOutputStream(out, StandardCharsets.UTF_8);
        put(zip, "[Content_Types].xml", contentTypes());
        put(zip, "_rels/.rels", rootRels());
        put(zip, "xl/workbook.xml", workbook());
        put(zip, "xl/_rels/workbook.xml.rels", workbookRels());
        put(zip, "xl/styles.xml", styles());
        zip.putNextEntry(new ZipEntry("xl/worksheets/sheet1.xml"));
        writeSheet(zip);
        zip.closeEntry();
        zip.finish();
        zip.flush();
    }

    // ------------------------------------------------------------ 包内各部件

    private String contentTypes() {
        return XML_DECL
                + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                + "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>"
                + "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>"
                + "<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>"
                + "</Types>";
    }

    private String rootRels() {
        return XML_DECL
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId1\""
                + " Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\""
                + " Target=\"xl/workbook.xml\"/>"
                + "</Relationships>";
    }

    private String workbook() {
        return XML_DECL
                + "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\""
                + " xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">"
                + "<sheets><sheet name=\"" + escape(sheetName) + "\" sheetId=\"1\" r:id=\"rId1\"/></sheets>"
                + "</workbook>";
    }

    private String workbookRels() {
        return XML_DECL
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId1\""
                + " Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\""
                + " Target=\"worksheets/sheet1.xml\"/>"
                + "<Relationship Id=\"rId2\""
                + " Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\""
                + " Target=\"styles.xml\"/>"
                + "</Relationships>";
    }

    /**
     * 只定义三种样式：0 默认、1 表头（加粗 / 居中 / 灰底 / 换行）、2 正文（换行 / 顶端对齐）。
     * <p>颜色用 rgb 直接写死，不引 theme：包里没有 theme1.xml 时引用主题色是坏引用。
     */
    private String styles() {
        return XML_DECL
                + "<styleSheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
                + "<fonts count=\"2\">"
                + "<font><sz val=\"11\"/><color rgb=\"FF000000\"/><name val=\"Calibri\"/></font>"
                + "<font><b/><sz val=\"11\"/><color rgb=\"FF000000\"/><name val=\"Calibri\"/></font>"
                + "</fonts>"
                + "<fills count=\"3\">"
                + "<fill><patternFill patternType=\"none\"/></fill>"
                + "<fill><patternFill patternType=\"gray125\"/></fill>"
                + "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FFDDEBF7\"/><bgColor indexed=\"64\"/></patternFill></fill>"
                + "</fills>"
                + "<borders count=\"1\"><border><left/><right/><top/><bottom/><diagonal/></border></borders>"
                + "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>"
                + "<cellXfs count=\"3\">"
                + "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/>"
                + "<xf numFmtId=\"0\" fontId=\"1\" fillId=\"2\" borderId=\"0\" xfId=\"0\""
                + " applyFont=\"1\" applyFill=\"1\" applyAlignment=\"1\">"
                + "<alignment horizontal=\"center\" vertical=\"center\" wrapText=\"1\"/></xf>"
                + "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\" applyAlignment=\"1\">"
                + "<alignment vertical=\"top\" wrapText=\"1\"/></xf>"
                + "</cellXfs>"
                + "<cellStyles count=\"1\"><cellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/></cellStyles>"
                + "</styleSheet>";
    }

    /**
     * 工作表：表头 + 逐行正文，**边拼边写进 zip**（不在堆里留一份整表 XML）。
     */
    private void writeSheet(OutputStream zip) throws IOException {
        Writer w = new BufferedWriter(new OutputStreamWriter(zip, StandardCharsets.UTF_8), 1 << 16);
        int last = rows.size() + 1;
        String lastCol = colName(headers.length);
        w.write(XML_DECL);
        w.write("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">");
        w.write("<dimension ref=\"A1:" + lastCol + last + "\"/>");
        // 表头行冻结：翻到几百行时还看得见"这一列是什么"
        w.write("<sheetViews><sheetView workbookViewId=\"0\">"
                + "<pane ySplit=\"1\" topLeftCell=\"A2\" activePane=\"bottomLeft\" state=\"frozen\"/>"
                + "</sheetView></sheetViews>");
        w.write("<sheetFormatPr defaultRowHeight=\"15\"/>");
        w.write("<cols>");
        for (int i = 0; i < widths.length; i++) {
            w.write("<col min=\"" + (i + 1) + "\" max=\"" + (i + 1)
                    + "\" width=\"" + widths[i] + "\" customWidth=\"1\"/>");
        }
        w.write("</cols>");
        w.write("<sheetData>");
        w.write("<row r=\"1\" ht=\"22\" customHeight=\"1\">");
        for (int i = 0; i < headers.length; i++) {
            cell(w, colName(i + 1) + "1", 1, headers[i]);
        }
        w.write("</row>");
        for (int r = 0; r < rows.size(); r++) {
            int rowNo = r + 2;
            w.write("<row r=\"" + rowNo + "\">");
            String[] row = rows.get(r);
            for (int i = 0; i < headers.length; i++) {
                cell(w, colName(i + 1) + rowNo, 2, row[i]);
            }
            w.write("</row>");
        }
        w.write("</sheetData>");
        // 表头带筛选下拉，导出来就能自己按关键字挑
        w.write("<autoFilter ref=\"A1:" + lastCol + last + "\"/>");
        w.write("</worksheet>");
        // 只 flush 不 close：close 会把调用方的 zip 流一起关掉
        w.flush();
    }

    private static void cell(Writer w, String ref, int style, String raw) throws IOException {
        w.write("<c r=\"" + ref + "\" s=\"" + style + "\"");
        if (raw == null || raw.isEmpty()) {
            // 空值：给个只有样式的空格子，别写一个空的 inlineStr（有些阅读器会当成有内容）
            w.write("/>");
            return;
        }
        w.write(" t=\"inlineStr\"><is><t xml:space=\"preserve\">");
        w.write(escape(clip(raw)));
        w.write("</t></is></c>");
    }

    // ------------------------------------------------------------ 文本处理

    /** 硬截断（兜底）：调用方应当自己先截好并补说明，这里只是"绝不写出 Excel 打不开的文件"。 */
    private static String clip(String s) {
        return s.length() <= MAX_CELL_CHARS ? s : s.substring(0, MAX_CELL_CHARS);
    }

    /**
     * XML 转义 + 清理。
     *
     * <p>清理的两件事：丢掉 XML 1.0 不允许的控制字符（保留 {@code \t} 与 {@code \n}）；
     * 把换行统一成 {@code \n}（裸 {@code \r} 在 XML 解析时会被抹掉，原文的换行就少了）。
     */
    private static String escape(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\r') {
                if (i + 1 < s.length() && s.charAt(i + 1) == '\n') {
                    continue;
                }
                b.append('\n');
                continue;
            }
            if (c == '\t' || c == '\n') {
                b.append(c);
                continue;
            }
            if (c < 0x20 || c == 0xFFFE || c == 0xFFFF) {
                continue;
            }
            switch (c) {
                case '&':
                    b.append("&amp;");
                    break;
                case '<':
                    b.append("&lt;");
                    break;
                case '>':
                    b.append("&gt;");
                    break;
                case '_':
                    // "_x0041_" / "_X0041_"：OOXML 的字符引用写法，原样写进去会被读成别的字。
                    // 规范给的转义是把那个下划线写成 _x005F_，读回来仍是原文
                    if (isPhantomRef(s, i)) {
                        b.append("_x005F_");
                    } else {
                        b.append('_');
                    }
                    break;
                default:
                    b.append(c);
            }
        }
        return b.toString();
    }

    private static boolean isPhantomRef(String s, int i) {
        // 大小写的 x 都当字符引用处理：规范里写的时候用小写，但读的一方不一定只认小写，
        // 而多转义一次是安全的（读回来仍是原文），漏转义一次就是正文被换掉一个字。
        if (i + 6 >= s.length() || (s.charAt(i + 1) != 'x' && s.charAt(i + 1) != 'X') || s.charAt(i + 6) != '_') {
            return false;
        }
        for (int k = i + 2; k <= i + 5; k++) {
            char c = s.charAt(k);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    /** 列号 → 列名（1 → A、27 → AA）。 */
    private static String colName(int index) {
        StringBuilder b = new StringBuilder(3);
        int n = index;
        while (n > 0) {
            int rem = (n - 1) % 26;
            b.insert(0, (char) ('A' + rem));
            n = (n - 1) / 26;
        }
        return b.toString();
    }

    private static void put(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
