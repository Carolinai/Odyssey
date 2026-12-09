package org.odyssey.service;

/**
 * 反问挂起桥（spec-smart-support-m2 Task 5）：
 * {@link org.odyssey.service.tools.AskUserTool} 经此阻塞等待用户作答，
 * 实现（{@link SupportAgentService}）持有 askId→答案队列注册表并负责挂起/摘除，
 * 工具层不直接依赖 Controller，也不感知挂起细节。
 *
 * 依赖说明：AskUserTool（SupportTool bean）构造注入本接口、SupportAgentService 构造
 * 收集全部 SupportTool bean，存在构造循环——AskUserTool 侧用 Spring @Lazy 注入代理打断，
 * 运行期才解析到 SupportAgentService 实例。
 */
public interface AnswerBridge {

    /**
     * 阻塞等待指定提问的用户作答。
     *
     * @param askId     提问记录 id（SSE 事件与 support_ask 主键）
     * @param timeoutSec 最长等待秒数（调用方已按预算折算）
     * @return 用户回答原文；null=超时/被中断（无答案）
     */
    String waitForAnswer(long askId, long timeoutSec);
}
