# 构建信息即时查询 实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 把同事的 fetch-build-info.sh 移植为 Odyssey 内的即时查询页：输入 IP 与端口，并发扫 `/actuator/info`，展示部署的分支/版本/commit，结果不落库。

**Architecture:** Java HttpClient 并发探测替代 shell+curl（Docker 内零外部依赖），Jackson 解析构建信息；Controller 薄封装；前端沿用现有 static HTML + common.js 侧栏骨架，菜单挂「工单」组并做 v3→v4 存档迁移。

**Tech Stack:** Java 17、Spring Boot 2（javax.servlet）、Jackson、原生 HTML/JS；测试用 JUnit 5 + MockMvc + `com.sun.net.httpserver.HttpServer`。

**Spec:** `docs/superpowers/specs/2026-11-21-build-info-design.md`

## Global Constraints

- 零新增 Maven 依赖：网络探测用 `java.net.http.HttpClient`，解析用已有 Jackson。
- **mvn 与 git 命令一律不自行执行**（CLAUDE.md）：凡「运行测试」「提交」步骤，给出命令并提示用户手动执行，等用户回报结果。
- JDK 17 环境编译（默认 JAVA_HOME 是 JDK 8 编不过）；mvn 用 `mvn.cmd`。
- 注释与测试方法名用中文，遵循 `GitLabClientParseTest` / `PreRepairControllerTest` 的既有风格。
- 结果不落库、不关联客户、无定时任务（二期再做）。
- 状态值口径（前后端共用）：`OK` / `HTTP <code>`（200 以外） / `非Actuator`（200 但无 build/git） / `无构建信息`（四主字段全 "-"） / `未响应`（连接失败或超时）。

## Review Focus

- 端口范围过大（如 `1-65535`）会把展开列表与并发探测拖死 → 展开后超过 1024 个端口直接拒绝（IllegalArgumentException）。测试在 Task 1。
- `/actuator/info` 返回 200 但不是构建 JSON（如 HTML 登录页、health 聚合）→ 必须归为「非Actuator」，不得 500。测试在 Task 1、Task 2。
- `git.dirty` 缺失或时间字段无 `epochSecond` → 显示 `-`，不出现 `"null"` 字样。测试在 Task 1。
- IP 输入带空白、逗号尾随 → 前端拆分 trim，后端跳过空白项。测试在 Task 3。
- 老用户的个人菜单存档（version=3）看不到新子项 → 必须 v3→v4 组子项补入迁移，否则只有未自定义菜单的人能看到。验证在 Task 5。

---

### Task 1: BuildInfoService 纯逻辑——端口展开与 /actuator/info 解析

**Files:**
- Create: `src/main/java/org/odyssey/service/BuildInfoService.java`
- Test: `src/test/java/org/odyssey/service/BuildInfoServiceTest.java`

**Interfaces:**
- Consumes: 无（首个任务）
- Produces（包级静态方法，Task 2 复用）:
  - `static List<Integer> expandPorts(List<String> portArgs)` — 入参元素如 `"8080"`、`"9000-9100"`；空/null 入参返回默认 `[8080] + 9000..9100`；范围展开；非法项跳过；去重升序；展开后超过 1024 个抛 `IllegalArgumentException("端口数量超过上限 1024")`
  - `static String[] parseInfo(JsonNode body)` — 无 `build`/`git` 字段返回 `null`；否则返回 7 元素 `[app, branch, version, commit, buildTime, commitTime, dirty]`，缺失取 `"-"`；`build.artifact` 缺失回落 `build.name`；version 缺失回落 `git.build.version`；`git.commit.id` 为对象时取 `full` 否则 `abbrev`，为字符串时直接取；时间为 `epochSecond`（Long）→ 按 `ZoneId.systemDefault()` 格式化 `yyyy-MM-dd HH:mm:ss`，无 epochSecond 时 `"-"`；commit 超 8 位截前 8 位

- [ ] **Step 1: 写失败测试** `BuildInfoServiceTest`（纯 JUnit，不起 Spring），用例：
  - `expandPorts_空入参默认8080与9000到9100` — 断言首项 8080、含 9000 与 9100、共 102 个
  - `expandPorts_范围展开去重升序跳过非法项` — 入参 `["9001-9003","8080","abc","9001-9003"]` → `[8080,9001,9002,9003]`
  - `expandPorts_超过1024个端口抛异常` — 入参 `["1-65535"]` → 抛 IllegalArgumentException
  - `parseInfo_build与git齐全` — 样例 JSON（含 `build.artifact/version/time.epochSecond`、`git.branch`、`git.commit.id` 为 `{"full":"f79814b1aaa1234","abbrev":"f79814b1"}`、`git.commit.time.epochSecond`、`git.dirty`）→ 7 列值正确、时间已格式化、commit 截为 8 位
  - `parseInfo_commitId为字符串时直接取` — `"git.commit.id":"abc123"` → 第 4 列为 `abc123`
  - `parseInfo_无构建信息返回null` — `{"status":"UP"}` → null
  - `parseInfo_缺失字段降级为-` — 仅 `{"git":{"branch":"dev"}}` → `[ "-", "dev", "-", "-", "-", "-", "-" ]`（不出现 "null" 字样）
  - 样例 JSON 参考 `../../../WorkOrderNeed/三期工程/fetch-build-info.sh` 第 96-105 行 jq 提取式
- [ ] **Step 2: 提示用户手动运行**：`mvn -Dtest=BuildInfoServiceTest test`，期望 FAIL（类不存在）
- [ ] **Step 3: 实现** `BuildInfoService` 中的 `expandPorts` 与 `parseInfo`（及私有 `formatEpoch`）；类上加中文 javadoc 说明来源脚本与用途
- [ ] **Step 4: 提示用户手动运行** 同上命令，期望 PASS
- [ ] **Step 5: 提示用户手动提交**：`git add src/main/java/org/odyssey/service/BuildInfoService.java src/test/java/org/odyssey/service/BuildInfoServiceTest.java && git commit -m "feat:构建信息采集-端口展开与actuator解析"`

### Task 2: BuildInfoService.scan——并发探测与汇总

**Files:**
- Modify: `src/main/java/org/odyssey/service/BuildInfoService.java`
- Test: `src/test/java/org/odyssey/service/BuildInfoServiceTest.java`

**Interfaces:**
- Consumes: Task 1 的 `expandPorts` / `parseInfo`
- Produces（Task 3、4 依赖，嵌套公共静态类，字段带 getter/setter 供 Jackson）:
  - `ScanRequest { List<String> ips; List<String> ports; Integer timeout; Integer concurrency; }`
  - `ScanRow { String ip; int port; String status; String app, branch, version, commit, buildTime, commitTime, dirty; }`
  - `ScanResult { List<ScanRow> rows; int okCount; int noInfoCount; int noRespCount; }`
  - `public ScanResult scan(ScanRequest req)` — `timeout` 缺省 2 秒、`concurrency` 缺省 20；每探测点按 Global Constraints 状态口径产出一行；`okCount`=OK 行数，`noInfoCount`=HTTP x / 非Actuator / 无构建信息 行数，`noRespCount`=未响应 行数；rows 按 ip、port 升序

- [ ] **Step 1: 写失败测试**（在 Task 1 的测试类追加）：
  - `scan_本地HttpServer命中OK与非Actuator与未响应` — 两个 `com.sun.net.httpserver.HttpServer` 各绑临时端口：一个的 `/actuator/info` 返回 Task 1 的齐全样例 JSON，另一个的 `/actuator/info` 返回 404；再加 `127.0.0.1` 的端口 `1`（连接拒绝）。请求 `scan(ips=[127.0.0.1, " ", ""], ports=[<两个临时端口>, "1"], timeout=2, concurrency=3)`（`ips` 含空白项，应被跳过不产生行），断言：OK 行 9 列字段值、`HTTP 404` 行归 noInfoCount、端口 1 行 status 为 `未响应` 归 noRespCount、okCount/noInfoCount/noRespCount 计数正确、rows 升序
  - `scan_200非JSON归为非Actuator` — HttpServer 上下文返回 `Content-Type: text/html` 的 `<html>login</html>`（200）→ status `非Actuator`、计入 noInfoCount
- [ ] **Step 2: 提示用户手动运行**：`mvn -Dtest=BuildInfoServiceTest test`，期望 FAIL
- [ ] **Step 3: 实现** `scan`：`HttpClient`（`connectTimeout` = timeout）；每个 `(ip, port)` 一个探测任务，固定线程池（大小 = min(concurrency, 探测点数)），`CompletableFuture` 收集；200 → 读 body 交 `parseInfo`（null→`非Actuator`，全 "-"→`无构建信息`）；非 200 → `HTTP <code>`；`IOException`/超时 → `未响应`；`ips` 中空白项跳过
- [ ] **Step 4: 提示用户手动运行** 同上命令，期望 PASS
- [ ] **Step 5: 提示用户手动提交**：`git add ... && git commit -m "feat:构建信息采集-并发探测与汇总"`

### Task 3: BuildInfoController

**Files:**
- Create: `src/main/java/org/odyssey/api/BuildInfoController.java`
- Test: `src/test/java/org/odyssey/api/BuildInfoControllerTest.java`

**Interfaces:**
- Consumes: Task 2 的 `BuildInfoService.scan(ScanRequest)` 与三个嵌套类
- Produces: `POST /api/build-info/scan`，请求体即 `ScanRequest`，响应体即 `ScanResult`；`ips` 全空白或 `ports` 为空 → 抛 `IllegalArgumentException`（已有 `ApiExceptionHandler` 统一转 400 + `message`）

- [ ] **Step 1: 写失败测试** `BuildInfoControllerTest`（仿 `PreRepairControllerTest`：`@SpringBootTest + @AutoConfigureMockMvc + @Import(AuthedMockMvcConfig.class) + @TempDir + @DynamicPropertySource odyssey.data-dir`）：
  - `ips为空时返回400带提示` — POST 空对象 `{}` → 400、`$.message` 含「IP」
  - `ports为空时返回400带提示` — `{"ips":["127.0.0.1"]}` → 400、`$.message` 含「端口」
  - `扫描本地拒绝端口返回未响应行` — `{"ips":["127.0.0.1"],"ports":["1"],"timeout":1,"concurrency":1}` → 200、`$.rows[0].status == "未响应"`、`$.noRespCount == 1`
- [ ] **Step 2: 提示用户手动运行**：`mvn -Dtest=BuildInfoControllerTest test`，期望 FAIL
- [ ] **Step 3: 实现** Controller：`@RestController @RequestMapping("/api/build-info")`，校验（`ips` 过滤 trim 后全空白→拒绝；`ports` null/空→拒绝）后委托 `scan`；无需登录态参数（`/api/**` 已被 authInterceptor 覆盖）
- [ ] **Step 4: 提示用户手动运行** 同上命令，期望 PASS
- [ ] **Step 5: 提示用户手动提交**：`git add ... && git commit -m "feat:构建信息采集-扫描接口"`

### Task 4: 前端页面 build-info.html + js/build-info.js

**Files:**
- Create: `src/main/resources/static/build-info.html`
- Create: `src/main/resources/static/js/build-info.js`

**Interfaces:**
- Consumes: Task 3 的 `POST /api/build-info/scan`；`common.js` 的 `api()` / 侧栏；`style.css` 的 `.layout/.sidebar/.container/.form-section/.form-row/.btn/.data-table` 与状态配色 `.st-done/.st-failed/.st-running`
- Produces: 页面 `data-page="build-info"`（Task 5 菜单高亮依赖该 key）

- [ ] **Step 1: 写页面骨架** `build-info.html`，仿 `ticket-sync.html`：`<body data-page="build-info">`、侧栏、`<h1>构建信息</h1>`、`page-hint` 说明用途与来源脚本；一个 `form-section`：
  - IP 输入框（text，占位 `10.0.106.110`，多个用逗号分隔）
  - 端口输入框（text，占位 `8080, 9000-9100`，支持范围写法）
  - `<details>` 高级选项：超时秒（number，默认 2）、并发数（number，默认 20）
  - `#build-info-run` 按钮「开始扫描」
  - 结果区：`#build-info-summary` 汇总行、`#build-info-table`（`.data-table`，9 列：IP/端口/应用/分支/版本/提交/构建时间/提交时间/dirty/状态）、`#build-info-copy` 「复制 TSV」按钮
- [ ] **Step 2: 写页面逻辑** `build-info.js`：
  - 点扫描：IP/端口按逗号拆分 trim、过滤空项；空 IP 或空端口前端直接提示不发请求；按钮置灰文案「扫描中…」
  - `api('/api/build-info/scan', { method:'POST', headers:{'Content-Type':'application/json'}, body: JSON.stringify(req) })` 渲染
  - 汇总行：`发现应用 N 个 · 有响应未取到 M · 未响应 K（共 X 个探测点）`（X = rows.length）
  - 状态列：`OK`→`st-done`，`未响应`→`st-failed`，其余→`st-running`
  - commit 展示截前 8 位（单元格 `title` 放完整值）；dirty 布尔显示 true/false，缺失显示 `-`
  - 复制 TSV：`navigator.clipboard.writeText`，首行为 `ip\tport\tstatus\tapp\tbranch\tversion\tcommit\tbuild_time\tcommit_time\tdirty`，复制成功用现有 `showToast`（如无则页面内提示）
- [ ] **Step 3: 提示用户手动验证**：用户以惯用方式本地起服务后访问 `/build-info.html`，确认表单、扫描 `10.0.106.110`（或本机任一 Spring Boot 端口）出表格、TSV 复制可用
- [ ] **Step 4: 提示用户手动提交**：`git add src/main/resources/static/build-info.html src/main/resources/static/js/build-info.js && git commit -m "feat:构建信息采集-前端页面"`

### Task 5: 菜单接入（common.js，含 v3→v4 迁移）

**Files:**
- Modify: `src/main/resources/static/js/common.js:62-84`（DEFAULT_MENUS、MENU_VERSION）、`MENU_ICONS`、`loadMenuOverride` 迁移段（约 136-152 行）

**Interfaces:**
- Consumes: Task 4 的页面 `/build-info.html`
- Produces: 侧栏「工单」组新增子项「构建信息」；`MENU_VERSION = 4`

- [ ] **Step 1: 修改 DEFAULT_MENUS** — `group-ticket` 的 children 末尾（`ticket-sync` 之后）加 `{ key: 'build-info', label: '构建信息', url: '/build-info.html' }`；`MENU_VERSION` 3→4
- [ ] **Step 2: 加图标** — `MENU_ICONS` 增加 `build-info`（feather "server" 图形）：`'<rect x="2" y="2" width="20" height="8" rx="2" ry="2"/><rect x="2" y="14" width="20" height="8" rx="2" ry="2"/><line x1="6" y1="6" x2="6.01" y2="6"/><line x1="6" y1="18" x2="6.01" y2="18"/>'`
- [ ] **Step 3: 补 v3→v4 迁移** — 在 `loadMenuOverride` 现有 `version >= 3 && version < MENU_VERSION` 补新块内追加组子项补入逻辑：找 `key === 'group-ticket'` 且 `Array.isArray(children)` 的项，若其 children 无 `key === 'build-info'` 且无 `url === '/build-info.html'`，则 push DEFAULT_MENUS 中该子项的深拷贝；原有「组节点跳过」的平铺补入循环保持不变（build-info 是组子项，不会被平铺循环重复补入）；迁移后照旧 `saveMenuOverride(items)` 落 v4
- [ ] **Step 4: 提示用户手动验证**（前端无自动化测试，按项目惯例人工验）：本地起服务后——①未自定义菜单的浏览器：工单组出现「构建信息」且当前页高亮；②曾自定义过菜单（localStorage 有 `odyssey.menus.custom` 且 version=3）的浏览器：刷新后工单组自动补入该项；③该浏览器删除该项后刷新，不回弹（v4 存档已落）
- [ ] **Step 5: 提示用户手动提交**：`git add src/main/resources/static/js/common.js && git commit -m "feat:构建信息采集-菜单接入与v4迁移"`

---

## 交付边界（对照 spec）

- 后端接口/解析/并发 → Task 1-3；前端页面/TSV → Task 4；菜单挂载 → Task 5
- spec 非目标（不落库、不关联客户、无定时）在本计划中无对应任务，属预期
