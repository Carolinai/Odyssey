package org.odyssey.service;

import java.util.Map;

/**
 * 智能支持 agent 可用工具接口（spec-smart-support-m1）。
 *
 * Spring 会收集所有实现 bean 注入 {@link SupportAgentService} 的工具注册表，
 * 模型 tool_use 块按 {@link #name()} 匹配执行。
 */
public interface SupportTool {

    /** 工具名（全局唯一，模型 tool_use 块按此匹配） */
    String name();

    /** 给模型看的工具功能说明 */
    String description();

    /** Anthropic input_schema（JSON Schema 对象，描述入参） */
    Map<String, Object> inputSchema();

    /**
     * 执行工具，返回纯文本结果。
     * 异常时返回「工具执行失败：...」文本，不向外抛出。
     *
     * @param user       当前提问用户（审计/归因用）
     * @param credential 当前提问用户的 Jenkins 凭据（jenkins 类工具专用，其余工具忽略）
     * @param sessionId  支持会话 id（需要会话上下文的工具用）
     * @param args       模型给出的工具入参
     */
    String execute(String user, String credential, long sessionId, Map<String, Object> args);
}
