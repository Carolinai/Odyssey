# 智能支持延迟优化 — 专项文档（供独立会话执行）

日期：2026-12-24
状态：分析完成，待用户指定会话实施
来源：用户反馈「智能支持使用过程比较慢」+ 2026-12-24 调用链解剖（SupportController/SupportAgentService/AiGatewayClient 全链路代码走查）
分支：建议在 feature_4thEng 或独立分支实施
本文档**自包含**：实施会话无需本分析会话的上下文。

## 一、结论先行

**慢的主因不是模型**（glm-5.3-flash 首字 1450ms 已是网关最快档，2026-12-23 实测），而是三类工程浪费：全局 3 秒限速串行一切、最终答案生成两遍、假流式让用户感知延迟=全部延迟。典型提问（3 工具轮）≈6 次 LLM 调用、~18 秒纯人为等待，总时长 1.5–4 分钟。预期优化后压到 **30–60 秒**，叠加真流式感知再减半。

## 二、根因清单（按严重排序，含精确位置）

| # | 根因 | 位置 |
|---|------|------|
| R1 | **全局 3s 限速串行一切**：AiGatewayClient 单例的 lastCallAt 是实例级共享字段，throttle() 在每次 postMessages 每个 attempt 前执行——agent 每轮+3s，**跨用户互相排队**，全站吞吐被压到 1 次/3s；ask 链路/工单同步/摘要/embedBatch 全共用同一节拍 | AiGatewayClient.java:53（字段）、:368-382（throttle）、:298（调用点）；配置 ai_call_interval_ms=3000 |
| R2 | **假流式**：SSE 的 content 事件是收口后按 120 字符切片模拟（SupportAgentService:538-544），用户感知延迟=全部轮次总延迟 | SupportAgentService.java:538-544 |
| R3 | **收口轮 thinking 丢弃重发**：收口轮带 thinking 则整轮作废、去 thinking 原样重发（regenDone :359-365）——几乎每个提问的最终答案生成两遍 | SupportAgentService.java:359-365 |
| R4 | 每轮 thinking 2048（thinkingExtraBody :1017-1028 每轮现读），工具轮也带思考，纯增延迟 | SupportAgentService.java:1017-1028、:334/346 |
| R5 | 全量历史逐轮重发：图片 base64（≤6 张）在每轮 tool_use/收口/续写中重复上传；工具结果最大 40k 字符 | runLoop:346、firstUserMessage:638-667 |
| R6 | 长答案续写最多 4 次串行（MAX_CONTINUATIONS=4 :88，:373-385），每次全量上下文重发 | SupportAgentService.java:88、:373-385 |
| R7 | 重试退避 2s×2 + 重试每次再过 3s throttle + 读超时 180s（最坏路径） | AiGatewayClient.java:44-47 |

调用链结构：一次提问 = 单循环 N 轮 chatRound（轮 1 理解+tool_use → 工具并发执行（4 线程池）→ 轮 2..k 回填 tool_result → 无 tool_use 即收口）→ 收口 → 续写。同轮多工具已并行；跨 ask 的 8 线程池被 R1 串行化（虚假并行）。

## 三、优化项（实施清单）

### O1 零代码（配置，立即可做）
`ai_call_interval_ms`: 3000 → 500（GlobalConfig 页面热更新即可改）。网关是绑 IP 专用 Key，429 由重试兜底。效果：典型提问人为等待 18s→3s。**观察点**：网关是否开始返回 429（看 AIKeyHub 侧统计），429 频繁则回调到 1000。

### O2 收口轮去 thinking（消灭答案生成两遍）
工具轮全部结束、进入收口时**预先 suppressThinking**（构造下一轮请求时不带 thinkingExtraBody），让收口轮首轮即无 thinking——删除/退化 regenDone 重发逻辑（:359-365）。保留 chatRoundWithFallback（:1035-1059）作为网关报错兜底。
注意：预算准入强制收口路径（:490）与续写轮（:376）本就无 thinking，不受影响。

### O3 限速分桶（交互与批量分离）
throttle 按"调用方桶"限速：交互式 ask 链路（chatRound）不限速或按会话限速（如同一会话 ≥1 次/500ms 即可）；批量任务（工单同步、摘要、嵌入）保留全局间隔。实现：AiGatewayClient 增加 throttleKey 参数（或独立方法 postMessagesInteractive），SupportAgentService 走交互桶，TicketSync/Insight/Embedding 走批量桶。**跨用户排队问题一并解决**。

### O4 图片只随首轮发送
首条 user 消息保留 image 块；第 2 轮起的 messages 历史中把 image 块替换为占位文本「[用户已上传图片 N 张，内容已在首轮提供]」。注意：工具执行若依赖图片（附件读取工具 read_attachment）不受影响（它读文件不走消息历史）。需验证多轮后模型对图片上下文的引用质量（评测 2-3 个真实案例）。

### O5 resolve 知识提炼异步化
SupportKnowledgeService.distill 目前在 resolve 端点同步执行拖慢 HTTP 响应（SupportController:787）——改为提交 TaskExecutor 任务异步执行，resolve 响应立即返回。

### O6 真流式（可选，体验质变）
网关 SSE 已实测支持（2026-12-23 实测：/v1/messages stream:true 返回标准 message_start/content_block_delta 事件链）。chatRound 增加 stream 通道（SSE 解析 content_block_delta.text_delta 实时转发给前端 SseHub）。注意 thinking_delta 与 text_delta 区分（只转发 text_delta）；tool_use 轮不透传（内部轮次），仅收口轮流式。**AI 知识库需求（D11）要做同款流式通道，两处共用一套实现**。
延迟采样参考（2026-12-23，单次）：gpt-6.2-sol 首字 1575ms、glm-5.3-flash 1450ms、gpt-6.3-astra 3494ms。

### 模型层面（结论：换模型收益≈0，不建议为提速换）
glm-5.3-flash 已是网关最快档。质量升级可选 gpt-6.2-sol（速度几乎持平、无思考失控前科），但那是质量动机不是速度动机。

## 四、实施建议

- **顺序**：O1（立即）→ O2+O3+O5（一个批次）→ O4（单独验证）→ O6（与 AI 知识库流式通道合并实施）
- **验证基准**：改前先测 3 个真实案例（简单提问/多工具提问/带图提问）记录总时长；改后同案例对比。目标：30-60s。
- **不许破坏**：agent loop 的 tool_use 协议语义、反问/终止流程、审计与知识提炼、per-ask 指定模型、附件上限。
- **测试**：SupportAgentService 现有测试风格（若有）；throttle 分桶需要单测（交互桶不受批量桶节拍影响）。
- 预估工作量：O1 零；O2/O3/O5 各半天内；O4 一天含验证；O6 1-2 天。
