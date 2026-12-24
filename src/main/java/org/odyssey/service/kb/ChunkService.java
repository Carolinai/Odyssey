package org.odyssey.service.kb;

import java.util.ArrayList;
import java.util.List;

/**
 * 切片服务：把提取出的文本块（{@link ExtractResult} 的 blocks）切成约 800 字符的检索单元。
 *
 * <p>切分规则：
 * <ul>
 *   <li>块内超过 800 字符时按段落边界（'\n'）再切；窗口内无段落边界则按 800 硬切；</li>
 *   <li>相邻片保留 100 字符重叠（重叠部分取前片尾部）；</li>
 *   <li>不足 20 字符的短块并入下一片；文档末尾的短块并入前一片，不产生独立超短切片；
 *       连续短块累积到 ≥20 字符时先独立成片，防止末片无界膨胀；</li>
 *   <li>空文本块直接跳过，不产生空切片；全空输入返回空列表；</li>
 *   <li>seq 在整篇文档内从 1 连续递增，locatorType/locator 原样继承来源块。</li>
 * </ul>
 *
 * <p>注意：xlsx 行组块可能本身已超 800 字符（Task 1 按行组聚合），本服务对其二次切分，
 * 切分后 locator 保留原 sheet_row 标记并追加 “-片k” 子序号。
 */
public class ChunkService {

    /** 单片目标最大字符数（尾部并入短块的片最多到 MAX_CHARS + SHORT_CHARS - 1） */
    static final int MAX_CHARS = 800;

    /** 相邻片重叠字符数（重叠部分取前片尾部） */
    static final int OVERLAP = 100;

    /** 低于该长度的块视为超短块，并入相邻片而不单独成片 */
    static final int SHORT_CHARS = 20;

    /**
     * 把提取结果切分为切片序列。
     *
     * @param result 统一文档提取结果（可为空对象，其 blocks 可为空列表）
     * @return 切片列表，seq 从 1 连续递增；全空输入返回空列表
     */
    public List<Chunk> chunk(ExtractResult result) {
        List<Chunk> chunks = new ArrayList<Chunk>();
        if (result == null || result.getBlocks() == null) {
            return chunks;
        }

        // 短块缓冲：等待并入下一个有效块；若到文档结尾仍未并入，则并入前一片
        StringBuilder pending = new StringBuilder();
        String pendingType = "paragraph";
        String pendingLocator = "";

        for (ExtractedBlock block : result.getBlocks()) {
            String text = block.getText() == null ? "" : block.getText().trim();
            if (text.isEmpty()) {
                // 空内容直接跳过，不产生空切片
                continue;
            }
            if (text.length() < SHORT_CHARS) {
                // 超短块：先缓冲，并入下一个有效块
                if (pending.length() > 0) {
                    pending.append('\n');
                }
                pending.append(text);
                pendingType = block.getLocatorType();
                pendingLocator = block.getLocator();
                if (pending.length() >= SHORT_CHARS) {
                    // 连续短块累积到可独立成片时先成片，防止 pending 无界增长把末片撑爆
                    emitBlock(pending.toString(), pendingType, pendingLocator, chunks);
                    pending.setLength(0);
                }
                continue;
            }
            // 有效块：把缓冲中的短块文本接到块头一起切分
            String effective = pending.length() > 0 ? pending.toString() + "\n" + text : text;
            pending.setLength(0);
            emitBlock(effective, block.getLocatorType(), block.getLocator(), chunks);
        }

        if (pending.length() > 0) {
            if (chunks.isEmpty()) {
                // 全文只有超短块：仍产出一片，避免丢内容
                chunks.add(new Chunk(1, pending.toString(), pendingType, pendingLocator,
                        "ocr_block".equals(pendingType)));
            } else {
                // 文档末尾的短块并入前一片
                chunks.get(chunks.size() - 1).appendText(pending.toString());
            }
        }
        return chunks;
    }

    /** 产出一个块的切片：块长 ≤800 直接入列；超长块先二次切分再入列 */
    private void emitBlock(String text, String locatorType, String locator, List<Chunk> chunks) {
        boolean ocr = "ocr_block".equals(locatorType);
        if (text.length() <= MAX_CHARS) {
            chunks.add(new Chunk(chunks.size() + 1, text, locatorType, locator, ocr));
            return;
        }
        List<String> pieces = splitLong(text);
        for (int i = 0; i < pieces.size(); i++) {
            // 二次切分的片追加子序号，保留原 locator 前缀便于溯源
            String pieceLocator = pieces.size() == 1
                    ? locator
                    : locator + "-片" + (i + 1);
            chunks.add(new Chunk(chunks.size() + 1, pieces.get(i), locatorType,
                    pieceLocator, ocr));
        }
    }

    /**
     * 超长文本二次切分：优先在窗口内的段落边界（'\n'）断开，无边界则按 800 硬切；
     * 相邻片保留 100 字符重叠（重叠取前片尾部）；边界后剩余过短时直接吃到底，避免超短尾片。
     */
    static List<String> splitLong(String text) {
        List<String> pieces = new ArrayList<String>();
        int len = text.length();
        int start = 0;
        while (start < len) {
            int end = Math.min(start + MAX_CHARS, len);
            if (end < len) {
                int nl = text.lastIndexOf('\n', end - 1);
                if (nl > start + SHORT_CHARS) {
                    // 有可用的段落边界（离片头足够远，避免极短首片）
                    end = (len - nl < SHORT_CHARS) ? len : nl;
                }
                // 无边界（或边界太靠片头）按 800 硬切；剩余过短时并入本片
                if (end < len && len - end < SHORT_CHARS) {
                    end = len;
                }
            }
            pieces.add(text.substring(start, end));
            if (end >= len) {
                break;
            }
            // 下一片从本片尾部倒退 OVERLAP 个字符开始，形成重叠
            start = Math.max(end - OVERLAP, start + 1);
        }
        return pieces;
    }
}
