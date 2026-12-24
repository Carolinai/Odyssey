package org.odyssey.service.kb;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 统一文档提取服务测试：全部样本在测试内现场生成（PDFBox/POI），不依赖外部文件。
 * 覆盖：pdf 按页 / docx 按段落 / xlsx 按行组（含工作表名）/ 加密 pdf / 不支持格式 / txt / md / csv。
 */
class DocumentExtractServiceTest {

    private final DocumentExtractService service = new DocumentExtractService();

    // ------------------------------------------------------------------
    // PDF
    // ------------------------------------------------------------------

    @Test
    void pdf两页_按页产出page块_定位与文本命中() throws Exception {
        byte[] pdf = twoPagePdf("Alpha page one knowledge", "Beta page two content");

        ExtractResult result = service.extract(pdf, "manual.pdf");

        List<ExtractedBlock> blocks = result.getBlocks();
        assertEquals(2, blocks.size());
        assertEquals("page", blocks.get(0).getLocatorType());
        assertEquals("page", blocks.get(1).getLocatorType());
        assertEquals("第1页", blocks.get(0).getLocator());
        assertEquals("第2页", blocks.get(1).getLocator());
        assertTrue(blocks.get(0).getText().contains("Alpha page one"));
        assertTrue(blocks.get(1).getText().contains("Beta page two"));
    }

    @Test
    void 加密pdf_抛EncryptedDocException() throws Exception {
        byte[] encrypted = encryptedPdf();

        assertThrows(EncryptedDocException.class, () -> service.extract(encrypted, "locked.pdf"));
    }

    @Test
    void 加密docx_OLE2魔数_抛EncryptedDocException() {
        // 加密的 OOXML 物理上是 OLE2 容器（正常 docx 是 ZIP/PK 头）：
        // 手工构造 OLE2 魔数 D0 CF 11 E0 A1 B1 1A E1 开头的假 docx 字节，POI 打开即失败
        byte[] fakeEncrypted = new byte[16];
        fakeEncrypted[0] = (byte) 0xD0;
        fakeEncrypted[1] = (byte) 0xCF;
        fakeEncrypted[2] = 0x11;
        fakeEncrypted[3] = (byte) 0xE0;
        fakeEncrypted[4] = (byte) 0xA1;
        fakeEncrypted[5] = (byte) 0xB1;
        fakeEncrypted[6] = 0x1A;
        fakeEncrypted[7] = (byte) 0xE1;

        assertThrows(EncryptedDocException.class, () -> service.extract(fakeEncrypted, "locked.docx"));
    }

    // ------------------------------------------------------------------
    // docx
    // ------------------------------------------------------------------

    @Test
    void docx两段_产出paragraph块_顺序与文本命中() throws Exception {
        byte[] docx;
        try (XWPFDocument doc = new XWPFDocument()) {
            XWPFParagraph p1 = doc.createParagraph();
            p1.createRun().setText("First paragraph about deployment steps");
            XWPFParagraph p2 = doc.createParagraph();
            p2.createRun().setText("Second paragraph about rollback plan");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.write(out);
            docx = out.toByteArray();
        }

        ExtractResult result = service.extract(docx, "runbook.docx");

        List<ExtractedBlock> blocks = result.getBlocks();
        assertEquals(2, blocks.size());
        assertEquals("paragraph", blocks.get(0).getLocatorType());
        assertEquals("段落1", blocks.get(0).getLocator());
        assertTrue(blocks.get(0).getText().contains("deployment steps"));
        assertTrue(blocks.get(1).getText().contains("rollback plan"));
    }

    // ------------------------------------------------------------------
    // xlsx
    // ------------------------------------------------------------------

    @Test
    void xlsx两个工作表_sheet_row块含工作表名_第二表唯一编号命中() throws Exception {
        byte[] xlsx;
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            Sheet overview = workbook.createSheet("Overview");
            Row header = overview.createRow(0);
            header.createCell(0).setCellValue("Item");
            header.createCell(1).setCellValue("Value");
            Row data = overview.createRow(1);
            data.createCell(0).setCellValue("host");
            data.createCell(1).setCellValue("10.0.106.110");

            Sheet secret = workbook.createSheet("Secret");
            Row secretRow = secret.createRow(0);
            secretRow.createCell(0).setCellValue("UNIQ-777");
            secretRow.createCell(1).setCellValue("only in sheet two");

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            workbook.write(out);
            xlsx = out.toByteArray();
        }

        ExtractResult result = service.extract(xlsx, "inventory.xlsx");

        List<ExtractedBlock> blocks = result.getBlocks();
        assertTrue(blocks.size() >= 2, "至少应有两个工作表的块");
        // 每块都是 sheet_row 类型且 locator 带工作表名（Sheet名!行a-b）
        for (ExtractedBlock block : blocks) {
            assertEquals("sheet_row", block.getLocatorType());
            assertTrue(block.getLocator().contains("!"), "locator 应含工作表名：" + block.getLocator());
        }
        // Overview 表：表头 + 数据在定位前缀与文本中命中
        assertTrue(blocks.stream().anyMatch(b -> b.getLocator().startsWith("Overview!行")
                && b.getText().contains("10.0.106.110")));
        // 第二个表：唯一编号可定位
        assertTrue(blocks.stream().anyMatch(b -> b.getLocator().startsWith("Secret!行")
                && b.getText().contains("UNIQ-777")));
    }

    // ------------------------------------------------------------------
    // 不支持格式 / txt / md / csv
    // ------------------------------------------------------------------

    @Test
    void 不支持扩展名zip_抛UnsupportedFormatException() {
        byte[] bytes = "PK fake zip bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8);

        UnsupportedFormatException e = assertThrows(UnsupportedFormatException.class,
                () -> service.extract(bytes, "archive.zip"));
        assertTrue(e.getMessage() != null && !e.getMessage().isEmpty());
    }

    @Test
    void txt两段_按空行分段产出两个paragraph块() throws Exception {
        String text = "first paragraph line one\nline two\n\nsecond paragraph after blank";
        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);

        ExtractResult result = service.extract(bytes, "notes.txt");

        List<ExtractedBlock> blocks = result.getBlocks();
        assertEquals(2, blocks.size());
        assertEquals("paragraph", blocks.get(0).getLocatorType());
        assertEquals("段落1", blocks.get(0).getLocator());
        assertTrue(blocks.get(0).getText().contains("line two"));
        assertTrue(blocks.get(1).getText().contains("second paragraph after blank"));
    }

    @Test
    void md文件_按空行分段_标题与正文各成一段() throws Exception {
        String text = "# Ops Runbook\n\nRestart the service and check logs";
        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);

        ExtractResult result = service.extract(bytes, "runbook.md");

        List<ExtractedBlock> blocks = result.getBlocks();
        assertEquals(2, blocks.size());
        assertEquals("paragraph", blocks.get(0).getLocatorType());
        assertTrue(blocks.get(0).getText().contains("# Ops Runbook"));
        assertTrue(blocks.get(1).getText().contains("Restart the service"));
    }

    @Test
    void csv多行_按行组合成paragraph块_内容命中() throws Exception {
        String text = "id,name\n1,alpha\n2,beta";
        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);

        ExtractResult result = service.extract(bytes, "export.csv");

        List<ExtractedBlock> blocks = result.getBlocks();
        assertEquals(1, blocks.size());
        assertEquals("paragraph", blocks.get(0).getLocatorType());
        assertEquals("段落1", blocks.get(0).getLocator());
        assertTrue(blocks.get(0).getText().contains("id,name"));
        assertTrue(blocks.get(0).getText().contains("alpha"));
        assertTrue(blocks.get(0).getText().contains("beta"));
    }

    // ------------------------------------------------------------------
    // 样本生成辅助
    // ------------------------------------------------------------------

    /** 现场生成两页 PDF（英文文本规避 PDFBox 2.x 中文需内嵌字体的限制） */
    private static byte[] twoPagePdf(String page1Text, String page2Text) throws IOException {
        PDDocument doc = new PDDocument();
        try {
            addTextPage(doc, page1Text);
            addTextPage(doc, page2Text);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        } finally {
            doc.close();
        }
    }

    /** 在 PDF 末尾追加一页并写入一行文本 */
    private static void addTextPage(PDDocument doc, String text) throws IOException {
        PDPage page = new PDPage();
        doc.addPage(page);
        PDPageContentStream cs = new PDPageContentStream(doc, page);
        try {
            cs.beginText();
            cs.setFont(PDType1Font.HELVETICA, 12);
            cs.newLineAtOffset(50, 700);
            cs.showText(text);
            cs.endText();
        } finally {
            cs.close();
        }
    }

    /** 现场生成受密码保护的 PDF（用户密码 + 权限密码，禁止内容提取） */
    private static byte[] encryptedPdf() throws IOException {
        PDDocument doc = new PDDocument();
        try {
            addTextPage(doc, "secret content should not leak");
            AccessPermission permission = new AccessPermission();
            permission.setCanExtractContent(false);
            StandardProtectionPolicy policy =
                    new StandardProtectionPolicy("owner-password", "user-password", permission);
            doc.protect(policy);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        } finally {
            doc.close();
        }
    }
}
