package com.wms.analyzer.domain;

/**
 * AI 接口协议格式。不同厂商/网关的请求与响应结构不同，用该枚举区分。
 */
public enum ApiFormat {

    /** OpenAI 兼容的 /v1/chat/completions（DeepSeek、通义、Kimi、vLLM、One-API 等绝大多数网关）。 */
    OPENAI("OpenAI 兼容 (chat/completions)"),

    /** OpenAI 新版 /v1/responses 接口。 */
    OPENAI_RESPONSE("OpenAI Responses (/v1/responses)"),

    /** Anthropic Claude /v1/messages。 */
    ANTHROPIC("Anthropic Claude (messages)"),

    /** Google Gemini generateContent。 */
    GEMINI("Google Gemini"),

    /** 本地 Ollama /api/chat。 */
    OLLAMA("Ollama 本地模型");

    private final String label;

    ApiFormat(String label) {
        this.label = label;
    }

    public String getLabel() {
        return label;
    }
}
