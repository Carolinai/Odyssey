# Odyssey 使用手册（功能操作指南）实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 产出 `docs/user-guide.md` 中文功能操作指南，每个主要功能配一张生产服务器真实界面截图。

**Architecture:** 纯文档任务，无代码改动。三个产出物：UI 考察笔记（界面事实的来源）→ 截图文件集 → 手册正文。手册章节按已批准的结构：简介与登录 / 客户环境管理 / 工单助手 / 其他功能 / 常见问题。

**Tech Stack:** Markdown + `design-taste-frontend` 的 `inspect.mjs`（`--cookie` 注入截图）+ curl 登录。

**Spec:** `docs/superpowers/specs/2026-12-05-user-guide-design.md`

## Global Constraints

- 全文简体中文；技术名词保留原文。
- 界面文案（按钮名、菜单名、字段名）以实际页面代码为准，不得凭空编写；先勘察后成文。
- 截图一律使用**服务器 10.0.106.110:8787** + **chouhp** 账号（用户指定）；登录接口 `POST /api/auth/login`，JSON 字段 `{"username":"chouhp","credential":"<密码>"}`，会话 Cookie 名 `ODYSSEY_TOKEN`。
- 手册中不得放任何账号密码明文（包括 chouhp 的密码本身）；登录命令示例用 `<密码>` 占位。
- 不执行任何 git 命令——提交时提示用户手动执行（用户全局规则）。
- 截图存 `docs/images/user-guide/`，文件名与章节对应（如 `login.png`、`env-search.png`）。

## Review Focus

- **界面描述与实际不符**：手册里写的入口/按钮名必须能在对应 html/js 中找到出处；每写完一章回对 ui-notes.md。
- **截图与章节错位**：每张截图插入后必须人工目检（Read 图片）确认内容与上下文一致。
- **敏感信息泄露**：截图若含真实客户密文/密码字段，正文中注明"演示数据"；不放任何凭据明文。
- **登录失败降级**：若服务器登录不通，文字章节照常完成，对应截图位留 `<!-- TODO: 截图 -->` 标注并向用户报告，不擅自换本地环境截图。
- **术语一致性**：手册用词与 `CONTEXT.md` 领域术语一致（环境块、到达路径、解决经验等）。

---

### Task 1: 前端 UI 勘察

**Files:**
- Create: `.scratch/user-guide/ui-notes.md`

**Interfaces:**
- Produces: 每个页面的「入口菜单名 → 主要操作 → 关键按钮/字段名」事实清单，供 Task 3 写作时逐条引用。

- [ ] **Step 1: 通读各页面 html/js，按页记录**

覆盖页面（`src/main/resources/static/`）：`login.html`、`index.html`（侧栏两级菜单结构）、`env.html/js`（搜索、环境块、服务器信息、到达路径、附件、找回入口）、`menus.html/js`、`decrypt.html/js`、`ticket-sync.html/js`、`ticket-dashboard.html/js`、`ticket-reports.html/js`、`ticket-insights.html/js`、`ticket-qa.html/js`、`ticket-prepair.html/js`、`audit.html/js`、`personal.html/js`、`config.html/js`、`feedback.html/js`、`jenkins.html/js`。

- [ ] **Step 2: 把事实写入 ui-notes.md**

每页一条：菜单路径（侧栏一级/二级名称）、页面主要用途、按用户操作顺序列出的按钮/字段/交互（含确切文案）。涉及 IDEA 插件的，读 `idea-plugin/` 的 README 或说明补充使用方式。

- [ ] **Step 3: 自检**

对照 `CONTEXT.md` 术语表逐条核对笔记中用词。Expected: 无术语错用。

---

### Task 2: 服务器登录与截图

**Files:**
- Create: `docs/images/user-guide/*.png`（约 12–18 张）

**Interfaces:**
- Consumes: Task 1 的 ui-notes.md（决定截哪些页面）。
- Produces: 截图文件清单（文件名 ↔ 页面 URL），供 Task 3 引用。

- [ ] **Step 1: 登录拿 Token**

```bash
curl -s -c /tmp/odyssey-cookie.txt -H "Content-Type: application/json" \
  -d '{"username":"chouhp","credential":"<密码>"}' \
  http://10.0.106.110:8787/api/auth/login
```

Expected: 返回含 `"user":"chouhp"`。失败则按 Review Focus 降级规则处理并报告用户（密码未知时先询问用户）。

- [ ] **Step 2: 逐页截图**

用 `node C:\Users\chouhp\.claude\skills\design-taste-frontend\scripts\inspect.mjs --url "http://10.0.106.110:8787/<page>.html" --cookie "ODYSSEY_TOKEN=<值>" --out docs/images/user-guide/<name>.png` 截整页。清单至少覆盖：登录页、index 主界面、env 搜索/环境详情、ticket-sync、ticket-dashboard、ticket-reports、ticket-insights、ticket-qa、ticket-prepair、audit、personal。需要交互态（如弹窗、会话展开）的页面按 ui-notes 先操作再截。

- [ ] **Step 3: 目检每张截图**

用 Read 逐张查看。Expected: 页面已登录（非登录页重定向）、内容与目标章节匹配、无报错弹层。不合格的重截。

- [ ] **Step 4: 写截图清单**

把「文件名 ↔ 页面 ↔ 用于哪章」追加到 `.scratch/user-guide/ui-notes.md` 末尾。

---

### Task 3: 编写手册正文

**Files:**
- Create: `docs/user-guide.md`

**Interfaces:**
- Consumes: Task 1 ui-notes.md（界面事实）、Task 2 截图清单。
- Produces: 完整手册。

- [ ] **Step 1: 按批准的目录结构成文**

章节：①系统简介与登录 ②客户环境管理（搜索、环境块详情、新增/编辑、找回流程、附件）③工单助手（同步、看板、AI 报告、解决经验、问答、预修复单）④其他功能（审计日志、个人配置、IDEA 插件）⑤常见问题。每章：功能是什么 → 入口在哪 → 按操作顺序的步骤 → 截图。每个界面事实必须能在 ui-notes.md 找到出处。

- [ ] **Step 2: 嵌入截图**

相对路径 `docs/images/user-guide/<name>.png`；截图前后有说明文字（图里看什么、演示数据说明）。

- [ ] **Step 3: 交叉自检**

对照 ui-notes 逐章回对；对照 Review Focus 检查敏感信息与术语。Expected: 所有图片引用的文件存在、无凭据明文。

---

### Task 4: 用户验收

- [ ] **Step 1: 交付**

向用户报告：手册路径、章节数、截图数、Task 2 中遇到的降级项（如有）。提示用户手动 review `docs/user-guide.md`。

- [ ] **Step 2: 按用户反馈修订**

- [ ] **Step 3: 提交（提示用户手动执行）**

```bash
git add docs/user-guide.md docs/images/user-guide .scratch/user-guide
git commit -m "docs: 新增系统使用手册"
```
