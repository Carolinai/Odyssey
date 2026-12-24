package org.odyssey.service.kb;

import org.junit.jupiter.api.Test;
import org.odyssey.config.OdysseyProperties;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 视觉 OCR 服务测试（打桩 OcrChatInvoker，不做真实网关调用）：
 * 覆盖正常 JSON 返回 / 非 JSON 纯文本兜底 / 低质量阈值置空 / 阈值可配置 /
 * mediaType 映射与非法类型 / 网关异常原样抛出 / prompt 结构断言。
 */
class VisionOcrServiceTest {

    // ------------------------------------------------------------------
    // 打桩工具：记录调用入参，按预设返回正文
    // ------------------------------------------------------------------

    /** 记录一次 invoker 调用的入参快照 */
    private static class Captured {
        byte[] image;
        String mediaType;
        String prompt;
    }

    /** 固定返回正文的打桩 invoker */
    private static class StubInvoker implements VisionOcrService.OcrChatInvoker {
        final String reply;
        final List<Captured> calls = new ArrayList<>();

        StubInvoker(String reply) {
            this.reply = reply;
        }

        @Override
        public String invoke(byte[] image, String mediaType, String prompt) {
            Captured c = new Captured();
            c.image = image;
            c.mediaType = mediaType;
            c.prompt = prompt;
            calls.add(c);
            return reply;
        }
    }

    /** 抛异常的打桩 invoker */
    private static class ThrowingInvoker implements VisionOcrService.OcrChatInvoker {
        final RuntimeException ex;

        ThrowingInvoker(RuntimeException ex) {
            this.ex = ex;
        }

        @Override
        public String invoke(byte[] image, String mediaType, String prompt) {
            throw ex;
        }
    }

    /** 默认阈值（50）的服务 */
    private VisionOcrService service(VisionOcrService.OcrChatInvoker invoker) {
        OdysseyProperties props = new OdysseyProperties();
        return new VisionOcrService(invoker, props);
    }

    /** 自定义阈值的服务 */
    private VisionOcrService service(VisionOcrService.OcrChatInvoker invoker, int minChars) {
        OdysseyProperties props = new OdysseyProperties();
        props.getKb().setOcrMinChars(minChars);
        return new VisionOcrService(invoker, props);
    }

    private static byte[] fakeImage() {
        return "fake-png-bytes".getBytes(StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------
    // ① 正常 JSON 返回：块结构 / 前缀 / 摘要 / 置信度
    // ------------------------------------------------------------------

    @Test
    void 正常JSON返回_两块文字带块前缀换行分隔_摘要保留_置信度为1() {
        // 两块文字去空白合计需 ≥ 阈值 50，避免被低质量路径误置空
        StubInvoker stub = new StubInvoker(
                "{\"blocks\":[{\"text\":\"服务器部署手册第一章：生产环境部署流程与回滚说明\"},"
                        + "{\"text\":\"登录地址为 https://odyssey.example.com 请使用统一认证账号访问\"}],"
                        + "\"summary\":\"一张系统部署说明截图\"}");
        VisionOcrService svc = service(stub);
        byte[] img = fakeImage();

        OcrResult r = svc.ocr(img, "png");

        assertEquals("块1：服务器部署手册第一章：生产环境部署流程与回滚说明\n"
                        + "块2：登录地址为 https://odyssey.example.com 请使用统一认证账号访问",
                r.getText(), "text 应逐块带「块k：」前缀并以换行分隔");
        assertEquals("一张系统部署说明截图", r.getSummary());
        assertEquals(1.0, r.getConfidence(), 0.0001);

        // 入参断言：图片字节原样传入，mediaType 规范化为 image/png
        assertEquals(1, stub.calls.size());
        assertSame(img, stub.calls.get(0).image);
        assertEquals("image/png", stub.calls.get(0).mediaType);
    }

    @Test
    void prompt结构_包含blocks与summary的JSON格式要求() {
        StubInvoker stub = new StubInvoker("{\"blocks\":[{\"text\":\"" + repeat('字', 60) + "\"}],\"summary\":\"摘要\"}");
        service(stub).ocr(fakeImage(), "png");

        String prompt = stub.calls.get(0).prompt;
        assertTrue(prompt.contains("blocks"), "prompt 应要求 blocks 数组");
        assertTrue(prompt.contains("summary"), "prompt 应要求 summary 摘要");
        assertTrue(prompt.contains("JSON"), "prompt 应要求 JSON 输出");
    }

    // ------------------------------------------------------------------
    // ② 非 JSON 纯文本：单块兜底
    // ------------------------------------------------------------------

    @Test
    void 非JSON纯文本返回_整段作为单块_摘要为空_置信度为0_5() {
        String raw = "这张图片是一份运维值班表，列出了本周各天的值班人员与联系方式，"
                + "并附有升级流程说明，内容较长以满足低质量阈值的字符数要求。";
        StubInvoker stub = new StubInvoker(raw);
        VisionOcrService svc = service(stub);

        OcrResult r = svc.ocr(fakeImage(), "jpg");

        assertEquals("块1：" + raw, r.getText(), "非 JSON 返回应整段作为单块并带「块1：」前缀");
        assertEquals("", r.getSummary(), "兜底路径摘要应为空");
        assertEquals(0.5, r.getConfidence(), 0.0001);
        assertEquals("image/jpeg", stub.calls.get(0).mediaType, "jpg 应映射为 image/jpeg");
    }

    // ------------------------------------------------------------------
    // ③ 低质量阈值：去空白字符不足 → text 置空、summary 保留
    // ------------------------------------------------------------------

    @Test
    void 识别文字去空白不足阈值_text置空但summary保留() {
        StubInvoker stub = new StubInvoker(
                "{\"blocks\":[{\"text\":\"登录\"}],\"summary\":\"登录页截图\"}");
        VisionOcrService svc = service(stub);

        OcrResult r = svc.ocr(fakeImage(), "webp");

        assertEquals("", r.getText(), "识别文字去空白后仅 2 字符（<50），text 应置空");
        assertEquals("登录页截图", r.getSummary(), "低质量时 summary 应保留");
        assertEquals(1.0, r.getConfidence(), 0.0001);
        assertEquals("image/webp", stub.calls.get(0).mediaType, "webp 应映射为 image/webp");
    }

    @Test
    void 阈值可配置_自定义低阈值时短文字保留() {
        // 识别文字去空白 2 字符，阈值降为 2（2 不小于 2）→ 保留
        StubInvoker stub = new StubInvoker(
                "{\"blocks\":[{\"text\":\"登录\"}],\"summary\":\"登录页截图\"}");
        VisionOcrService svc = service(stub, 2);

        OcrResult r = svc.ocr(fakeImage(), "png");

        assertEquals("块1：登录", r.getText(), "阈值调低为 2 后，2 字符识别结果应保留");
        assertEquals("登录页截图", r.getSummary());
    }

    // ------------------------------------------------------------------
    // ④ mediaType 映射：短格式与全格式、非法类型
    // ------------------------------------------------------------------

    @Test
    void mediaType映射_png_jpg_jpeg_webp及image全格式映射正确() {
        String[][] cases = {
                {"png", "image/png"},
                {"image/png", "image/png"},
                {"jpg", "image/jpeg"},
                {"jpeg", "image/jpeg"},
                {"image/jpg", "image/jpeg"},
                {"image/jpeg", "image/jpeg"},
                {"webp", "image/webp"},
                {"image/webp", "image/webp"},
        };
        for (String[] c : cases) {
            StubInvoker stub = new StubInvoker("{\"blocks\":[{\"text\":\"" + repeat('字', 60) + "\"}],\"summary\":\"s\"}");
            service(stub).ocr(fakeImage(), c[0]);
            assertEquals(c[1], stub.calls.get(0).mediaType,
                    "mediaType " + c[0] + " 应映射为 " + c[1]);
        }
    }

    @Test
    void 非法mediaType_抛IllegalArgumentException且不发起网关调用() {
        StubInvoker stub = new StubInvoker("anything");
        VisionOcrService svc = service(stub);

        assertThrows(IllegalArgumentException.class, () -> svc.ocr(fakeImage(), "gif"));
        assertThrows(IllegalArgumentException.class, () -> svc.ocr(fakeImage(), "bmp"));
        assertThrows(IllegalArgumentException.class, () -> svc.ocr(fakeImage(), null));
        assertThrows(IllegalArgumentException.class, () -> svc.ocr(fakeImage(), ""));
        assertEquals(0, stub.calls.size(), "非法格式应在调用网关前拦截");
        // 空 / null 图片字节同样前置拦截
        assertThrows(IllegalArgumentException.class, () -> svc.ocr(null, "png"));
        assertThrows(IllegalArgumentException.class, () -> svc.ocr(new byte[0], "png"));
        assertFalse(stub.calls.size() > 0, "空图片字节也不应发起网关调用");
    }

    // ------------------------------------------------------------------
    // ⑤ 网关异常：原样抛出
    // ------------------------------------------------------------------

    @Test
    void 网关调用异常_原样抛出由调用方转失败语义() {
        RuntimeException boom = new RuntimeException("AI 调用失败：网关超时");
        VisionOcrService svc = service(new ThrowingInvoker(boom));

        RuntimeException ex = assertThrows(RuntimeException.class, () -> svc.ocr(fakeImage(), "png"));
        assertSame(boom, ex, "网关异常应原样抛出（同一实例）");
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private static String repeat(char c, int n) {
        char[] arr = new char[n];
        Arrays.fill(arr, c);
        return new String(arr);
    }
}
