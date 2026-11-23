# Odyssey IDEA 插件

在 IDEA 右侧边栏内嵌使用 Odyssey 系统（http://10.0.106.110:8787），无需切换浏览器。

## 环境要求

- IntelliJ IDEA 2024.1 及以上版本

## 安装方法

1. 获取插件 zip 包（`odyssey-idea-plugin-*.zip`）
2. 打开 `Settings → Plugins`
3. 点击右上角齿轮图标 ⚙，选择 **Install Plugin from Disk...**
4. 选择 zip 文件，确认后**重启 IDEA**
5. 右侧边栏出现 Odyssey 图标，点开即可使用

## 已知限制

- 如果 IDEA 使用了**不带 JCEF（内嵌浏览器）的自定义 JRE**，窗口内无法显示页面，
  会自动降级为提示 + 「在外部浏览器打开」按钮。默认安装的 IDEA（使用官方 JetBrains Runtime）
  不受影响。
- 页面登录使用 Odyssey 系统自己的账号，插件内不保存密码。
