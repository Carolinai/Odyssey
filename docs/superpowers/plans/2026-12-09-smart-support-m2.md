# 智能支持 M2 实现计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 智能支持二期（协作闭环）：转研发待认领池+双角色续聊、问答知识沉淀（终态 AI 提炼+手动增编+检索工具）、工单草稿组装+回填关联+经验回流联动、反问卡片（ask_user_question）、前端配套。

**Architecture:** 复用 M1 全部底座（agent 循环/SseHub/附件/套路/统计）。新增：chat_session 三列（status/claimed_by/ticket_number）+ knowledge 表；会话状态机 open→escalated→claimed（双角色发言权）；SupportKnowledgeService（AI 提炼复用摘要模型链路）；ask_user_question 工具以「SSE 事件+CountDownLatch+超时收口」实现挂起；前端四块 UI。

**Tech Stack:** 同 M1（Java 8 / Spring Boot 2.7.18 / SQLite / JUnit5+MockMvc+Mockito）。

**Spec:** docs/superpowers/specs/2026-12-05-smart-support-design.md（M2 部分）+ M1 计划 docs/superpowers/plans/2026-12-08-smart-support-m1.md（既有接口，本计划大量引用其产物）

## Global Constraints（沿 M1 全部约束，另加）

- mvn 由控制器代跑（JDK17=C:\Program Files\Eclipse Adoptium\jdk-17.0.11.9-hotspot，mvn.cmd=D:\apache-maven-3.8.3-bin\apache-maven-3.8.3\bin\mvn.cmd）；git 由用户手动；**M1 代码未提交前不删 M1 的 SDD 工作区**
- Java 8 语法；中文注释；签名与下文一字不差
- 状态机：`open →(提问人 escalate)→ escalated →(任意登录用户 claim)→ claimed`；resolved 由提问人（或 claimed 后认领人）标记
- 双角色发言权：会话归属 = created_by **或** claimed_by（escalated 态只有提问人可发言喂料）
- 反问超时 600 秒；超时/用户放弃时工具返回「用户未作答，请用已有证据收口并写明缺少哪些信息」，循环正常继续
- 知识沉淀内容 ≤2000 字；提炼走 AiGatewayClient（summaryModelBody 兜底，空正文守卫照 QaService 模式）；AI 失败不阻断终态标记，提示手动编辑
- 沿 M1 终审备忘：**assistant 消息附 askId**（M1 遗留 Important 的根治版，本计划 Task 1 顺带做：chat_message 加 ask_id 列，agent 收口 insertMessage 时带上，messages 端点透出，mark 映射改为按 askId 精确关联——替代 M1 的按序映射与空 answer 过滤）

## Review Focus

1. **状态机并发**：两人同时 claim 同一会话只允许一人成功（UPDATE ... WHERE status='escalated' 原子条件），失败者得友好提示 → T2 测试
2. **双角色越权**：escalated 态第三人不能发言/喂料/认领后越权 mark；非提问人不能 escalate/resolved → T2 测试
3. **反问挂起不泄漏**：ask_user_question 等待期间线程池被占满（2 线程 × 长挂起）不得饿死其他提问 → T5 设计上限测试（挂起不计入 MAX_ASK_DURATION？——计入，反问等待同样受 15 分钟总预算约束，超时按未作答收口）→ T5 测试
4. **知识提炼失败不阻断**：AI 异常时终态标记照常成功，返回提示手动编辑 → T3 测试
5. **回填工单号校验**：不存在的工单号 400；关联后 messages 附带工单状态快照 → T4 测试

---

### Task 1: Schema 迁移 + 存储扩展（含 M1 遗留 askId 根治）

**Files:**
- Modify: `store/TicketSchemaInitializer.java`（DDL+迁移）
- Modify: `store/ChatStore.java`、`store/SupportAskStore.java`
- Create: `store/SupportKnowledgeStore.java`
- Modify: `service/SupportAgentService.java`（收口 insertMessage 带 askId）
- Modify: `api/SupportController.java`（messages 改按 askId 关联 mark；chat_message 输出附 askId）
- Test: `src/test/java/org/odyssey/store/SupportStoresTest.java`（追加）、`SupportControllerTest`（mark 用例改写）

**Interfaces:**
- 列迁移（probe-migrate）：`chat_session.status TEXT DEFAULT 'open'`、`chat_session.claimed_by TEXT`、`chat_session.ticket_number TEXT`；`chat_message.ask_id INTEGER`
- 新表 `knowledge(id, session_id, title, content_md, source TEXT, created_by, created_at, updated_at)` + `idx_knowledge_session`
- `SupportKnowledgeStore.create(sessionId,title,contentMd,source,createdBy)` / `list(q?)` / `get(id)` / `update(id,title,contentMd)` / `delete(id)`
- `ChatStore` 新增：`setStatus(id,status)`、`setClaimedBy(id,user)`（原子：`UPDATE chat_session SET status='claimed', claimed_by=? WHERE id=? AND status='escalated'`，返回受影响行数）、`setTicketNumber(id,number)`、`findSession` 输出含新列
- `SupportAgentService` 收口处 `chatStore.insertMessage(...)` 改为带 askId 的六参重载；`SupportController.messages`：assistant 消息附 `askId`，mark 映射改 `bySession` 后按 askId get 精确关联（删除按序映射与空 answer 过滤逻辑）
- Steps: 测试先行（fail）→ 实现 → 用户命令 `mvn.cmd test "-Dtest=SupportStoresTest,SupportControllerTest,SupportAgentLoopTest"` → 提示提交

### Task 2: 会话状态机与双角色（转研发/认领/续聊）

**Files:**
- Modify: `api/SupportController.java`
- Modify: `service/SupportAgentService.java`、`service/SupportAttachmentService.java`、`api/SupportAttachmentController.java`（归属校验统一改「owner 或 claimed_by」）
- Test: `SupportControllerTest` 追加

**Interfaces:**
- 归属判定收敛为私有方法 `canParticipate(session, user)`：`created_by.equals(user) || user.equals(session.get("claimed_by"))`（escalated/claimed 态均需此判定；open 态仍仅 owner）
- 新端点：`POST /api/support/sessions/{id}/escalate`（仅 owner；open→escalated）→`{"status":"escalated"}`；`GET /api/support/claim-pool`（escalated 列表，任何登录用户可看）→`{"sessions":[...]}`；`POST /api/support/sessions/{id}/claim`（非 owner 任意登录用户；原子 UPDATE，0 行=已被抢→409 DuplicateEnvironmentException 复用？**不**——抛 IllegalStateException 文案「已被他人认领」→409 由 handler 映射？handler 无此映射，改抛 IllegalArgumentException→400 不可。**新增**：ResponseStatusException(HttpStatus.CONFLICT,"已被他人认领")）→`{"status":"claimed"}`；`POST /api/support/sessions/{id}/resolve`（owner 或 claimed；任意状态→resolved，终态触发知识沉淀见 T3）→`{"status":"resolved"}`
- ask/messages/attachments/resolve 的权限全部走 canParticipate；escalate 仅 owner；claim 仅非 owner
- Steps: 测试先行（含 Review Focus 1/2 全部场景）→ 实现 → `mvn.cmd test -Dtest=SupportControllerTest` → 提示提交

### Task 3: 问答知识沉淀（AI 提炼 + 手动增编）

**Files:**
- Create: `service/SupportKnowledgeService.java`
- Modify: `api/SupportController.java`（resolve 时联动）
- Create: `api/SupportKnowledgeController.java`（@RequestMapping("/api/support/knowledge")）
- Test: `src/test/java/org/odyssey/service/SupportKnowledgeServiceTest.java`

**Interfaces:**
- `SupportKnowledgeService.distill(String user, long sessionId)`：取会话全部消息（user 提问 + assistant 结论）拼语料 → `ai.chat(user, SYSTEM_PROMPT_KNOWLEDGE, corpus, 2048, ai.summaryModelBody())`——SYSTEM_PROMPT_KNOWLEDGE 输出「## 问题现象 / ## 原因分析 / ## 解决方式」三段 Markdown（结构照 InsightService）；空正文守卫（失败抛 IllegalStateException 文案「AI 提炼失败，请手动编辑」）
- `resolve` 端点联动：resolved 后调用 distill，成功→create(source='session')；AI 失败→仍 resolved，响应附 `{"knowledgeError": "..."}`（不阻断，Review Focus 4）
- `SupportKnowledgeController`：`GET /api/support/knowledge?q=`（list）、`POST`（手动新增 body {title,contentMd,sessionId?}，≤2000 字校验，source='manual'）、`PUT /{id}`（update）、`DELETE /{id}`；写操作审计（target=智能支持）
- 前端后续 T6 消费；本任务交付纯后端
- Steps: 测试先行（@MockBean AiGatewayClient：成功提炼落库/空正文报错不阻断 resolve/手动增编 512→2000 校验）→ 实现 → `mvn.cmd test -Dtest=SupportKnowledgeServiceTest` → 提示提交

### Task 4: 工单草稿组装 + 回填关联 + 经验回流联动

**Files:**
- Modify: `api/SupportController.java`
- Test: `SupportControllerTest` 追加

**Interfaces:**
- `POST /api/support/sessions/{id}/draft`（canParticipate）：组装 Markdown 工单草稿返回 `{"draft": "..."}`——结构：标题（首问截断）/客户/问题描述（首问原文）/附件清单（文件名列表）/AI 已排查结论（最后一条 assistant 消息全文）/备注（本会话由智能支持生成，#会话id）。不调 AI，纯拼装
- `POST /api/support/sessions/{id}/link-ticket` body {ticketNumber}：`ticketStore.findByNumber` 校验存在（不存在 IllegalArgumentException「工单不存在」）；写入 chat_session.ticket_number；审计
- `GET messages`：会话级附 `linkedTicket: {number, status_name, customer_name}`（读本地 ticket 表快照；工单转 done 后 InsightService 现有自动增量会产出解决经验——回流链路复用既有机制，本任务只做关联与状态透出）
- Steps: 测试先行（草稿结构含各段/回填 404 工单号 400/关联后 messages 附 linkedTicket）→ 实现 → `mvn.cmd test -Dtest=SupportControllerTest` → 提示提交

### Task 5: 反问卡片（ask_user_question）

**Files:**
- Create: `service/tools/AskUserTool.java`
- Modify: `service/SseHub.java`（无结构变化，复用 publish；question/answer 事件类型）
- Modify: `api/SupportController.java`（answer 端点）、`service/SupportAgentService.java`（ask 上下文暴露 answer 注册表）
- Test: `src/test/java/org/odyssey/service/tools/AskUserToolTest.java`

**Interfaces:**
- 工具 name=`ask_user_question`，args `{question: string}`；execute 阻塞：`sseHub.publish(askId, "question", question)` → `CountDownLatch.await(600, SECONDS)` → 有人作答返回「用户回答：<text>」；超时/中断返回「用户未作答，请用已有证据收口并写明缺少哪些信息」
- 挂起机制：`SupportAgentService` 持 `ConcurrentHashMap<Long, SynchronousQueue<String>>`（askId→answer 队列），ask 时创建；工具经构造注入一个 `AnswerBridge` 函数接口 `(askId, timeoutSec)->String`，由 Service 提供（queue.poll(timeout)）——**工具层不直接依赖 Controller**
- `POST /api/support/asks/{askId}/answer` body {answer}（canParticipate）：offer 进队列（队列满/无挂起→400「当前没有等待中的反问」）；同时 publish "question_answered" 事件（前端收起卡片）
- 预算：反问等待计入 MAX_ASK_DURATION_MS（Queue.poll 的 timeout 取 min(600s, 剩余预算)），超时按未作答文本返回，循环继续
- 前端消费在 T6；本任务交付后端 + 事件
- Steps: 测试先行（作答返回/超时返回收口指引/无挂起时 answer 400/挂起不超总预算）→ 实现 → `mvn.cmd test -Dtest=AskUserToolTest,SupportAgentLoopTest` → 提示提交

### Task 6: 前端 M2（认领池/红点/知识/草稿/反问/关联）

**Files:**
- Modify: `static/support.html`、`static/js/support.js`、`static/js/common.js`（红点）
- Test: 无自动化（node --check + 用户冒烟）

**Interfaces:**
- 会话卡片状态徽标（open/escalated/claimed/resolved 颜色区分）+「转研发」按钮（owner+open 态，confirm 后 POST escalate）
- 左栏新增「待认领」入口：GET claim-pool 列表 + 每行「认领」按钮（POST claim；409 提示已被认领）；**导航红点**：common.js 菜单渲染支持 badge——support 菜单项挂 pending 数（前端 setInterval 30s 轮询 GET claim-pool 取长度，零后端改动）
- 认领后进入会话：正常续聊（输入框可用），顶部显示「已由 xx 认领」
- 三档标注旁新增「标记解决」（POST resolve）→ 成功后若响应含 knowledgeError 弹「AI 提炼失败，请到知识库手动编辑」；知识沉淀成功弹确认
- 反问卡片：message 流中消费 question 事件 → 渲染问题卡（输入框+提交）；POST answer 后收起并显示回执；question_answered 事件后刷新
- 知识库页（新 knowledge.html 或并入现有页——**独立页 knowledge.html + 菜单项「排查知识」**）：列表/搜索 q、新增/编辑/删除（显式保存按钮，照 odyssey-ui-explicit-save 偏好）
- 工单草稿：会话工具条「生成工单草稿」按钮 → POST draft → 弹层显示 Markdown + 「复制」按钮；「回填工单号」输入框 → POST link-ticket → 顶部显示关联工单状态徽标
- Steps: 实现 → node --check → 报告含冒烟清单 → 提示提交

### Task 7: 全链路验收 + 终审

- 用户冒烟（清单由 T6 报告给出）：转研发→另一账号认领→双方续聊→反问卡片问答→标记解决→知识沉淀→草稿复制→回填工单号→状态徽标
- 控制器跑全量 `mvn.cmd test` → 终审（最能力模型，跨任务+暂存项分级）→ 修复波 → 复审 → 收工清单
