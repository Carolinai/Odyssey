# 智能支持 M3（统计重看板）实现计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 智能支持五组维度（流量/效果/转化/分布/消耗）统计看板，口径严守设计文档「统计口径纪律」。

**Architecture:** 补齐 `support_ask` 统计采集缺口（token/轮次/模型/客户/产品线）→ 新建 `SupportStatsStore` 纯 SQL 聚合 + `SupportStatsController` → 热门主题复用工单聚类模式（AI 分批聚类+归并，TaskExecutor 后台）→ 前端新页 `support-dashboard.html`（ECharts，复用工单看板模式）。

**Tech Stack:** Java 8 + Spring Boot + SQLite（JdbcTemplate）、ECharts（`js/lib/echarts.min.js` 已有）、Mockito/JdbcTransactionTest 既有测试设施。

**Spec:** `docs/superpowers/specs/2026-12-05-smart-support-design.md`「统计重看板（五组维度）」+「统计口径纪律」章节

## Global Constraints

- Java 8 语法（无 Map.of/var/switch 表达式），手工组 LinkedHashMap，中文注释
- 统计口径纪律（spec 原文，逐条硬约束）：
  - 有结论率 = ok=1 的提问 ÷ 全部提问（**失败也落库、也进分母**）
  - 解决率 = resolved ÷ (resolved + unresolved)，**人工三档标注**；失败/中止（mark 为 NULL）与 not_issue **不进分母**
  - 报表全走 SQL 聚合（Java 层只做比率计算与 null 兜底，不做行级过滤聚合）
  - 同一人短时间重问只记日志，不自动改标注（本计划不触碰 mark 写路径）
- 存量库迁移走 `TicketSchemaInitializer.migrate()` probe-ALTER 模式（照 `chat_session +status` 先例，列存在即跳过）
- 界面样式沿用现有蓝色系（用户已确认的风格方向，不做大面积改色）
- mvn 与 git 命令一律提示用户手动执行（用户 CLAUDE.md 规则）
- 测试命令：`mvn.cmd test "-Dtest=<类>"`，JDK 17 环境（JAVA_HOME 需指向 jdk-17，默认 JDK 8 编不过）

## Review Focus

spec 隐含但任务测试之外最易咬人的五类输入（各已在归属任务加测试钉住）：

1. **失败/中止的提问**（ok=0、answer 空）：进有结论率分母、**不进解决率分母** —— Task 3 测试 `失败提问进有结论率分母但不进解决率分母`
2. **not_issue 标注**（误问/测试）：不进解决率分母也不进分子 —— Task 3 测试 `notIssue不进解决率分母`
3. **迁移后的旧行**（token/轮次/模型/客户列为 NULL）：聚合用 COALESCE/AVG 忽略，不得出 NaN 或把 NULL 计成 0 除数 —— Task 3 测试 `旧行NULL列不产生NaN`
4. **客户/产品线未命中的提问**（提取为 null/空）：行保留、分布归「未识别」，不丢行 —— Task 4 测试 `客户未命中归未识别不丢行`
5. **空会话**（创建了但从没提问）：不计入转化分母 —— Task 4 测试 `空会话不计转化分母`

---

### Task 1: support_ask 统计列扩展 + 迁移

**Files:**
- Modify: `src/main/java/org/odyssey/store/TicketSchemaInitializer.java`（support_ask CREATE TABLE 补列 + migrate() 增 ALTER）
- Modify: `src/main/java/org/odyssey/store/SupportAskStore.java`
- Test: `src/test/java/org/odyssey/store/SupportStoresTest.java`（追加用例）

**Interfaces:**
- Consumes: M2.1 已落地的 4 参 `SupportAskStore.insert(sessionId, user, question, model)` 与 `support_ask.model` 列（优化轮 Task 4 per-ask 模型切换，勿重复添加）
- Produces:
  - `SupportAskStore.insert(long sessionId, String user, String question, String model, String customer, List<String> products)` → long（既有 4 参/3 参签名**保留为 overload**，转发新签名传 null——避免调用方改动前全模块编译失败）
  - `SupportAskStore.recordProducts(long askId, List<String> products)`（逐行落 support_ask_product；products 空则不落）
  - `SupportAskStore.updateUsage(long id, int aiRounds, int aiFailed, long inputTokens, long outputTokens)`（model 已由 insert 落库，不再入参）
  - 表结构：support_ask **新增 5 列** `customer TEXT, ai_rounds INTEGER, ai_failed INTEGER, input_tokens INTEGER, output_tokens INTEGER`（model 列 M2.1 已加，跳过）；新表 `support_ask_product(id PK AUTOINCREMENT, ask_id INTEGER, product TEXT)` + `idx_support_ask_product(ask_id)` + `idx_support_ask_product_name(product)`

- [ ] **Step 1: 写失败测试**

`SupportStoresTest` 追加：

```java
@Test
void insert带客户产品线并回填用量统计() {
    long sid = chatStore.createSession("tester", null, "support");
    long askId = askStore.insert(sid, "tester", "金斯瑞环境登录失败", "glm-5.3-flash", "金斯瑞",
            java.util.Arrays.asList("workorder", "env"));
    askStore.updateUsage(askId, 7, 1, 5230, 812);
    Map<String, Object> row = askStore.get(askId);
    assertEquals("金斯瑞", row.get("customer"));
    assertEquals("glm-5.3-flash", row.get("model"));   // model 列 M2.1 已有，insert 落值即可
    assertEquals(7, ((Number) row.get("ai_rounds")).intValue());
    assertEquals(1, ((Number) row.get("ai_failed")).intValue());
    assertEquals(5230L, ((Number) row.get("input_tokens")).longValue());
    // 产品线子表逐行可查
    List<Map<String, Object>> ps = jdbc.queryForList(
            "SELECT product FROM support_ask_product WHERE ask_id = ? ORDER BY product", askId);
    assertEquals(java.util.Arrays.asList("env", "workorder"), 产品线列表(ps));
}
```

（`jdbc` 与辅助方法按该测试文件既有写法；`产品线列表` 取列值组 List<String>。）

- [ ] **Step 2: 跑测试确认失败**

请用户手动执行：`mvn.cmd test "-Dtest=SupportStoresTest"` —— 预期编译失败（insert 3 参签名不匹配 / updateUsage 不存在）。

- [ ] **Step 3: 实现**

- `TicketSchemaInitializer`：CREATE TABLE support_ask 语句补 5 列（新库直接带全列，model 列已在 M2.1 DDL 中）；migrate() 按既有 probe-ALTER 先例逐列补：customer、ai_rounds、ai_failed、input_tokens、output_tokens；CREATE TABLE support_ask_product + 两个索引放新表段落，照 knowledge 表注释风格写中文说明（「M3 统计看板：提问命中产品线逐行落表，供 SQL GROUP BY 分布聚合」）
- `SupportAskStore`：insert 扩为 6 参（model + customer 落列；products 判空后调 recordProducts——insert 内部直接落，askId 已由 KeyHolder 拿到；既有 4 参/3 参 overload 转发）；新增 recordProducts / updateUsage 两个方法，JdbcTemplate 写法照本类既有 update()

- [ ] **Step 4: 跑测试确认通过**

请用户手动执行：`mvn.cmd test "-Dtest=SupportStoresTest"` —— 预期 PASS。

- [ ] **Step 5: 请用户手动提交**

`git add` 上述三个文件后 `git commit -m "feat:智能支持M3 - support_ask统计列扩展"`（提交由用户手动执行；Task 1 结束时全模块可编译——3 参 overload 已保留）

---

### Task 2: 采集落库（控制器 + agent 循环）

**Files:**
- Modify: `src/main/java/org/odyssey/api/SupportController.java`（ask 端点 ~278-286）
- Modify: `src/main/java/org/odyssey/service/SupportAgentService.java`（ask 签名 ~166、runLoop while 循环 ~213-250 与收口落库 ~359/异常路径 ~395）
- Test: `src/test/java/org/odyssey/service/SupportAgentLoopTest.java`（追加）、`src/test/java/org/odyssey/api/SupportControllerTest.java`（追加）

**Interfaces:**
- Consumes: Task 1 的 insert(6 参)/updateUsage/recordProducts；M2.1 现状：`SupportAgentService.ask` 已落 per-ask 模型（`SupportAgentService.java:222` `askStore.insert(sessionId, user, question, actualModel)`，模型来自 aiModelOptions 切换逻辑，勿再自取）、SupportController.ask 已有 `boundCustomer`（会话绑定客户，`:417` 优先于 extractCustomer）
- Produces: `SupportAgentService.ask(...)` 增 customer/products 两参（在既有最新签名上扩展；既有签名保留 overload 转发传 null，既有测试不破）
  - 统计落库口径：`ai_rounds` = 收到网关正常响应的请求次数（含收口轮/续写轮/去 thinking 重发轮）；`ai_failed` = chatRoundWithFallback 抛异常次数；`input_tokens`/`output_tokens` = 各轮 `resp.path("usage").path("input_tokens"/"output_tokens")` 累加；model 已由 insert 落库，本任务不重复处理
  - customer 落库口径：`boundCustomer`（会话绑定客户）优先，回退 `extractCustomer(question)`——与提示词组装同一口径

- [ ] **Step 1: 写失败测试**

`SupportAgentLoopTest` 追加（Mockito fake 照本文件既有 `when(ai.chatRound(...))` 模式，响应节点带 usage）：

```java
@Test
void 循环回填token轮次与模型() throws Exception {
    // fake 响应：第一轮 tool_use（usage 100/50），第二轮收口 text（usage 200/80）
    when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
            .thenReturn(toolUseResp("search_tickets", 100, 50))
            .thenReturn(textResp("结论", 200, 80));
    long askId = service.ask("tester", "测试员", null, sessionId, "问题", null, null, null, null, null);
    Awaitility 或照本文件既有等待模式轮询 askStore.get(askId) 非 null answer;
    Map<String, Object> row = askStore.get(askId);
    assertEquals(2, ((Number) row.get("ai_rounds")).intValue());
    assertEquals(0, ((Number) row.get("ai_failed")).intValue());
    assertEquals(300L, ((Number) row.get("input_tokens")).longValue());
    assertEquals(130L, ((Number) row.get("output_tokens")).longValue());
    assertNotNull(row.get("model"));
}

@Test
void 网关异常计failed轮() throws Exception {
    when(ai.chatRound(anyString(), anyString(), anyList(), anyList(), anyInt()))
            .thenThrow(new RuntimeException("网关超时"));
    long askId = service.ask(...同上);
    等待落库后：assertEquals(0, ai_rounds); assertEquals(1, ai_failed); ok=0;
}
```

（toolUseResp/textResp 为本测试文件既有 fake 响应构造的话直接复用，缺 usage 参数就加 4 参重载。）

`SupportControllerTest` 追加：ask 端点落库 customer/products —— 提问文本含某环境名（EnvironmentStore 预置）与某产品线名（ticketStore.listProductNames 可注入）时，`support_ask.customer` 非空、`support_ask_product` 有对应行。

- [ ] **Step 2: 跑测试确认失败**

请用户手动执行：`mvn.cmd test "-Dtest=SupportAgentLoopTest,SupportControllerTest"` —— 预期 FAIL（usage 未采集、customer 未落库）。

- [ ] **Step 3: 实现**

- `SupportController.ask`（`:400` 附近，M2.1 后行号有移动，以 `boundCustomer` 所在 ask 方法为准）：已有 `customer`（boundCustomer 优先、extractCustomer 回退）与 `extractProducts(question)` 结果，将其透传 `agentService.ask(..., customer, products)`
- `SupportAgentService`：
  - ask 在既有最新签名上加 2 参（customer/products），insert 改调 Task 1 的 6 参签名（actualModel 照旧传入）；既有签名 overload 转发
  - runLoop：开头 `int okRounds = 0; int failRounds = 0; long inTok = 0; long outTok = 0;`
  - while 内 `chatRoundWithFallback(...)` 成功返回后：`okRounds++; inTok += resp.path("usage").path("input_tokens").asLong(0); outTok += resp.path("usage").path("output_tokens").asLong(0);`
  - 外层 catch (Exception e) 进入处：`failRounds++`（异常路径与正常路径都要 updateUsage）
  - 正常收口 update 之后、异常路径 update 之后：`askStore.updateUsage(askId, okRounds, failRounds, inTok, outTok)`（两处都加，照既有 try/catch 兜底风格）

- [ ] **Step 4: 跑测试确认通过**

请用户手动执行：`mvn.cmd test "-Dtest=SupportAgentLoopTest,SupportControllerTest,SupportStoresTest"` —— 预期 PASS。

- [ ] **Step 5: 请用户手动提交**

`git commit -m "feat:智能支持M3 - 提问统计采集落库(token/轮次/模型/客户/产品线)"`

---

### Task 3: SupportStatsStore — 流量 + 效果聚合

**Files:**
- Create: `src/main/java/org/odyssey/store/SupportStatsStore.java`
- Test: `src/test/java/org/odyssey/store/SupportStatsStoreTest.java`（新建）

**Interfaces:**
- Consumes: Task 1 表结构
- Produces:
  - `static class Filter { Long from; Long to; String user; String customer; String product; }` + `static Filter of(...)`（照 TicketStatsStore.Filter.trimToNull 模式）；product 筛选 SQL 为 `EXISTS (SELECT 1 FROM support_ask_product p WHERE p.ask_id = a.id AND p.product = ?)`
  - 按模型聚合直接用 M2.1 已有的 `support_ask.model` 列（`COALESCE(model,'未知')`）
  - `Map<String, Object> overview(Filter f, String granularity)`：granularity ∈ "day"/"week"（非法按 day）
  - 返回键（后续 Task 6 前端契约）：`totalAsks, okAsks, conclusionRate, resolvedCnt, unresolvedCnt, resolveRate, avgRounds, avgElapsedMs, aiRounds, aiFailed, aiCallSuccessRate, askUsers, activeUsers, trend: [{bucket, asks, okAsks}]`
  - 提问人数 `askUsers` = `COUNT(DISTINCT a.user)`；活跃用户 `activeUsers` = 区间内提问 ≥3 次的用户数（SQL：distinct user 中 HAVING COUNT(*) >= 3，口径注释写明，会话数由 transform.totalSessions 提供）

- [ ] **Step 1: 写失败测试**

`SupportStatsStoreTest`（新建，JdbcTransactionTest 既有基类设施照 SupportStoresTest）：预置行覆盖口径矩阵——

```java
// 预置：6 行提问
// ① ok=1 mark=resolved  ② ok=1 mark=unresolved  ③ ok=1 mark=NULL
// ④ ok=0 mark=NULL（失败） ⑤ ok=1 mark=not_issue  ⑥ ok=0 mark=NULL
// ai_rounds 3,2,1,null,2,1  ai_failed 0,0,0,null,0,1  elapsed_ms 1000,2000,3000,null,1500,500
@Test
void 有结论率与解决率分母口径() {
    Map<String, Object> r = store.overview(Filter.of(null, null, null, null, null), "day");
    assertEquals(6L, r.get("totalAsks"));          // 失败也进分母
    assertEquals(4L, r.get("okAsks"));
    assertEquals(4.0 / 6, (Double) r.get("conclusionRate"), 1e-9);
    assertEquals(1L, r.get("resolvedCnt"));
    assertEquals(1L, r.get("unresolvedCnt"));
    assertEquals(0.5, (Double) r.get("resolveRate"), 1e-9);   // 1/(1+1)，not_issue 与 NULL 不进分母
}

@Test
void 平均轮次耗时忽略NULL() {
    Map<String, Object> r = store.overview(Filter.of(null, null, null, null, null), "day");
    assertEquals((3+2+1+2+1) / 5.0, (Double) r.get("avgRounds"), 1e-9);   // 旧行 NULL 不进均值
    assertEquals((1000+2000+3000+1500+500) / 5.0, (Double) r.get("avgElapsedMs"), 1e-9);
    assertEquals(9.0 / 10, (Double) r.get("aiCallSuccessRate"), 1e-9);    // Σrounds/(Σrounds+Σfailed)
    assertEquals(3L, r.get("askUsers"));           // 预置行共 3 个不同 user
    assertEquals(1L, r.get("activeUsers"));        // 仅 1 人提问 ≥3 次
}

@Test
void 日周趋势分组与筛选() {
    // 预置两行不同日（created_at 差 >24h）→ day 趋势 2 桶；user 筛选只命中一行
    // 周粒度同一周的两行合 1 桶
}
```

- [ ] **Step 2: 跑测试确认失败**

请用户手动执行：`mvn.cmd test "-Dtest=SupportStatsStoreTest"` —— 预期编译失败（类不存在）。

- [ ] **Step 3: 实现**

纯 SQL 聚合（JdbcTemplate，中文注释标明口径）：

- 公共 Where 构造（a 为 support_ask 别名）：`a.created_at >= ?` / `<= ?` / `a.user = ?` / `a.customer = ?` / product EXISTS
- 汇总行：`COUNT(*) totalAsks, COALESCE(SUM(a.ok),0) okAsks, SUM(CASE WHEN a.mark='resolved' THEN 1 ELSE 0 END) resolvedCnt, SUM(CASE WHEN a.mark='unresolved' THEN 1 ELSE 0 END) unresolvedCnt, AVG(a.ai_rounds) avgRounds, AVG(a.elapsed_ms) avgElapsedMs, COALESCE(SUM(a.ai_rounds),0) aiRounds, COALESCE(SUM(a.ai_failed),0) aiFailed`
- 趋势：day → `date(a.created_at/1000,'unixepoch','localtime')`；week → `strftime('%Y-%W', a.created_at/1000,'unixepoch','localtime')`；GROUP BY 1 ORDER BY 1，行键 bucket、值 asks/okAsks
- 比率在 Java 算：conclusionRate = okAsks/totalAsks（分母 0 → null）；resolveRate = resolved/(resolved+unresolved)（分母 0 → null）；aiCallSuccessRate 同理；AVG 结果判 null 后转 double（防 NaN 入 JSON）

- [ ] **Step 4: 跑测试确认通过**

请用户手动执行：`mvn.cmd test "-Dtest=SupportStatsStoreTest"` —— 预期 PASS。

- [ ] **Step 5: 请用户手动提交**

`git commit -m "feat:智能支持M3 - 流量与效果SQL聚合"`

---

### Task 4: 转化 + 分布 + 消耗聚合 + SupportStatsController

**Files:**
- Modify: `src/main/java/org/odyssey/store/SupportStatsStore.java`
- Create: `src/main/java/org/odyssey/api/SupportStatsController.java`
- Test: `src/test/java/org/odyssey/store/SupportStatsStoreTest.java`（追加）、`src/test/java/org/odyssey/api/SupportStatsControllerTest.java`（新建）

**Interfaces:**
- Consumes: Task 3 Filter/Where 构造
- Produces（Task 6 前端契约，HTTP 层）：
  - `GET /api/support/stats/overview?from&to&user&customer&product&granularity` → Task 3 overview 输出
  - `GET /api/support/stats/transform?...` → `totalSessions, escalatedSessions, ticketSessions, escalateRate, ticketRate, statusDist: [{status, n}]`
  - `GET /api/support/stats/distribution?...` → `byUser: [{name, n}], byCustomer: [{name, n}], byProduct: [{name, n}]`
  - `GET /api/support/stats/consumption?...` → `byUserToken: [{name, inputTokens, outputTokens, aiRounds}], byModel: [{model, inputTokens, outputTokens, aiRounds}]`
  - `GET /api/support/stats/options` → `users, customers, products`（三个 distinct 列表，供前端下拉）
  - 转化口径（**M2.1 新状态机 open→forwarded→resolved，owner 归属人模型**）：会话 = `chat_session cs WHERE cs.kind='support' AND EXISTS(SELECT 1 FROM chat_message m WHERE m.session_id = cs.id)`；时间筛选用 `cs.created_at`；转研发 = `cs.status='forwarded' OR (cs.status='resolved' AND cs.owner IS NOT NULL AND cs.owner != cs.created_by)`（在途转发 + 转发后解决的历史会话）；转工单 = `cs.ticket_number IS NOT NULL`；状态分布按新状态值 open/forwarded/resolved；两个比率 Java 算（分母 0 → null）
  - 提问人展示名：分布/消耗返回可附带 UserNameStore 映射的显示名（M2.1 新增），非硬性——实现者读该 store 现有用法后决定

- [ ] **Step 1: 写失败测试**

`SupportStatsStoreTest` 追加：

```java
@Test
void 转化口径只计非空支持会话() {
    // 预置：3 个 support 会话（A 有消息+status='forwarded'；B 有消息+ticket_number；C 无消息）
    // 另 1 个 qa 会话有消息（不得计入）
    Map<String, Object> r = store.transform(Filter.of(null, null, null, null, null));
    assertEquals(2L, r.get("totalSessions"));      // 空会话与 qa 会话都不进分母
    assertEquals(1L, r.get("escalatedSessions"));  // A：status='forwarded' 即转研发
    assertEquals(1L, r.get("ticketSessions"));
    assertEquals(0.5, (Double) r.get("escalateRate"), 1e-9);
}

@Test
void 客户未命中归未识别不丢行() {
    // 预置 customer='金斯瑞' 与 customer=NULL 各一行
    List<Map<String,Object>> dist = (List) store.distribution(Filter.of(...)).get("byCustomer");
    // 两行都在：金斯瑞 n=1、未识别 n=1（SQL: COALESCE(NULLIF(TRIM(a.customer),''),'未识别')）
}

@Test
void 产品线分布走子表聚合() {
    // 预置 ask 命中两个产品线 → byProduct 两行各 n=1
}
```

消耗：byUserToken 按人 SUM(input_tokens)/SUM(output_tokens)/SUM(ai_rounds)，model 为 NULL 的行归「未知」（`COALESCE(a.model,'未知')`）。

`SupportStatsControllerTest`（新建，照 SupportControllerTest 基建）：overview/transform/distribution/consumption/options 五端点 200 + 返回键齐全 + 未登录 401（照既有鉴权测试写法）。

- [ ] **Step 2: 跑测试确认失败**

请用户手动执行：`mvn.cmd test "-Dtest=SupportStatsStoreTest,SupportStatsControllerTest"` —— 预期 FAIL。

- [ ] **Step 3: 实现**

- Store 三方法 `transform(Filter)` / `distribution(Filter)` / `consumption(Filter)` + `options()`，全部单条 SQL GROUP BY（分布/消耗 GROUP BY 表达式见测试注释）
- Controller 照 SupportController 风格：`@RequestMapping("/api/support/stats")`，Filter.of 从 request param 组装（from/to 为毫秒时间戳字符串，可空）；注释写明口径引用 spec 统计纪律

- [ ] **Step 4: 跑测试确认通过**

请用户手动执行：`mvn.cmd test "-Dtest=SupportStatsStoreTest,SupportStatsControllerTest,SupportControllerTest"` —— 预期 PASS。

- [ ] **Step 5: 请用户手动提交**

`git commit -m "feat:智能支持M3 - 转化分布消耗聚合与统计API"`

---

### Task 5: 热门问题主题（AI 聚类）

**Files:**
- Modify: `src/main/java/org/odyssey/store/TicketSchemaInitializer.java`（新表 support_topic_cluster）
- Create: `src/main/java/org/odyssey/service/SupportTopicClusterService.java`
- Modify: `src/main/java/org/odyssey/api/SupportStatsController.java`（两端点）
- Test: `src/test/java/org/odyssey/service/SupportTopicClusterServiceTest.java`（新建）

**Interfaces:**
- Consumes: `AiGatewayClient.chat(...)`（照 TicketReportService.clusterTickets 调用方式，模型覆盖用 `ai.clusterModelBody()`）、`TaskExecutor.submit(name, params, user, ctx -> ...)`（照 TicketSummaryService.submitTask:99-104）
- Produces:
  - 表：`support_topic_cluster(id PK AUTOINCREMENT, days INTEGER, corpus_count INTEGER, clusters_json TEXT, updated_by TEXT, updated_at INTEGER)`；每次重跑插新行，读取取最新一行
  - `long runNow(String user, int days)` → taskId；`Map<String, Object> latest()`（无记录返回空 map）
  - 簇 JSON 结构：`[{"topic": "...", "count": N, "askIds": [123, 456]}]`（askIds 已校验真实存在，照 TicketReportService 工单号校验先例）
  - HTTP：`POST /api/support/stats/topics/recluster?days=30`（days 缺省 30，范围 7-90 截断）→ `{taskId}`；`GET /api/support/stats/topics/latest` → latest()
  - 任务状态查询照 ticket-reports 前端轮询既有端点（TaskController 既有设施，本任务不新增）

- [ ] **Step 1: 写失败测试**

`SupportTopicClusterServiceTest`（fake AI 照 TicketReportService 测试既有 fake 模式；若其测试类不便于复用，用 Mockito fake `ai.chat` 返回簇 JSON）：

```java
@Test
void 聚类落库且askId校验真实存在() {
    // 预置 2 条 support_ask（id 1、2），fake AI 返回 [{"topic":"登录失败","count":2,"askIds":[1,2,999]}]
    service.runForTest(user, 30);   // 同步执行任务体的测试入口（照 TicketSummaryService.run 可直调）
    Map<String, Object> latest = store 最新行;
    List<Map<String,Object>> clusters = parse(latest.get("clusters_json"));
    assertEquals(1, clusters.size());
    assertEquals(Arrays.asList(1L, 2L), clusters.get(0).get("askIds"));   // 999 不存在被剔除
    assertEquals(2, latest.get("corpus_count"));
}

@Test
void 语料上限1500行() {
    // 预置 1600 条 → corpus_count == 1500（取最近优先，照 TicketReportService 聚类上限防御）
}

@Test
void AI未配置抛出可读异常() {
    // ai.isConfigured() false → markFailed 语义 / 异常信息含「全局 AI 未配置」
}
```

- [ ] **Step 2: 跑测试确认失败**

请用户手动执行：`mvn.cmd test "-Dtest=SupportTopicClusterServiceTest"` —— 预期编译失败。

- [ ] **Step 3: 实现**

- 服务照 `TicketReportService.clusterTickets`（:352-405）模式：语料行「#askId | user | customer | question 截 200 字」→ 100 行/批分批聚类（prompt 照 :372-375 含「宁可少归并不要硬凑」）→ 簇间归并一次 → 解析 JSON + askId 校验 → 落库；上限 1500 行、AI 配置检查、异常 markFailed 语义照抄对应先例
- DDL 与 migrate 同 Task 1 模式
- 端点：POST 记审计（`auditService.record(user, ..., "智能支持", "主题聚类", ...)` 照 SupportController 既有调用），GET 只读

- [ ] **Step 4: 跑测试确认通过**

请用户手动执行：`mvn.cmd test "-Dtest=SupportTopicClusterServiceTest,SupportStatsControllerTest"` —— 预期 PASS。

- [ ] **Step 5: 请用户手动提交**

`git commit -m "feat:智能支持M3 - 热门问题主题AI聚类"`

---

### Task 6: 前端支持看板页

**Files:**
- Create: `src/main/resources/static/support-dashboard.html`
- Create: `src/main/resources/static/js/support-dashboard.js`
- Modify: `src/main/resources/static/css/style.css`（追加段落 `/* ---------- 支持看板（support-dashboard） ---------- */`，照 ：919 工单看板段落风格）
- Modify: `src/main/resources/static/js/common.js`（DEFAULT_MENUS 加 `{ key: 'support-dashboard', label: '支持看板', url: '/support-dashboard.html' }` 置于「智能支持」之后；`MENU_VERSION` 9→10（M2.1 已把 9 用于项目组设置）；ICONS 加 `'support-dashboard'` 图标行；v9→v10 迁移归位逻辑照 M2.1 的 v8→v9「项目组设置」归位写法）
- Test: 无自动化（静态页无测试设施；以 Step 3 浏览器人工冒烟替代，入口清单在 Step 写明）

**Interfaces:**
- Consumes: Task 3/4/5 的六个 HTTP 端点（键名见各 Produces）

- [ ] **Step 1: 写页面骨架**

`support-dashboard.html` 照 `ticket-dashboard.html` 结构：`data-page="support-dashboard"`、引入 `/js/lib/echarts.min.js` + `/js/common.js` + `/js/support-dashboard.js`。区块自上而下：

```
筛选条：时间范围（近7天/近30天/近90天/自定义 from-to 日期）、提问人/客户/产品线下拉（options 端点）、查询按钮
① 流量：tiles（会话数/提问数/提问人数/活跃用户）+ 日/周切换趋势折线图（echarts）
② 效果：tiles（有结论率/解决率/平均轮次/平均耗时/AI调用成功率）
③ 转化：tiles（转研发率/转工单率）+ 会话状态分布条
④ 分布：提问人/客户/产品线三张条形图 + 热门主题列表（簇名+次数，附「重新聚类」按钮与任务进行中轮询）
⑤ 消耗：按人 token 条形图（输入/输出堆叠）+ 按模型 token 条形图
```

- [ ] **Step 2: 写 JS**

`support-dashboard.js` 照 `ticket-dashboard.js` 既有模式（fetch 封装、echarts init/resize、日期参数拼装）；比率 null 显示「—」；流量 tiles 的「会话数」取 transform.totalSessions、「提问数」取 overview.totalAsks、「提问人数/活跃用户」取 overview.askUsers/activeUsers；热门主题的 recluster POST 后按 taskId 轮询既有任务状态端点，完成后刷新主题区。

- [ ] **Step 3: 人工冒烟（请用户配合）**

本地起服务后请用户确认：菜单出现「支持看板」（老浏览器 localStorage 自动迁移 MENU_VERSION 9）、五组区块渲染、筛选联动、比率分母为 0 显示「—」。样式保持现有蓝色系不动主色。

- [ ] **Step 4: 请用户手动提交**

`git commit -m "feat:智能支持M3 - 统计看板前端页"`

---

### Task 7: 全量回归 + 终审

- [ ] **Step 1: 请用户手动执行全量测试**

`mvn.cmd test`（JDK 17）—— 全绿；不绿则修复后重跑。

- [ ] **Step 2: 全分支终审 + 修复波**

照 M1/M2 惯例：全分支终审（最能力模型 fresh review）→ 修复波 → 复审。输入：本计划 + 台账 progress.md + 全部 M3 变更文件。

- [ ] **Step 3: 部署与真实数据冒烟（请用户执行）**

MCP `odyssey-deploy`（**skip_tests=true**，JDK8 跑测试必挂）→ 启动日志确认 probe-ALTER「已迁移」行（support_ask 6 列 + support_topic_cluster 新表）→ 用真实提问验证：提问后 support_ask 各统计列落值、看板五组数字与库内数据一致、主题聚类任务跑通。

- [ ] **Step 4: 更新记忆**

终审通过后更新 `smart-support-phase3.md`：M3 完成、三期工程全部交付、待统一验收。
