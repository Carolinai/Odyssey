# MDZY Platform — 明度制药生态平台

> 面向制药行业的一站式数字化解决方案，集成质量管理（QMS）、培训管理（TMS）、文档管理（DMS/QDMS）、工作流引擎、用户权限等核心能力，基于 Spring Cloud 微服务架构构建的多租户 SaaS 平台。

## Purpose & Scope

MDZY Platform 是明度智云（浙江）技术有限公司为制药行业打造的综合性数字化平台。平台围绕 GxP 合规要求，提供从质量管理、培训管理、文档受控到电子签名、审计追踪的完整业务闭环，帮助制药企业实现数字化转型。

平台采用多租户架构，支持集团化部署，每个租户可独立配置流程、权限和数据隔离。核心业务覆盖：质量事件管理（偏差、CAPA、变更控制、OOS/OOT）、培训矩阵与考核管理、受控文档全生命周期管理（DCC 分发、DCR 变更、打印回收）、电子签名与审计追踪。

## Tech Stack

| 类别 | 技术 | 用途 |
|------|------|------|
| 语言 | Java 8 | 全栈后端开发语言 |
| 框架 | Spring Boot 2.2.6 + Spring Cloud Hoxton.SR6 | 微服务基础框架 |
| 构建工具 | Maven | 多模块项目构建与依赖管理 |
| ORM | MyBatis-Plus | 数据库访问层，支持动态数据源 |
| 数据库 | MySQL 5.7+ | 主数据存储 |
| 数据库迁移 | Liquibase | 数据库版本管理与迁移 |
| 缓存 | Redis 3.0+（Jedis 客户端） | 会话缓存、分布式锁、热数据缓存 |
| 消息队列 | RabbitMQ | 异步消息与事件驱动 |
| 搜索引擎 | Elasticsearch 7.15.2 | 全文检索与审计日志索引 |
| 服务网关 | Netflix Zuul | API 网关、路由转发、统一鉴权 |
| 服务发现 | Nacos | 服务注册与发现 |
| 安全 | Spring Security OAuth2 | 认证授权 |
| 配置加密 | Jasypt 3.0.5 | 敏感配置加密 |
| API 文档 | Knife4j（Swagger 增强） | API 文档自动生成 |
| 数据同步 | Alibaba Canal | 数据库变更数据捕获（CDC） |
| 监控 | Prometheus + Arthas | 指标采集与在线诊断 |
| 文件存储 | MinIO / 华为云 OBS | 文档与文件对象存储 |
| 文档处理 | OnlyOffice | 在线文档预览与编辑 |
| 视频转码 | FFmpeg | 培训视频转码（HLS） |
| 工具库 | Lombok、Hutool、PageHelper、Guava | 开发效率工具 |

## Repository Structure

```mermaid
graph TD
    Root["mdzy-platform（根项目）"]
    
    Root --> HSSU["mdzy-platform-service-hssu<br/>超共享业务单元 HSSU"]
    Root --> ESB["mdzy-platform-middleware-esb<br/>企业服务总线 ESB"]
    Root --> Gateway["mdzy-platform-webapi-gateway<br/>API 网关"]
    Root --> QDTMS["mdzy-qdt-service-qdtms<br/>质量培训文档管理系统"]
    
    HSSU --> UCenter["mdzy-user-center<br/>用户中心"]
    HSSU --> MsgCenter["mdzy-msg-center<br/>消息中心"]
    HSSU --> LogCenter["mdzy-log-center<br/>日志审计中心"]
    HSSU --> PermCenter["mdzy-permission-center<br/>权限中心"]
    HSSU --> Workflow["mdzy-workflow<br/>工作流引擎"]
    HSSU --> DMS["mdzy-dms<br/>文档管理系统"]
    HSSU --> FormCenter["mdzy-form-center<br/>表单中心"]
    HSSU --> SeCenter["mdzy-se-center<br/>电子签名中心"]
    HSSU --> FileConv["mdzy-file-converter<br/>文件转换服务"]
    HSSU --> EJob["mdzy-ejob<br/>异步任务服务"]
    HSSU --> BasicData["mdzy-basic-data<br/>基础数据服务"]
    HSSU --> Identifier["mdzy-identifier<br/>标识符生成"]
    HSSU --> License["mdzy-license<br/>许可证服务"]
    HSSU --> Canal["mdzy-canal<br/>数据同步服务"]
    HSSU --> Redis["mdzy-redis<br/>Redis 服务封装"]
    HSSU --> Report["mdzy-report<br/>报表服务"]
    HSSU --> WebApp["mdzy-hssu-webapp<br/>HSSU Web 聚合应用"]
    
    ESB --> EsbBail["esb-bail<br/>启动器"]
    ESB --> EsbServer["esb-server<br/>核心服务"]
    ESB --> EsbSdk["esb-sdk<br/>SDK"]
    ESB --> EsbWebapp["esb-webapp<br/>Web 应用"]
    ESB --> EsbLaunch["esb-launch<br/>启动器"]
    ESB --> EsbOpenApi["esb-openapi-gateway<br/>开放 API 网关"]
    
    Gateway --> Mgw["mdzy-gateway<br/>Zuul 网关"]
    Gateway --> Devops["mdzy-devops<br/>运维模块"]
    Gateway --> MsgGw["mdzy-message-center<br/>消息中心网关"]
    Gateway --> DingPortal["mdzy-ding-portal<br/>钉钉门户"]
    Gateway --> Discovery["mdzy-discovery<br/>服务发现"]
    Gateway --> IdGw["mdzy-identifier<br/>标识符网关"]
    
    QDTMS --> TMS["tms<br/>培训管理系统"]
    QDTMS --> QMS["qms<br/>质量管理系统"]
    QDTMS --> QDMS["qdms<br/>质量文档管理系统"]
```

## Core Systems Overview

```mermaid
graph LR
    Client["客户端（浏览器/钉钉）"]
    
    Client --> Zuul["Zuul 网关<br/>mdzy-gateway :9001"]
    Zuul --> ESBGW["ESB OpenAPI 网关<br/>:9002"]
    
    Zuul --> HSSUApp["HSSU 聚合应用<br/>mdzy-hssu-center :9015"]
    Zuul --> WorkflowApp["工作流引擎<br/>mdzy-workflow-webapp"]
    Zuul --> FormApp["表单中心<br/>mdzy-form-center"]
    Zuul --> DMSApp["文档管理<br/>mdzy-smart-doc :9031"]
    Zuul --> TMSApp["培训管理<br/>mdzy-qdtms-tms :9036"]
    Zuul --> QMSApp["质量管理<br/>mdzy-qdtms-qms"]
    Zuul --> QDMSApp["文档管理<br/>mdzy-qdtms-qdms"]
    Zuul --> ESBApp["ESB 服务<br/>mdzy-platform-esb :9040"]
    Zuul --> EJobApp["异步任务<br/>mdzy-ejob-webapp"]
    
    HSSUApp --> MySQL["MySQL"]
    HSSUApp --> Redis["Redis"]
    HSSUApp --> RabbitMQ["RabbitMQ"]
    
    TMSApp --> MySQL
    TMSApp --> ES["Elasticsearch"]
    QMSApp --> MySQL
    QDMSApp --> MySQL
    QDMSApp --> OBS["华为云 OBS / MinIO"]
    
    Canal["Canal 数据同步"] --> MySQL
    Canal --> ES
```

## Design Philosophy & Key Decisions

### Core Concept

MDZY Platform 的核心设计理念是"超共享业务单元"（Hyper Sharable Service Unit, HSSU）——将企业级应用中可复用的基础能力（用户、权限、消息、日志、工作流、文档、表单、签名）抽象为独立的微服务，每个服务可独立部署、独立扩展，同时又通过 SDK（Feign 客户端）和事件总线（RabbitMQ）紧密协作。

这种设计解决了制药行业 SaaS 产品的核心矛盾：不同客户（制药企业）需要高度定制化的业务流程，但底层的基础能力（如用户管理、审计追踪）必须统一且合规。通过将"可变"的业务层（QMS/TMS/QDMS）与"不变"的基础服务层（HSSU）分离，平台既能快速响应客户定制需求，又能保证核心合规能力的一致性。

### Key Technical Decisions

| 决策 | 选择 | 替代方案 | 理由 |
|------|------|----------|------|
| 服务通信 | Feign + SDK 模式 | REST API 直接调用 | 每个服务提供 SDK 模块封装 Feign 接口，调用方引入 SDK 即可获得类型安全的远程调用能力，减少重复定义 |
| 多租户 | 共享数据库 + 租户字段隔离 | 独立数据库/独立 Schema | 制药行业中小客户为主，共享数据库降低运维成本；通过 `TenantContextHolder` 在上下文传递租户信息 |
| 工作流引擎 | 自研 Activiti 封装 | Flowable/Camunda | 在 Activiti 基础上深度定制，扩展了与业务系统的集成能力（如 DMS 关联、审批记录、自定义字段） |
| 数据同步 | Canal + ES | MQ 双写 | 通过 Canal 监听 MySQL binlog 实现数据变更捕获，异步同步到 Elasticsearch，解耦业务代码与索引逻辑 |
| 文档存储 | 华为云 OBS + MinIO | 本地文件系统 | 支持私有化部署（MinIO）和云部署（OBS），通过 `prop.mode` 配置切换 |
| 配置管理 | 本地 YAML + 环境变量 | Nacos Config | 通过环境变量注入敏感信息（数据库密码等），Jasypt 加密本地敏感配置 |
| 网关 | Zuul | Spring Cloud Gateway | 项目初期选型，遗留兼容性考虑 |
| 模块化 | bail/launch + server + sdk + webapp | 单体 Spring Boot | 每个业务模块拆分为：启动器（依赖组装）、服务端（业务实现）、SDK（Feign 客户端）、Web 应用（Controller + 配置），清晰分离关注点 |

### Architecture Principles

- **SDK 优先的消费模式**：每个基础服务（用户中心、权限中心、日志中心等）都提供 SDK 模块（`*-sdk`），内含 Feign 接口定义和 DTO，业务模块通过引入 SDK 而非直接写 HTTP 调用，实现编译期类型安全和服务发现的透明化
- **事件驱动的异步解耦**：通过 RabbitMQ 实现服务间的异步通信，包括用户操作事件（UserMenuDeptActionEvent）、数据字段变更事件（DataFieldEvent）、审计日志事件等，避免同步调用链过长
- **LOCAL/REMOTE 环境切换模式**：每个依赖的外部服务都配置 `env: LOCAL` 或 `env: REMOTE`，开发时可将依赖服务切换为本地模式（LOCAL），避免启动全部微服务
- **多层级审计追踪**：通过 `@AuditLog` 注解实现声明式审计日志记录，支持统一审计日志（unify）和 ES 全文检索，满足制药行业 GxP 合规要求

## Module Inventory

| 模块 | 路径 | 职责 | 关键依赖 |
|------|------|------|----------|
| 用户中心 | `mdzy-platform-service-hssu/mdzy-user-center` | 用户认证、组织架构、角色管理、菜单权限、LDAP 集成 | workflow-client, form-center-api, log-center-sdk |
| 消息中心 | `mdzy-platform-service-hssu/mdzy-msg-center` | 系统消息推送、邮件通知、站内信 | RabbitMQ, Nacos |
| 日志审计中心 | `mdzy-platform-service-hssu/mdzy-log-center` | 操作日志记录、审计追踪、ES 索引 | Elasticsearch, 国际化 |
| 权限中心 | `mdzy-platform-service-hssu/mdzy-permission-center` | 细粒度权限控制、数据权限 | 用户中心 SDK |
| 工作流引擎 | `mdzy-platform-service-hssu/mdzy-workflow` | 流程定义、实例管理、任务审批、定时节点 | Activiti, DMS SDK, 用户中心 SDK |
| 文档管理（DMS） | `mdzy-platform-service-hssu/mdzy-dms` | 文档上传下载、版本管理、在线预览、团队文档 | OnlyOffice, MinIO/OBS, Netty |
| 表单中心 | `mdzy-platform-service-hssu/mdzy-form-center` | 动态表单设计、数据管理、表单渲染 | 基础数据 SDK |
| 电子签名中心 | `mdzy-platform-service-hssu/mdzy-se-center` | 电子签章、签名验证、证书管理 | ES 索引 |
| 文件转换服务 | `mdzy-platform-service-hssu/mdzy-file-converter` | PDF/Office 文档格式转换 | — |
| 异步任务服务 | `mdzy-platform-service-hssu/mdzy-ejob` | 任务调度、执行、监控、重试 | — |
| 基础数据服务 | `mdzy-platform-service-hssu/mdzy-basic-data` | 字典管理、配置管理、基础数据维护 | MinIO, 华为云 OBS |
| 标识符生成 | `mdzy-platform-service-hssu/mdzy-identifier` | 分布式 ID 生成、序列号管理 | — |
| 许可证服务 | `mdzy-platform-service-hssu/mdzy-license` | 软件许可证验证、授权管理 | — |
| 数据同步（Canal） | `mdzy-platform-service-hssu/mdzy-canal` | 数据库 CDC、ES 索引同步 | Canal Client, ES |
| Redis 服务 | `mdzy-platform-service-hssu/mdzy-redis` | Redis 缓存封装、分布式锁 | Jedis |
| 报表服务 | `mdzy-platform-service-hssu/mdzy-report` | 报表设计、生成、导出 | — |
| ESB 中间件 | `mdzy-platform-middleware-esb` | 外部系统集成、OAuth2 认证、飞书集成 | Azure AD, Microsoft Graph |
| API 网关 | `mdzy-platform-webapi-gateway` | Zuul 路由转发、WebSocket、统一鉴权 | Zuul, RabbitMQ, Redis |
| TMS 培训管理 | `mdzy-qdt-service-qdtms/tms` | 培训课程、考试、技能矩阵、年度评估 | 工作流, DMS, 电子签名, FFmpeg |
| QMS 质量管理 | `mdzy-qdt-service-qdtms/qms` | 质量流程、严重性评估、供应商管理 | 工作流, 电子签名, 表单 |
| QDMS 文档管理 | `mdzy-qdt-service-qdtms/qdms` | 受控文档全生命周期、DCC/DCR、打印管理 | 工作流, 电子签名, 表单, AI 代理 |

## Module Dependency Architecture

```mermaid
graph TD
    Framework["mdzy-framework<br/>基础框架 0.0.1-SNAPSHOT"]
    
    Framework --> Launch["mdzy-framework-launch<br/>启动器 0.1.9-SNAPSHOT"]
    Framework --> Core["mdzy-framework-core<br/>核心 0.1.9-SNAPSHOT"]
    Framework --> DataSource["mdzy-framework-datasource<br/>动态数据源"]
    Framework --> Tenant["mdzy-framework-tenant<br/>多租户"]
    
    Launch --> HSSU["HSSU 聚合应用<br/>mdzy-hssu-center"]
    Launch --> ESB["ESB 中间件<br/>mdzy-platform-esb"]
    Launch --> QDTMS["QDTMS 平台<br/>mdzy-qdtms"]
    
    HSSU --> UCenter["用户中心 SDK"]
    HSSU --> PermCenter["权限中心 SDK"]
    HSSU --> LogCenter["日志中心 SDK"]
    HSSU --> MsgCenter["消息中心 SDK"]
    HSSU --> BasicData["基础数据 SDK"]
    HSSU --> DMS["DMS SDK"]
    HSSU --> Workflow["工作流客户端"]
    HSSU --> SeCenter["电子签名 SDK"]
    HSSU --> FileConv["文件转换 SDK"]
    HSSU --> EJob["异步任务 SDK"]
    HSSU --> License["许可证客户端"]
    HSSU --> Redis["Redis 模块"]
    HSSU --> Report["报表 SDK"]
    HSSU --> Tools["mdzy-tools 工具库"]
    
    QDTMS --> QDTContext["mdzy-qdt-context<br/>多租户上下文"]
    QDTMS --> QDTCore["mdzy-qdt-core<br/>QDT 核心"]
    QDTMS --> QDTSharding["mdzy-qdt-sharding<br/>分片"]
    QDTMS --> QDTCanary["mdzy-qdt-canary<br/>灰度"]
    
    QDTMS --> TMS["TMS 培训管理"]
    QDTMS --> QMS["QMS 质量管理"]
    QDTMS --> QDMS["QDMS 文档管理"]
    
    TMS --> Workflow
    TMS --> DMS
    TMS --> SeCenter
    QMS --> Workflow
    QMS --> SeCenter
    QDMS --> Workflow
    QDMS --> SeCenter
```

## ESB 企业服务总线

<details>
<summary>Related Source Files</summary>

- `mdzy-platform-middleware-esb/esb-server/src/main/java/com/mdzy/platform/esb/server/controller/v1/auth/AuthController.java` — OAuth2 认证与 RSA 加密
- `mdzy-platform-middleware-esb/esb-server/src/main/java/com/mdzy/platform/esb/server/controller/api/RestApi.java` — API 路由常量定义
- `mdzy-platform-middleware-esb/esb-server/src/main/java/com/mdzy/platform/esb/server/controller/v1/init/InitController.java` — 初始化接口
- `mdzy-platform-middleware-esb/esb-server/src/main/java/com/mdzy/platform/esb/server/controller/v1/feishu/FeishuWikiController.java` — 飞书知识库集成
- `mdzy-platform-middleware-esb/esb-openapi-gateway/src/main/resources/application.yml` — OpenAPI 网关路由配置
- `mdzy-platform-middleware-esb/pom.xml` — ESB 父 POM，依赖管理

</details>

### Problem & Approach

在制药行业生态中，企业通常需要将内部系统（如 MES、WMS、ERP）与 MDZY 平台对接。传统方案是每个业务系统各自维护一套对外接口，导致接口风格不统一、认证方式混乱、难以治理。

ESB 模块采用"集成中心"模式：将外部系统对接统一收敛到 ESB 服务，通过 OAuth2 统一认证和 RSA 加密保障安全，同时提供回调机制将外部系统数据回写至平台内部。ESB 还作为飞书知识库、Azure AD 等多种外部系统的集成桥梁。

### System Architecture

```mermaid
graph TD
    External["外部系统<br/>MES / WMS / ERP / 飞书"]
    
    External --> OpenApiGW["ESB OpenAPI 网关<br/>:9002 Zuul"]
    OpenApiGW --> EsbWebapp["ESB Web 应用<br/>:9040"]
    
    EsbWebapp --> AuthController["认证模块<br/>OAuth2 + RSA"]
    EsbWebapp --> UserAPI["用户 API<br/>HSSU 用户同步"]
    EsbWebapp --> DeptAPI["部门 API<br/>HSSU 组织同步"]
    EsbWebapp --> CourseAPI["课程 API<br/>TMS 培训集成"]
    EsbWebapp --> ProcessAPI["流程 API<br/>QMS 质量集成"]
    EsbWebapp --> FileAPI["文件 API<br/>DMS 文档集成"]
    EsbWebapp --> Feishu["飞书集成<br/>知识库同步"]
    
    AuthController --> OAuth["OAuth2 Token"]
    AuthController --> RSA["RSA 公钥加密"]
    
    EsbWebapp --> Callback["回调机制<br/>defMesCallback<br/>mdzyDmsCallback"]
```

### Core Workflows

```mermaid
sequenceDiagram
    participant External as 外部系统
    participant OpenGW as ESB OpenAPI 网关
    participant ESB as ESB 服务
    participant HSSU as HSSU 平台服务
    participant MQ as RabbitMQ
    
    External->>OpenGW: POST /api/v1/auth（RSA 加密凭证）
    OpenGW->>ESB: 路由转发
    ESB->>ESB: RSA 解密 + 验证
    ESB-->>OpenGW: Token 返回
    OpenGW-->>External: Access Token
    
    External->>OpenGW: POST /api/v1/tms/course（带 Token）
    OpenGW->>ESB: 路由转发
    ESB->>ESB: Token 校验
    ESB->>HSSU: Feign 调用 TMS 服务
    HSSU-->>ESB: 处理结果
    ESB->>MQ: 发送回调事件
    ESB-->>External: 响应结果
```

### Key Components

| 组件 | 文件 | 职责 |
|------|------|------|
| AuthController | `esb-server/.../controller/v1/auth/AuthController.java` | OAuth2 认证、RSA 加密、Token 申请 |
| RestApi | `esb-server/.../controller/api/RestApi.java` | API 路径常量定义 |
| FeishuWikiController | `esb-server/.../controller/v1/feishu/FeishuWikiController.java` | 飞书知识库多租户配置同步 |
| InitController | `esb-server/.../controller/v1/init/InitController.java` | 系统初始化接口 |
| UserController | `esb-server/.../controller/v1/hssu/UserController.java` | 外部系统用户同步 |
| CourseController | `esb-server/.../controller/v1/tms/CourseController.java` | 培训课程外部集成 |
| ProcessController | `esb-server/.../controller/v1/qms/ProcessController.java` | 质量流程外部集成 |

### Design Decisions & Trade-offs

| 决策 | 选择 | 替代方案 | 理由 |
|------|------|----------|------|
| 外部认证 | OAuth2 + RSA 加密 | API Key / JWT | 制药行业对数据安全要求高，RSA 非对称加密确保传输安全 |
| 版本管理 | URL 路径版本 `/api/v1/` | Header 版本 | 简单直观，便于网关路由配置 |
| 回调机制 | RabbitMQ 事件驱动 | HTTP 回调 | 解耦 ESB 与业务系统，支持重试和异步处理 |
| 多租户飞书 | 按 tenantId 配置 spaceId | 单一飞书空间 | 支持多租户独立飞书知识库 |

## 用户中心

<details>
<summary>Related Source Files</summary>

- `mdzy-platform-service-hssu/mdzy-user-center/user-center-server/src/main/java/com/mdzy/platform/ucenter/server/controller/UcUserController.java` — 用户管理核心 Controller
- `mdzy-platform-service-hssu/mdzy-user-center/user-center-server/src/main/java/com/mdzy/platform/ucenter/server/controller/UcRoleController.java` — 角色管理
- `mdzy-platform-service-hssu/mdzy-user-center/user-center-server/src/main/java/com/mdzy/platform/ucenter/server/controller/UcDepartmentController.java` — 组织架构管理
- `mdzy-platform-service-hssu/mdzy-user-center/user-center-server/src/main/java/com/mdzy/platform/ucenter/server/controller/UcMenuController.java` — 菜单权限管理
- `mdzy-platform-service-hssu/mdzy-user-center/user-center-server/src/main/java/com/mdzy/platform/ucenter/server/controller/DingPortalController.java` — 钉钉门户集成
- `mdzy-platform-service-hssu/mdzy-user-center/user-center-server/src/main/java/com/mdzy/platform/ucenter/server/controller/LdapConfigController.java` — LDAP 配置管理
- `mdzy-platform-service-hssu/mdzy-user-center/user-center-server/src/main/java/com/mdzy/platform/ucenter/server/controller/LicenseController.java` — 许可证管理

</details>

### Problem & Approach

制药企业通常有复杂的组织架构（集团→子公司→部门→岗位）和严格的权限管控需求（GxP 合规要求职责分离）。传统方案中，每个业务系统各自维护一套用户体系，导致数据孤岛、权限不一致、审计困难。

用户中心采用"统一身份认证 + 多维度权限模型"的方式：将用户、部门、角色、菜单权限统一管理，通过 SDK 提供给所有业务模块消费。同时支持 LDAP 对接企业现有目录服务、钉钉门户实现移动端访问、许可证管理控制功能授权。

### System Architecture

```mermaid
graph TD
    UCWebApp["user-center-webapp<br/>Web 应用入口"]
    
    UCWebApp --> UCServer["user-center-server<br/>核心业务服务"]
    UCWebApp --> UCSdk["user-center-sdk<br/>Feign 客户端 SDK"]
    UCWebApp --> UCBail["user-center-bail<br/>业务逻辑层"]
    
    UCBail --> UserService["UcUserServiceImpl<br/>用户管理"]
    UCBail --> TenantService["TenantService<br/>租户管理"]
    UCBail --> UserImportService["UserImportService<br/>用户导入"]
    UCBail --> UserAuthFactory["UserAuthFactory<br/>认证工厂"]
    
    UserAuthFactory --> EmailAuth["EmailAuthServiceImpl<br/>邮箱认证"]
    UserAuthFactory --> LdapAuth["LDAP 认证"]
    UserAuthFactory --> DingAuth["钉钉认证"]
    
    UCBail --> MQ["RabbitMQ<br/>用户事件发布"]
    UCBail --> EventPublisher["ApplicationEventPublisher<br/>Spring 事件"]
```

### Core Workflows

```mermaid
sequenceDiagram
    participant Client as 客户端
    participant Gateway as Zuul 网关
    participant UC as 用户中心
    participant DB as MySQL
    participant MQ as RabbitMQ
    participant Log as 日志中心
    
    Client->>Gateway: POST /userCenter/user/login
    Gateway->>UC: 路由转发
    UC->>UC: 认证工厂选择策略（邮箱/LDAP/钉钉）
    UC->>DB: 查询用户信息
    DB-->>UC: 用户信息 + 密码哈希
    UC->>UC: 密码验证（AES 解密 + BCrypt）
    UC->>UC: 生成 Token
    UC->>MQ: 发布用户登录事件
    UC->>Log: 记录审计日志
    UC-->>Client: Token + 用户信息 + 权限菜单
```

### Key Components

| 组件 | 文件 | 职责 |
|------|------|------|
| UcUserController | `ucenter/server/controller/UcUserController.java` | 用户 CRUD、登录、密码管理、导入导出 |
| UcRoleController | `ucenter/server/controller/UcRoleController.java` | 角色 CRUD 与权限分配 |
| UcDepartmentController | `ucenter/server/controller/UcDepartmentController.java` | 组织架构树管理 |
| UcMenuController | `ucenter/server/controller/UcMenuController.java` | 菜单权限管理 |
| UcUserServiceImpl | `ucenter/bail/apiimpl/UcUserServiceImpl.java` | 用户业务逻辑实现 |
| UserAuthFactory | `ucenter/bail/service/factory/UserAuthFactory.java` | 多认证方式策略工厂 |
| GroupUserMiddleHandler | `ucenter/group/middle/GroupUserMiddleHandler.java` | 集团用户中间处理 |
| UserImportService | `ucenter/bail/service/UserImportService.java` | 批量导入用户 |

### Design Decisions & Trade-offs

| 决策 | 选择 | 替代方案 | 理由 |
|------|------|----------|------|
| 多认证方式 | 策略工厂模式 | 单一认证方式 | 支持邮箱、LDAP、钉钉等多种认证方式灵活切换 |
| 密码加密 | AES + BCrypt 双重加密 | 单一 BCrypt | 前端传输 AES 加密防窃听，存储 BCrypt 防拖库 |
| 用户导入 | Excel 批量导入 + RabbitMQ 异步 | 同步导入 | 大批量用户导入避免阻塞请求线程 |
| 国际化 | 独立国际化 Controller | 前端 i18n | 服务端提供国际化翻译接口，支持多语言 |

## 工作流引擎

<details>
<summary>Related Source Files</summary>

- `mdzy-platform-service-hssu/mdzy-workflow/mdzy-workflow-server/src/main/java/com/mdzy/platform/framework/workflow/service/ProcessDefinitionService.java` — 流程定义服务
- `mdzy-platform-service-hssu/mdzy-workflow/mdzy-workflow-server/src/main/java/com/mdzy/platform/framework/workflow/service/ProcessInstanceService.java` — 流程实例服务
- `mdzy-platform-service-hssu/mdzy-workflow/mdzy-workflow-server/src/main/java/com/mdzy/platform/framework/workflow/service/UserTaskService.java` — 用户任务服务
- `mdzy-platform-service-hssu/mdzy-workflow/mdzy-workflow-server/src/main/java/com/mdzy/platform/framework/workflow/service/ApprovalRecordService.java` — 审批记录服务
- `mdzy-platform-service-hssu/mdzy-workflow/mdzy-workflow-server/src/main/java/com/mdzy/platform/framework/workflow/service/TimerNodeService.java` — 定时节点服务
- `mdzy-platform-service-hssu/mdzy-workflow/mdzy-workflow-server/src/main/java/com/mdzy/platform/framework/workflow/service/ProcessRelationService.java` — 流程关联服务
- `mdzy-platform-service-hssu/mdzy-workflow/mdzy-workflow-api/pom.xml` — 工作流 API 模块定义

</details>

### Problem & Approach

制药行业的业务流程（质量事件处理、文档审批、培训任务分配）通常涉及多级审批、条件分支、定时触发等复杂场景。Activiti 原生引擎虽然功能强大，但缺少与业务系统的深度集成能力（如 DMS 文档关联、审批记录自定义、流程关联等）。

工作流引擎在 Activiti 基础上进行深度封装，提供：流程定义与分类管理、流程实例的全生命周期管理、用户任务与审批记录管理、定时节点自动触发、流程关联（父子流程）、任务转交与代理、自定义字段扩展、与 DMS/用户中心/消息中心的紧密集成。

### System Architecture

```mermaid
graph TD
    WFWebapp["mdzy-workflow-webapp<br/>Web 应用入口"]
    
    WFWebapp --> WFServer["mdzy-workflow-server<br/>核心服务"]
    WFWebapp --> WFClient["mdzy-workflow-client<br/>Feign 客户端"]
    WFWebapp --> WFApi["mdzy-workflow-api<br/>API 定义"]
    
    WFServer --> Activiti["Activiti 引擎"]
    WFServer --> ProcDefService["ProcessDefinitionService<br/>流程定义"]
    WFServer --> ProcInstService["ProcessInstanceService<br/>流程实例"]
    WFServer --> UserTaskService["UserTaskService<br/>用户任务"]
    WFServer --> ApprovalService["ApprovalRecordService<br/>审批记录"]
    WFServer --> TimerService["TimerNodeService<br/>定时节点"]
    WFServer --> ProcRelService["ProcessRelationService<br/>流程关联"]
    WFServer --> DmsService["DmsService<br/>DMS 集成"]
    WFServer --> SignService["SignUserService<br/>签章用户"]
    WFServer --> MsgService["MessageSendService<br/>消息发送"]
```

### Core Workflows

```mermaid
sequenceDiagram
    participant User as 用户
    participant WF as 工作流引擎
    participant Activiti as Activiti
    participant DMS as 文档管理
    participant Msg as 消息中心
    participant MQ as RabbitMQ
    
    User->>WF: 发起流程
    WF->>Activiti: 启动流程实例
    Activiti-->>WF: 流程实例 ID
    WF->>WF: 记录流程关联关系
    WF->>DMS: 关联文档
    WF->>Msg: 发送待办通知
    
    User->>WF: 审批任务
    WF->>Activiti: 完成任务
    WF->>WF: 记录审批记录
    WF->>WF: 检查定时节点条件
    WF->>MQ: 发布流程状态变更事件
    WF->>Msg: 发送审批结果通知
    
    Note over WF,Activiti: 定时节点自动触发
    WF->>Activiti: 定时触发下一节点
    Activiti-->>WF: 节点完成
```

### Key Components

| 组件 | 文件 | 职责 |
|------|------|------|
| ProcessDefinitionService | `workflow-server/.../service/ProcessDefinitionService.java` | 流程定义 CRUD 与版本管理 |
| ProcessInstanceService | `workflow-server/.../service/ProcessInstanceService.java` | 流程实例的启动、暂停、终止 |
| UserTaskService | `workflow-server/.../service/UserTaskService.java` | 用户任务查询、认领、完成、转交 |
| ApprovalRecordService | `workflow-server/.../service/ApprovalRecordService.java` | 审批记录管理与查询 |
| TimerNodeService | `workflow-server/.../service/TimerNodeService.java` | 定时节点配置与触发 |
| ProcessRelationService | `workflow-server/.../service/ProcessRelationService.java` | 父子流程关联管理 |
| DmsService | `workflow-server/.../service/DmsService.java` | 与 DMS 系统的集成服务 |
| SignUserService | `workflow-server/.../service/SignUserService.java` | 签章用户管理与验证 |
| GatewayService | `workflow-server/.../service/GatewayService.java` | 流程网关条件判断 |

### Design Decisions & Trade-offs

| 决策 | 选择 | 替代方案 | 理由 |
|------|------|----------|------|
| 流程引擎 | Activiti 深度封装 | Flowable/Camunda | 项目初期 Activiti 社区活跃度高，封装后切换成本可控 |
| 流程关联 | 自建关联表 | Activiti 子流程 | 业务场景需要灵活的流程间关联（非严格父子关系），自建更灵活 |
| 定时节点 | 自研 TimerNode | Activiti Timer | 需要更复杂的定时策略（如工作日计算、业务日历） |
| 审批记录 | 独立存储 | Activiti 历史表 | 审批记录需要与业务数据关联，独立存储便于查询和报表 |

## TMS 培训管理系统

<details>
<summary>Related Source Files</summary>

- `mdzy-qdt-service-qdtms/tms/server/src/main/java/com/mdzy/platform/tms/server/course/controller/CourseController.java` — 课程管理
- `mdzy-qdt-service-qdtms/tms/server/src/main/java/com/mdzy/platform/tms/server/trainresult/controller/TrainTaskController.java` — 培训任务管理
- `mdzy-qdt-service-qdtms/tms/server/src/main/java/com/mdzy/platform/tms/server/exam/controller/ExamController.java` — 考试管理
- `mdzy-qdt-service-qdtms/tms/server/src/main/java/com/mdzy/platform/tms/server/trainingmatrix/controller/TrainingMatrixController.java` — 培训矩阵
- `mdzy-qdt-service-qdtms/tms/server/src/main/java/com/mdzy/platform/tms/server/userskill/controller/UserSkillController.java` — 用户技能管理
- `mdzy-qdt-service-qdtms/tms/server/src/main/java/com/mdzy/platform/tms/server/learnerrole/controller/TRoleController.java` — 培训角色管理
- `mdzy-qdt-service-qdtms/tms/server/src/main/java/com/mdzy/platform/tms/server/trainplan/controller/TrainPlanController.java` — 培训计划

</details>

### Problem & Approach

制药行业对员工培训有严格的 GxP 合规要求：每个岗位需要定义培训矩阵（哪些 SOP 需要培训），员工入职/转岗需自动触发培训任务，培训效果需通过考试验证，所有培训记录需可审计追溯。

TMS 参考了制药行业的最佳实践（如 Veeva Vault Training），构建了完整的培训管理闭环：培训矩阵定义 → 培训计划制定 → 课程分配 → 在线学习/课堂培训 → 考试评估 → 培训结果归档。

### System Architecture

```mermaid
graph TD
    TMSWebapp["tms-webapp<br/>:9036"]
    
    TMSWebapp --> TMSServer["tms-server<br/>核心服务"]
    TMSWebapp --> TMSSdk["tms-sdk<br/>SDK"]
    
    TMSServer --> Course["课程管理<br/>CourseController"]
    TMSServer --> TrainTask["培训任务<br/>TrainTaskController"]
    TMSServer --> Exam["考试管理<br/>ExamController"]
    TMSServer --> Skill["技能管理<br/>UserSkillController"]
    TMSServer --> Matrix["培训矩阵<br/>TrainingMatrixController"]
    TMSServer --> Plan["培训计划<br/>TrainPlanController"]
    TMSServer --> Role["培训角色<br/>TRoleController"]
    TMSServer --> Assess["年度评估<br/>YearlyAssessController"]
    TMSServer --> Survey["问卷调查<br/>SurveyTemplateController"]
    TMSServer --> Lecturer["讲师管理<br/>LecturerController"]
    TMSServer --> Notify["通知配置<br/>NotifyConfigController"]
    
    TMSServer --> Workflow["工作流集成"]
    TMSServer --> DMS["DMS 文档集成"]
    TMSServer --> SeCenter["电子签名集成"]
    TMSServer --> FFmpeg["视频转码 FFmpeg"]
```

### Core Workflows

```mermaid
sequenceDiagram
    participant Admin as 培训管理员
    participant TMS as TMS 系统
    participant WF as 工作流引擎
    participant User as 员工
    participant DMS as DMS 文档服务
    participant ES as Elasticsearch
    
    Admin->>TMS: 定义培训矩阵（岗位-SOP 映射）
    Admin->>TMS: 创建培训计划
    TMS->>TMS: 按矩阵自动分配培训任务
    TMS->>WF: 启动培训审批流程
    WF-->>TMS: 审批通过
    
    User->>TMS: 查看我的培训任务
    TMS->>DMS: 获取培训材料（SOP 文档）
    DMS-->>TMS: 文档内容
    User->>TMS: 在线学习/完成课程
    TMS->>TMS: 记录学习进度
    User->>TMS: 参加考试
    TMS->>TMS: 自动评分
    TMS->>ES: 索引培训结果
    TMS->>TMS: 更新培训矩阵完成状态
```

### Key Components

| 组件 | 文件 | 职责 |
|------|------|------|
| CourseController | `tms/server/course/controller/CourseController.java` | 课程 CRUD、分类、等效课程 |
| TrainTaskController | `tms/server/trainresult/controller/TrainTaskController.java` | 培训任务分配、执行、完成 |
| ExamController | `tms/server/exam/controller/ExamController.java` | 在线考试、自动评分、成绩管理 |
| TrainingMatrixController | `tms/server/trainingmatrix/controller/TrainingMatrixController.java` | 岗位-培训需求矩阵定义 |
| UserSkillController | `tms/server/userskill/controller/UserSkillController.java` | 员工技能档案管理 |
| TrainPlanController | `tms/server/trainplan/controller/TrainPlanController.java` | 年度/季度培训计划制定 |
| CourseTableController | `tms/server/coursetable/controller/CourseTableController.java` | 课程表与签到管理 |
| YearlyAssessController | `tms/server/yearlyassess/controller/YearlyAssessController.java` | 年度培训评估 |
| VideoTranscode | 配置于 `application.yml` | FFmpeg 视频转码为 HLS 流 |

### Design Decisions & Trade-offs

| 决策 | 选择 | 替代方案 | 理由 |
|------|------|----------|------|
| 培训矩阵 | 岗位-SOP 映射 + 自动分配 | 手动分配培训 | 合规要求每个岗位有明确的培训需求，自动化减少人工遗漏 |
| 视频处理 | FFmpeg 转码 HLS | 云服务转码 | 私有化部署需要，支持自适应码率 |
| 考试机制 | 题库随机抽题 + 自动评分 | 固定试卷 | 满足 GxP 对培训效果验证的随机性要求 |
| 消息重试 | RabbitMQ + 指数退避重试 | 同步调用 | 培训任务分配量大，异步处理保证系统稳定性 |

## QMS 质量管理系统

<details>
<summary>Related Source Files</summary>

- `mdzy-qdt-service-qdtms/qms/qms-server/src/main/java/com/mdzy/platform/qms/server/process/controller/ProcessController.java` — 质量流程核心
- `mdzy-qdt-service-qdtms/qms/qms-server/src/main/java/com/mdzy/platform/qms/server/severity/controller/SeverityController.java` — 严重性评估
- `mdzy-qdt-service-qdtms/qms/qms-server/src/main/java/com/mdzy/platform/qms/server/supplier/controller/SupplierInfoController.java` — 供应商管理
- `mdzy-qdt-service-qdtms/qms/qms-server/src/main/java/com/mdzy/platform/qms/server/workflow/controller/WorkflowController.java` — 工作流集成
- `mdzy-qdt-service-qdtms/qms/qms-server/src/main/java/com/mdzy/platform/qms/server/statistical/controller/QmsStatisticalProcessController.java` — 统计分析
- `mdzy-qdt-service-qdtms/qms/qms-server/src/main/java/com/mdzy/platform/qms/server/bizconfig/controller/ProcessLinkageController.java` — 流程联动配置

</details>

### Problem & Approach

制药行业的质量管理（QMS）需要覆盖偏差管理、CAPA（纠正与预防措施）、变更控制、OOS/OOT（超标/超趋势结果）、供应商管理、投诉处理等核心流程。每个流程都有严格的 SOP 要求，且流程之间需要联动（如偏差可能触发 CAPA，变更可能触发培训）。

QMS 模块采用"流程配置化 + 事件联动"的架构：通过流程配置实现质量事件类型的灵活定义，通过事件机制实现流程间的自动联动，通过工作流引擎实现审批流转。

### Core Workflows

```mermaid
sequenceDiagram
    participant User as 质量人员
    participant QMS as QMS 系统
    participant WF as 工作流引擎
    participant Severity as 严重性评估
    participant TMS as TMS 培训系统
    participant QDMS as QDMS 文档系统
    
    User->>QMS: 创建质量事件（偏差/CAPA/变更）
    QMS->>Severity: 自动评估严重性等级
    Severity-->>QMS: 等级结果
    QMS->>WF: 启动对应审批流程
    WF-->>QMS: 流程进行中
    
    Note over QMS,WF: 审批完成
    QMS->>QMS: 检查流程联动规则
    QMS->>TMS: 触发关联培训任务（如变更需要培训）
    QMS->>QDMS: 触发关联文档更新（如变更需要更新 SOP）
    QMS->>QMS: 更新质量事件状态
```

### Design Decisions & Trade-offs

| 决策 | 选择 | 替代方案 | 理由 |
|------|------|----------|------|
| 流程联动 | 配置化事件联动 | 硬编码流程 | 不同客户的质量流程差异大，配置化实现灵活定制 |
| 严重性评估 | 自动规则 + 人工确认 | 人工评估 | 减少主观判断偏差，提高评估一致性 |
| 统计过程控制 | 集成 BI 报表 | 自建图表 | 复用成熟的 BI 工具能力，减少开发成本 |

## QDMS 质量文档管理系统

<details>
<summary>Related Source Files</summary>

- `mdzy-qdt-service-qdtms/qdms/mdzy-qdms-server/src/main/java/com/mdzy/platform/qdms/server/file/controller/FileController.java` — 文件核心管理
- `mdzy-qdt-service-qdtms/qdms/mdzy-qdms-server/src/main/java/com/mdzy/platform/qdms/server/dcc/controller/DccController.java` — DCC 文档分发控制
- `mdzy-qdt-service-qdtms/qdms/mdzy-qdms-server/src/main/java/com/mdzy/platform/qdms/server/dcr/controller/DcrController.java` — DCR 文档变更请求
- `mdzy-qdt-service-qdtms/qdms/mdzy-qdms-server/src/main/java/com/mdzy/platform/qdms/server/print/controller/QdPrintController.java` — 受控打印管理
- `mdzy-qdt-service-qdtms/qdms/mdzy-qdms-server/src/main/java/com/mdzy/platform/qdms/server/am/controller/ArchivesManagerController.java` — 档案管理
- `mdzy-qdt-service-qdtms/qdms/mdzy-qdms-server/src/main/java/com/mdzy/platform/qdms/server/agent/controller/FileSopAgentController.java` — SOP AI 代理

</details>

### Problem & Approach

制药行业的文档管理（QDMS）与普通文档管理有本质区别：文档需要受控（不能随意修改），需要经过 DCC（Document Change Control）流程才能变更，纸质副本打印需要受控（打印登记、回收管理），需要满足 21 CFR Part 11 的电子记录和电子签名要求。

QDMS 模块围绕"受控文档全生命周期"构建：文档创建 → 审批流程 → 生效分发 → 使用 → 变更请求（DCR）→ 变更控制（DCC）→ 新版本生效 → 旧版本归档 → 定期回顾 → 最终销毁。辅以受控打印、水印管理、WebDAV 访问、AI 智能识别等扩展能力。

### Core Workflows

```mermaid
stateDiagram-v2
    [*] --> Draft: 创建文档
    Draft --> Reviewing: 提交审批
    Reviewing --> Approved: 审批通过
    Reviewing --> Rejected: 审批拒绝
    Rejected --> Draft: 修改后重新提交
    Approved --> Effective: 培训完成生效
    Effective --> DCR: 发起变更请求
    DCR --> DCC: 变更控制流程
    DCC --> Draft: 创建新版本
    Effective --> Archiving: 定期归档
    Archiving --> Destroyed: 到期销毁
    Destroyed --> [*]
```

### Key Components

| 组件 | 文件 | 职责 |
|------|------|------|
| FileController | `qdms-server/.../file/controller/FileController.java` | 受控文件 CRUD、版本管理 |
| DccController | `qdms-server/.../dcc/controller/DccController.java` | 文档变更控制流程 |
| DcrController | `qdms-server/.../dcr/controller/DcrController.java` | 文档变更请求管理 |
| QdPrintController | `qdms-server/.../print/controller/QdPrintController.java` | 受控打印与回收管理 |
| ArchivesManagerController | `qdms-server/.../am/controller/ArchivesManagerController.java` | 档案归档与生命周期管理 |
| FileSopAgentController | `qdms-server/.../agent/controller/FileSopAgentController.java` | SOP 文档 AI 智能处理 |
| FileTranslateAgentController | `qdms-server/.../agent/controller/FileTranslateAgentController.java` | 文档翻译 AI 代理 |
| CatalogRecognizeController | `qdms-server/.../catrec/controller/CatalogRecognizeController.java` | 目录结构智能识别 |
| WatermarkController | `qdms-server/.../watermark/controller/FmWkTemplateController.java` | 水印模板管理 |

### Design Decisions & Trade-offs

| 决策 | 选择 | 替代方案 | 理由 |
|------|------|----------|------|
| 文档存储 | 华为云 OBS / MinIO | 本地文件系统/NAS | 支持云部署和私有化，通过 `prop.mode` 配置切换 |
| 文件加密 | 可选加密（128位） | 强制加密 | 平衡安全性与性能，客户可根据合规需求选择 |
| 水印 | 动态水印模板 | 静态水印 | 支持不同文档类型、不同用户角色使用不同水印 |
| 合同管理 | 集成 Documentum 赛孚士 | 自建 | 部分客户使用 Documentum，通过 mock-enabled 开关支持开发模式 |

## Canal 数据同步服务

<details>
<summary>Related Source Files</summary>

- `mdzy-platform-service-hssu/mdzy-canal/mdzy-canal-sync/src/main/java/com/mdzy/platform/canal/CanalSyncApplication.java` — 应用启动类
- `mdzy-platform-service-hssu/mdzy-canal/mdzy-canal-sync/src/main/java/com/mdzy/platform/canal/sync/generic/GenericBiz.java` — 通用表同步到 ES
- `mdzy-platform-service-hssu/mdzy-canal/mdzy-canal-sync/src/main/java/com/mdzy/platform/canal/sync/workflow/ProcessBiz.java` — 工作流数据同步
- `mdzy-platform-service-hssu/mdzy-canal/mdzy-canal-sync/src/main/java/com/mdzy/platform/canal/sync/tms/TrainResultBiz.java` — 培训结果同步
- `mdzy-platform-service-hssu/mdzy-canal/mdzy-canal-sync/src/main/java/com/mdzy/platform/canal/sync/qdms/FileInitBiz.java` — 文档初始化同步
- `mdzy-platform-service-hssu/mdzy-canal/mdzy-canal-sync/src/main/java/com/mdzy/platform/canal/sync/config/JdbcTemplateHelper.java` — JDBC 模板辅助

</details>

### Problem & Approach

在微服务架构中，多个服务需要将数据同步到 Elasticsearch 以实现全文检索。传统方案在每个业务服务中"双写"（写 MySQL 同时写 ES），导致业务代码耦合索引逻辑、数据一致性问题难以保证。

Canal 同步服务采用 CDC（Change Data Capture）模式：通过 Alibaba Canal 监听 MySQL binlog 变更，将变更数据异步同步到 Elasticsearch。业务代码只需关注 MySQL 写入，索引更新完全由 Canal 服务负责，实现了关注点分离。

### Data Flow

```mermaid
flowchart LR
    MySQL["MySQL<br/>业务数据写入"]
    Canal["Alibaba Canal<br/>binlog 监听"]
    CanalSync["CanalSyncApplication<br/>数据同步服务"]
    
    MySQL -->|binlog 事件| Canal
    Canal -->|CanalRow 变更数据| CanalSync
    
    CanalSync --> GenericBiz["GenericBiz<br/>通用表同步"]
    CanalSync --> ProcessBiz["ProcessBiz<br/>工作流同步"]
    CanalSync --> TrainResultBiz["TrainResultBiz<br/>培训结果同步"]
    CanalSync --> FileInitBiz["FileInitBiz<br/>文档初始化"]
    
    GenericBiz --> ES["Elasticsearch<br/>全文检索"]
    ProcessBiz --> ES
    TrainResultBiz --> ES
    FileInitBiz --> ES
```

## API 网关

<details>
<summary>Related Source Files</summary>

- `mdzy-platform-webapi-gateway/mdzy-gateway/src/main/resources/application.yml` — 网关路由配置（Zuul routes）
- `mdzy-platform-webapi-gateway/mdzy-gateway/pom.xml` — 网关依赖（Zuul、WebSocket、Redis、RabbitMQ）
- `mdzy-platform-webapi-gateway/pom.xml` — 网关父 POM

</details>

### Problem & Approach

微服务架构中，前端需要对接多个后端服务，每个服务有不同的地址和认证方式。Zuul 网关作为统一入口，提供路由转发、统一鉴权、请求过滤、WebSocket 代理等能力。

网关配置了 20+ 条路由规则，将 `/userCenter/**`、`/dms/**`、`/qms/**`、`/tms/**`、`/esb/**` 等路径转发到对应的微服务，同时定义了 `share-services` 白名单，允许特定服务绕过网关直接访问。

### Route Configuration

| 路由前缀 | 目标服务 | 说明 |
|----------|----------|------|
| `/userCenter/**` | mdzy-hssu-center | 用户中心 API |
| `/process-**/**` | mdzy-workflow-webapp | 工作流流程 API |
| `/task/**` | mdzy-workflow-webapp | 工作流任务 API |
| `/fc/**` | mdzy-form-center | 表单中心 |
| `/dms/**` | mdzy-smart-doc | 文档管理 |
| `/qdms/**` | mdzy-qdtms-qdms | 质量文档管理 |
| `/qms/**` | mdzy-qdtms-qms | 质量管理 |
| `/tms/**` | mdzy-qdtms-tms | 培训管理 |
| `/esb/**` | mdzy-platform-esb | ESB 服务 |
| `/ejob/**` | mdzy-ejob-webapp | 异步任务 |
| `/dingPortal/**` | mdzy-ding-portal | 钉钉门户 |
| `/ws/**` | forward:/ws | WebSocket 直连 |

## Infrastructure & Toolchain

### Build System

#### Build Pipeline

```mermaid
flowchart LR
    Source["源代码<br/>*.java"]
    Maven["Maven 编译<br/>mvn clean install"]
    Lombok["Lombok<br/>注解处理"]
    Test["测试<br/>单元测试"]
    Package["打包<br/>spring-boot:repackage"]
    Docker["Docker 镜像<br/>Dockerfile"]
    
    Source --> Maven
    Maven --> Lombok
    Lombok --> Test
    Test --> Package
    Package --> Docker
```

#### Build Configuration

| 配置项 | 值 | 说明 |
|--------|-----|------|
| Java 版本 | 8 | 编译源和目标版本 |
| 编码 | UTF-8 | 项目统一编码 |
| 构建工具 | Maven 3.6+ | 多模块管理 |
| 父 POM | mdzy-framework 0.0.1-SNAPSHOT | 统一依赖版本管理 |
| 打包方式 | spring-boot-maven-plugin repackage | 可执行 JAR |
| 代码质量 | SonarQube（sonar-maven-plugin） | 静态代码分析 |
| Git 信息 | git-commit-id-plugin | 生成 git.properties |

### Testing Infrastructure

| 测试类型 | 工具 | 说明 |
|----------|------|------|
| 单元测试 | JUnit（Spring Boot Test） | 各模块独立单元测试 |
| 编译跳过 | `-DskipTests` | 快速编译跳过测试 |

### Dependency Management

#### Key Dependencies

| 依赖 | 版本 | 用途 |
|------|------|------|
| Spring Boot | 2.2.6.RELEASE | 微服务基础框架 |
| Spring Cloud | Hoxton.SR6 | 微服务治理 |
| MyBatis-Plus | — | ORM 框架 |
| MySQL Connector | 8.x（com.mysql.cj.jdbc） | 数据库驱动 |
| Elasticsearch | 7.15.2 | 全文检索 |
| RabbitMQ（spring-boot-starter-amqp） | 2.4.17（spring-amqp） | 消息队列 |
| Redis（Jedis） | — | 缓存 |
| Activiti | — | 工作流引擎 |
| Liquibase | 3.6.3 | 数据库迁移 |
| Lombok | 1.18.20 | 代码简化 |
| PageHelper | 1.3.0 | 分页插件 |
| Knife4j | — | API 文档 |
| Jasypt | 3.0.5 | 配置加密 |
| Hutool | — | 工具类库 |
| OkHttp | 4.3.1 | HTTP 客户端 |
| FreeMarker | 2.3.30 | 模板引擎 |
| FFmpeg | — | 视频转码 |
| MinIO | 8.5.2 | 对象存储 |
| 华为云 OBS | 3.21.8+ | 华为云对象存储 |
| Prometheus（micrometer） | 1.3.20 | 监控指标 |
| Arthas | 3.5.6 | 在线诊断 |
| Guava | 20.0 | 工具类库 |

#### Dependency Strategy

- **版本统一管理**：通过 `mdzy-framework` 父 POM 的 `dependencyManagement` 统一管理所有子模块的依赖版本
- **模块化 SDK**：每个基础服务提供 SDK 模块，业务模块按需引入，避免依赖膨胀
- **版本锁定**：关键依赖（Spring Boot、Spring Cloud、Elasticsearch）在父 POM 中锁定版本
- **排除冲突**：通过 `<exclusions>` 排除传递依赖中的冲突版本（如 Druid、Antlr、Log4j）
- **安全加固**：使用 Jasypt 加密敏感配置，Tomcat 版本锁定 9.0.89

### CI/CD Pipeline

```mermaid
flowchart LR
    Git["Git Push"]
    Build["Maven Build<br/>mvn clean install"]
    Test["Run Tests<br/>sonar:sonar"]
    Package["Package JAR<br/>spring-boot:repackage"]
    DockerBuild["Docker Build<br/>docker build"]
    Deploy["Deploy<br/>docker run / K8s"]
    
    Git --> Build
    Build --> Test
    Test --> Package
    Package --> DockerBuild
    DockerBuild --> Deploy
```

### 部署架构

```mermaid
graph TD
    subgraph "外部访问层"
        Client["浏览器/移动端"]
        DingTalk["钉钉"]
        ExternalSys["外部系统 MES/WMS"]
    end
    
    subgraph "网关层"
        Zuul["Zuul 网关 :9001"]
        ESBGW["ESB OpenAPI 网关 :9002"]
    end
    
    subgraph "核心服务层"
        HSSU["HSSU 聚合 :9015"]
        Workflow["工作流引擎"]
        DMS["DMS 文档 :9031"]
        TMS["TMS 培训 :9036"]
        QMS["QMS 质量"]
        QDMS["QDMS 文档"]
        ESB["ESB 集成 :9040"]
        Form["表单中心"]
        Msg["消息中心 :9018"]
        EJob["异步任务"]
    end
    
    subgraph "中间件层"
        MySQL["MySQL"]
        Redis["Redis"]
        RabbitMQ["RabbitMQ"]
        Nacos["Nacos"]
        ES["Elasticsearch"]
    end
    
    subgraph "存储层"
        OBS["华为云 OBS"]
        MinIO["MinIO"]
    end
    
    Client --> Zuul
    DingTalk --> Zuul
    ExternalSys --> ESBGW
    
    Zuul --> HSSU
    Zuul --> Workflow
    Zuul --> DMS
    Zuul --> TMS
    Zuul --> QMS
    Zuul --> QDMS
    Zuul --> ESB
    Zuul --> Form
    Zuul --> Msg
    Zuul --> EJob
    
    ESBGW --> ESB
    
    HSSU --> MySQL
    HSSU --> Redis
    HSSU --> RabbitMQ
    TMS --> ES
    DMS --> OBS
    DMS --> MinIO
    QDMS --> OBS
    QDMS --> MinIO
```

## 服务端口分配

| 服务 | 端口 | 说明 |
|------|------|------|
| mdzh-gateway | 9001 | Zuul 主网关 |
| mdzy-esb-openapi-gateway | 9002 | ESB OpenAPI 网关 |
| mdzy-hssu-center | 9015 | HSSU 聚合应用 |
| mdzh-message-center | 9018 | 消息中心 |
| mdzy-smart-doc | 9031 | DMS 文档管理 |
| mdzy-qdtms-tms | 9036 | TMS 培训管理 |
| mdzy-platform-esb | 9040 | ESB 企业服务总线 |

## DMS 文档管理系统

<details>
<summary>Related Source Files</summary>

- `mdzy-platform-service-hssu/mdzy-dms/dms-webapp/src/main/resources/application.yml` — DMS 应用配置，包含 OnlyOffice、OBS、Netty 配置
- `mdzy-platform-service-hssu/mdzy-dms/dms-server/` — DMS 核心服务端
- `mdzy-platform-service-hssu/mdzy-dms/dms-sdk/` — DMS Feign 客户端 SDK
- `mdzy-platform-service-hssu/mdzy-dms/dms-webapp/` — DMS Web 应用入口
- `mdzy-platform-service-hssu/mdzy-dms/dms-launch/` — DMS 启动器

</details>

### Problem & Approach

DMS（Document Management System）是 HSSU 平台中的通用文档管理服务，与 QDMS（受控文档管理）不同，DMS 面向的是更通用的文档场景：团队文档协作、文档在线预览编辑、文档版本对比、文件分享等。DMS 通过集成 OnlyOffice 实现在线编辑，通过 Netty 实现大文件传输，通过 OBS/MinIO 实现云存储。

### System Architecture

```mermaid
graph TD
    DMSWebapp["dms-webapp<br/>:9031"]
    
    DMSWebapp --> DMSServer["dms-server<br/>核心服务"]
    DMSWebapp --> DMSSdk["dms-sdk<br/>SDK 客户端"]
    
    DMSServer --> OnlyOffice["OnlyOffice 集成<br/>在线预览/编辑"]
    DMSServer --> Netty["Netty 服务<br/>:9899 大文件传输"]
    DMSServer --> Comparison["文档对比服务<br/>版本差异比较"]
    DMSServer --> TeamDoc["团队文档<br/>协作空间"]
    DMSServer --> Share["文件分享<br/>外链/水印"]
    DMSServer --> Security["安全控制<br/>Token 认证/水印"]
    
    DMSServer --> OBS["华为云 OBS"]
    DMSServer --> MinIO["MinIO"]
    DMSServer --> MQ["RabbitMQ<br/>异步任务/重试"]
```

### Core Workflows

```mermaid
sequenceDiagram
    participant User as 用户
    participant DMS as DMS 服务
    participant OnlyOffice as OnlyOffice
    participant OBS as OBS/MinIO
    participant MQ as RabbitMQ
    
    User->>DMS: 上传文档
    DMS->>DMS: 文件校验（大小/类型）
    DMS->>OBS: 存储文件
    OBS-->>DMS: 存储路径
    DMS->>DMS: 记录文件元数据
    DMS-->>User: 上传成功
    
    User->>DMS: 在线编辑文档
    DMS->>OnlyOffice: 获取编辑 Token
    OnlyOffice-->>DMS: Token
    DMS-->>User: 编辑器 URL
    
    OnlyOffice->>DMS: 保存回调
    DMS->>OBS: 更新文件
    DMS->>MQ: 发布文件变更事件
```

### Key Components

| 组件 | 文件 | 职责 |
|------|------|------|
| OnlyOffice 集成 | 配置于 `application.yml` | 文档在线预览与编辑 |
| 文档对比 | `comparison-server` 配置 | 文档版本差异对比 |
| Netty 服务 | 端口 9899 | 大文件分片上传 |
| 安全控制 | `security.secret` 配置 | Token 认证与过期管理 |
| 水印 | `watermark.suffix` 配置 | 文档水印生成 |
| MQ 消费者 | `mq.enableConsumer` | 异步文件处理与重试 |

### Design Decisions & Trade-offs

| 决策 | 选择 | 替代方案 | 理由 |
|------|------|----------|------|
| 在线编辑 | OnlyOffice | Collabora/LibreOffice Online | OnlyOffice 与 Office 格式兼容性最佳 |
| 大文件传输 | Netty 自定义协议 | HTTP 分片上传 | Netty 零拷贝和高并发能力更适合大文件场景 |
| 存储模式 | `prop.mode: UPLOAD_OBS` | 本地存储 | 通过配置切换 OBS 和 MinIO，支持混合部署 |
| 异步处理 | RabbitMQ + 定时重试 | 同步处理 | 文件转换/同步等耗时操作异步化 |

## 消息中心

<details>
<summary>Related Source Files</summary>

- `mdzy-platform-service-hssu/mdzy-msg-center/msg-center-webapp/src/main/resources/application.yml` — 消息中心配置，含 Nacos 服务发现
- `mdzy-platform-service-hssu/mdzy-msg-center/msg-center-server/` — 消息核心服务
- `mdzy-platform-service-hssu/mdzy-msg-center/msg-center-sdk/` — 消息 SDK
- `mdzy-platform-service-hssu/mdzy-msg-center/msg-center-bail/` — 消息业务逻辑层

</details>

### Problem & Approach

微服务架构中，各业务模块（工作流审批、培训任务、质量事件）都需要发送通知消息。如果每个模块各自实现消息发送，会导致消息格式不统一、发送渠道难管理、用户偏好无法统一配置。

消息中心提供统一的消息发送服务：系统消息推送、邮件通知、短信通知、站内消息。业务模块通过 SDK 调用消息中心，消息中心负责消息模板渲染、渠道选择、发送和追踪。

### System Architecture

```mermaid
graph TD
    MsgWebapp["msg-center-webapp<br/>:9018"]
    
    MsgWebapp --> MsgServer["msg-center-server<br/>核心服务"]
    MsgWebapp --> MsgSdk["msg-center-sdk<br/>SDK"]
    MsgWebapp --> MsgBail["msg-center-bail<br/>业务逻辑"]
    
    MsgServer --> Template["消息模板引擎<br/>FreeMarker"]
    MsgServer --> ChannelRouter["渠道路由器<br/>站内信/邮件/短信"]
    MsgServer --> Nacos["Nacos 服务发现"]
    MsgServer --> MQ["RabbitMQ<br/>消息队列"]
    MsgServer --> DB["MySQL<br/>消息记录"]
```

### Core Workflows

```mermaid
sequenceDiagram
    participant Biz as 业务模块
    participant MsgSDK as 消息 SDK
    participant Msg as 消息中心
    participant MQ as RabbitMQ
    participant User as 用户
    
    Biz->>MsgSDK: 发送消息请求
    MsgSDK->>Msg: Feign 调用
    Msg->>Msg: 加载消息模板
    Msg->>Msg: 渲染模板内容
    Msg->>Msg: 路由选择发送渠道
    Msg->>MQ: 发布消息事件
    Msg->>DB: 记录消息日志
    MQ->>User: 推送通知
    Msg-->>Biz: 发送结果
```

### Key Components

| 组件 | 职责 |
|------|------|
| 消息模板引擎 | 基于 FreeMarker 的消息内容渲染 |
| 渠道路由器 | 根据消息类型和用户偏好选择发送渠道 |
| 线程池 | `coreSize: 20, maxSize: 200` 处理高并发消息发送 |
| Nacos 注册 | 服务注册与发现，支持动态扩缩容 |
| 手动确认 | RabbitMQ `acknowledge-mode: MANUAL` 确保消息不丢失 |

## 日志审计中心

<details>
<summary>Related Source Files</summary>

- `mdzy-platform-service-hssu/mdzy-log-center/log-center-bail/src/main/java/com/mdzy/platform/hssu/log/bail/service/CommonAuditLogService.java` — 通用审计日志服务
- `mdzy-platform-service-hssu/mdzy-log-center/log-center-sdk/src/main/java/com/mdzy/platform/hssu/log/sdk/annotation/AuditLog.java` — 审计日志注解
- `mdzy-platform-service-hssu/mdzy-log-center/log-center-sdk/src/main/java/com/mdzy/platform/hssu/log/sdk/enums/Module.java` — 模块枚举定义
- `mdzy-platform-service-hssu/mdzy-log-center/log-center-launch/` — 日志启动器

</details>

### Problem & Approach

制药行业对审计追踪有严格的 GxP 合规要求：所有关键操作必须记录操作人、操作时间、操作内容、操作结果、IP 地址等信息，且审计日志不可篡改、不可删除。

日志审计中心通过 `@AuditLog` 注解实现声明式审计日志记录，业务代码只需在方法上添加注解，AOP 自动拦截并记录审计信息。同时支持统一审计日志（unify）和 ES 全文检索，满足合规审计的查询需求。

### System Architecture

```mermaid
graph TD
    LogSdk["log-center-sdk<br/>@AuditLog 注解"]
    LogBail["log-center-bail<br/>CommonAuditLogService"]
    LogLaunch["log-center-launch<br/>AOP 切面拦截"]
    LogWebapp["log-center-webapp<br/>查询 API"]
    
    LogSdk --> LogLaunch
    LogLaunch --> LogBail
    LogBail --> DB["MySQL<br/>审计日志存储"]
    LogBail --> ES["Elasticsearch<br/>全文检索"]
    LogBail --> International["国际化服务<br/>多语言支持"]
    LogWebapp --> DB
    LogWebapp --> ES
```

### Core Workflows

```mermaid
sequenceDiagram
    participant Biz as 业务方法
    participant AOP as @AuditLog AOP
    participant LogService as CommonAuditLogService
    participant DB as MySQL
    participant ES as Elasticsearch
    
    Biz->>AOP: 方法执行
    AOP->>AOP: 提取注解信息
    AOP->>AOP: 获取原始数据（@OriginalData）
    AOP->>Biz: 执行原方法
    Biz-->>AOP: 返回结果
    AOP->>LogService: 构建审计日志
    LogService->>DB: 存储审计日志
    LogService->>ES: 索引审计日志（可选）
    AOP-->>Biz: 返回结果
```

### Key Components

| 组件 | 职责 |
|------|------|
| @AuditLog | 声明式审计日志注解，配置模块、操作类型、描述 |
| @OriginalData | 标记需要记录原始数据的方法参数 |
| CommonAuditLogService | 审计日志核心服务，处理日志构建、存储、索引 |
| Module 枚举 | 定义所有业务模块的标识（UNIFY, TMS, QMS, QDMS 等） |
| 统一审计 | `unify: 1` 启用统一审计日志格式 |
| ES 索引 | 可选启用（`es.enable: 0/1`），支持全文检索 |

## 权限中心

<details>
<summary>Related Source Files</summary>

- `mdzy-platform-service-hssu/mdzy-permission-center/permission-center-server/` — 权限核心服务
- `mdzy-platform-service-hssu/mdzy-permission-center/permission-center-sdk/` — 权限 SDK，含 `@EnablePermissionClient` 注解
- `mdzy-platform-service-hssu/mdzy-permission-center/permission-center-bail/` — 权限业务逻辑
- `mdzy-platform-service-hssu/mdzy-hssu-webapp/src/main/java/com/mdzy/platform/hssu/HssuApp.java:28` — 权限客户端启用示例

</details>

### Problem & Approach

制药行业的权限管理需要支持：功能权限（菜单/按钮级别）、数据权限（按部门/角色隔离）、角色继承与组合。传统 RBAC 模型难以满足复杂的业务权限需求。

权限中心扩展了 RBAC 模型，通过 `@EnablePermissionClient` 注解在业务模块中启用权限校验，支持自定义权限验证实现（如 `MenuPermissionVerifyImpl`），提供细粒度的数据权限控制。

### System Architecture

```mermaid
graph TD
    PermSdk["permission-center-sdk<br/>@EnablePermissionClient"]
    PermServer["permission-center-server<br/>核心服务"]
    PermBail["permission-center-bail<br/>业务逻辑"]
    
    PermSdk --> PermServer
    PermServer --> PermBail
    PermBail --> RoleService["角色权限管理"]
    PermBail --> DataPermService["数据权限控制"]
    PermBail --> MenuService["菜单权限"]
    PermBail --> DB["MySQL<br/>权限数据"]
```

### Key Components

| 组件 | 职责 |
|------|------|
| @EnablePermissionClient | 权限客户端启用注解，配置权限验证实现类 |
| MenuPermissionVerifyImpl | 菜单权限验证实现，在 HSSU 聚合应用中注册 |
| 角色权限管理 | 角色 CRUD、权限分配、角色继承 |
| 数据权限控制 | 按部门/角色/租户隔离数据访问范围 |

## 电子签名中心

<details>
<summary>Related Source Files</summary>

- `mdzy-platform-service-hssu/mdzy-se-center/se-center-server/` — 电子签名核心服务
- `mdzy-platform-service-hssu/mdzy-se-center/se-center-sdk/` — 电子签名 SDK
- `mdzy-platform-service-hssu/mdzy-se-center/se-center-bail/` — 电子签名业务逻辑
- `mdzy-platform-service-hssu/mdzy-se-center/se-center-webapp/` — 电子签名 Web 应用

</details>

### Problem & Approach

制药行业对电子签名有严格的 21 CFR Part 11 合规要求：电子签名必须与手写签名具有同等法律效力，必须包含签名人身份验证、签名意图确认、签名不可抵赖等特性。

电子签名中心提供完整的电子签名服务：签章管理、签名验证、证书管理、签名审计。与工作流引擎紧密集成，在审批节点自动触发签名流程。

### Core Workflows

```mermaid
sequenceDiagram
    participant User as 用户
    participant WF as 工作流引擎
    participant SE as 电子签名中心
    participant Cert as 证书管理
    participant Audit as 审计日志
    
    WF->>SE: 请求签名（审批节点）
    SE->>User: 弹出签名确认
    User->>SE: 输入签名密码/生物特征
    SE->>Cert: 验证证书有效性
    Cert-->>SE: 证书有效
    SE->>SE: 生成电子签名
    SE->>Audit: 记录签名审计日志
    SE-->>WF: 签名完成
    WF->>WF: 继续流程
```

### Design Decisions & Trade-offs

| 决策 | 选择 | 替代方案 | 理由 |
|------|------|----------|------|
| 签名方式 | 密码 + 证书双因子 | 单一密码 | 满足 21 CFR Part 11 的身份验证要求 |
| 签名存储 | 独立签名表 + ES 索引 | 仅数据库 | 支持审计查询和全文检索 |

## 表单中心

<details>
<summary>Related Source Files</summary>

- `mdzy-platform-service-hssu/mdzy-form-center/mdzy-form-center-api/pom.xml` — 表单 API 模块，被用户中心依赖
- `mdzy-platform-service-hssu/mdzy-form-center/mdzy-form-center-server/` — 表单核心服务
- `mdzy-platform-service-hssu/mdzy-form-center/mdzy-form-center-bail/` — 表单业务逻辑
- `mdzy-platform-service-hssu/mdzy-form-center/mdzy-form-center-webapp/` — 表单 Web 应用

</details>

### Problem & Approach

制药行业的业务表单（质量事件报告、培训记录、审计检查表）格式多样且经常变化，如果每个表单都硬编码开发，开发效率低且难以维护。

表单中心提供动态表单能力：通过可视化表单设计器定义表单结构，运行时动态渲染表单，表单数据统一存储和查询。表单可与工作流绑定，在审批节点自动展示。

### System Architecture

```mermaid
graph TD
    FormApi["mdzy-form-center-api<br/>API 定义"]
    FormServer["mdzy-form-center-server<br/>核心服务"]
    FormBail["mdzy-form-center-bail<br/>业务逻辑"]
    FormWebapp["mdzy-form-center-webapp<br/>Web 应用"]
    
    FormApi --> FormServer
    FormServer --> FormBail
    FormBail --> FormDesign["表单设计器<br/>拖拽式设计"]
    FormBail --> FormRender["表单渲染引擎<br/>动态渲染"]
    FormBail --> FormData["表单数据管理<br/>存储与查询"]
    FormBail --> Workflow["工作流绑定<br/>审批节点展示"]
    FormBail --> DB["MySQL<br/>表单定义与数据"]
```

## 异步任务服务（EJob）

<details>
<summary>Related Source Files</summary>

- `mdzy-platform-service-hssu/mdzy-ejob/mdzy-ejob-server/` — 异步任务核心服务
- `mdzy-platform-service-hssu/mdzy-ejob/mdzy-ejob-sdk/` — 异步任务 SDK
- `mdzy-platform-service-hssu/mdzy-ejob/mdzy-ejob-bail/` — 异步任务业务逻辑
- `mdzy-platform-service-hssu/mdzy-ejob/mdzy-ejob-webapp/` — 异步任务 Web 应用

</details>

### Problem & Approach

制药平台中存在大量耗时操作：批量数据导入、报表生成、文件转换、定时任务（如培训任务自动分配、课程到期提醒）。这些操作如果在请求线程中同步执行，会导致超时和用户体验差。

EJob 提供异步任务调度与执行能力：任务注册、调度触发、执行监控、失败重试、进度查询。支持 Cron 定时调度和即时触发两种模式。

### Core Workflows

```mermaid
sequenceDiagram
    participant Biz as 业务模块
    participant EJob as EJob 服务
    participant Scheduler as 调度器
    participant Worker as 执行器
    participant DB as MySQL
    
    Biz->>EJob: 注册任务
    EJob->>DB: 存储任务定义
    Scheduler->>DB: 扫描待执行任务
    Scheduler->>Worker: 分配任务
    Worker->>Worker: 执行任务逻辑
    Worker->>DB: 更新任务状态
    Worker->>Biz: 回调通知
```

## 文件转换服务

<details>
<summary>Related Source Files</summary>

- `mdzy-platform-service-hssu/mdzy-file-converter/file-converter-server/` — 文件转换核心服务
- `mdzy-platform-service-hssu/mdzy-file-converter/file-converter-sdk/` — 文件转换 SDK
- `mdzy-platform-service-hssu/mdzy-file-converter/file-converter-bail/` — 文件转换业务逻辑
- `mdzy-platform-service-hssu/mdzy-file-converter/file-converter-webapp/` — 文件转换 Web 应用

</details>

### Problem & Approach

制药平台需要处理多种文件格式的转换：Office 文档转 PDF、PDF 转图片、文件预览生成等。转换需求分散在多个业务模块中，各自实现会导致重复开发和资源浪费。

文件转换服务提供统一的文件格式转换能力，支持 PDF 转换、Office 文档转换、图片处理等。通过 SDK 提供给各业务模块调用，支持 LOCAL/REMOTE 模式切换。

### Design Decisions & Trade-offs

| 决策 | 选择 | 替代方案 | 理由 |
|------|------|----------|------|
| 转换引擎 | 独立服务封装 | 业务模块内嵌 | 统一管理转换资源，避免资源竞争 |
| 环境切换 | LOCAL/REMOTE 模式 | 固定远程调用 | 开发时 LOCAL 模式直接调用本地服务，无需部署 |

## 基础数据服务

<details>
<summary>Related Source Files</summary>

- `mdzy-platform-service-hssu/mdzy-basic-data/basic-data-server/src/main/java/com/mdzy/platform/hssu/basicdata/bail/` — 基础数据核心实现
- `mdzy-platform-service-hssu/mdzy-basic-data/basic-data-server/src/main/java/com/mdzy/platform/hssu/basicdata/bail/entity/` — 基础数据实体类（20+ 实体）
- `mdzy-platform-service-hssu/mdzy-basic-data/basic-data-server/src/main/java/com/mdzy/platform/hssu/basicdata/bail/mapper/` — 基础数据 Mapper（17 个）
- `mdzy-platform-service-hssu/mdzy-basic-data/basic-data-server/src/main/java/com/mdzy/platform/hssu/basicdata/bail/feign/` — Feign 客户端（DmsClient, FormCenterClient, QmsClient, TmsClient）

</details>

### Problem & Approach

制药平台中，基础数据（字典、配置、业务对象定义、流程类型等）被所有业务模块依赖。如果每个模块各自维护，会导致数据不一致和维护困难。

基础数据服务提供统一的基础数据管理：字典管理（BizFieldConfig）、配置管理（BasicConfig, DbCommonConfig）、业务对象定义（BizObj）、流程类型配置（ProctypeInfo）、数据关系管理（DataRel）、数据迁移（DataMigration）等。

### System Architecture

```mermaid
graph TD
    BasicDataServer["basic-data-server<br/>核心服务"]
    
    BasicDataServer --> BizObj["业务对象管理<br/>BizObj/BizRel/BizFieldConfig"]
    BasicDataServer --> ProcType["流程类型配置<br/>ProctypeInfo/ProctypePdkey"]
    BasicDataServer --> DictConfig["字典与配置<br/>BasicConfig/ConfigDetail/DbCommonConfig"]
    BasicDataServer --> DataRel["数据关系<br/>DataRel/DataTypeRel"]
    BasicDataServer --> DataMig["数据迁移<br/>DataMigration/BdMigrationDbConfig"]
    BasicDataServer --> QueryMgr["查询管理<br/>BdQueryMgr"]
    BasicDataServer --> ProcGroup["流程分组<br/>ProcGroup"]
    
    BasicDataServer --> Feigns["外部 Feign 客户端<br/>DmsClient/FormCenterClient/QmsClient/TmsClient"]
    BasicDataServer --> DB["MySQL"]
    BasicDataServer --> MinIO["MinIO"]
    BasicDataServer --> OBS["华为云 OBS"]
```

### Key Entities

| 实体 | 文件 | 职责 |
|------|------|------|
| BizObj | `entity/BizObj.java` | 业务对象定义 |
| BizFieldConfig | `entity/BizFieldConfig.java` | 业务字段配置 |
| BizRel | `entity/BizRel.java` | 业务对象关系 |
| ProctypeInfo | `entity/ProctypeInfo.java` | 流程类型信息 |
| BasicConfig | `entity/BasicConfig.java` | 基础配置项 |
| DbCommonConfig | `entity/DbCommonConfig.java` | 数据库通用配置 |
| DataMigration | `entity/DataMigration.java` | 数据迁移任务 |
| ProcGroup | `entity/ProcGroup.java` | 流程分组 |
| BdQueryMgr | `entity/BdQueryMgr.java` | 查询管理器 |

### Design Decisions & Trade-offs

| 决策 | 选择 | 替代方案 | 理由 |
|------|------|----------|------|
| 查询条件转换 | 策略模式（QueryConditionConvertAbstract） | if-else 分支 | 不同字段类型需要不同的查询条件转换逻辑，策略模式便于扩展 |
| 数据迁移 | 独立迁移服务 + 批量导入导出 | 手动 SQL | 支持大数据量迁移，提供进度追踪和错误处理 |
| 事件驱动 | Spring Event（DataFieldEvent） | 直接调用 | 数据字段变更时通知相关模块，解耦业务逻辑 |
| 重复检测 | DuplicateNameDetectionEnum 枚举 | 硬编码规则 | 支持多种重复检测策略，灵活配置 |

## 许可证服务

<details>
<summary>Related Source Files</summary>

- `mdzy-platform-service-hssu/mdzy-license/mdzy-license-server/` — 许可证核心服务
- `mdzy-platform-service-hssu/mdzy-license/mdzy-license-client/` — 许可证客户端，被 QDTMS 模块引用
- `mdzy-platform-service-hssu/mdzy-license/mdzy-license-sdk/` — 许可证 SDK
- `mdzy-platform-service-hssu/mdzy-license/mdzy-license-bail/` — 许可证业务逻辑

</details>

### Problem & Approach

作为商业化 SaaS 产品，MDZY 平台需要控制客户的功能使用权限和有效期。传统方案将许可证校验嵌入每个业务模块，导致校验逻辑分散、难以统一管理。

许可证服务提供独立的许可证管理能力：许可证验证、授权管理、到期提醒。业务模块通过 `mdzy-license-client` 引入客户端，在启动时自动校验许可证有效性。

### Key Components

| 组件 | 职责 |
|------|------|
| 许可证验证 | 验证许可证签名、有效期、功能授权 |
| 授权管理 | 管理客户购买的功能模块授权 |
| 客户端集成 | `mdzy-license-client` 提供启动时自动校验 |

## 标识符生成服务

<details>
<summary>Related Source Files</summary>

- `mdzy-platform-service-hssu/mdzy-identifier/` — 标识符生成服务

</details>

### Problem & Approach

制药平台中需要生成大量唯一标识符：文档编号、流程实例号、培训任务号、质量事件号等。这些编号需要满足特定的编码规则（如含日期、流水号、前缀等），且需要保证分布式环境下的唯一性。

标识符生成服务提供统一的唯一标识符生成能力，支持分布式 ID 生成和自定义序列号规则。

## Redis 服务封装

<details>
<summary>Related Source Files</summary>

- `mdzy-platform-service-hssu/mdzy-redis/` — Redis 服务封装

</details>

### Design Decisions & Trade-offs

| 决策 | 选择 | 替代方案 | 理由 |
|------|------|----------|------|
| 客户端 | Jedis | Lettuce | 项目初期选型，Jedis 社区成熟度高 |
| 连接池 | `max-active: 50, max-idle: 20` | 默认配置 | 根据并发量调优，避免连接耗尽 |
| 超时 | 5000ms 连接超时 | 默认 2000ms | 网络波动场景下避免频繁超时 |

## 报表服务

<details>
<summary>Related Source Files</summary>

- `mdzy-platform-service-hssu/mdzy-report/report-server/` — 报表核心服务
- `mdzy-platform-service-hssu/mdzy-report/report-sdk/` — 报表 SDK
- `mdzy-platform-service-hssu/mdzy-report/report-bail/` — 报表业务逻辑

</details>

### Problem & Approach

制药平台需要多种报表：培训报表、质量趋势报表、审计报表等。报表需求多变且每个客户可能有不同的报表格式。

报表服务提供统一的报表生成和管理能力，同时集成 BI 报表工具（ReportBI），通过 JWT 参数实现免登录跳转，支持嵌入式报表展示。

### Key Components

| 组件 | 职责 |
|------|------|
| 报表设计 | 可视化报表模板设计 |
| 报表生成 | 基于模板和数据源动态生成报表 |
| 报表导出 | 支持 PDF、Excel 等多种格式导出 |
| BI 集成 | `reportbi.hostname` 配置 BI 报表工具地址，JWT 免登录跳转 |

## 飞书集成

<details>
<summary>Related Source Files</summary>

- `mdzy-platform-middleware-esb/esb-server/src/main/java/com/mdzy/platform/esb/server/controller/v1/feishu/FeishuWikiController.java` — 飞书知识库集成
- `mdzy-platform-middleware-esb/esb-webapp/src/main/resources/application.yml:72-78` — 飞书多租户配置

</details>

### Problem & Approach

制药企业越来越多地使用飞书作为协作平台，需要将 MDZY 平台的文档、流程与飞书知识库打通。

ESB 模块通过飞书开放 API 实现知识库同步，支持多租户独立配置（每个租户可配置独立的飞书 spaceId 和 cloudParentNode），实现文档的自动同步到飞书知识库。

### Key Configuration

| 配置项 | 说明 |
|--------|------|
| `mdzy.feishu.wiki.configs` | 多租户飞书知识库配置列表 |
| `tenantId` | 租户 ID（如 group01） |
| `spaceId` | 飞书知识库空间 ID |
| `cloudParentNode` | 飞书知识库父节点 Token |

## 钉钉门户集成

<details>
<summary>Related Source Files</summary>

- `mdzy-platform-webapi-gateway/mdzy-ding-portal/` — 钉钉门户模块
- `mdzy-platform-service-hssu/mdzy-user-center/user-center-server/src/main/java/com/mdzy/platform/ucenter/server/controller/DingPortalController.java` — 钉钉门户用户控制器

</details>

### Problem & Approach

制药企业员工需要移动端访问培训、审批等功能。钉钉作为企业常用的移动办公平台，集成钉钉门户可以让员工在钉钉内直接使用 MDZY 平台功能。

网关通过 `/dingPortal/**` 路由将请求转发到钉钉门户模块，用户中心提供钉钉认证和用户同步。

## 多租户架构

<details>
<summary>Related Source Files</summary>

- `mdzy-platform-service-hssu/mdzy-hssu-webapp/src/main/java/com/mdzy/platform/hssu/HssuApp.java:25` — `@EnableTenant` 注解
- `mdzy-platform-service-hssu/mdzy-hssu-webapp/src/main/java/com/mdzy/platform/hssu/MyMdzyTenantHandler.java` — 自定义租户处理器
- `mdzy-qdt-service-qdtms/pom.xml:35` — `mdzy-qdt-context` 多租户上下文依赖

</details>

### Problem & Approach

SaaS 平台需要支持多个客户（租户）共享同一套系统，同时保证数据隔离。制药行业还需要支持集团型租户（一个集团下有多个子公司）。

MDZY 平台采用"共享数据库 + 租户字段隔离"模式，通过 `TenantContextHolder` 在请求上下文中传递租户信息，MyBatis-Plus 拦截器自动在 SQL 中添加租户过滤条件。HSSU 聚合应用通过 `@EnableTenant` 注解启用多租户，并自定义 `MyMdzyTenantHandler` 实现租户解析逻辑。

### System Architecture

```mermaid
sequenceDiagram
    participant Request as HTTP 请求
    participant Filter as 租户过滤器
    participant Context as TenantContextHolder
    participant MyBatis as MyBatis 拦截器
    participant DB as MySQL
    
    Request->>Filter: 请求到达
    Filter->>Filter: 从 Header/Token 解析租户 ID
    Filter->>Context: 设置租户上下文
    Request->>MyBatis: 执行 SQL
    MyBatis->>Context: 获取租户 ID
    MyBatis->>MyBatis: 添加租户过滤条件
    MyBatis->>DB: 执行带租户条件的 SQL
    DB-->>MyBatis: 查询结果
    MyBatis-->>Request: 返回结果
    Filter->>Context: 清理租户上下文
```

### Key Components

| 组件 | 职责 |
|------|------|
| @EnableTenant | 启用多租户功能，配置租户处理器 |
| TenantContextHolder | 线程级租户上下文持有者 |
| MyMdzyTenantHandler | 自定义租户解析逻辑 |
| mdzy-qdt-context | QDT 模块共享的租户上下文组件 |
| mdzy-qdt-sharding | 分片策略，支持大数据量租户的数据分片 |
| mdzy-qdt-canary | 灰度发布策略，支持租户级别的灰度 |

## 模块开发规范

### 标准模块结构

每个业务模块遵循统一的四层结构，以用户中心为例：

```
mdzy-user-center/
├── pom.xml                          # 模块父 POM，管理子模块依赖
├── user-center-server/              # 服务端：核心业务逻辑实现
│   └── src/main/java/com/mdzy/platform/ucenter/server/
│       ├── controller/              # 控制器层（41 个 Controller）
│       ├── manager/                 # 业务管理器
│       └── ...
├── user-center-webapp/              # Web 应用入口
│   └── src/main/resources/
│       └── application.yml          # 应用配置
├── user-center-sdk/                 # SDK 客户端：Feign 接口 + DTO
│   └── src/main/java/com/mdzy/platform/hssu/ucenter/sdk/
│       ├── api/                     # Feign 接口定义
│       ├── dto/                     # 数据传输对象
│       ├── request/                 # 请求对象
│       ├── response/                # 响应对象
│       └── enums/                   # 枚举定义
└── user-center-bail/                # 业务逻辑层：Service 实现
    └── src/main/java/com/mdzy/platform/hssu/ucenter/bail/
        ├── apiimpl/                 # API 实现类
        ├── service/                 # 业务服务接口与实现
        ├── entity/                  # 数据库实体
        ├── mapper/                  # MyBatis Mapper
        ├── dto/                     # 内部 DTO
        ├── enums/                   # 业务枚举
        ├── event/                   # Spring 事件定义
        └── constants/               # 常量定义
```

### 分层职责

| 层级 | 子模块 | 职责 | 依赖方向 |
|------|--------|------|----------|
| API 定义 | `*-api` | 定义 Feign 接口、DTO、Request/Response | 无依赖 |
| SDK 客户端 | `*-sdk` | 封装 Feign 调用，提供类型安全的远程调用 | 依赖 api |
| 业务逻辑 | `*-bail` | Service 实现、Entity 定义、Mapper 数据访问 | 依赖 sdk |
| 服务端 | `*-server` | 组装 bail + sdk，实现 Controller | 依赖 bail, sdk |
| 启动器 | `*-launch` | 依赖组装、启动配置 | 依赖 server |
| Web 应用 | `*-webapp` | Spring Boot 启动类、配置文件 | 依赖 launch |

### 服务间通信模式

```mermaid
sequenceDiagram
    participant Consumer as 消费方（如 TMS）
    participant SDK as 提供方 SDK（如 user-center-sdk）
    participant Feign as Feign 客户端
    participant Gateway as Zuul 网关
    participant Provider as 提供方（如 user-center）
    
    Consumer->>SDK: 调用 SDK 接口方法
    SDK->>Feign: 发起 HTTP 请求
    Feign->>Gateway: 通过网关路由
    Gateway->>Provider: 转发到目标服务
    Provider->>Provider: 执行业务逻辑
    Provider-->>Gateway: 返回结果
    Gateway-->>Feign: 返回结果
    Feign-->>SDK: 反序列化响应
    SDK-->>Consumer: 返回类型安全的 DTO
```

### 代码架构模式

#### 1. 平台启动器模式

```java
// HssuApp.java:30 — HSSU 聚合应用启动类
@PlatformRunner(moduleCode = "mdzy-hssu-center")
@EnableTenant(tenantHandler = MyMdzyTenantHandler.class)
@EnableLog(module = Module.UNIFY)
@EnableCaching
@EnablePermissionClient(permissionVerfify = {MenuPermissionVerifyImpl.class})
@EnableQdtBatchFeignClient
public class HssuApp {
    public static void main(String[] args) {
        BootUtils.startBefore();
        SpringApplication.run(HssuApp.class, args);
        BootUtils.startAfter();
    }
}
```

**关键设计点**：
- `@PlatformRunner` — 平台统一启动器注解，标识模块编码
- `@EnableTenant` — 启用多租户，指定自定义租户处理器
- `@EnableLog` — 启用统一审计日志，指定模块标识
- `@EnablePermissionClient` — 启用权限客户端，注册权限验证实现
- `@EnableQdtBatchFeignClient` — 启用批量 Feign 客户端扫描
- `BootUtils.startBefore()/startAfter()` — 启动前后的自定义处理

#### 2. 事件驱动模式

用户中心通过 Spring Event 发布事件（UserMenuDeptActionEvent），各模块监听处理。基础数据模块定义 DataFieldEvent 和 MigCompareEvent 实现数据变更通知。

#### 3. 策略工厂模式

用户认证采用策略工厂模式（UserAuthFactory），根据认证类型选择 EmailAuthServiceImpl 或 LDAP 等策略。基础数据查询条件转换采用策略模式（QueryConditionConvertAbstract），支持日期、关键字、范围等不同转换策略。

#### 4. Feign 客户端集成模式

基础数据模块通过 Feign 调用 DmsClient、FormCenterClient、QmsClient、TmsClient 等外部服务。Canal 同步模块通过 WorkFlowClient 和 FileClient 调用工作流和文件服务。

## 数据架构

### 数据库设计

```mermaid
graph TD
    subgraph "共享数据库"
        MasterDB["master 数据源<br/>主业务数据"]
    end
    
    MasterDB --> UC["用户中心表<br/>uc_user, uc_role, uc_dept, uc_menu"]
    MasterDB --> WF["工作流表<br/>act_*, ext_*"]
    MasterDB --> DMS["文档表<br/>dms_file, dms_folder"]
    MasterDB --> TMS["培训表<br/>tms_course, tms_task, tms_exam"]
    MasterDB --> QMS["质量表<br/>qms_process, qms_severity"]
    MasterDB --> QDMS["文档受控表<br/>qdms_file, qdms_dcc, qdms_dcr"]
    MasterDB --> BD["基础数据表<br/>bd_*, biz_*, proc_*"]
    MasterDB --> Log["审计日志表<br/>audit_log"]
    MasterDB --> Msg["消息表<br/>msg_*"]
```

### 数据库迁移策略

- **工具**：Liquibase 3.6.3
- **配置文件**：`classpath:/liquibase/master.xml`
- **策略**：每个模块独立管理自己的数据库变更，通过 `master.xml` 引入变更集

### 动态数据源

- **框架**：`mdzy-framework-datasource`（基于 dynamic-datasource）
- **配置**：`spring.datasource.dynamic.datasource.master`
- **能力**：支持多数据源动态切换

## 安全架构

### 认证流程

```mermaid
sequenceDiagram
    participant Client as 客户端
    participant Gateway as Zuul 网关
    participant UC as 用户中心
    participant Redis as Redis
    
    Client->>Gateway: POST /userCenter/user/login
    Gateway->>UC: 路由转发
    UC->>UC: 选择认证策略（邮箱/LDAP/钉钉）
    UC->>UC: 验证用户凭证
    UC->>Redis: 存储 Token
    UC-->>Client: 返回 Token + 用户信息
    
    Client->>Gateway: 后续请求（带 Token）
    Gateway->>Gateway: AOP 拦截校验 Token
    Gateway->>Gateway: 检查 passUrlArray 白名单
    Gateway->>UC: 转发请求
    UC-->>Client: 返回业务数据
```

### 安全配置

| 配置项 | 值 | 说明 |
|--------|-----|------|
| 密码加密 | AES + BCrypt | 传输加密 + 存储哈希 |
| 配置加密 | Jasypt 3.0.5 | 敏感配置加密存储 |
| Token 认证 | OAuth2 | 基于 Spring Security OAuth2 |
| 密码策略 | `pwdConfig.open: true` | 密码复杂度、过期策略 |
| 白名单 | `mdzh.aop.passUrlArray` | 网关 AOP 放行路径 |
| 共享服务 | `mdzy.share-services` | 允许绕过网关的服务列表 |

## 消息与事件架构

### RabbitMQ 消息流

```mermaid
graph LR
    subgraph "生产者"
        UC_P["用户中心<br/>用户事件"]
        WF_P["工作流<br/>流程事件"]
        TMS_P["TMS<br/>培训事件"]
        Canal_P["Canal<br/>数据变更"]
    end
    
    subgraph "RabbitMQ"
        Exchange["Topic Exchange<br/>dev-mq"]
        UC_Q["用户队列"]
        WF_Q["工作流队列"]
        TMS_Q["培训队列"]
        DLX["死信队列"]
    end
    
    subgraph "消费者"
        Log_C["日志中心<br/>审计记录"]
        Msg_C["消息中心<br/>通知推送"]
        ES_C["Canal Sync<br/>ES 索引"]
        DMS_C["DMS<br/>异步处理"]
    end
    
    UC_P --> Exchange
    WF_P --> Exchange
    TMS_P --> Exchange
    Canal_P --> Exchange
    
    Exchange --> UC_Q
    Exchange --> WF_Q
    Exchange --> TMS_Q
    
    UC_Q --> Log_C
    UC_Q --> Msg_C
    WF_Q --> Log_C
    TMS_Q --> ES_C
    TMS_Q --> DMS_C
    
    UC_Q -.->|超时/失败| DLX
    WF_Q -.->|超时/失败| DLX
```

### 消息配置

| 配置项 | 值 | 说明 |
|--------|-----|------|
| Virtual Host | `dev-mq` | 开发环境虚拟主机 |
| 连接超时 | 15000ms | 连接建立超时 |
| 发布确认 | `publisher-confirm-type: correlated` | 确保消息到达 Broker |
| 消费并发 | `concurrency: 3, max: 10` | 消费端线程池配置 |
| 预取数量 | `prefetch: 10` | 每次拉取消息数量 |
| 重试策略 | 指数退避（5s→10s→20s→40s→60s） | TMS 模块重试配置 |
| 最大重试 | 3 次 | 失败后进入死信队列 |

## 文件存储架构

### 存储策略

```mermaid
graph TD
    App["业务应用"]
    
    App --> ModeSwitch["prop.mode<br/>存储模式切换"]
    
    ModeSwitch -->|"UPLOAD_OBS"| OBS["华为云 OBS<br/>modePath: test-dms"]
    ModeSwitch -->|"UPLOAD_MINIO"| MinIO["MinIO<br/>modePath: qdms"]
    ModeSwitch -->|"UPLOAD_LOCAL"| Local["本地文件系统<br/>upload.folder"]
    
    App --> Encrypt["文件加密<br/>encrypt: false/true<br/>encrypt-level: 128"]
    App --> Watermark["水印<br/>watermark.suffix: png"]
```

### 文件配置

| 模块 | 存储模式 | 上传路径 | 加密 | 说明 |
|------|----------|----------|------|------|
| DMS | `UPLOAD_OBS` | `/mdzy/dms` | 可选 128 位 | 通用文档存储 |
| TMS | `UPLOAD_OBS` | `/mdzy/dms` | 可选 128 位 | 培训材料存储 |
| QDMS | `UPLOAD_OBS` | `/mdzy/dms` | 可选 128 位 | 受控文档存储 |
| 基础数据 | OBS + MinIO | — | — | 基础数据附件 |

## 配置管理

### 配置层次

```mermaid
graph TD
    EnvVar["环境变量<br/>MYSQL_URL, REDIS_HOST, RABBITMQ_ADDR"]
    AppYml["application.yml<br/>Spring Boot 配置"]
    Jasypt["Jasypt 加密<br/>敏感配置"]
    MdzyConfig["mdzy.* 自定义配置<br/>LOCAL/REMOTE 切换"]
    
    EnvVar --> AppYml
    AppYml --> Jasypt
    AppYml --> MdzyConfig
```

### LOCAL/REMOTE 环境切换

所有依赖的外部服务都支持 `LOCAL` 或 `REMOTE` 模式：

```yaml
mdzy:
  ucenter:
    env: LOCAL          # 用户中心本地模式
  esbCenter:
    env: REMOTE         # ESB 服务远程模式
  log-center:
    env: LOCAL
    audit:
      es:
        enable: 0       # ES 审计禁用
      unify: 1          # 统一审计启用
  tms:
    env: REMOTE         # TMS 培训远程模式
  qms:
    env: REMOTE         # QMS 质量远程模式
  qdms:
    env: REMOTE         # QDMS 文档远程模式
```

**设计意图**：开发时可将不关心的依赖服务设为 `LOCAL`，避免启动全部微服务；生产环境统一设为 `REMOTE`，通过 Feign 远程调用。

## 关键业务流程

### 培训管理完整流程

```mermaid
sequenceDiagram
    participant Admin as 培训管理员
    participant TMS as TMS 系统
    participant WF as 工作流引擎
    participant DMS as DMS 文档
    participant User as 员工
    participant Exam as 考试系统
    
    Admin->>TMS: 1. 定义培训矩阵
    Admin->>TMS: 2. 创建培训计划
    TMS->>WF: 3. 启动审批流程
    WF-->>TMS: 审批通过
    
    TMS->>TMS: 4. 自动分配培训任务
    TMS->>User: 5. 通知员工培训
    
    User->>TMS: 6. 查看培训任务
    TMS->>DMS: 7. 获取培训材料
    DMS-->>User: SOP 文档
    User->>TMS: 8. 完成在线学习
    TMS->>TMS: 9. 记录学习进度
    
    User->>Exam: 10. 参加考试
    Exam->>Exam: 11. 自动评分
    Exam-->>TMS: 12. 考试成绩
    
    TMS->>TMS: 13. 更新培训矩阵完成状态
    TMS->>TMS: 14. 归档培训记录
```

### 质量事件处理流程

```mermaid
flowchart LR
    Event["质量事件<br/>偏差/CAPA/变更/OOS"]
    Create["创建事件<br/>QMS"]
    Severity["严重性评估<br/>自动评分"]
    WF["工作流审批<br/>多级审批"]
    Link["流程联动<br/>自动触发关联"]
    
    Event --> Create
    Create --> Severity
    Severity --> WF
    WF --> Link
    
    Link --> TMS["触发培训<br/>TMS"]
    Link --> QDMS["触发文档变更<br/>QDMS"]
    Link --> Notify["通知相关人员<br/>消息中心"]
    Link --> Audit["审计记录<br/>日志中心"]
```

### 受控文档变更流程

```mermaid
flowchart LR
    Need["变更需求"]
    DCR["发起 DCR<br/>文档变更请求"]
    DCC["DCC 流程<br/>变更控制"]
    Review["审核评估"]
    Update["更新文档<br/>新版本"]
    Approve["审批生效"]
    Train["关联培训<br/>TMS"]
    Archive["旧版本归档"]
    
    Need --> DCR
    DCR --> DCC
    DCC --> Review
    Review --> Update
    Update --> Approve
    Approve --> Train
    Update --> Archive
```

## 外部系统集成全景

```mermaid
graph TD
    MDZY["MDZY 平台"]
    
    subgraph "外部系统"
        MES["MES<br/>制造执行系统"]
        WMS["WMS<br/>仓库管理系统"]
        ERP["ERP<br/>企业资源计划"]
        AD["Azure AD<br/>微软身份认证"]
        Feishu["飞书<br/>知识库协作"]
        DingTalk["钉钉<br/>移动办公"]
        Documentum["Documentum<br/>赛孚士文档管理"]
        BI["ReportBI<br/>商业智能报表"]
    end
    
    MDZY -->|ESB SOAP/HTTP| MES
    MDZY -->|ESB SOAP| WMS
    MDZY -->|ESB| ERP
    MDZY -->|Microsoft Graph| AD
    MDZY -->|飞书 API| Feishu
    MDZY -->|钉钉 API| DingTalk
    MDZY -->|Documentum API| Documentum
    MDZY -->|JWT 免登| BI
```

## 技术债务与待优化项

| 类别 | 问题 | 影响 | 建议 |
|------|------|------|------|
| 网关 | Zuul 已停止维护 | 安全漏洞风险 | 迁移到 Spring Cloud Gateway |
| Java 版本 | Java 8 已停止免费更新 | 安全与性能 | 升级到 Java 17 LTS |
| Spring Boot | 2.2.6 已 EOL | 安全漏洞 | 升级到 2.7.x 或 3.x |
| 配置管理 | 本地 YAML 管理 | 配置分散 | 引入 Nacos Config 统一配置 |
| 日志 | stdout 输出 SQL 日志 | 性能影响 | 生产环境关闭 SQL 日志 |
| 测试 | 缺少自动化测试 | 回归风险 | 补充单元测试和集成测试 |
| 监控 | 仅 Prometheus + Arthas | 缺少链路追踪 | 引入 SkyWalking 或 Sleuth+Zipkin |
| 文档 | 部分模块缺少文档 | 维护困难 | 补充各模块 README |

## 项目统计

| 指标 | 数值 |
|------|------|
| 顶级模块 | 4 |
| 子模块总数 | 约 100+（含 Maven 模块） |
| Java 源文件 | 约 6,653 个 |
| 业务服务 | 20+ 个微服务 |
| 控制器数量 | 约 200+ 个 |
| 实体类 | 约 300+ 个 |
| Maven POM | 100+ 个 |
| 配置文件 | 30+ 个 application.yml |
| 支持外部系统 | 8+ 种（MES/WMS/ERP/Azure AD/飞书/钉钉/Documentum/BI） |

## 服务端口分配

| 服务 | 端口 | 说明 |
|------|------|------|
| mdzh-gateway | 9001 | Zuul 主网关 |
| mdzy-esb-openapi-gateway | 9002 | ESB OpenAPI 网关 |
| mdzy-hssu-center | 9015 | HSSU 聚合应用 |
| mdzh-message-center | 9018 | 消息中心 |
| mdzy-smart-doc | 9031 | DMS 文档管理 |
| mdzy-qdtms-tms | 9036 | TMS 培训管理 |
| mdzy-platform-esb | 9040 | ESB 企业服务总线 |

## 许可证

明度智云（浙江）技术有限公司 版权所有
Copyright © 2018-2024 Mingdu Zhiyun (Zhejiang) Technology Co., Ltd. All rights reserved.