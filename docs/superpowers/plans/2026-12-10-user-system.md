# Odyssey 用户体系与角色权限实现计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 建立独立用户体系（双登录通道：本地密码 + Jenkins 自动建号）、角色权限模型（三内置角色 + 权限点=页面级 + 角色权限可配置）、用户管理页、菜单按权限下发。

**Architecture:** `odyssey_user`/`role`/`role_permission` 三表；BCrypt 密码哈希（新增 spring-security-crypto 依赖）；登录双通道（本地校验 / Jenkins 认证后自动 upsert 本地账号，jenkins_bound=1，默认角色 member）；权限点=页面级 key（与菜单 key 同源），`AuthInterceptor` 按「API 前缀→权限点」映射拦截（403），前端菜单按 `/api/users/me/permissions` 过滤；用户管理/角色管理页仅 super_admin。

**Tech Stack:** 同前（Java 8 / Spring Boot 2.7.18 / SQLite），新增依赖 `org.springframework.security:spring-security-crypto`（仅 BCrypt，无全家桶）。

**Spec:** 用户会话共识（2026-12-10）：Q1 双通道+Jenkins 自动建号；Q2 Jenkins 构建工具暂不对非 Jenkins 账号使用（无服务账号兜底）；Q3 角色标识=权限级别+业务权限（三内置角色，业务范围角色管理页可配）；Q4 BCrypt+管理员重置。

## Global Constraints

- mvn 控制器代跑；git 用户手动；Java 8；中文注释；签名照计划一字不差
- 权限点 = 页面级 key（与菜单 key 一致）：support/support-dashboard/knowledge/ticket-insights/ticket-dashboard/ticket-reports/ticket-prepair/ticket-qa/ticket-sync/env/build-info/jenkins/rsa/feedback/audit/config/group-management/menus/**users/roles**（后两项仅 super_admin 权限集）
- 三内置角色（built_in=1 不可删）：super_admin（全部权限点+users/roles）、admin（全部页面权限点，不含 users/roles）、member（业务面：support/support-dashboard/knowledge/ticket-*/env/build-info/feedback；**不含** jenkins/rsa/audit/config/group-management/menus/users/roles）
- 初始化：启动时 odyssey_user 表空 → 创建 `chouhp / role=super_admin`，初始密码随机 16 位**打印到启动日志一次**（WARN 级）；role/role_permission 空表初始化三内置角色与默认权限集（幂等）
- Jenkins 自动建号：authenticate 成功 → upsert odyssey_user(account 同名, jenkins_bound=1, role=member, password_hash=NULL)；已存在账号（本地）则只更新 name 与绑定标记，**不改角色不碰密码**
- BCrypt：新依赖 spring-security-crypto；密码哈希成本默认；password_hash=NULL 表示不可本地登录（Jenkins 同源账号）
- 降级口径（Q2）：AuthSession.credential 为 null（非 Jenkins 会话）时——`/api/views` 返回 403 文案「需要 Jenkins 账号」；SupportAgentService.ask 的 credential=null → 工具注册表**剔除 3 个 jenkins 工具**（模型不可见）；前端按 /users/me/permissions 的 hasJenkins 隐藏 Jenkins 视图菜单
- 迁移：存量 Jenkins 会话 token 保持有效；chouhp 若 odyssey_user 已存在则不重复创建

---

### Task 1: 依赖、三表 DDL、用户/角色存储与初始化

**Files:**
- Modify: `pom.xml`（spring-security-crypto）、`store/TicketSchemaInitializer.java`（odyssey_user/role/role_permission 三表 DDL）、`config/AuthInterceptor` 不动
- Create: `store/OdysseyUserStore.java`（create/findByAccount/updateRole/setDisabled/resetPassword/list 含 role 名/jenkinsBound 标记/countUsers）、`store/RoleStore.java`（内置角色与权限点初始化 initBuiltIns 幂等/listRoles/listPermissions(role)/setRolePermissions(role,keys)/createRole/deleteRole(仅非 built_in)/allPermissionKeys）
- Create: `security/PasswordHasher.java`（BCrypt hash/verify 薄封装）
- Modify: `OdysseyApplication` 或独立 Runner：初始化钩子（表空建 chouhp 超管+随机密码日志；role 空初始化内置角色+默认权限集）
- Test: `src/test/java/org/odyssey/store/UserSystemStoreTest.java`（BCrypt 往返/建号/改角色/禁用/内置角色初始化幂等/超管自动创建幂等）

**Interfaces:**
- `OdysseyUserStore.create(account, passwordHash, name, roleKey, jenkinsBound)`；`verifyAndUpdateLogin(account)`；`updatePassword(account, hash)`；`updateRole(account, roleKey)`；`setDisabled(account, boolean)`；`list()`；`exists(account)`
- `RoleStore.initBuiltIns()`（三角色+默认权限集，幂等）；`setRolePermissions`（super_admin 的权限集不可修改——恒为全部，写死守卫）

### Task 2: 登录双通道 + 会话 credential 可空

**Files:**
- Modify: `api/AuthController.java`（body 加 mode 可选：缺省走旧 Jenkins 流程兼容前端未更新；mode=local → odyssey_user 密码校验+disabled 拦截；mode=jenkins→认证成功后 upsert 本地账号逻辑）、`service/AuthService.java`（create 增加 jenkinsBound 参数）、`store/SessionStore.java`（credential 可空已天然支持）
- Test: `AuthControllerTest` 追加（local 登录成功/密码错 401/disabled 401/jenkins 登录自动建号默认 member/重复登录不重建）

**Interfaces:**
- 登录请求：`{username, credential, mode?}`——mode 缺省=jenkins（兼容），mode=local 走 BCrypt
- 响应与 token/Cookie 机制不变；AuthSession 增加 `jenkinsBound` boolean

### Task 3: 权限点注册表 + 拦截器 + 权限查询端点

**Files:**
- Create: `security/PermissionRegistry.java`（权限点常量清单+API 前缀→权限点映射表，静态注册）
- Modify: `config/AuthInterceptor.java`（登录校验后：查角色权限集→映射命中则校验，无权限 403 JSON；users/roles 前缀仅 super_admin）
- Modify: `api/` 新端点（放 AuthController 或新 UserSystemController）：`GET /api/users/me/permissions` → {permissions:[keys], hasJenkins, role, name}
- Test: `PermissionInterceptorTest`（member 访问 /api/config 403 / 访问 /api/tickets/insights 200 / super_admin 全通 / 未登录 401 / disabled 401）

### Task 4: 用户管理页（super_admin）

**Files:**
- Create: `api/UserAdminController.java`（/api/users：GET 列表含角色/绑定标记/禁用态、POST 建号、PUT /{account}/password 重置、PUT /{account}/role、PUT /{account}/disabled）——**类级校验仅 super_admin**；`static/users.html`+`js/users.js`（列表/建号/重置密码/角色下拉/禁用切换，显式保存+appConfirm）；common.js 菜单「用户管理」放系统组（MENU_VERSION+1）
- Test: `UserAdminControllerTest`（super_admin 建/改/禁全通；非 super_admin 全部 403）

### Task 5: 角色管理页（super_admin）+ 权限点勾选

**Files:**
- Create: `api/RoleAdminController.java`（/api/roles：GET 角色+各自权限点、POST 自建角色、PUT /{key}/permissions、DELETE 非 built_in 角色）——类级 super_admin；`static/roles.html`+`js/roles.js`（角色列表/权限点矩阵勾选（显式保存）/自建/删除）
- Test: `RoleAdminControllerTest`（勾选保存往返/super_admin 权限集修改被拒/非 super_admin 403/built_in 删除被拒）

### Task 6: 前端登录双通道 + 菜单权限过滤

**Files:**
- Modify: `static/login.html`+`js/login.js`（登录方式切换：本地/Jenkins；Jenkins 同源提示）、`js/common.js`（renderSidebar 前拉 /users/me/permissions 过滤菜单；403 统一处理提示「无权限访问」）、`static/js/` 各页无需改（403 由拦截器层兜底）
- Test: node --check；无自动化（冒烟清单）

### Task 7: 全链路验收 + 终审

用户冒烟：chouhp 本地密码首登（日志取初始密码）→ 用户管理建运维号 → 运维号登录（只见业务菜单）→ 转派全流程跨角色跑 → Jenkins 账号登录自动建号 → 角色权限勾选实时生效 → 智能支持 jenkins 工具对纯本地账号不可见。控制器全量 mvn test → opus 终审（安全重点：密码哈希/权限绕过/越权矩阵）→ 修复波 → 收工清单
