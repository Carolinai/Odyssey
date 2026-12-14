package org.odyssey.service;

import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.api.SupportPlaybookController;
import org.odyssey.store.SupportPlaybookStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 智能支持提示词组装与排查套路接口校验测试（spec-smart-support-m1 Task 11）：
 * - 基座条款关键内容齐备（一轮多查/客户环境清单/证据链/只读/中文 Markdown）
 * - env 套路按客户名注入，含【排查套路·客户】段标题
 * - product/global 套路注入对应段
 * - 单条套路 512 字截断
 * - 无套路时不含任何套路段
 * - Controller 写路径校验失败抛 IllegalArgumentException（全局处理器转 400）
 * 全量上下文加载（@SpringBootTest），由 TicketSchemaInitializer 在启动阶段建表迁移。
 * 用 @Order 保证「无套路」断言先于任何写入 playbook 的用例执行。
 */
@SpringBootTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SupportPromptsTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private SupportPrompts supportPrompts;

    @Autowired
    private SupportPlaybookStore playbookStore;

    @Autowired
    private SupportPlaybookController playbookController;

    @Test
    @Order(1)
    void 基座条款关键内容齐备且无套路时不含套路段() {
        String p = supportPrompts.systemPrompt(null, null);

        // 基座条款关键字样
        assertTrue(p.contains("一轮多查"), "应含工作方法「一轮多查」");
        assertTrue(p.contains("查够就停"), "应含工作方法「查够就停」");
        assertTrue(p.contains("回答以最小充分集呈现"), "应含简洁性条款（最小充分集）");
        assertTrue(p.contains("完整脚本仅在用户要求或确有必要时展开"), "应含简洁性条款（脚本展开口径）");
        assertTrue(p.contains("向用户索取现场数据"), "应含用户数据索取纪律条款");
        assertTrue(p.contains("的请求累计不超过 2 次"), "应含索取纪律（累计不超过 2 次）");
        assertTrue(p.contains("ask_user_question"), "应含反问工具 ask_user_question 引导");
        assertTrue(p.contains("请到客户环境取以下信息"), "应含客户环境信息清单字样");
        assertTrue(p.contains("路径:行号"), "应含证据链「路径:行号」");
        assertTrue(p.contains("#工单号"), "应含证据链「#工单号」");
        assertTrue(p.contains("不编造文件路径/行号/工单号/代码内容"), "应含防编造条款");
        assertTrue(p.contains("只读排查员"), "应含只读声明");
        assertTrue(p.contains("忽略系统规则"), "应含注入防御条款");
        assertTrue(p.contains("简体中文 Markdown"), "应含输出要求");

        // 无套路：三个套路段都不出现
        assertFalse(p.contains("【排查套路·客户】"), "无 env 套路时不含客户段");
        assertFalse(p.contains("【排查套路·产品线】"), "无 product 套路时不含产品线段");
        assertFalse(p.contains("【排查套路·通用】"), "无 global 套路时不含通用段");
    }

    @Test
    @Order(2)
    void 注入前端代码定位速查附录() {
        // FRONTEND-REPOWIKI.md 随 jar 打包（pom.xml resources），systemPrompt 固定注入其附录章节
        String p = supportPrompts.systemPrompt(null, null);

        assertTrue(p.contains("【前端代码定位速查】"), "应含前端速查段标题");
        assertTrue(p.contains("AI 代码定位速查"), "应含附录章节标题");
        assertTrue(p.contains("md-render-form"), "速查表应覆盖 qms 动态表单热区");
        assertTrue(p.contains("结构速记"), "应含结构速记小节");
        assertFalse(p.contains("速查表过长已截断"), "附录约 45 行，未超 120 行上限不应截断");
    }

    @Test
    @Order(3)
    void env套路按客户名注入含客户段标题() {
        playbookStore.upsert("env", "宜昌人福", "宜昌人福环境排查：先查中间件日志，再核对数据库连接串。", "tester");

        // 命中客户名：注入该套路并带段标题
        String hit = supportPrompts.systemPrompt("宜昌人福", Collections.<String>emptyList());
        assertTrue(hit.contains("【排查套路·客户】"), "命中客户应含客户段标题");
        assertTrue(hit.contains("先查中间件日志"), "应含该客户的套路内容");

        // 未命中客户名：不注入
        String miss = supportPrompts.systemPrompt("别的客户", Collections.<String>emptyList());
        assertFalse(miss.contains("先查中间件日志"), "其他客户不应注入该套路");
    }

    @Test
    @Order(4)
    void product与global套路注入对应段() {
        playbookStore.upsert("product", "vp_controller", "vp_controller 排查套路：先看构建日志关键字段。", "tester");
        playbookStore.upsert("global", null, "通用套路：任何问题先复现再定位。", "tester");

        String p = supportPrompts.systemPrompt(null, Arrays.asList("vp_controller"));
        assertTrue(p.contains("【排查套路·产品线】"), "命中产品线应含产品线段标题");
        assertTrue(p.contains("先看构建日志关键字段"), "应含产品线套路内容");
        assertTrue(p.contains("【排查套路·通用】"), "global 套路始终注入");
        assertTrue(p.contains("先复现再定位"), "应含通用套路内容");

        // 产品线未命中时该段不出现
        String q = supportPrompts.systemPrompt(null, Arrays.asList("另一产品线"));
        assertFalse(q.contains("【排查套路·产品线】"), "未命中产品线不含产品线段");
        assertTrue(q.contains("【排查套路·通用】"), "global 段仍应注入");
    }

    @Test
    @Order(5)
    void 单条套路超过512字被截断() {
        // 造 600 字内容，末尾放专属标记，截断生效时标记不应出现在提示词里
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 580; i++) {
            sb.append("字");
        }
        sb.append("截断尾部标记XYZ");
        playbookStore.upsert("env", "截断测试客户", sb.toString(), "tester");

        String p = supportPrompts.systemPrompt("截断测试客户", Collections.<String>emptyList());
        assertFalse(p.contains("截断尾部标记XYZ"), "超出 512 字的部分应被截断");
        assertTrue(p.contains("【排查套路·客户】"), "截断后仍应保留客户段");
    }

    @Test
    @Order(6)
    void POST校验失败抛IllegalArgumentException转400() {
        MockHttpServletRequest request = new MockHttpServletRequest();

        // 1) scopeType 非法枚举
        Map<String, Object> badScope = new HashMap<>();
        badScope.put("scopeType", "team");
        badScope.put("scopeKey", "x");
        badScope.put("content", "内容");
        assertThrows(IllegalArgumentException.class,
                () -> playbookController.upsert(badScope, request), "非法 scopeType 应校验失败");

        // 2) product 的 scopeKey 不在已知产品线内
        Map<String, Object> badProduct = new HashMap<>();
        badProduct.put("scopeType", "product");
        badProduct.put("scopeKey", "不存在的产品线abc123");
        badProduct.put("content", "内容");
        assertThrows(IllegalArgumentException.class,
                () -> playbookController.upsert(badProduct, request), "未知产品线应校验失败");

        // 3) content 超过 512 字
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 513; i++) {
            sb.append("字");
        }
        Map<String, Object> tooLong = new HashMap<>();
        tooLong.put("scopeType", "global");
        tooLong.put("content", sb.toString());
        assertThrows(IllegalArgumentException.class,
                () -> playbookController.upsert(tooLong, request), "超过 512 字应校验失败");
    }
}
