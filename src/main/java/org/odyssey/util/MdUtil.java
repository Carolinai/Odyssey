package org.odyssey.util;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.regex.Pattern;

/**
 * Markdown 工具：AI 产物写入时的围栏平衡统一守卫。
 *
 * 背景（生产 msg#57 乱版根因）：模型长输出被 max_tokens 截断后，续写模型可能不逐字续写
 * 而自起新标题/重开围栏，导致整文档 ``` 围栏奇偶错位、尾部落入未闭合代码块渲染成一大块。
 * 防线（两道闸）：
 * - 第一道闸（全局 choke point）：{@code AiGatewayClient.chat} 续写拼接循环每轮拼接后
 *   平衡（覆盖经验提炼/知识沉淀/报告/摘要/工单问答等全部调用方）；智能支持 agent 的
 *   chatRound 循环由 SupportAgentService 在收口拼接处调用同一工具；
 * - 第二道闸（落库守卫，防漏网）：各 AI 产物落库点（问答/知识/经验/报告/摘要）落库前
 *   再平衡一次。
 * 修正动作记 info 日志一笔，便于追溯。
 */
public final class MdUtil {

    private static final Logger log = LoggerFactory.getLogger(MdUtil.class);

    /** 代码块围栏标记（``` 与 ```lang 形式均以该子串开头） */
    private static final String FENCE = "```";

    /**
     * 围栏行归一化正则：行首（允许空格/Tab 缩进）≥4 连续反引号折叠为恰好 3。
     * 只匹配围栏行（行首反引号串），不碰行内反引号；字符类用 [ \t] 而非 \s，
     * 防止空行 + 围栏行组合被贪婪吞行。
     */
    private static final Pattern LONG_FENCE_LINE = Pattern.compile("(?m)^([ \\t]*)`{4,}");

    /** 围栏行识别（strip 后）：≥3 连续反引号开头，group(1) 为语言标注（空 = 裸围栏） */
    private static final Pattern FENCE_LINE = Pattern.compile("^`{3,}(.*)$");

    private MdUtil() {
    }

    /**
     * 围栏行归一化：行首 ≥4 连续反引号折叠为恰好 3（如 ``````sql → ```sql——模型连敲
     * 6 反引号会让 parity 计数按 2 个计入、骗过奇偶守卫，生产 msg#64 根因）；
     * 仅处理围栏行（行首反引号串），行内反引号不动。null 归一为空串。
     */
    public static String normalizeFenceLines(String text) {
        if (text == null) {
            return "";
        }
        return LONG_FENCE_LINE.matcher(text).replaceAll("$1" + FENCE);
    }

    /**
     * 自动配对（连续开栏修复，与 scripts/repair_msg64.py 验证过的算法同源）：
     * 先归一化，再 walk 全部围栏行维护开/闭状态——
     * - 已在围栏内又遇带语言标注的开栏（```lang）时，在其前插入一行 ``` 闭合悬空块
     *   （该行作为新开栏，状态保持围栏内）；
     * - 裸 ```（无语言标注）按开/关切换；非围栏态遇带语言标注行 = 开栏；
     * - 文末仍处围栏内时追加一行闭合。
     * 修正动作记 info 日志一笔（汇总条数）。null 归一为空串。
     */
    public static String autoPairFences(String text) {
        String normalized = normalizeFenceLines(text);
        String[] lines = normalized.split("\n", -1);
        StringBuilder out = new StringBuilder();
        boolean inFence = false;
        int inserts = 0;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            java.util.regex.Matcher m = FENCE_LINE.matcher(line.trim());
            boolean isFence = m.matches();
            if (i > 0) {
                out.append('\n');
            }
            if (isFence && inFence && !m.group(1).trim().isEmpty()) {
                // 悬空块收口：前置插入一行闭合，当前行作为新开栏（状态保持围栏内）
                out.append(FENCE).append('\n');
                inserts++;
            } else if (isFence) {
                // 裸 ``` 开/关切换；非围栏态的带语言标注行 = 开栏
                inFence = !inFence;
            }
            out.append(line);
        }
        if (inFence) {
            out.append('\n').append(FENCE);
            inserts++;
        }
        if (inserts > 0) {
            log.info("围栏自动配对：检测到 {} 处连续开栏/未闭合围栏，已插入闭合围栏", inserts);
        }
        return out.toString();
    }

    /**
     * 不可变版本三步管线：归一化围栏行 → 自动配对（连续开栏/未闭合）→ parity 兜底
     *（自动配对后计数恒为偶，parity 仅作最终保险）；修正动作记 info 日志；
     * null 归一为空串。落库守卫（第二道闸）与续写拼接（第一道闸的字符串场景）统一走此方法。
     */
    public static String balanceFences(String text) {
        if (text == null) {
            return "";
        }
        String normalized = normalizeFenceLines(text);
        if (!normalized.equals(text)) {
            log.info("围栏行归一化：检测到行首 ≥4 连续反引号的围栏行，已折叠为恰好 3（防 parity 计数被骗）");
        }
        String paired = autoPairFences(normalized);
        if (fenceCount(paired) % 2 != 0) {
            log.info("围栏平衡保底：AI 产物存在未闭合代码块（``` 计数为奇），已追加一行闭合围栏");
            return paired + "\n" + FENCE;
        }
        return paired;
    }

    /**
     * 可变版本（续写拼接循环用，避免反复拷贝字符串）：三步管线同字符串版，
     * 日志口径一致。
     */
    public static void balanceFences(StringBuilder sb) {
        String paired = balanceFences(sb.toString());
        if (!paired.contentEquals(sb)) {
            sb.setLength(0);
            sb.append(paired);
        }
    }

    /** 统计文本中 ``` 围栏出现次数（```bash 等带语言标注围栏按子串一并计入） */
    public static int fenceCount(String text) {
        if (text == null) {
            return 0;
        }
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(FENCE, idx)) >= 0) {
            count++;
            idx += FENCE.length();
        }
        return count;
    }
}
