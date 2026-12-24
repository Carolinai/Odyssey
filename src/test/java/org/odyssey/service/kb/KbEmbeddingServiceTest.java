package org.odyssey.service.kb;

import org.junit.jupiter.api.Test;
import org.odyssey.config.OdysseyProperties;
import org.odyssey.service.AiGatewayClient;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 知识库嵌入服务测试（打桩 EmbedInvoker，不做真实网关调用）：
 * 覆盖批量 >16 自动分批且顺序保持、空列表零调用、超长截断到 8000、
 * 模型名取自配置、按响应 index 归位（乱序响应）、响应缺项报错、
 * 批间维度不一致报错、网关异常原样抛出、默认模型名。
 */
class KbEmbeddingServiceTest {

    /** 记录一次 invoker 调用的入参快照 */
    private static class Captured {
        String model;
        List<String> texts;
    }

    /** 按预设脚本逐次返回响应的打桩 invoker（记录全部调用） */
    private static class StubInvoker implements KbEmbeddingService.EmbedInvoker {
        final List<String> scriptReplies;
        final List<Captured> calls = new ArrayList<>();
        int cursor = 0;

        StubInvoker(String... replies) {
            this.scriptReplies = Arrays.asList(replies);
        }

        @Override
        public String invoke(String model, List<String> texts) {
            Captured c = new Captured();
            c.model = model;
            c.texts = new ArrayList<>(texts);
            calls.add(c);
            if (cursor >= scriptReplies.size()) {
                throw new AssertionError("打桩脚本响应不够用（第 " + (cursor + 1) + " 批）");
            }
            return scriptReplies.get(cursor++);
        }
    }

    /** 按文本内容动态生成嵌入的打桩 invoker：文本「t{N}」→ 嵌入 [N]，校验分批后全局顺序 */
    private static class OrderAwareInvoker implements KbEmbeddingService.EmbedInvoker {
        final List<Captured> calls = new ArrayList<>();
        boolean shuffle = false;

        @Override
        public String invoke(String model, List<String> texts) {
            Captured c = new Captured();
            c.model = model;
            c.texts = new ArrayList<>(texts);
            calls.add(c);
            StringBuilder data = new StringBuilder();
            // 乱序模式：按倒序输出 data 项，验证按 index 归位
            int[] idx = new int[texts.size()];
            for (int i = 0; i < idx.length; i++) {
                idx[i] = i;
            }
            if (shuffle) {
                for (int i = 0; i < idx.length / 2; i++) {
                    int t = idx[i];
                    idx[i] = idx[idx.length - 1 - i];
                    idx[idx.length - 1 - i] = t;
                }
            }
            for (int k = 0; k < idx.length; k++) {
                int i = idx[k];
                if (k > 0) {
                    data.append(',');
                }
                data.append("{\"index\":").append(i).append(",\"embedding\":[")
                        .append(globalIndexOf(texts.get(i))).append("]}");
            }
            return "{\"object\":\"list\",\"data\":[" + data + "]}";
        }

        /** 文本「t{N}」→ 全局序号 N */
        private static int globalIndexOf(String text) {
            return Integer.parseInt(text.substring(1));
        }
    }

    /** 抛异常的打桩 invoker */
    private static class ThrowingInvoker implements KbEmbeddingService.EmbedInvoker {
        final RuntimeException ex;

        ThrowingInvoker(RuntimeException ex) {
            this.ex = ex;
        }

        @Override
        public String invoke(String model, List<String> texts) {
            throw ex;
        }
    }

    /** 默认配置的服务 */
    private KbEmbeddingService service(KbEmbeddingService.EmbedInvoker invoker) {
        return new KbEmbeddingService(invoker, new OdysseyProperties().getKb().getEmbeddingModel());
    }

    /** 自定义模型名的服务（模拟 odyssey.kb.embedding-model 配置生效） */
    private KbEmbeddingService service(KbEmbeddingService.EmbedInvoker invoker, String model) {
        return new KbEmbeddingService(invoker, model);
    }

    /** 构造一批响应 JSON：index 0..n-1 顺序，每条向量单元素 [index] */
    private static String reply(int n) {
        return replyWithDims(n, 1);
    }

    /** 构造一批响应 JSON：index 0..n-1 顺序，每条向量为 dims 维递增数值 */
    private static String replyWithDims(int n, int dims) {
        StringBuilder sb = new StringBuilder("{\"object\":\"list\",\"data\":[");
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"index\":").append(i).append(",\"embedding\":[");
            for (int d = 0; d < dims; d++) {
                if (d > 0) {
                    sb.append(',');
                }
                sb.append(i * dims + d);
            }
            sb.append("]}");
        }
        return sb.append("]}").toString();
    }

    // ------------------------------------------------------------------
    // ① 分批与顺序
    // ------------------------------------------------------------------

    @Test
    void 三十五条文本_自动分批为16_16_3且返回顺序与输入一致() {
        OrderAwareInvoker stub = new OrderAwareInvoker();
        List<String> input = new ArrayList<>();
        for (int i = 0; i < 35; i++) {
            input.add("t" + i);
        }

        List<float[]> result = service(stub).embed(input);

        assertEquals(3, stub.calls.size(), "35 条应分 3 批");
        assertEquals(KbEmbeddingService.BATCH_SIZE, stub.calls.get(0).texts.size());
        assertEquals(KbEmbeddingService.BATCH_SIZE, stub.calls.get(1).texts.size());
        assertEquals(3, stub.calls.get(2).texts.size(), "末批应为剩余 3 条");
        assertEquals(35, result.size(), "返回条数应与输入一致");
        for (int i = 0; i < 35; i++) {
            assertEquals((float) i, result.get(i)[0],
                    "第 " + i + " 条返回向量应对应输入 t" + i + "（顺序保持）");
        }
    }

    @Test
    void 恰好十六条_单批一次调用不空批() {
        OrderAwareInvoker stub = new OrderAwareInvoker();
        List<String> input = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            input.add("t" + i);
        }

        List<float[]> result = service(stub).embed(input);

        assertEquals(1, stub.calls.size(), "16 条应恰好单批");
        assertEquals(16, result.size());
    }

    @Test
    void 响应data乱序返回_仍按index归位顺序正确() {
        OrderAwareInvoker stub = new OrderAwareInvoker();
        stub.shuffle = true;
        List<String> input = Arrays.asList("t0", "t1", "t2", "t3");

        List<float[]> result = service(stub).embed(input);

        assertEquals(4, result.size());
        for (int i = 0; i < 4; i++) {
            assertEquals((float) i, result.get(i)[0], "响应乱序时应按 index 归位");
        }
    }

    // ------------------------------------------------------------------
    // ② 空列表 / 截断 / 模型名
    // ------------------------------------------------------------------

    @Test
    void 空列表_直接返回空且不发起调用() {
        StubInvoker stub = new StubInvoker();
        assertEquals(0, service(stub).embed(new ArrayList<>()).size());
        assertEquals(0, service(stub).embed(null).size(), "null 输入同样返回空");
        assertEquals(0, stub.calls.size(), "空列表不应发起任何网关调用");
    }

    @Test
    void 单文本超四千字符_自动截断到四千() {
        // 上限为字符数（非 token）：中文约 0.5-1.5 token/字，4000 字留足 8191 token 余量
        StubInvoker stub = new StubInvoker(reply(2));
        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < 4500; i++) {
            longText.append('字');
        }

        service(stub).embed(Arrays.asList(longText.toString(), "短文本"));

        assertEquals(4000, stub.calls.get(0).texts.get(0).length(),
                "超长文本应截断到 4000 字符（兜底防超嵌入模型 token 上限）");
        assertEquals("短文本", stub.calls.get(0).texts.get(1), "未超长文本应原样保留");
    }

    @Test
    void 模型名取自配置_透传给网关() {
        StubInvoker stub = new StubInvoker(reply(2));
        KbEmbeddingService svc = service(stub, "text-embedding-3-large");

        svc.embed(Arrays.asList("a", "b"));

        assertEquals(1, stub.calls.size());
        assertEquals("text-embedding-3-large", stub.calls.get(0).model,
                "调用应使用配置的嵌入模型名");
    }

    @Test
    void 默认配置_嵌入模型为text_embedding_3_large() {
        assertEquals("text-embedding-3-large",
                new OdysseyProperties().getKb().getEmbeddingModel(),
                "odyssey.kb.embedding-model 默认值应为 text-embedding-3-large");
    }

    // ------------------------------------------------------------------
    // ③ 响应容错与异常
    // ------------------------------------------------------------------

    @Test
    void 响应缺少某项向量_抛AiCallException明确指出缺失位置() {
        // data 只有 index 0，缺 index 1
        StubInvoker stub = new StubInvoker("{\"data\":[{\"index\":0,\"embedding\":[1,2]}]}");
        KbEmbeddingService.EmbedInvoker s = stub;

        AiGatewayClient.AiCallException ex = assertThrows(AiGatewayClient.AiCallException.class,
                () -> service(s).embed(Arrays.asList("a", "b")));
        assertTrue(ex.getMessage().contains("1"), "异常消息应指出缺失项下标");
    }

    @Test
    void 批间向量维度不一致_抛AiCallException() {
        // 第 1 批（16 条）2 维、第 2 批（2 条）3 维
        StubInvoker stub = new StubInvoker(replyWithDims(16, 2),
                "{\"data\":[{\"index\":0,\"embedding\":[1,2,3]},{\"index\":1,\"embedding\":[4,5,6]}]}");
        KbEmbeddingService.EmbedInvoker s = stub;
        List<String> input = new ArrayList<>();
        for (int i = 0; i < 18; i++) {
            input.add("t" + i);
        }

        AiGatewayClient.AiCallException ex = assertThrows(AiGatewayClient.AiCallException.class,
                () -> service(s).embed(input));
        assertTrue(ex.getMessage().contains("维度不一致"), "批间维度不一致应有明确提示");
    }

    @Test
    void 网关配置类异常_原样抛出不改语义() {
        AiGatewayClient.AiConfigException boom =
                new AiGatewayClient.AiConfigException("AI 配置不完整");
        KbEmbeddingService svc = service(new ThrowingInvoker(boom));

        AiGatewayClient.AiConfigException ex = assertThrows(
                AiGatewayClient.AiConfigException.class,
                () -> svc.embed(Collections.singletonList("文本")));
        assertSame(boom, ex, "配置类异常应原样抛出（同一实例）");
    }

    @Test
    void 网关调用异常_包装为AiCallException保留原因() {
        IOException boom = new IOException("connect timed out");
        KbEmbeddingService.EmbedInvoker invoker = (model, texts) -> {
            throw boom;
        };

        AiGatewayClient.AiCallException ex = assertThrows(AiGatewayClient.AiCallException.class,
                () -> service(invoker).embed(Collections.singletonList("文本")));
        assertEquals("嵌入调用失败：connect timed out", ex.getMessage());
    }

    // ------------------------------------------------------------------
    // ④ 维度从响应取（不硬编码 3072）
    // ------------------------------------------------------------------

    @Test
    void 向量维度从响应取_非固定值() {
        StubInvoker stub = new StubInvoker("{\"data\":["
                + "{\"index\":0,\"embedding\":[1,2,3,4,5,6,7,8]},"
                + "{\"index\":1,\"embedding\":[9,10,11,12,13,14,15,16]}]}");
        KbEmbeddingService.EmbedInvoker s = stub;

        List<float[]> result = service(s).embed(Arrays.asList("a", "b"));

        assertEquals(8, result.get(0).length, "维度应直接取自响应向量长度");
        assertEquals(8, result.get(1).length);
    }
}
