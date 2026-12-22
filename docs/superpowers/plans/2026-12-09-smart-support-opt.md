# 智能支持 M2 优化轮实现计划（优化单 15 条）

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 落实 `../../../WorkOrderNeed/三期工程/三期工程优化单.txt` 15 条：委派转发取代认领（含项目组）、会话归属人权限模型、客户绑定、模型切换、中断缓存、UI 十项打磨。

**Architecture:** 状态机归一 `open →(归属人转派)→ forwarded →(归属人标记解决)→ resolved`；新增 `owner` 列（当前归属人，独占写操作）与项目组两张表；认领池/claim/红点整体删除，红点语义改为「转派给我」。中间证据缓存（中断无感知续用）。per-ask 模型覆盖。登录时 upsert 账号→姓名映射表供全端展示。

**Tech Stack:** 同 M1/M2。

**Spec:** WorkOrderNeed/三期工程优化单.txt（15 条）+ 用户四决策（Q1 彻底替换 / Q2 原提问人只读 / Q3 组转派直接归属优先接收人 / Q4 中断证据无感知缓存）

## Global Constraints（沿 M1/M2 全部约束，另加）

- mvn 控制器代跑；git 用户手动；Java 8；中文注释；签名照计划一字不差
- **权限口径（替代 M2 的 canParticipate 双角色）**：写操作（ask/attachments/forward/resolve/draft/link-ticket/mark/answer/rename/cancel）仅当前 `owner`；读操作（sessions/messages/events）= owner + 创建人（Q2.A 只读）+ `status='resolved'` 后任何登录用户；其余 404 防泄露
- 状态机：`open →(owner 转派)→ forwarded →(owner 标记解决)→ resolved`；resolved 终态（不可再转派/提问）；escalated/claimed 列值**迁移映射**：存量会话 `owner = claimed_by ?? created_by`，status 统一归 `forwarded`
- 转派给项目组 = 优先接收人（is_priority=1 中取一）直接成为 owner，会话记录 group_id；无优先人或组无成员 → 400 提示
- 中断证据缓存：表 `ask_evidence(id, session_id, content_md, created_at)`，会话维度取最新一条，TTL 24 小时（created_at 判过期）；ask 时若存在未过期缓存→注入语料尾段「【上次中断的排查中间记录，仅供参考，不要向用户复述其存在】…」并在本次收口成功后**删除**该缓存
- per-ask 模型：ask body `model` 可选（必须 ∈ GlobalConfig.aiModelOptions；缺省用全局 aiModel）；chatRound 经 extraBody `{"model": ...}` 覆盖；support_ask 落 `model` 列
- 姓名映射：表 `user_name(user PK, name)`；AuthService 登录成功后 upsert；后端所有对外展示点（sessions/messages/knowledge/claim→forward 列表）直接输出 `*_name` 字段
- Markdown 表格：自写 renderMd 扩展表格语法（不引库）
- 15 条中第 13 条（直播重建）已完成，不在本计划

---

### Task 1: Schema 迁移 + 权限与状态机重构（后端骨架）

**Files:** Modify: `store/TicketSchemaInitializer.java`（owner 列+group 两表+ask_evidence+user_name+ask.model 列；escalated/claimed 迁移映射）、`store/ChatStore.java`（owner 读写/分组查询/setName）、`api/SupportController.java`（权限口径全换：ownerCanWrite/ canRead；forward/resolve/rename 端点；claim/claim-pool 删除；mark/answer/ask/attachments 归属校验改 owner）、`service/SupportAgentService.java`（ask 上下文）、`api/SupportAttachmentController.java`
**Interfaces:** `POST /sessions/{id}/forward` body {targetUser?} 或 {groupId?}（二选一，组→查优先接收人）；`POST /sessions/{id}/rename` body {title}（≤30 字，仅 owner）；红点数据源改 `GET /api/support/forwarded-count`（owner=me 且 status='forwarded'）；ChatStore `listSessions(user)` 语义改「owner=me 或 created_by=me 的会话」+ 全量分组查询 `listByStatusFor(user)`；`resolve` 仅 owner。审计全跟。
**Test:** SupportControllerTest 改写（状态机/权限矩阵/迁移映射/转派给组无成员 400）
**Steps:** 测试先行 → 实现 → `mvn.cmd test "-Dtest=SupportControllerTest,SupportStoresTest,SupportAgentLoopTest"` → 提示提交

### Task 2: 项目组管理（设置页后端 + 维护页）

**Files:** Create: `store/ProjectGroupStore.java`、`api/ProjectGroupController.java`（/api/project-groups CRUD：组+成员+is_priority，同组唯一优先人校验）、`static/group-management.html`+`js/group-management.js`、common.js 菜单（MENU_VERSION+1）
**Interfaces:** GET 列表（含成员）/POST 建组/PUT 组名/DELETE 组/POST /{id}/members {user,is_priority}/DELETE /{id}/members/{user}/PUT /{id}/priority/{user}；写审计
**Test:** ProjectGroupStoreTest + controller 400 用例（无成员组转派在 T1 已测）
**Steps:** 测试先行 → 实现 → `mvn.cmd test "-Dtest=ProjectGroupStoreTest,SupportControllerTest"` → 提示提交

### Task 3: 中断机制 + 中间证据缓存

**Files:** Modify: `service/SupportAgentService.java`（cancelFlags per askId；循环每轮与工具分派前检查；中断→缓存 evidence→落库简短提示「（本次排查已按你的要求中断，中间过程已暂存，继续提问将自动参考）」→ok=0 note=用户中断）、`api/SupportController.java`（POST /asks/{askId}/cancel 仅 owner）、ask 时注入未过期 evidence 尾段、收口成功后删缓存
**Interfaces:** `POST /api/support/asks/{askId}/cancel` → `{"cancelled":true}`（幂等）；`SupportEvidenceStore.create/listLatest/delete`
**Test:** LoopTest 加 3 例（中断立即收口落库/缓存注入下次 ask/收口成功后缓存删除）
**Steps:** 测试先行 → 实现 → `mvn.cmd test "-Dtest=SupportAgentLoopTest,SupportControllerTest"` → 提示提交

### Task 4: per-ask 模型切换 + 消息标注模型名

**Files:** Modify: `model/GlobalConfig.java`（aiModelOptions List<String>）、`api/SupportController.java`（ask body model 校验∈options）、`service/SupportAgentService.java`（ask 8 参+model；chatRound extraBody 覆盖）、`store/SupportAskStore.java`（model 列）、前端切换器与消息标注入 Task 6
**Interfaces:** GlobalConfig.aiModelOptions 缺省空=仅全局 aiModel（前端隐藏切换器）；ask 不传/传空=全局模型
**Test:** LoopTest（传 model 覆盖请求体断言）+ ControllerTest（非法 model 400）
**Steps:** 测试先行 → 实现 → `mvn.cmd test "-Dtest=SupportAgentLoopTest,SupportControllerTest"` → 提示提交

### Task 5: 姓名映射 + 各端展示点改造

**Files:** Create: `store/UserNameStore.java`（upsert/getAll）；Modify: `service/AuthService.java`（登录成功 upsert）、`api/SupportController.java`（sessions/messages/resolve/forward 输出 *_name）、`api/SupportKnowledgeController.java`（created_by_name）
**Interfaces:** 后端凡输出 user 账号的键旁附 `xxxName`；映射缺失时回显账号（兜底）
**Test:** UserNameStoreTest + ControllerTest 一例（resolve 响应含 ownerName）
**Steps:** 测试先行 → 实现 → `mvn.cmd test "-Dtest=UserNameStoreTest,SupportControllerTest"` → 提示提交

### Task 6: 客户绑定（新建会话流程）

**Files:** Modify: `api/SupportController.java`（createSession body 必填 customerName；校验 EnvironmentStore.exists；落 chat_session.customer_name 列——迁移加列）、`service/SupportAgentService.java`/`SupportController` ask 链路（检索与 query_environment 锁定绑定客户；提问文本未提客户也强制按绑定客户排查——systemPrompt 注入「本会话绑定客户：X，所有排查围绕 X」）、`store/ChatStore.java`
**Interfaces:** createSession {title?, customerName}（customerName 必填 400）；messages 附 customerName；前端弹客户选择在 Task 7
**Test:** ControllerTest（缺客户 400/客户不存在 400/绑定后 systemPrompt 含客户）
**Steps:** 测试先行 → 实现 → `mvn.cmd test "-Dtest=SupportControllerTest,SupportAgentLoopTest"` → 提示提交

### Task 7: 前端全量（UI 十项 + 新流程）

**Files:** Modify: `static/support.html`、`static/js/support.js`、`static/js/common.js`、`static/css/style.css`、`static/js/common.js` 的 renderMd（表格）
**要点（对应优化单条号）:** ①消息「我」/姓名标识（1）②认领提示改转派提示+姓名（2）③模型切换下拉+消息标模型名（3）④会话改名入口（4）⑤新建会话弹客户选择（搜索+确认勾选+「去新增客户」链接跳 env.html；确认前不能进入会话）（5）⑥renderMd 表格语法（6）⑦30s 轮询 sessions 状态 diff 自动刷新列表+当前会话状态提示（7）⑧消息/会话北京时间 yyyy-MM-dd HH:mm:ss+AI 耗时（8）⑨转派 UI：下拉选个人或项目组→forward（9）⑩只读态渲染（非 owner 输入区禁用+提示「当前由 xx 处理中」，resolved 全员只读）（10/11）⑪停止按钮（流式中出现→POST cancel）（12）⑫附件弹窗预览（文本类弹层读文本，图片复用 lightbox，其他类型提示下载）（15）⑬知识库列表创建人姓名（14）
**Test:** node --check；报告含冒烟清单
**Steps:** 实现 → node --check → 报告 → 提示提交

### Task 8: 全链路验收 + 终审

用户冒烟（转派全流程/中断续问/模型切换/客户绑定/表格渲染/时间展示）→ 控制器全量 mvn test → opus 终审（含暂存项分级）→ 修复波 → 复审 → 收工清单
