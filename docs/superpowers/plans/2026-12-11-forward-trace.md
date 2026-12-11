# 智能支持转派追踪与可见性完善计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task.

**Goal:** 落实用户四需求：①会话转派追踪（从谁开始/转给过谁/到谁结束，页面可见）②转派链历史参与人保留只读可见（转回后原归属人仍可看不可操作，会话列表仍可见）③转回提交者按钮位置二次确认弹窗（系统 UI）④详情页右下角悬浮按钮→右侧抽屉列提问清单→点击匀速滚动定位。

**Tech Stack:** 同前。

## Global Constraints

- 沿用户体系计划全部约束（mvn 控制器代跑/git 用户手动/Java 8/中文注释）
- 权限口径调整：`canRead` = owner ∪ created_by ∪ **forward_log 中出现过的账号**（转派链历史参与人）；写操作仍仅当前 owner；resolved 后全员只读不变
- 前端任何转派成功回调必须按新归属立即重渲染头部/输入区（消灭陈旧可操作态）

---

### Task 1: 后端——转派链存储 + 可见性规则扩展

**Files:** Modify: `store/TicketSchemaInitializer.java`（新表 `session_forward_log(id, session_id, from_user, to_user, to_group_id, created_at)`）、`store/ChatStore.java`（forward 时写 log；`forwardLog(sessionId)`；listSessions 可见性含 forward 参与人——新查询或 listSessions 改造）、`api/SupportController.java`（forward 端点写 log；canRead 扩展；messages/会话详情响应附 forwardLog 数组 [{fromUser,toUser,toGroupName?,time}]，姓名映射旁注）
**Interfaces:** `ChatStore.addForwardLog(sessionId, fromUser, toUser, toGroupId)`；`ChatStore.forwardLog(sessionId)`；`ChatStore.forwardParticipants(sessionId)`（去重账号集）；canRead 改为 `owner || created_by || forwardParticipants.contains(user)`；`GET messages` 响应附 `forwardLog`。
**Test:** SupportControllerTest/SupportStoresTest 追加（转派写 log/历史参与人可读不可写/列表仍可见/转回场景全链路）

### Task 2: 前端——转派追踪条 + 确认弹窗 + 悬浮提问抽屉

**Files:** Modify: `static/support.html`、`static/js/support.js`、`static/css/style.css`
**要点:**
1. 会话头部下加「转派追踪」条：时间线式渲染 forwardLog（创建人发起 → 转给 x → 转给项目组(优先人 y) → 转回提交者），姓名显示
2. 转派成功回调：强制刷新头部/列表/输入区到新归属态（转回去后操作者页面立即变只读+「已转回给 xx」）
3. 「转回提交者」按钮点击 → 按钮位置弹小型确认浮层（复用转派弹层样式，非原生 confirm）→ 确认才 POST
4. 右下角悬浮按钮（固定定位）→ 点击右侧滑出抽屉：列出本会话全部 user 消息的提问文字（截断+序号）→ 点击条目 → 会话消息区匀速滚动到该消息位置（requestAnimationFrame 恒速，非 scrollTo 瞬跳；滚动时长按距离 0.5~1.5s 线性）→ 抽屉可收起
**Test:** node --check；无自动化（冒烟清单）
**Steps:** 实现 → node --check → 报告（含冒烟清单）→ 提示提交

### Task 3: 验收 + 终审

用户冒烟四点全验 → 全量回归 → opus 终审（可见性规则为安全重点）→ 修复波 → 收工
