package com.wms.analyzer.ai;

import lombok.Getter;
import lombok.Setter;

/**
 * 归一化的对话消息。
 *
 * <p>换到内核之后它只剩一件事：把平台这边的历史（用户问过什么、当时答了什么）交给
 * {@code DshAgentEngine.flatten} 拼成一次提问的提示词。工具调用、思考过程、{@code role=tool}
 * 这些中间形态全由内核自己管，不再经过这里 —— 所以这个类刻意只有角色与正文两个字段。
 */
@Getter
@Setter
public class AiMessage {

    public static final String ROLE_SYSTEM = "system";
    public static final String ROLE_USER = "user";
    public static final String ROLE_ASSISTANT = "assistant";

    private String role;
    private String content;

    public AiMessage() {
    }

    public static AiMessage system(String content) {
        AiMessage m = new AiMessage();
        m.role = ROLE_SYSTEM;
        m.content = content;
        return m;
    }

    public static AiMessage user(String content) {
        AiMessage m = new AiMessage();
        m.role = ROLE_USER;
        m.content = content;
        return m;
    }

    public static AiMessage assistant(String content) {
        AiMessage m = new AiMessage();
        m.role = ROLE_ASSISTANT;
        m.content = content;
        return m;
    }
}
