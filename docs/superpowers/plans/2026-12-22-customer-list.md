# 四期客户列表定制 实现计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 客户实体新增 9 个项目属性字段，客户页新增默认「列表」表格视图（筛选/排序/前端分页），详情页以表格展示+编辑，审计自动留痕。

**Architecture:** 后端仅改 Environment 模型（YAML 文件存储自动兼容，无迁移）+ EnvironmentDiff 中文标签；列表/详情全部为前端改造（静态 HTML/JS，无框架），筛选/排序/分页均在客户端完成（存量 <100 条，接口 `detail=true` 全量返回已含新字段）。审计走现有 `EnvironmentDiff` 通用 JSON 树对比，新字段自动覆盖。

**Tech Stack:** Spring Boot + Jackson（snake_case）、每客户一个 YAML 文件；前端原生 JS。

**Spec:** `docs/superpowers/specs/2026-12-22-customer-list-design.md`

## Global Constraints

- 新字段 JSON/YAML 键（snake_case，`@JsonNaming` 自动）：`customer_type`、`deploy_version`、`product_type`(数组)、`project_status`、`project_manager`、`project_branch`、`dev_owner`、`release_plan_owner`（第 9 个字段「客户名称」即现有 `name`，不新增）。
- 枚举固定值：客户类型=`SaaS`/`OP`（新建默认 `OP`）；项目状态=`未启动`/`执行中`/`售后`/`已作废`；产品类型=`QMS`/`DMS`/`TMS`（多选）。
- **人员字段（project_manager / dev_owner / release_plan_owner）存用户账号 `account`**（唯一、稳定）；所有展示处经 `GET /api/users`（返回 `{users:[{account,name,...}]}`）映射显示 `name`，无映射（用户已删）时显示 `account` 本身。
- 必填 5 项：`customer_type`、`deploy_version`、`product_type`（至少选一个）、`project_status`、`project_manager`；**仅保存时校验**（新建与历史记录编辑同规则），存量空值照常展示。
- 每次进列表页**默认「列表」视图**，不做视图持久化记忆；卡片视图（1/2/3 列）保留可切，仅当次会话生效。
- 列表恰好 9 列，客户名称可点进详情，不加额外列；默认排序 `updated_at` 倒序；列头点击排序为前端排序。
- 前端分页：每页默认 20，可切 10/20/50，带「共 N 条」；后端接口不加任何参数。
- 环境块「代码分支」不动；「项目分支」是客户级独立字段，候选=全部客户 `project_branch` 去重（前端拉 `detail=true` 收集），允许自由输入。
- **mvn 与 git 命令一律不自动执行**：运行测试/提交时输出命令让用户手动执行（测试需 JDK 17：`JAVA_HOME` 指向 JDK 17 后 `mvn test`）。

## Review Focus

1. **旧客户 YAML 无新字段**：详情页/列表显示空值不报错、可正常保存其余字段——Task 1 测试钉住，Task 7 走查。
2. **必填为空的存量客户点保存**：逐项提示缺失字段（alert 列出字段名），不静默通过也不 500——Task 6 步骤钉住。
3. **人员字段引用已删除/禁用账号**：列表与详情显示 `account` 本身，不抛错不空白——Task 3/5 验证步骤钉住。
4. **筛选结果为空**：显示「没有匹配的客户」空态，分页条不出现 NaN/负数页码——Task 4 验证步骤钉住。
5. **产品类型（数组）审计粒度**：整组记一条变更（旧值集合→新值集合），不是逐元素 N 条——Task 2 测试钉住。

---

### Task 1: Environment 模型新增 8 个字段

**Files:**
- Modify: `src/main/java/org/odyssey/model/Environment.java`
- Test: `src/test/java/org/odyssey/store/EnvironmentStoreTest.java`

**Interfaces:**
- Produces: `Environment` 新增 getter/setter——`String getCustomerType()/setCustomerType(String)`、`String getDeployVersion()/setDeployVersion(String)`、`List<String> getProductType()/setProductType(List<String>)`、`String getProjectStatus()/setProjectStatus(String)`、`String getProjectManager()/setProjectManager(String)`、`String getProjectBranch()/setProjectBranch(String)`、`String getDevOwner()/setDevOwner(String)`、`String getReleasePlanOwner()/setReleasePlanOwner(String)`。类上已有 `@JsonInclude(NON_NULL)` + `@JsonNaming(SnakeCaseStrategy)`，无需额外注解。

- [ ] **Step 1: 写失败测试**（加在 `EnvironmentStoreTest`，沿用现有 yamlMapper/TempDir 风格）

```java
@Test
void 新项目字段_序列化为snake_case且旧数据缺省为null() throws Exception {
    // a) 存入含新字段的客户，读回断言
    Environment env = new Environment();
    env.setName("字段测试客户");
    env.setCustomerType("OP");
    env.setDeployVersion("release-2025R1.0");
    env.setProductType(Arrays.asList("QMS", "TMS"));
    env.setProjectStatus("执行中");
    env.setProjectManager("zhangsan");
    env.setProjectBranch("release-2025R1.0");
    env.setDevOwner("lisi");
    env.setReleasePlanOwner("wangwu");
    store.create(env);
    Environment loaded = store.get("字段测试客户");
    assertEquals("OP", loaded.getCustomerType());
    assertEquals(Arrays.asList("QMS", "TMS"), loaded.getProductType());
    assertEquals("执行中", loaded.getProjectStatus());
    assertEquals("zhangsan", loaded.getProjectManager());
    assertEquals("wangwu", loaded.getReleasePlanOwner());

    // b) YAML 落盘为 snake_case 键
    String yaml = Files.readString(tempDir.resolve("data").resolve("environments")
            .resolve("字段测试客户.yaml"));
    assertTrue(yaml.contains("customer_type: OP"));
    assertTrue(yaml.contains("project_manager: zhangsan"));

    // c) 旧格式（无新字段）反序列化后全部为 null，且序列化不输出这些键
    Environment legacy = yamlMapper.readValue("name: 老客户\nalias: [旧别名]\n", Environment.class);
    assertNull(legacy.getCustomerType());
    assertNull(legacy.getProjectType());
    String roundTrip = yamlMapper.writeValueAsString(legacy);
    assertFalse(roundTrip.contains("customer_type"));
    assertFalse(roundTrip.contains("release_plan_owner"));
}
```

- [ ] **Step 2: 运行测试确认失败**（提示用户手动执行，JDK 17）：`mvn test -Dtest=EnvironmentStoreTest`
  预期：编译失败（getter/setter 不存在）。

- [ ] **Step 3: 实现**——`Environment.java` 按上面签名加 8 个字段与 getter/setter，中文注释（客户类型/部署版本/产品类型/项目状态/项目经理/项目分支/开发负责人/发布计划负责人，四期新增）。只加字段，不改任何现有代码。

- [ ] **Step 4: 运行测试确认通过**：`mvn test -Dtest=EnvironmentStoreTest`；再跑 `mvn test -Dtest=EnvironmentControllerTest,EnvironmentDiffTest` 确认无回归。

- [ ] **Step 5: 提交**（提示用户手动执行）：`git add src/main/java/org/odyssey/model/Environment.java src/test/java/org/odyssey/store/EnvironmentStoreTest.java && git commit -m "feat: 客户实体新增四期项目属性字段"`

### Task 2: 审计日志中文标签

**Files:**
- Modify: `src/main/java/org/odyssey/service/EnvironmentDiff.java`（LABELS 静态块，约 32-70 行）
- Test: `src/test/java/org/odyssey/service/EnvironmentDiffTest.java`

**Interfaces:**
- Consumes: Task 1 的 Environment 字段。`EnvironmentDiff.changes()` 是通用 JSON 树对比，新字段自动参与，仅需补标签。
- Produces: 审计 `module` 形如 `基本信息→项目经理`（顶层字段统一归「基本信息」前缀，现有 `pathLabels` 逻辑，无需改动）。

- [ ] **Step 1: 写失败测试**

```java
@Test
void 四期新字段_审计标签与数组整体记录() {
    Environment before = new Environment();
    before.setName("审计客户");
    before.setProjectManager("zhangsan");
    before.setProductType(Arrays.asList("QMS"));

    Environment after = new Environment();
    after.setName("审计客户");
    after.setProjectManager("lisi");
    after.setProductType(Arrays.asList("QMS", "DMS"));
    after.setCustomerType("OP");

    List<Change> result = changes(before, after);
    Change mgr = result.stream().filter(c -> "项目经理".equals(c.getField())).findFirst().orElseThrow();
    assertEquals("基本信息→项目经理", mgr.getModule());
    assertEquals("zhangsan → lisi", mgr.getOldValue() + " → " + mgr.getNewValue());
    // 产品类型数组整体一条，不是逐元素多条
    assertEquals(1, result.stream().filter(c -> "产品类型".equals(c.getField())).count());
    Change pt = result.stream().filter(c -> "产品类型".equals(c.getField())).findFirst().orElseThrow();
    assertEquals("QMS", pt.getOldValue());
    assertEquals("QMS、DMS", pt.getNewValue()); // 标量数组顿号连接（render 现有行为）
    Change ct = result.stream().filter(c -> "客户类型".equals(c.getField())).findFirst().orElseThrow();
    assertEquals("新增", ct.getAction());
}
```

- [ ] **Step 2: 运行确认失败**（用户手动）：`mvn test -Dtest=EnvironmentDiffTest`，预期断言失败（字段名显示为英文键）。

- [ ] **Step 3: 实现**——`LABELS` 静态块追加 8 条：`customer_type→客户类型`、`deploy_version→部署版本`、`product_type→产品类型`、`project_status→项目状态`、`project_manager→项目经理`、`project_branch→项目分支`、`dev_owner→开发负责人`、`release_plan_owner→发布计划负责人`。

- [ ] **Step 4: 运行确认通过**：`mvn test -Dtest=EnvironmentDiffTest`。

- [ ] **Step 5: 提交**（用户手动）：`git commit -m "feat: 审计日志覆盖四期客户新字段的中文标签"`

### Task 3: 列表页「列表」视图——表格、默认视图、分页

**Files:**
- Modify: `src/main/resources/static/index.html`
- Modify: `src/main/resources/static/js/index.js`
- Modify: `src/main/resources/static/css/style.css`（表格/分页样式，沿用现有深蓝+蓝色风格，不动整体配色）

**Interfaces:**
- Consumes: `GET /api/environments?kw=&detail=true`（返回已含新字段）、`GET /api/users`。
- Produces: `state.data`（全量客户数组）、`filteredData()`（筛选+排序后数组，Task 4 只改其内部）、`renderTable()`、`renderPager()`；`accountName(account)` 函数（account→显示名映射，无映射回退 account，Task 4/5 复用同逻辑）。
- 交互约束：每次加载**默认列表视图**；现有 `localStorage` 列数记忆逻辑（index.js:14-30）移除持久化，卡片按钮仅当次生效。

- [ ] **Step 1: index.html**——`#list-cols` 按钮组**前面**加 `<button type="button" data-view="table" class="active">列表</button>`（文字按钮，与图标按钮同组）；`#env-list` 之前加表格容器 `<div id="env-table" class="hidden"></div>` 与分页条 `<div id="pager" class="table-pager"></div>`。
- [ ] **Step 2: index.js**——页面加载即拉全量 `detail=true` 存 `state.data`；拉 `/api/users` 建 `userMap`（account→name）；`data.view` 默认 `'table'`：列表视图渲染 9 列表格（列序=设计文档字段表：客户名称/客户类型/部署版本/产品类型/项目状态/项目经理/项目分支/开发负责人/发布计划负责人），空值显示 `—`，产品类型顿号连接，人员列用 `accountName()`；客户名称单元格 `<a href="/env.html?name=...">`。点卡片视图按钮时隐藏表格、按现有 `renderEnvCard` 渲染卡片；默认不激活任何卡片列按钮。
- [ ] **Step 3: 分页**——`pageSize` 默认 20，分页条含「共 N 条」、每页条数下拉（10/20/50）、上一页/下一页+页码；筛选变化时回第 1 页（Task 4 接线）。
- [ ] **Step 4: 验证**——用户手动启动应用（或提示用户执行），浏览器检查：进页面默认表格；卡片按钮可切回卡片、刷新后回表格；不足 100 条数据下分页页码正确；无新字段的老客户对应列显示 `—`；人员列显示姓名（无映射账号显示账号本身）。
- [ ] **Step 5: 提交**（用户手动）：`git commit -m "feat: 客户页新增默认列表表格视图与前端分页"`

### Task 4: 列表页查询条件区与列头排序

**Files:**
- Modify: `src/main/resources/static/index.html`（搜索框下方加 `#filter-bar`）
- Modify: `src/main/resources/static/js/index.js`
- Modify: `src/main/resources/static/css/style.css`

**Interfaces:**
- Consumes: Task 3 的 `state.data`、`accountName()`、`renderTable()`。
- Produces: `applyFilters()`（读条件→过滤→排序→分页→渲染，列表数据唯一入口）；筛选控件 id：`f-customer-type`、`f-deploy-version`、`f-product-type`、`f-project-status`、`f-project-manager`、`f-dev-owner`、`f-project-branch`；排序状态 `state.sort = { key: 'updated_at', dir: 'desc' }`。

- [ ] **Step 1: 查询条件区**（搜索框下方一行，带「重置」按钮）——8 个可查字段控件：客户类型单选下拉（全部/SaaS/OP）；部署版本文本模糊（不区分大小写 contains）；产品类型多选下拉（自制 checkbox 展开组，选值含任一即命中）；项目状态多选下拉（同组件，四档全选=不限）；项目经理/开发负责人普通 `<select>`（选项来自 `/api/users`，显示 `name（account）`、值=account，前端头部加「全部」）；项目分支 `<input>` + `<datalist>`（候选=`state.data` 的 `project_branch` 去重，模糊 contains）。任一条件变化即触发 `applyFilters()`（150ms debounce），重置按钮清空全部条件。
- [ ] **Step 2: 列头排序**——9 列表头点击切换该列 `asc/desc`（同列再点反向）；默认 `updated_at desc`（数据来自后端已排序，未点列头时保持）。人员列按 `account` 排，产品类型按首值排，其余按显示值 `localeCompare('zh')`。
- [ ] **Step 3: 验证**——浏览器走查：各条件单独/组合过滤正确；重置恢复全量；筛选到 0 条时空态提示「没有匹配的客户」且分页条隐藏（不出现 NaN）；列头排序正反向正确。
- [ ] **Step 4: 提交**（用户手动）：`git commit -m "feat: 客户列表查询条件区与列头排序"`

### Task 5: 详情页项目信息表格（查看态/编辑态/人员弹窗）

**Files:**
- Modify: `src/main/resources/static/js/env.js`（renderBasic 之后插入 `renderProjectInfo()`；`init()` 中 `renderBasic()` 后调用；`collectAll()` 扩展 `product_type`）
- Modify: `src/main/resources/static/css/style.css`

**Interfaces:**
- Consumes: `state`（Environment）、`fieldRow(label, path, opts)`（env.js:46，简单文本控件复用）、`sharedDatalist(id, options)`（env.js:142，分支候选）、`collectAll()`/`getPath()/setPath()`、`GET /api/users`、`GET /api/environments?detail=true`（分支候选）。
- Produces: `renderProjectInfo(editing)`；人员弹窗 `openPeoplePicker(current, cb)`（cb 回填所选 account）；新建模式（`isNew`）直接进入编辑态。
- 展示规则：编辑态与查看态都渲染在「别名」行之后、「标签」区之前（`#basic-section` 末尾追加）；表格标题行右侧按钮：查看态显示「编辑」→ 进编辑态；编辑态显示「取消」→ 重渲染查看态丢弃修改。**保存只有一条通道**：页面现有统一保存按钮（`#save-btn` → collectAll → PUT），保存成功后 `init()` 重渲染自然回到查看态，不另设表格级保存按钮。

- [ ] **Step 1: 查看态表格**——2 列网格（字段名/值）9 行：产品类型顿号连接；3 个人人员段用 `accountName()`；空值显示 `—`。标题「项目信息」+「编辑」按钮。
- [ ] **Step 2: 编辑态控件**（全部带 `data-path`，接现有 collectAll 通道）：`customer_type` select（SaaS/OP，默认 OP 仅新建时预填）；`deploy_version` 复用 `fieldRow`；`product_type` 复选组（checkbox，值 QMS/DMS/TMS）；`project_status` select 四档；`project_manager`/`dev_owner`/`release_plan_owner` 只读 input+「选择」按钮（触发 `openPeoplePicker`）；`project_branch` input+`sharedDatalist('branch-candidates', ...)`。
- [ ] **Step 3: 人员弹窗**——遮罩+面板：搜索框（按 name/account 过滤）+ 用户列表（`name（account）`，禁用账号置灰但可选）+ 单击选中回调关闭；复用于三个人员字段。
- [ ] **Step 4: collectAll 扩展**——`product_type` 复选组按 `data-path="product_type"` 收集为**数组**（勾选项集合，空则 `undefined`），模式同 alias 的特殊处理（env.js:162-167）。
- [ ] **Step 5: 新建模式**——`isNew` 时渲染编辑态且 `customer_type` 预置 `OP`。
- [ ] **Step 6: 验证**——浏览器走查：详情页表格位置（别名下、标签上）；编辑→改值→保存→重渲染新值；取消不落盘；弹窗选人回填；老客户（无新字段）打开不报错、显示 `—`。
- [ ] **Step 7: 提交**（用户手动）：`git commit -m "feat: 客户详情页项目信息表格与人员选择弹窗"`

### Task 6: 保存必填校验

**Files:**
- Modify: `src/main/resources/static/js/env.js`（`#save-btn` 处理器，env.js:1002 起）

**Interfaces:**
- Consumes: Task 5 编辑态控件与 `state`。
- Produces: 保存前校验 5 个必填项（`customer_type`、`deploy_version`、`product_type` 非空数组、`project_status`、`project_manager`），缺失时 `alert('以下必填项未填写：' + 缺失字段中文名列表)` 并**中断保存**（不发 PUT）。

- [ ] **Step 1: 实现**——在现有 `state.name` 校验（env.js:1006）之前插入必填校验；字段中文名映射：客户类型/部署版本/产品类型/项目状态/项目经理。
- [ ] **Step 2: 验证**——浏览器走查：新建客户清空任一必填项点保存 → alert 列出全部缺失项、不发请求；补齐后保存成功；存量必填全空的客户不做任何修改时列表照常展示（校验只发生在保存动作）。
- [ ] **Step 3: 提交**（用户手动）：`git commit -m "feat: 客户保存时校验四期必填字段"`

### Task 7: 全链路验收

**Files:** 无新改动，只验证与修复。

- [ ] **Step 1: 后端回归**（用户手动，JDK 17）：`mvn test` 全量通过。
- [ ] **Step 2: 浏览器走查**（用户手动或截图辅助）：设计文档「页面形态」逐条核对——列表默认视图/9 列/排序/分页/8 条件筛选/重置；详情表格位置与编辑流；新建含新字段+默认 OP+必填拦截；审计日志出现 `基本信息→客户类型` 等新条目且旧值→新值正确。
- [ ] **Step 3: 部署验收**（可选，用户同意后用 `deploy_odyssey`，`skip_tests=false` 需 JDK17 环境注意——按 memory 建议传 `skip_tests=true` 由本地已验证兜底）。
