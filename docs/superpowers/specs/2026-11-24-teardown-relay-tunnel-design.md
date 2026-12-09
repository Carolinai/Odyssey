# 拆除 SSH 反向隧道 / 中继机制 — 设计文档

日期：2026-11-24
状态：待用户批准
分支：feature_workorder

## 背景与动机

Odyssey 生产服务器（10.0.106.110）过去因出网受限，依赖两条「借道用户电脑」的线路访问上游：

1. **HTTP 中继**（主用）：用户电脑常驻中继代理 `RelayAgentMain`，轮询 `/api/relay/poll` 代发上游请求（`RelayService` 调度）。
2. **SSH 反向隧道**（兜底）：用户 SSH 连服务器，携带三条转发 `127.0.0.{槽位}:18081/18082/18083`。

2026-11-23/24 四条上游全部打通直连：

| 上游 | 直连方式 |
|------|---------|
| Jenkins | 内网地址 `http://10.170.154.117:30975/jk` |
| ONES | 运维放行 `10.10.191.213:80` |
| AI 网关 | `extra_hosts` 域名映射 + 服务器专用 Key |
| GitLab | `extra_hosts` 域名映射（`10.0.100.120`） |

中继/隧道失去全部业务功能，且用户侧部署麻烦（每台电脑装代理、登录前强制检查在线状态），用户决定**彻底删除**。

## 目标 / 非目标 / 反目标

**目标**
- 删除所有中继/隧道相关的代码、配置、测试、文档引用
- 提供一键卸载脚本，清理用户电脑上已部署的代理
- 清理服务器系统层残留（systemd 单元、sshd 配置段、系统账号、数据目录）

**非目标**
- 不改动 Jenkins/ONES/AI/GitLab 的业务逻辑本身（只简化线路候选为直连）
- 不删除 GitLab/预修复单功能
- 不迁移/清洗历史审计数据（`data/relay`、`data/tunnel` 仅归档不解析）

**反目标（做了就算失败）**
- 登录流程被破坏（登录不再有任何前置检查，但必须仍能正常登录）
- 拆除后任何一个上游功能回归失败（Jenkins 视图、ONES 同步、AI 问答、预修复单 GitLab 取数）
- 生产 `sshd` 重载后 SSH 免密部署通道失效

## 已确认的决策

1. **全拆**（用户选定）：GitLab 经 `extra_hosts` 已直连，无需保留中继。否决了「中继保留给 GitLab」与「代码保留仅停用」两个方案。
2. **用户电脑清理方式**（用户选定）：提供一键卸载脚本，放在登录页提供下载，用户双击执行。
3. **部署顺序**：代码拆除 + 前端 + 卸载脚本一次性上线；服务器系统层清理在部署成功后进行。

## 拆除清单

### A. 后端 Java（删除文件）

| 文件 | 说明 |
|------|------|
| `service/TunnelService.java` | 隧道登记/初始化脚本生成 |
| `service/RelayService.java` | 中继调度服务 |
| `service/RelayConnection.java` | relay:// 适配器（GitLabClient 等在用，改为直连） |
| `service/SshKeyGen.java` | ed25519 密钥生成（仅隧道用） |
| `agent/RelayAgentMain.java` | 用户电脑中继代理（整个 agent 包） |
| `api/RelayController.java` | /api/relay/poll、/api/relay/agent.jar |

### B. 后端 Java（修改）

| 文件 | 改动 |
|------|------|
| `api/AuthController.java` | 删 `tunnelService`/`relayService` 字段、`GET /tunnel-status`、`GET /tunnel-script` |
| `service/JenkinsService.java` | 候选线路只留 `props.getBaseUrl()`；删 relay/隧道候选与 `RelayConnection` 引用（改直连）；`lastGoodBase` 只剩单线路，随之删除 |
| `config/JenkinsProperties.java` | 删 `tunnelStart/tunnelEnd/tunnelPort/tunnelContext` 四个字段 |
| `service/OnesClient.java` | 删 `RELAY_BASE_URL`、`relayBaseOf`、TUNNEL_* 常量、隧道候选、`SWEEP_MAX` 重扫逻辑（注释「Wi-Fi 漫游断连窗口」场景不复存在）；候选只留直连 |
| `service/AiGatewayClient.java` | 删 `Route.hostHeader`/中继/隧道线路（TUNNEL_* 常量、`relay://` 分支）；候选只留配置地址直连 |
| `service/GitLabClient.java` | `RelayConnection.open(url)` → 标准 `new URL(url).openConnection()` |
| `config/WebMvcConfig.java` | 删 `/api/relay/**` 放行规则 |
| `OdysseyApplication.java` | 删 `sun.net.http.allowRestrictedHeaders` 系统属性（只为隧道线路改写 Host 头而设，实现时先 grep 确认无其他使用）及隧道注释 |

### C. 测试（删除文件）

`TunnelServiceTest`、`RelayServiceTest`、`RelayConnectionTest`、`RelayServiceResultHeadersTest`、`SshKeyGenTest`

### D. 前端

| 文件 | 改动 |
|------|------|
| `login.html` / `js/login.js` | 删隧道遮罩、`ensureTunnel` 前置检查、脚本下载链接；登录直达。新增一行公告：「已升级直连，请下载卸载脚本清理旧代理」（带下载链接） |
| `personal.html` / `js/personal.js` | 删隧道状态区块、「重新下载初始化脚本」按钮、`refreshTunnelState` |
| `css/style.css` | 删 `.tunnel-mask*` 样式 |

### E. 新增：卸载脚本

静态资源 `static/uninstall-relay.bat`（登录页提供下载），内容：

```bat
@echo off
rem Odyssey 中继代理卸载：结束代理与守护 → 删启动项 → 删目录
rem 1) 结束 java 代理进程（按命令行精准匹配，避免误杀其他 java）
wmic path win32_process where "commandline like '%%relay-agent.jar%%'" call terminate >nul 2>&1
rem 2) 结束 start-relay.bat 守护循环（cmd 进程，会无限拉起 java，必须一并杀）
wmic path win32_process where "commandline like '%%start-relay.bat%%'" call terminate >nul 2>&1
rem 3) 结束手动兜底 ssh 隧道（按私钥路径特征匹配，不影响用户其他 ssh 会话）
wmic path win32_process where "commandline like '%%.odyssey-tunnel%%'" call terminate >nul 2>&1
rem 4) 删启动项（新旧两个）与整个目录（含 SSH 私钥）
del "%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\odyssey-relay.vbs" >nul 2>&1
del "%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\odyssey-tunnel.vbs" >nul 2>&1
rd /s /q "%USERPROFILE%\.odyssey-tunnel" >nul 2>&1
echo Odyssey 代理已清理完成。
pause
```

要点：三组进程都要杀——java 代理、`start-relay.bat` 守护循环（死循环，杀掉 java 后 10 秒会拉起，不杀则「卸载后代理复活」）、SSH 兜底隧道（按 `.odyssey-tunnel` 私钥路径特征匹配，不影响用户其他 ssh 会话）；同时清理新旧两个启动项 vbs。

### F. 配置

- `docker-compose.yml`（位于服务器 `~/odyssey/`，不在本仓库）：删 `ODYSSEY_TUNNEL_SSH_HOST`、`ODYSSEY_TUNNEL_HOST_KEY` 两个环境变量及注释（已核对生产文件，仅有这两个隧道变量；`ODYSSEY_TUNNEL_AUTHORIZED_KEYS` 代码里虽会读但生产从未设置，无需处理）
- `application.yml`：已核对，无 `odyssey.tunnel.*` 配置项，无需改动
- `WebMvcConfig` 放行名单随 B 项一并处理

### G. 服务器系统层（部署成功后手动执行）

1. `sudo systemctl disable --now odyssey-tunnel-keys.path odyssey-tunnel-keys.service`（path 单元有配套的 service 单元，两者一起禁用）→ 删除两个 unit 文件 → `daemon-reload`；删 `odyssey-tunnel` 账号前确认无其他单元/cron 以该账号运行
2. `/etc/ssh/sshd_config` 删 `Match User odyssey-tunnel` 段（149-154 行附近）→ **先 `sshd -t` 校验**再 reload（保命：SSH 免密部署通道不能断）
3. 删除系统账号 `odyssey-tunnel` 及其 home（`userdel -r`，先确认无其他用途）
4. 归档 `~/odyssey/data/tunnel/`、`~/odyssey/data/relay/`（tar 后移出数据目录，不直接删）

### H. 文档与杂项

- `CONTEXT.md`、`docs/` 中所有提到隧道/中继的段落改为「直连」表述（拆除完成后按实际状态重写）
- git 跟踪的 `mvn-compile.log`、`mvn-package.log`、`mvn-test.log`：内容含旧隧道测试输出，从仓库移除并加入 `.gitignore`（git 操作由用户执行）

## 顺序与风险

0. **部署前一次性导出**：`~/odyssey/data/relay/agents.json` 里存有「已装代理用户清单」，部署后即归档不再解析——先导出一份用户名列表（供企微公告定向提醒已装代理的同事跑卸载脚本）
1. **代码拆除**（A~F、H，本仓库分支）→ 本地测试通过；**注意：`personal.html` 有未提交的本地修改（AI Key 申请流程提示），实现时必须保留，不得覆盖**
2. **部署生产**（部署 MCP，测试按现有约定处理）→ 健康检查 + 四个上游功能抽查
3. **系统层清理**（G）→ 验证 ssh 免密仍可用、`systemctl` 无残留单元
4. **公告/卸载**：登录页公告已随 2 上线，用户（可按第 0 步清单定向提醒）陆续自行清理

主要风险与对策：
- sshd 改坏 → 改前备份 + `sshd -t` + 保留备份文件，出问题立即还原
- 漏删引用导致编译失败 → 删除后全量编译 + 全量测试（mvn 由用户执行或部署 MCP 跑）
- 前端还残留对已删端点的调用 → 全局 grep `tunnel-status|tunnel-script|relay` 清零后再部署
- 「直连只验证过单点」的担忧 → 不成立：拆除后所有上游调用（登录认证、ONES 同步、AI、GitLab、Jenkins 视图数据）都从**服务器**发起，与用户电脑所在网段无关，服务器侧已多日多场景验证。唯一依赖用户浏览器的是 Jenkins 视图详情链接（`getBaseUrl` 内网地址），该改动 11-23 已上线并被接受

## 审查轮定案（builder check 的处置）

- 5 个问题：4 个由对话/侦查事实直接回答（compose 位置与变量清单、service 配套单元、直连验证范围、卸载脚本增强），1 个（agents.json 导出）作为第 0 步纳入流程——**无需用户再回答任何新问题**
- 卸载脚本补杀守护循环与 ssh 属行为增强，已采纳进 E 节（未杀掉 cmd 守护循环会导致「卸载后代理复活」）

## 留给实现者的裁量

- 各客户端类删掉候选线路后的代码组织（内联直连 vs 保留单线路 failover 骨架）——以「改动最小、可读」为准
- `personal.js`/`login.js` 里与隧道相关的工具函数边界
- 卸载脚本的具体实现细节（wmic 在新 Windows 上的兼容性可换 PowerShell）
