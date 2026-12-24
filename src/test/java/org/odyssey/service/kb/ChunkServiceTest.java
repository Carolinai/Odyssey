package org.odyssey.service.kb;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 切片服务测试：覆盖多块顺序传递 / 超长块段落切分与重叠 / 无边界硬切 / 短块合并 /
 * xlsx 行组块二次切分 / 全空输入 / 字符守恒 / ocr 标记。
 */
class ChunkServiceTest {

    private final ChunkService service = new ChunkService();

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) {
            sb.append(c);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // 多块顺序传递
    // ------------------------------------------------------------------

    @Test
    void 多块顺序传递_seq连续递增且locator原样保留() {
        ExtractedBlock b1 = new ExtractedBlock("page", "第1页", repeat('甲', 100));
        ExtractedBlock b2 = new ExtractedBlock("paragraph", "段落5", repeat('乙', 150));
        ExtractedBlock b3 = new ExtractedBlock("page", "第2页", repeat('丙', 120));

        List<Chunk> chunks = service.chunk(new ExtractResult(Arrays.asList(b1, b2, b3)));

        assertEquals(3, chunks.size());
        for (int i = 0; i < 3; i++) {
            assertEquals(i + 1, chunks.get(i).getSeq(), "seq 应从 1 连续递增");
        }
        assertEquals("page", chunks.get(0).getLocatorType());
        assertEquals("第1页", chunks.get(0).getLocator());
        assertEquals("paragraph", chunks.get(1).getLocatorType());
        assertEquals("段落5", chunks.get(1).getLocator());
        assertEquals(repeat('乙', 150), chunks.get(1).getText());
        assertEquals("第2页", chunks.get(2).getLocator());
        assertFalse(chunks.get(0).isOcrFlag());
    }

    // ------------------------------------------------------------------
    // 超长块：按段落边界切 + 100 字符重叠 + 去重叠还原
    // ------------------------------------------------------------------

    @Test
    void 超长块_按段落边界切_相邻片100字符重叠且去重叠后还原原文() {
        // 10 段、每段 100 字符、段间 '\n'：总长 1009 > 800
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(repeat((char) ('A' + i), 100));
        }
        String text = sb.toString();
        assertTrue(text.length() > 800);

        ExtractedBlock block = new ExtractedBlock("paragraph", "段落1", text);
        List<Chunk> chunks = service.chunk(new ExtractResult(Arrays.asList(block)));

        assertEquals(2, chunks.size());
        Chunk c1 = chunks.get(0);
        Chunk c2 = chunks.get(1);
        assertTrue(c1.getText().length() <= 800);
        assertTrue(c2.getText().length() <= 800);
        // 相邻片重叠恰为 100 字符：c2 去掉头部 100 字符后与 c1 无缝衔接还原原文
        String restored = c1.getText() + c2.getText().substring(100);
        assertEquals(text, restored);
        // 重叠部分取前片尾部
        assertTrue(c2.getText().startsWith(c1.getText().substring(c1.getText().length() - 100)));
    }

    // ------------------------------------------------------------------
    // 无段落边界：按 800 硬切
    // ------------------------------------------------------------------

    @Test
    void 无段落边界的超长文本_按800硬切_相邻片保留100重叠() {
        String text = repeat('x', 2000);
        ExtractedBlock block = new ExtractedBlock("paragraph", "段落2", text);

        List<Chunk> chunks = service.chunk(new ExtractResult(Arrays.asList(block)));

        assertEquals(3, chunks.size());
        assertEquals(800, chunks.get(0).getText().length());
        assertEquals(800, chunks.get(1).getText().length());
        assertEquals(600, chunks.get(2).getText().length());
        // 去重叠后可还原原文（每片去头部 100 字符与前片衔接）
        String restored = chunks.get(0).getText()
                + chunks.get(1).getText().substring(100)
                + chunks.get(2).getText().substring(100);
        assertEquals(text, restored);
        assertEquals(1, chunks.get(0).getSeq());
        assertEquals(2, chunks.get(1).getSeq());
        assertEquals(3, chunks.get(2).getSeq());
    }

    // ------------------------------------------------------------------
    // 短块合并
    // ------------------------------------------------------------------

    @Test
    void 短块并入下一片_不产生独立超短切片() {
        ExtractedBlock b1 = new ExtractedBlock("paragraph", "段落1", repeat('短', 15));
        ExtractedBlock b2 = new ExtractedBlock("paragraph", "段落2", repeat('长', 100));

        List<Chunk> chunks = service.chunk(new ExtractResult(Arrays.asList(b1, b2)));

        assertEquals(1, chunks.size());
        assertEquals(repeat('短', 15) + "\n" + repeat('长', 100), chunks.get(0).getText());
        // 并入下一片：locator 用后一块的
        assertEquals("段落2", chunks.get(0).getLocator());
    }

    @Test
    void 末尾短块并入前片_不产生独立超短切片() {
        ExtractedBlock b1 = new ExtractedBlock("page", "第1页", repeat('前', 100));
        ExtractedBlock b2 = new ExtractedBlock("page", "第2页", repeat('尾', 15));

        List<Chunk> chunks = service.chunk(new ExtractResult(Arrays.asList(b1, b2)));

        assertEquals(1, chunks.size());
        assertEquals(repeat('前', 100) + "\n" + repeat('尾', 15), chunks.get(0).getText());
        // 并入前片：locator 用前一块的
        assertEquals("第1页", chunks.get(0).getLocator());
    }

    @Test
    void 连续短块_累积到阈值即成片_末片不无界膨胀() {
        // 60 个 15 字符连续短块（OCR 碎片场景）：修复前会全部堆成一个 959 字符末片
        List<ExtractedBlock> blocks = new ArrayList<ExtractedBlock>();
        for (int i = 0; i < 60; i++) {
            blocks.add(new ExtractedBlock("ocr_block", "块" + (i + 1), repeat('碎', 15)));
        }

        List<Chunk> chunks = service.chunk(new ExtractResult(blocks));

        // 每 2 个短块（15+1+15=31 ≥ 20）即触发成片：30 片、每片 31 字符
        assertEquals(30, chunks.size());
        int total = 0;
        for (int i = 0; i < chunks.size(); i++) {
            Chunk c = chunks.get(i);
            assertEquals(i + 1, c.getSeq());
            assertTrue(c.getText().length() <= 820, "任何单片都不应远超 800");
            assertTrue(c.getText().length() >= 15, "不应产生空/无意义切片");
            assertEquals("ocr_block", c.getLocatorType());
            assertTrue(c.isOcrFlag());
            total += c.getText().length();
        }
        // 字符守恒：60 块正文 + 片内 30 个连接换行
        assertEquals(60 * 15 + 30, total);
    }

    // ------------------------------------------------------------------
    // xlsx 行组块超 800 的二次切分
    // ------------------------------------------------------------------

    @Test
    void xlsx行组块超800_二次切分保留sheet_row标记与原locator前缀() {
        // 12 行、每行约 94 字符，总长 > 800
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 12; i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append("行").append(i).append(':').append(repeat('据', 90));
        }
        assertTrue(sb.length() > 800);
        ExtractedBlock block = new ExtractedBlock("sheet_row", "Sheet1!行5-24", sb.toString());

        List<Chunk> chunks = service.chunk(new ExtractResult(Arrays.asList(block)));

        assertTrue(chunks.size() >= 2, "超 800 的行组块应被二次切分");
        for (int i = 0; i < chunks.size(); i++) {
            Chunk c = chunks.get(i);
            assertEquals("sheet_row", c.getLocatorType());
            assertTrue(c.getLocator().startsWith("Sheet1!行5-24"), "locator 应保留原 sheet_row 标记");
            assertEquals(i + 1, c.getSeq());
            assertTrue(c.getText().length() <= 820, "单片不应显著超过 800（允许尾部并入短块）");
            assertFalse(c.getText().trim().isEmpty());
        }
    }

    // ------------------------------------------------------------------
    // 全空输入
    // ------------------------------------------------------------------

    @Test
    void 全空输入_返回空列表() {
        assertTrue(service.chunk(new ExtractResult(new ArrayList<ExtractedBlock>())).isEmpty());

        ExtractedBlock blank1 = new ExtractedBlock("page", "第1页", "");
        ExtractedBlock blank2 = new ExtractedBlock("page", "第2页", "   ");
        assertTrue(service.chunk(new ExtractResult(Arrays.asList(blank1, blank2))).isEmpty(),
                "全空文本块不应产生任何切片");
    }

    // ------------------------------------------------------------------
    // 字符守恒（粗粒度）
    // ------------------------------------------------------------------

    @Test
    void 混合输入_切片总量与字符粗粒度守恒() {
        String t1 = repeat('a', 100);
        String t2 = repeat('b', 900);  // 无换行 → 硬切 2 片
        String t3 = repeat('c', 10);   // 短块
        String t4 = repeat('d', 200);  // t3 并入 t4
        int original = t1.length() + t2.length() + t3.length() + t4.length();

        List<Chunk> chunks = service.chunk(new ExtractResult(Arrays.asList(
                new ExtractedBlock("paragraph", "段落1", t1),
                new ExtractedBlock("paragraph", "段落2", t2),
                new ExtractedBlock("paragraph", "段落3", t3),
                new ExtractedBlock("paragraph", "段落4", t4))));

        int total = 0;
        for (Chunk c : chunks) {
            total += c.getText().length();
            assertFalse(c.getText().trim().isEmpty(), "不应产生空切片");
        }
        // 总字符 ≥ 原始（切片重叠 + 合并短块引入换行符），且上界可控
        assertTrue(total >= original, "切片总字符应不小于原始字符数");
        assertTrue(total <= original + 100 * chunks.size() + chunks.size(),
                "切片总字符不应因重叠与合并而显著膨胀");
        // seq 连续无空洞
        assertEquals(chunks.size(), chunks.get(chunks.size() - 1).getSeq());
    }

    // ------------------------------------------------------------------
    // ocr 标记
    // ------------------------------------------------------------------

    @Test
    void ocr块_ocrFlag标记为真() {
        ExtractedBlock block = new ExtractedBlock("ocr_block", "块3", repeat('字', 50));

        List<Chunk> chunks = service.chunk(new ExtractResult(Arrays.asList(block)));

        assertEquals(1, chunks.size());
        assertTrue(chunks.get(0).isOcrFlag());
        assertEquals("ocr_block", chunks.get(0).getLocatorType());
        assertEquals("块3", chunks.get(0).getLocator());
    }
}
