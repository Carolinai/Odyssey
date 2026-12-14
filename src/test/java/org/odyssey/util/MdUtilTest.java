package org.odyssey.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * MdUtil 围栏平衡保底单测（自 SupportAgentLoopTest 迁移，实现收敛到 MdUtil）：
 * 奇数围栏追加一行闭合、偶数原样返回；带语言标注围栏（```bash）按子串一并计入；
 * StringBuilder 可变版本同口径；null/空串归一。
 */
class MdUtilTest {

    @Test
    void 围栏平衡保底奇数追加闭合偶数不动() {
        // 无围栏 / 偶数围栏：原样返回
        assertEquals("abc", MdUtil.balanceFences("abc"));
        assertEquals("a```b\nc```", MdUtil.balanceFences("a```b\nc```"));
        // 奇数围栏：追加一行闭合
        String odd = "a```b\nc";
        assertEquals(odd + "\n```", MdUtil.balanceFences(odd));
        // 带语言标注的围栏（```bash）同样按 "```" 子串计入
        assertEquals("```bash\ncode\n```", MdUtil.balanceFences("```bash\ncode\n```"));
        assertEquals("```bash\ncode" + "\n```", MdUtil.balanceFences("```bash\ncode"));
        // null/空串归一（null 显式转 String：两个重载间消歧，本用例只测 String 语义）
        assertEquals("", MdUtil.balanceFences((String) null));
        assertEquals("", MdUtil.balanceFences(""));
    }

    @Test
    void 可变版本StringBuilder围栏奇追加闭合偶不动() {
        StringBuilder even = new StringBuilder("a```b\nc```");
        MdUtil.balanceFences(even);
        assertEquals("a```b\nc```", even.toString());

        StringBuilder odd = new StringBuilder("```bash\ncode");
        MdUtil.balanceFences(odd);
        assertEquals("```bash\ncode\n```", odd.toString());

        StringBuilder empty = new StringBuilder();
        MdUtil.balanceFences(empty);
        assertEquals("", empty.toString());
    }

    @Test
    void fenceCount统计含带语言标注围栏() {
        assertEquals(0, MdUtil.fenceCount("无围栏文本"));
        assertEquals(2, MdUtil.fenceCount("```bash\ncode\n```"));
        assertEquals(3, MdUtil.fenceCount("a```\n```bash\nb\n```"));
    }

    // ---------- 围栏行归一化（生产 msg#64 根因：模型连敲 6 反引号骗过 parity 守卫） ----------

    @Test
    void 六反引号围栏行归一化防parity被骗() {
        // `````` 含两段 ```（parity 计 2 骗过守卫）：归一后恰好 3，奇偶恢复正常语义
        assertEquals("```sql\nSELECT 1\n```",
                MdUtil.balanceFences("``````sql\nSELECT 1\n``````"));
        // 归一后围栏为奇：文末补一行闭合（自动配对）
        assertEquals("```sql\nSELECT 1\n```", MdUtil.balanceFences("``````sql\nSELECT 1"));
        // 多处连续开栏：全部归一，第二处开栏前置插入闭合，文末再补闭合收尾第二块
        assertEquals("```sql\nSELECT 1\n```\n```sql\nSELECT 2\n```",
                MdUtil.balanceFences("``````sql\nSELECT 1\n``````sql\nSELECT 2"));
        // 行内 ≥4 反引号不碰（只归一围栏行）
        assertEquals("前缀 `````` 后缀", MdUtil.balanceFences("前缀 `````` 后缀"));
        // 缩进围栏行同样归一（归一后奇数文末补闭合）
        assertEquals("  ```js\ncode\n```", MdUtil.balanceFences("  ``````js\ncode"));
    }

    @Test
    void 可变版本归一化与奇偶混合() {
        StringBuilder even = new StringBuilder("``````sql\nSELECT 1\n``````");
        MdUtil.balanceFences(even);
        assertEquals("```sql\nSELECT 1\n```", even.toString());

        StringBuilder odd = new StringBuilder("``````sql\nSELECT 1");
        MdUtil.balanceFences(odd);
        assertEquals("```sql\nSELECT 1\n```", odd.toString());
    }

    @Test
    void normalizeFenceLines直接单测() {
        assertEquals("```sql", MdUtil.normalizeFenceLines("``````sql"));
        assertEquals("```", MdUtil.normalizeFenceLines("``````"));
        assertEquals("```", MdUtil.normalizeFenceLines("`````````"));
        assertEquals("  ```js", MdUtil.normalizeFenceLines("  ``````js"));
        assertEquals("行内 `````` 不变", MdUtil.normalizeFenceLines("行内 `````` 不变"));
        assertEquals("", MdUtil.normalizeFenceLines(null));
    }

    // ---------- 自动配对（封死第④类失败模式：连续开栏） ----------

    /** 连续开栏：```sql 开栏未闭 + 再开 ```sql → 自动插入闭合配平（两块各成一体） */
    @Test
    void 连续开栏自动插入闭合配平() {
        assertEquals("```sql\nSELECT 1\n```\n```sql\nSELECT 2\n```",
                MdUtil.balanceFences("```sql\nSELECT 1\n```sql\nSELECT 2"));
        // 正常开闭不受影响
        assertEquals("```sql\ncode\n```", MdUtil.balanceFences("```sql\ncode\n```"));
        // 裸 ``` 在围栏内 = 闭合（不插入）
        assertEquals("```\ncode\n```", MdUtil.balanceFences("```\ncode\n```"));
    }

    /** msg#64 端到端形态（六反引号 + 连续开栏混合）：归一化 → 自动配对 → 修复后配平且结构正确 */
    @Test
    void msg64形态端到端归一化配对配平() {
        String broken = "``````sql\nSELECT 1;\n``````sql\nSELECT 2;\n```bash\necho hi\n未闭合收尾内容";
        String fixed = MdUtil.balanceFences(broken);
        assertEquals(0, MdUtil.fenceCount(fixed) % 2, "修复后围栏必须配平，实际：" + fixed);
        assertEquals("```sql\nSELECT 1;\n```\n```sql\nSELECT 2;\n```\n```bash\necho hi\n未闭合收尾内容\n```", fixed);
    }
}
