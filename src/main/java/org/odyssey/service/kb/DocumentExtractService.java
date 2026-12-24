package org.odyssey.service.kb;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSheet;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 知识库入库管道的统一文档提取服务。
 * 输入文件字节 + 文件名，输出带定位信息的文本块列表（ExtractResult），
 * 供后续切块/向量化/引用溯源使用。图片类文件不走本服务（Task 3 视觉 OCR）。
 *
 * 异常语义（均为受检异常，供任务层转任务状态）：
 * - 扩展名不支持 → UnsupportedFormatException
 * - 文档受密码/权限保护 → EncryptedDocException
 * - 内容损坏等 IO 故障 → IOException 原样抛出
 */
@Service
public class DocumentExtractService {

    /** 表格/CSV 按行组块时的单块字符上限 */
    private static final int MAX_BLOCK_CHARS = 800;

    /** 本服务支持的扩展名（旧版二进制 .doc/.ppt 缺 poi-scratchpad，明确不支持） */
    private static final Set<String> SUPPORTED_EXTS = new HashSet<>(Arrays.asList(
            "pdf", "docx", "pptx", "xlsx", "xls", "txt", "md", "csv"));

    /**
     * 提取入口：按扩展名分发到对应解析器。
     *
     * @param bytes    文件完整字节
     * @param fileName 原始文件名（用扩展名判别格式）
     */
    public ExtractResult extract(byte[] bytes, String fileName)
            throws UnsupportedFormatException, EncryptedDocException, IOException {
        String ext = extensionOf(fileName);
        if (!SUPPORTED_EXTS.contains(ext)) {
            throw new UnsupportedFormatException("不支持的文档格式：" + ext + "（支持 pdf/docx/pptx/xlsx/xls/txt/md/csv）");
        }
        List<ExtractedBlock> blocks;
        switch (ext) {
            case "pdf":
                blocks = extractPdf(bytes);
                break;
            case "docx":
                blocks = extractDocx(bytes);
                break;
            case "pptx":
                blocks = extractPptx(bytes);
                break;
            case "xlsx":
            case "xls":
                blocks = extractWorkbook(bytes);
                break;
            case "csv":
                blocks = extractCsv(bytes);
                break;
            default:
                // txt / md：纯文本按空行分段
                blocks = extractPlainText(new String(bytes, StandardCharsets.UTF_8));
                break;
        }
        return new ExtractResult(blocks);
    }

    // ------------------------------------------------------------------
    // PDF：按页提取
    // ------------------------------------------------------------------

    /** PDF 按页提取，每页一块（locatorType=page，locator=第N页）；空白页跳过但页号保持真实。 */
    private List<ExtractedBlock> extractPdf(byte[] bytes) throws EncryptedDocException, IOException {
        // 加密 PDF：需要密码时 load 直接抛 InvalidPasswordException，统一转语义异常
        try (PDDocument doc = PDDocument.load(bytes)) {
            if (doc.isEncrypted() && !doc.getCurrentAccessPermission().canExtractContent()) {
                // 只有属主密码（仅限权限）的情况：能打开但禁止提取文本，同样按加密拒绝
                throw new EncryptedDocException("PDF 已加密且权限禁止文本提取");
            }
            PDFTextStripper stripper = new PDFTextStripper();
            List<ExtractedBlock> blocks = new ArrayList<>();
            int pages = doc.getNumberOfPages();
            for (int i = 1; i <= pages; i++) {
                stripper.setStartPage(i);
                stripper.setEndPage(i);
                String text = stripper.getText(doc);
                if (text == null || text.trim().isEmpty()) {
                    continue;
                }
                blocks.add(new ExtractedBlock("page", "第" + i + "页", text.trim()));
            }
            return blocks;
        } catch (InvalidPasswordException e) {
            throw new EncryptedDocException("PDF 受密码保护，无法读取", e);
        }
    }

    // ------------------------------------------------------------------
    // docx：按段落（含表格单元格）
    // ------------------------------------------------------------------

    /**
     * docx 按段落提取（表格单元格逐个并入段落块序列），空段落跳过。
     * 加密的 OOXML 物理上是 OLE2 容器，POI 打开即失败：借失败兜底按魔数识别为加密，
     * 避免被误报成"解析失败"。
     */
    private List<ExtractedBlock> extractDocx(byte[] bytes) throws EncryptedDocException, IOException {
        try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(bytes))) {
            List<ExtractedBlock> blocks = new ArrayList<>();
            int idx = 0;
            for (XWPFParagraph p : doc.getParagraphs()) {
                String text = p.getText();
                if (text == null || text.trim().isEmpty()) {
                    continue;
                }
                idx++;
                blocks.add(new ExtractedBlock("paragraph", "段落" + idx, text.trim()));
            }
            // 表格文本也纳入知识库（每格一块段落）
            for (XWPFTable table : doc.getTables()) {
                for (XWPFTableRow row : table.getRows()) {
                    for (XWPFTableCell cell : row.getTableCells()) {
                        String text = cell.getText();
                        if (text == null || text.trim().isEmpty()) {
                            continue;
                        }
                        idx++;
                        blocks.add(new ExtractedBlock("paragraph", "段落" + idx, text.trim()));
                    }
                }
            }
            return blocks;
        } catch (IOException | RuntimeException e) {
            // 加密 OOXML 是 OLE2 头（正常 docx 是 ZIP/PK 头），POI 抛 IO 系或 RuntimeException，统一按魔数判定
            if (isOle2Container(bytes)) {
                throw new EncryptedDocException("docx 文件已加密，无法读取");
            }
            if (e instanceof IOException) {
                throw (IOException) e;
            }
            throw (RuntimeException) e;
        }
    }

    // ------------------------------------------------------------------
    // pptx：按页（幻灯片）提取
    // ------------------------------------------------------------------

    /** pptx 按幻灯片提取，每页一块（locatorType=page）；空白页跳过但页号保持真实。 */
    private List<ExtractedBlock> extractPptx(byte[] bytes) throws EncryptedDocException, IOException {
        try (XMLSlideShow ppt = new XMLSlideShow(new ByteArrayInputStream(bytes))) {
            List<ExtractedBlock> blocks = new ArrayList<>();
            int idx = 0;
            for (XSLFSlide slide : ppt.getSlides()) {
                idx++;
                String text = slideText(slide);
                if (text.trim().isEmpty()) {
                    continue;
                }
                blocks.add(new ExtractedBlock("page", "第" + idx + "页", text.trim()));
            }
            return blocks;
        } catch (IOException | RuntimeException e) {
            if (isOle2Container(bytes)) {
                throw new EncryptedDocException("pptx 文件已加密，无法读取");
            }
            if (e instanceof IOException) {
                throw (IOException) e;
            }
            throw (RuntimeException) e;
        }
    }

    /**
     * 判断字节是否为 OLE2 复合文档魔数 D0 CF 11 E0 A1 B1 1A E1。
     * 命中即说明是加密 OOXML（或旧版二进制 Office），而非正常 ZIP 头的 OOXML。
     */
    private boolean isOle2Container(byte[] bytes) {
        if (bytes == null || bytes.length < 8) {
            return false;
        }
        return (bytes[0] & 0xFF) == 0xD0 && (bytes[1] & 0xFF) == 0xCF
                && (bytes[2] & 0xFF) == 0x11 && (bytes[3] & 0xFF) == 0xE0
                && (bytes[4] & 0xFF) == 0xA1 && (bytes[5] & 0xFF) == 0xB1
                && (bytes[6] & 0xFF) == 0x1A && (bytes[7] & 0xFF) == 0xE1;
    }

    /** 汇总单页所有文本形状的文字（标题+正文+占位符内容） */
    private String slideText(XSLFSheet slide) {
        StringBuilder sb = new StringBuilder();
        for (XSLFShape shape : slide.getShapes()) {
            if (shape instanceof XSLFTextShape) {
                String text = ((XSLFTextShape) shape).getText();
                if (text != null && !text.trim().isEmpty()) {
                    if (sb.length() > 0) {
                        sb.append('\n');
                    }
                    sb.append(text.trim());
                }
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // xlsx / xls：逐工作表逐行组块
    // ------------------------------------------------------------------

    /** 表格逐工作表逐行组块（locatorType=sheet_row，locator=Sheet名!行a-b），每块 ≤800 字符。 */
    private List<ExtractedBlock> extractWorkbook(byte[] bytes) throws EncryptedDocException, IOException {
        try (Workbook workbook = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
            DataFormatter formatter = new DataFormatter();
            List<ExtractedBlock> blocks = new ArrayList<>();
            for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
                String sheetName = workbook.getSheetName(i);
                Sheet sheet = workbook.getSheetAt(i);
                StringBuilder buf = new StringBuilder();
                int startRow = -1;
                int lastRow = -1;
                for (Row row : sheet) {
                    lastRow = row.getRowNum() + 1;
                    if (startRow < 0) {
                        startRow = lastRow;
                    }
                    if (buf.length() > 0) {
                        buf.append('\n');
                    }
                    buf.append(rowText(row, formatter));
                    if (buf.length() >= MAX_BLOCK_CHARS) {
                        blocks.add(new ExtractedBlock("sheet_row",
                                sheetName + "!行" + startRow + "-" + lastRow, buf.toString().trim()));
                        buf.setLength(0);
                        startRow = -1;
                    }
                }
                if (buf.length() > 0) {
                    blocks.add(new ExtractedBlock("sheet_row",
                            sheetName + "!行" + startRow + "-" + lastRow, buf.toString().trim()));
                }
            }
            return blocks;
        } catch (org.apache.poi.EncryptedDocumentException e) {
            // POI 对加密工作簿抛自身的 EncryptedDocumentException（RuntimeException），转语义异常
            throw new EncryptedDocException("工作簿受密码保护，无法读取", e);
        }
    }

    /** 单行各单元格文本用制表符连接；单元格原样格式化（数字/日期由 DataFormatter 统一转显示值） */
    private String rowText(Row row, DataFormatter formatter) {
        StringBuilder sb = new StringBuilder();
        for (Cell cell : row) {
            String text = formatter.formatCellValue(cell);
            if (text == null || text.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('\t');
            }
            sb.append(text);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // txt / md：按空行分段；csv：按行组块
    // ------------------------------------------------------------------

    /** txt/md 按空行分段，每段一块（locatorType=paragraph，locator=段落N） */
    private List<ExtractedBlock> extractPlainText(String text) {
        List<ExtractedBlock> blocks = new ArrayList<>();
        int idx = 0;
        for (String para : text.split("\\r?\\n\\s*\\r?\\n")) {
            String trimmed = para.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            idx++;
            blocks.add(new ExtractedBlock("paragraph", "段落" + idx, trimmed));
        }
        return blocks;
    }

    /** csv 按行组块（连续若干行合成一块，≤800 字符），locatorType=paragraph */
    private List<ExtractedBlock> extractCsv(byte[] bytes) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        List<ExtractedBlock> blocks = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        int idx = 0;
        for (String line : text.split("\\r?\\n")) {
            if (line.trim().isEmpty()) {
                continue;
            }
            if (buf.length() > 0) {
                buf.append('\n');
            }
            buf.append(line.trim());
            if (buf.length() >= MAX_BLOCK_CHARS) {
                idx++;
                blocks.add(new ExtractedBlock("paragraph", "段落" + idx, buf.toString()));
                buf.setLength(0);
            }
        }
        if (buf.length() > 0) {
            idx++;
            blocks.add(new ExtractedBlock("paragraph", "段落" + idx, buf.toString()));
        }
        return blocks;
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    /** 取文件名小写扩展名；无扩展名返回空串 */
    private String extensionOf(String fileName) {
        if (fileName == null) {
            return "";
        }
        String lower = fileName.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        return dot >= 0 ? lower.substring(dot + 1) : "";
    }
}
