# 拆除反向隧道/中继机制 — 实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 四条上游（Jenkins/ONES/AI 网关/GitLab）已全部直连，彻底删除 Odyssey 中的 HTTP 中继与 SSH 反向隧道机制（代码、前端、测试、配置、服务器系统层）。

**Architecture:** 纯拆除型重构：先改四个消费方（Jenkins/ONES/AI/GitLab 客户端收敛为纯直连），再删六个核心类与五个测试，然后清理前端与配置，最后是部署与服务器系统层清理。各客户端删掉多线路 failover 骨架后，业务逻辑（Cookie 管理、crumb、限速、重试）保持不变。

**Tech Stack:** Java 8 + Spring Boot 2.7（Maven）、原生 HTML/JS 前端、Ubuntu 服务器（systemd/sshd）、Docker Compose 部署。

**Spec:** `docs/superpowers/specs/2026-11-24-teardown-relay-tunnel-design.md`（已批准，随计划一起阅读）

## Global Constraints

- **git 命令一律由用户手动执行**：每个任务的提交步骤只输出建议命令，提示用户执行，AI 不得自行运行 git（用户全局规则）
- **mvn 命令需先征得用户同意**：Task 10 的编译/测试门禁由用户执行（或经用户同意后由 AI 用 `cmd.exe /c "D:\apache-maven-3.8.3-bin\apache-maven-3.8.3\bin\mvn.cmd ..."` 执行）
- **代码注释使用中文**（用户全局规则）
- **保留 `personal.html` 中未提交的本地修改**（AI Key 申请流程提示，2026-11-24 加入）——Task 7 编辑该文件时不得覆盖
- 不改动 GitLab/预修复单/Jenkins/ONES/AI 的业务逻辑本身；`OnesClient` 的 GraphQL 抖动重试（SHAKE_*）保留
- 反目标（出现即失败）：登录被破坏；任一上游功能回归；SSH 免密部署通道失效

## Review Focus

1. **登录流程**：`ensureTunnel` 前置检查删除后，登录必须直达 `/api/auth/login`；前端不得残留对已删端点 `/tunnel-status`、`/tunnel-script` 的任何调用 → Task 6 的 grep 清零步骤钉住
2. **GitLab 直连等价性**：`RelayConnection.open(url)` → `new URL(url).openConnection()` 必须保持超时/头部行为一致 → Task 4 保留原有 setConnectTimeout/setRequestProperty 设置不动，只换连接创建方式
3. **Jenkins Cookie 管理**：去掉 `instanceof RelayConnection` 分支后，`applyCookies`/`storeCookies` 对直连连接的行为必须与原先完全一致 → Task 1 中只删分支判断，不动存储逻辑
4. **ONES 单线路失败语义**：删掉 sweep 重扫后，连接层失败直接抛出（原来扫 7 轮）；GraphQL 抖动重试（SHAKE_*，fetchTaskAttachmentsBatch）不受影响 → Task 2 只删 SWEEP 常量与外层循环，SHAKE 逻辑一行不动
5. **卸载脚本进程匹配**：三组 wmic 匹配串必须精准（`relay-agent.jar` / `start-relay.bat` / `.odyssey-tunnel`），不能误杀用户其他 java/ssh 进程 → Task 8 按设计文档 E 节原文逐字落地

---

### Task 1: JenkinsService 与 JenkinsProperties 收敛为纯直连

**Files:**
- Modify: `src/main/java/org/odyssey/service/JenkinsService.java`（44-52、53-104、130-177 区段）
- Modify: `src/main/java/org/odyssey/config/JenkinsProperties.java`

**Interfaces:**
- Consumes: 无
- Produces: `JenkinsService` 对外方法签名全部不变（`getBaseUrl()`、`authenticate()`、`fetchViews()`、`executeScript()` 等被 `JenkinsController`/`AuthController` 调用，签名不可改）

- [ ] **Step 1: `JenkinsService` 删除中继/隧道引用**

具体改动（行号为当前文件实际行号）：
- 删字段 `lastGoodBase`（46-47 行）
- 删 `candidateBaseUrls()` 整个方法（136-155 行），`forAnyBase`（158-173 行）改为单线路直调：取 `props.getBaseUrl()`（空则抛原 `IllegalStateException("未配置 Jenkins 连接（jenkins.base-url）")`），成功即返回，连接层异常直接包装为 `IllegalStateException("Jenkins 连接：" + e.getMessage(), e)` 抛出——不再有循环与线路切换
- 删 `applyCookies`/`storeCookies` 中的 `if (conn instanceof RelayConnection) { return; }` 分支（63-65、82-84 行），其余存储逻辑一行不动
- 删 53-58 行方法注释中「中继线路由 RelayConnection 按同样的口径自行管理」一句
- 全文 `RelayConnection.open(...)` 调用（202、229、267 行）改为 `HttpURLConnection conn = (HttpURLConnection) new java.net.URL(url).openConnection();`，其余连接参数设置（method/timeout/header）原样保留
- 删 `import org.odyssey.service.RelayConnection;`（如存在）

- [ ] **Step 2: `JenkinsProperties` 删除隧道字段**

删 `tunnelStart`/`tunnelEnd`/`tunnelPort`/`tunnelContext` 四个字段及其 getter/setter（15-61 行），类注释相应更新（去掉隧道候选描述）。

- [ ] **Step 3: grep 验证**

Run: `Grep pattern "RelayConnection|lastGoodBase|tunnel" path src/main/java/org/odyssey/service/JenkinsService.java src/main/java/org/odyssey/config/JenkinsProperties.java`
Expected: 零命中（不含无关词如注释里残留，注释也需清理）

- [ ] **Step 4: 提示用户提交**

建议命令（提示用户手动执行）：
```bash
git add src/main/java/org/odyssey/service/JenkinsService.java src/main/java/org/odyssey/config/JenkinsProperties.java
git commit -m "refactor: Jenkins 客户端收敛为纯直连，移除中继/隧道候选线路"
```

### Task 2: OnesClient 收敛为纯直连

**Files:**
- Modify: `src/main/java/org/odyssey/service/OnesClient.java`（67-126、195-215、379-386 区段）

**Interfaces:**
- Produces: `OnesClient` 对外方法签名全部不变；`candidateBaseUrls()` 可保留但只返回单元素列表 `List.of(ONES_BASE_URL)`（JDK8 用 `Collections.singletonList`）——或直接内联，二选一以改动最小为准

- [ ] **Step 1: 删除中继/隧道线路**

- 删 `lastGoodBase` 字段（73 行）、`RELAY_BASE_URL`（76 行）、`relayBaseOf` 方法（78-86 行）
- 删 `TUNNEL_PORT`/`TUNNEL_SLOT_MIN`/`TUNNEL_SLOT_MAX`（89-91 行）；`intProp`（103-111 行）若无其他使用一并删除（先 grep `intProp` 确认）
- 删 `SWEEP_MAX`/`SWEEP_PAUSE_MS`（94-95 行）及 `forAnyEndpoint` 中的 sweep 外层循环（200-215 行附近）——连接层失败直接抛出；**SHAKE_* 与 fetchTaskAttachmentsBatch 的抖动重试一行不动**
- `candidateBaseUrls()`（113-126 行）收敛为直连单线路（见 Produces）
- 删 67-72 行方法注释中的中继/隧道描述，改为「直连（服务器已放行 10.10.191.213:80）」
- 删 384 行 `endpoints.add("relay://" + hostPort + pathAndQuery);`（379-386 行的附件下载端点列表，只留直连一行）

- [ ] **Step 2: grep 验证**

Run: `Grep pattern "relay|tunnel|TUNNEL|SWEEP|lastGoodBase" path src/main/java/org/odyssey/service/OnesClient.java -i`
Expected: 零命中

- [ ] **Step 3: 提示用户提交**

建议命令：`git commit -m "refactor: OnesClient 移除中继/隧道候选线路，收敛为直连"`

### Task 3: AiGatewayClient 收敛为纯直连

**Files:**
- Modify: `src/main/java/org/odyssey/service/AiGatewayClient.java`（50-54、56-57、97-133、305-312、339-360、471-474 区段）

**Interfaces:**
- Produces: `doOnce` 私有方法签名变化：删去 `String hostHeader` 参数（变为 `doOnce(UserConfig cfg, String url, String system, List<...> messages, ...)`，以现文件实际签名为准，只减 hostHeader）；调用方（312 行）同步改

- [ ] **Step 1: 删除多线路机制**

- 删 `TUNNEL_PORT`/`TUNNEL_SLOT_MIN`/`TUNNEL_SLOT_MAX`/`TUNNEL_HOST`（51-54 行）
- 删 `Route` 内部类（97-106 行）与 `candidateRoutes`（113-133 行）、`lastGoodBase`（56-57 行）
- 305-312 行调用处改为单次直连调用：`String url = trimEnd(cfg.getAiBaseUrl(), '/') + "/v1/messages";` 然后直接 `doOnce(cfg, url, ...)`；保留原有的 AI 配置缺失校验（282 行）与调用层重试（round 逻辑）不动
- `doOnce` 删 `hostHeader` 参数及 351 行的 Host 头设置块
- 删 `RelayConnection.open` 引用（343、473 行）→ 同 Task 1 的标准直连写法
- 108-111 行候选线路注释一并删除；34 行、50 行类注释中的隧道描述清理

- [ ] **Step 2: grep 验证**

Run: `Grep pattern "relay|TUNNEL|Route|hostHeader|lastGoodBase" path src/main/java/org/odyssey/service/AiGatewayClient.java`
Expected: 零命中（`routes` 局部变量一并消除）

- [ ] **Step 3: 提示用户提交**

建议命令：`git commit -m "refactor: AiGatewayClient 移除中继/隧道候选线路与 Host 头改写"`

### Task 4: GitLabClient 改直连

**Files:**
- Modify: `src/main/java/org/odyssey/service/GitLabClient.java:312`

**Interfaces:**
- Produces: 无签名变化（仅连接创建方式替换）

- [ ] **Step 1: 替换连接创建**

312 行 `HttpURLConnection conn = RelayConnection.open(url);` 改为 `HttpURLConnection conn = (HttpURLConnection) new java.net.URL(url).openConnection();`。**Review Focus 2**：该方法内既有的 setConnectTimeout/setReadTimeout/setRequestProperty 等调用一律不动。文件内如有其他 `RelayConnection` 引用（grep 确认当前仅 1 处）同样处理；删对应 import。

- [ ] **Step 2: grep 验证**

Run: `Grep pattern "RelayConnection" path src/main/java`
Expected: 仅剩 AuthController/RelayController 等待删文件中的引用（Task 5 处理）；`GitLabClient.java` 零命中

- [ ] **Step 3: 提示用户提交**

建议命令：`git commit -m "refactor: GitLabClient 改为标准直连"`

### Task 5: 删除核心类、测试与 API 端点

**Files:**
- Delete: `src/main/java/org/odyssey/service/TunnelService.java`、`service/RelayService.java`、`service/RelayConnection.java`、`service/SshKeyGen.java`、`agent/RelayAgentMain.java`（agent 目录整个删除）、`api/RelayController.java`
- Delete: `src/test/java/org/odyssey/service/TunnelServiceTest.java`、`RelayServiceTest.java`、`RelayConnectionTest.java`、`RelayServiceResultHeadersTest.java`、`SshKeyGenTest.java`
- Modify: `src/main/java/org/odyssey/api/AuthController.java`（5-6、44-52、104-125 行）
- Modify: `src/main/java/org/odyssey/config/WebMvcConfig.java:24`
- Modify: `src/main/java/org/odyssey/OdysseyApplication.java`（17-19 行）

- [ ] **Step 1: AuthController 删隧道端点与依赖**

- 删 import（5-6 行 `RelayService`/`TunnelService`）、字段（44-45 行）、构造参数与赋值（48、51 行）
- 删 `GET /tunnel-status`（107-109 行）与 `GET /tunnel-script`（118-125 行）两个端点及 104 行分组注释

- [ ] **Step 2: WebMvcConfig 删放行规则**

24 行 `.excludePathPatterns("/api/auth/**", "/api/relay/**")` → `.excludePathPatterns("/api/auth/**")`；9 行类注释中 relay 描述删除。

- [ ] **Step 3: OdysseyApplication 删系统属性**

17-19 行 `System.setProperty("sun.net.http.allowRestrictedHeaders", "true")` 及其注释删除（先 grep 全仓确认无其他 `allowRestrictedHeaders`/Host 头改写引用，Task 3 已删 AiGatewayClient 的使用处）。

- [ ] **Step 4: 删除文件**

删除上述 6 个主类（含 `agent/` 目录）与 5 个测试文件。注意：`mvn-test.log` 等 git 跟踪日志本任务不动（Task 9 处理）。

- [ ] **Step 5: grep 验证**

Run: `Grep pattern "TunnelService|RelayService|RelayConnection|RelayAgentMain|SshKeyGen|RelayController" path src/`
Expected: 零命中（`mvn-test.log` 中的历史输出不算）

- [ ] **Step 6: 提示用户提交**

建议命令：`git commit -m "refactor: 删除中继/隧道核心类、API 端点与测试"`

### Task 6: 登录页去隧道化 + 卸载公告

**Files:**
- Modify: `src/main/resources/static/login.html`（25、30-35 行）
- Modify: `src/main/resources/static/js/login.js`（13-100 行区段）
- Modify: `src/main/resources/static/css/style.css`（836-874 行）

**Interfaces:**
- Produces: 登录提交按钮的 handler 直接 POST `/api/auth/login`（不经任何前置检查）；`#tunnel-*` 元素全部消失

- [ ] **Step 1: login.js 重写登录流程**

删除：`tunnelSkipped`（13 行）、`getMask`（16 行）、`setMaskText`（20 行）、mask 显隐函数（24-28 行）、`downloadTunnelScript`（30-34 行）、`tunnelUp`（48 行）、`ensureTunnel`（57-100 行附近）。登录 submit handler 中对 `ensureTunnel(username)` 的调用改为直接进入原有认证流程（登录成功/失败分支逻辑保留不动）。

- [ ] **Step 2: login.html 删隧道元素**

删 25 行「重新下载初始化脚本」链接、30-35 行 `#tunnel-mask` 整块。在原 25 行位置改为卸载公告一行：

```html
<p class="page-hint">系统已升级直连，旧版代理可退役：<a id="uninstall-download" href="/uninstall-relay.bat" download>下载卸载脚本</a>，双击运行即可清理。</p>
```

- [ ] **Step 3: style.css 删遮罩样式**

删 `.tunnel-mask`、`.tunnel-mask.hidden`、`.tunnel-mask-box`、`.tunnel-mask-box h2`、`.tunnel-mask-box p`、`.tunnel-mask-box a`（836-874 行）。

- [ ] **Step 4: grep 验证**

Run: `Grep pattern "tunnel" path src/main/resources/static/js/login.js src/main/resources/static/login.html -i`
Expected: 仅剩 `uninstall-download` 相关（无 tunnel 字样）；`style.css` 零命中

- [ ] **Step 5: 提示用户提交**

建议命令：`git commit -m "refactor: 登录页移除隧道前置检查与遮罩，新增代理卸载公告"`

### Task 7: 个人页去隧道化

**Files:**
- Modify: `src/main/resources/static/personal.html`（约 118-127 行隧道区块）
- Modify: `src/main/resources/static/js/personal.js`（10、15-44 行）

⚠️ **该文件有未提交的本地修改（AI Key 申请流程提示），编辑时不得覆盖任何已有改动。**

- [ ] **Step 1: personal.html 删隧道区块**

删「隧道/代理状态」区块（`#tunnel-state`、`#tunnel-redownload` 所在的 div，约 118-127 行）。

- [ ] **Step 2: personal.js 删相关逻辑**

删 `refreshTunnelState()` 函数（15-30 行）、10 行的调用、32-44 行的两个事件监听（`tunnel-redownload` 点击下载）。**不动 AI 配置相关代码（50-97 行 ucfg-* 逻辑）。**

- [ ] **Step 3: grep 验证**

Run: `Grep pattern "tunnel" path src/main/resources/static/personal.html src/main/resources/static/js/personal.js -i`
Expected: 零命中；且 `grep -c "Key 申请流程" personal.html` = 1（确认提示仍在）

- [ ] **Step 4: 提示用户提交**

建议命令：`git commit -m "refactor: 个人页移除隧道状态区块"`

### Task 8: 新增一键卸载脚本

**Files:**
- Create: `src/main/resources/static/uninstall-relay.bat`

**Interfaces:**
- Consumes: Task 6 登录页公告中的 `/uninstall-relay.bat` 链接

- [ ] **Step 1: 按设计文档 E 节逐字创建脚本**

内容以 `docs/superpowers/specs/2026-11-24-teardown-relay-tunnel-design.md` E 节代码块为准（三组 wmic 进程终止 + 删两个启动项 vbs + `rd /s /q` 目录 + 完成提示与 pause），编码为 ASCII/GBK 兼容（脚本内注释用中文时保存为 GBK 或改用英文注释避免乱码——以「双击运行不乱码」为准，实现者可把注释改为英文）。文件末尾确保 CRLF 换行。

- [ ] **Step 2: 验证可下载**

Run: 本地启动应用或部署后 `curl -s -o /dev/null -w "%{http_code}" http://127.0.0.1:8787/uninstall-relay.bat`
Expected: 200（静态资源默认放行，无需额外配置——审查已确认 AuthInterceptor 只拦 `/api/**`）

- [ ] **Step 3: 提示用户提交**

建议命令：`git commit -m "feat: 新增中继代理一键卸载脚本"`

### Task 9: 仓库杂项清理

**Files:**
- Delete（git rm，由用户执行）: `mvn-compile.log`、`mvn-package.log`、`mvn-test.log`
- Modify: `.gitignore`（追加 `mvn-*.log`）

- [ ] **Step 1: .gitignore 追加一行** `mvn-*.log`（文件不存在则创建）
- [ ] **Step 2: 提示用户执行 git rm**：`git rm --cached mvn-compile.log mvn-package.log mvn-test.log && rm mvn-*.log` 后提交
- [ ] **Step 3: CONTEXT.md / docs 隧道表述检查**：grep `隧道|中继|tunnel|relay` 于 `CONTEXT.md`、`docs/**`（排除 `docs/superpowers/` 下本任务的 spec/plan），将过时表述改为「直连」；改动随本任务提交

### Task 10: 全量编译与测试门禁（用户执行）

- [ ] **Step 1: 提示用户执行**

```bat
cmd.exe /c "D:\apache-maven-3.8.3-bin\apache-maven-3.8.3\bin\mvn.cmd clean package"
```

Expected: BUILD SUCCESS（需 JDK 17 环境，见记忆 `mvn-location`）。若编译错误，按报错回到对应 Task 修复。

- [ ] **Step 2: 全局残留清零检查**

Run: `Grep pattern "tunnel-status|tunnel-script|/api/relay|relay://|RelayConnection|TunnelService|RelayService|RelayAgentMain" path src/ -i`
Expected: 除 `docs/superpowers/` 外零命中

### Task 11: 导出代理清单 → 部署 → 功能抽查

- [ ] **Step 1: 导出 agents.json 用户清单（部署前）**

```bash
ssh mingdu@10.0.106.110 "sudo cat ~/odyssey/data/relay/agents.json" | tee relay-agents-backup.json
```

把清单（用户名列表）报给用户，供企微定向提醒跑卸载脚本。

- [ ] **Step 2: 部署生产**

征得用户同意后调用 MCP `deploy_odyssey`（测试已在 Task 10 由用户跑过，传 `skip_tests=true`）。健康检查通过后抽查四个功能（与用户确认或在浏览器验证）：登录、Jenkins 视图、ONES 同步、AI 问答、预修复单 GitLab 取数。

- [ ] **Step 3: 提示用户提交（如部署中有临时改动）**

### Task 12: 服务器系统层清理（部署成功后）

- [ ] **Step 1: systemd 单元清理**

```bash
ssh mingdu@10.0.106.110 "sudo systemctl disable --now odyssey-tunnel-keys.path odyssey-tunnel-keys.service && sudo rm /etc/systemd/system/odyssey-tunnel-keys.{path,service} && sudo systemctl daemon-reload"
```
验证：`systemctl list-units --all | grep tunnel` 零命中。

- [ ] **Step 2: sshd 配置清理（高危，按设计文档 G2 流程）**

先备份 `sudo cp /etc/ssh/sshd_config /etc/ssh/sshd_config.bak-teardown`，删除 `Match User odyssey-tunnel` 段（149-154 行附近），**`sudo sshd -t` 校验通过后**才 `sudo systemctl reload sshd`；随后验证本机 SSH 免密仍可用（跑一条 `ssh mingdu@10.0.106.110 "echo ok"`）。

- [ ] **Step 3: 系统账号删除**

先确认无其他单元/cron 以 `odyssey-tunnel` 运行（`sudo crontab -l -u odyssey-tunnel 2>&1`、`grep -r odyssey-tunnel /etc/systemd/system/`），然后 `sudo userdel -r odyssey-tunnel`（home 目录随删）。

- [ ] **Step 4: 数据目录归档**

```bash
ssh mingdu@10.0.106.110 "cd ~/odyssey/data && sudo tar czf ~/odyssey/tunnel-relay-archive-20261124.tar.gz tunnel relay && sudo rm -rf tunnel relay"
```
归档文件放 `~/odyssey/`（数据 volume 之外），保留不删。

- [ ] **Step 5: docker-compose 清理隧道环境变量**

删除 `ODYSSEY_TUNNEL_SSH_HOST`、`ODYSSEY_TUNNEL_HOST_KEY` 两行及注释（9-13 行区段），`sudo docker compose up -d` 重建，健康检查通过。注意：**不要动 `extra_hosts` 两行与 `JENKINS_BASE_URL`**。

- [ ] **Step 6: 最终验证**

`systemctl` 无残留单元、sshd 配置干净、登录与四上游功能抽查通过；向用户汇报拆除完成与卸载脚本提醒清单。
