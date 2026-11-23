# IDEA 插件：Odyssey 工具窗口 — 设计文档

日期：2026-11-21
状态：待用户确认

## 意图

Odyssey 系统部署在服务器（10.0.106.110:8787），目前只能用浏览器打开。做一个 IDEA 插件，在 IDEA 右侧边栏（Maven/Gradle 所在位置）增加一个 Odyssey 工具窗口，点开后直接内嵌使用系统，免去切窗口，体验接近浏览器。

插件要分发给团队同事安装使用。

## 目标

- 右侧边栏出现 Odyssey 图标，点击打开工具窗口
- 窗口内用 JCEF（内嵌 Chromium）加载 `http://10.0.106.110:8787`
- 窗口顶部一行小工具栏：刷新、后退、前进、在外部浏览器打开
- 兼容 IDEA 2024.1 ~ 2026.x（`sinceBuild 241`，`untilBuild 262.*`）
- 构建产物为 zip，通过「Install Plugin from Disk」安装

## 非目标

- 不做服务器地址配置页（地址固定，写死）
- 不发布到插件市场（本地 zip 分发）
- 不做 SSO/免登（登录仍走系统自己的登录页，Cookie 由内嵌浏览器自然保留）
- 不在插件内做 Odyssey 业务功能

## 约束

- JCEF 依赖 JetBrains Runtime 自带版本（2020.2+ 默认包含）；个别用户若用不带 JCEF 的自定义 JRE 会加载失败，需检测并降级：弹提示告知原因，并引导用「在外部浏览器打开」
- 插件 API 以最低兼容版本（2024.1）为基准编写，确保区间内通用
- Windows 为主要使用环境

## 方案取舍

- **方案 A：极简窗口**（纯内嵌页面，无工具栏）— 代码最少，但页面白屏/加载失败时无法自救，被否。
- **方案 B：内嵌页面 + 原生小工具栏**（刷新/后退/前进/外部打开）— 成本几十行，白屏可自救，外部打开同时是 JCEF 缺失时的降级路径。**已选定 B。**

## 设计要点

- 插件项目放在本仓库 `idea-plugin/` 子目录，独立 Gradle 项目，与主工程一起走 git
- 使用 `org.jetbrains.intellij.platform` Gradle 插件构建
- 一个 `ToolWindowFactory`，注册到右侧 tool window 栏，图标用插件自带 SVG
- 工具窗口内容：顶部 JButton 工具栏（刷新/后退/前进/外部打开）+ `JBCefBrowser` 填满剩余空间
- 后退/前进/刷新调用 `JBCefBrowser` 的 `CefBrowser` 导航 API；外部打开调用 `BrowserUtil.browse()`
- JCEF 不可用时（`JBCefApp.isSupported()` 为 false）：窗口内显示提示文字 + 「在外部浏览器打开」按钮
- 无配置持久化需求，不需要 Settings 页面

## 留给实现者

- 工具栏图标样式与文案
- 窗口加载失败/白屏的具体提示文案
- Gradle、JBR 版本的具体选型
