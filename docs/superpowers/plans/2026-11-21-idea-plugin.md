# IDEA 插件：Odyssey 工具窗口 实现计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在 `idea-plugin/` 下构建一个 IDEA 插件，右侧边栏提供 Odyssey 工具窗口，内嵌 JCEF 浏览器加载 `http://10.0.106.110:8787`，顶部带刷新/后退/前进/外部打开工具栏，构建出可本地安装的 zip。

**Architecture:** 独立 Gradle 项目（仓库子目录 `idea-plugin/`），用 `org.jetbrains.intellij.platform` Gradle 插件构建。三个类：`OdysseyToolWindowFactory`（注册工具窗口）、`OdysseyPanel`（工具栏 + JBCefBrowser 或降级提示）。API 以 2024.1（build 241）为基准编写，兼容到 262.*。

**Tech Stack:** Java 17、Gradle 8.x、IntelliJ Platform Gradle Plugin 2.x、JCEF（`JBCefBrowser`）、Swing。

**Spec:** `docs/superpowers/specs/2026-11-21-idea-plugin-design.md`

## Global Constraints

- 服务器地址写死：`http://10.0.106.110:8787`（无配置页）
- `sinceBuild = "241"`，`untilBuild = "262.*"`
- 代码用 Java 17 编译（不用 Kotlin）
- JCEF 不可用时降级：窗口内显示提示 + 「在外部浏览器打开」按钮
- UI 文案全部中文
- 注释使用中文
- 本仓库规则：**git 命令一律由用户手动执行**；Gradle 命令可由实现者执行（注意首次构建会下载 IDEA Community 发行版约 1GB，需网络畅通）
- 平台 UI 代码不做单元测试（搭测试脚手架的成本远超收益），以 `buildPlugin` 成功 + `runIde` 人工验证为验收标准

## Review Focus

- **不带 JCEF 的自定义 JRE**：`JBCefApp.isSupported()` 为 false 时应看到中文降级提示和「在外部浏览器打开」按钮，而不是空白面板或异常。（Task 2 验证步骤 3，可通过临时改代码强制走降级分支观察）
- **服务器不可达**：页面显示加载错误，点「刷新」应重新发起加载恢复，插件本身不崩。（Task 2 验证步骤 2，可断网/改错地址观察）
- **窗口关闭后重开**：重新点开工具窗口应重新加载页面，不残留旧实例。（Task 2 验证步骤 4）
- **登录态**：窗口内登录一次后，刷新/后退/前进操作不丢失登录（Cookie 在本次会话内保留）。（Task 2 验证步骤 5）
- **2026.x 高版本安装**：API 仅用 241 就有的稳定接口（`ToolWindowFactory`、`ContentFactory`、`JBCefBrowser`、`BrowserUtil`），zip 在新版 IDEA 上安装不报不兼容。（Task 3 验证）

---

### Task 1: 项目脚手架 + 可构建的最小插件

**Files:**
- Create: `idea-plugin/settings.gradle.kts`
- Create: `idea-plugin/build.gradle.kts`
- Create: `idea-plugin/gradle.properties`
- Create: `idea-plugin/src/main/resources/META-INF/plugin.xml`
- Create: `idea-plugin/src/main/resources/icons/odysseyToolWindow.svg`
- Create: `idea-plugin/src/main/java/org/odyssey/ideaplugin/OdysseyToolWindowFactory.java`
- Create: `idea-plugin/README.md`

**Interfaces:**
- Produces: `org.odyssey.ideaplugin.OdysseyToolWindowFactory`（Task 2 只改它引用的 `OdysseyPanel`，本任务先把窗口内容做成占位 JLabel）；常量 `OdysseyToolWindowFactory.SERVER_URL`（String，值为 `http://10.0.106.110:8787`）

- [ ] **Step 1: 写 Gradle 构建文件**

`idea-plugin/settings.gradle.kts`：

```kotlin
rootProject.name = "odyssey-idea-plugin"
```

`idea-plugin/build.gradle.kts`：

```kotlin
plugins {
    id("org.jetbrains.intellij.platform") version "2.2.1"
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(17)
    }
}

repositories {
    mavenCentral()
    intellijPlatform { defaultRepositories() }
}

dependencies {
    intellijPlatform {
        // 用最低兼容版本 2024.1 作为编译基准，保证 API 只用区间内最旧可用的
        intellijIdeaCommunity("2024.1.7")
    }
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "241"
            untilBuild = "262.*"
        }
    }
}
```

`idea-plugin/gradle.properties`：

```properties
org.gradle.jvmargs=-Xmx2g
```

- [ ] **Step 2: 写 plugin.xml 与图标**

`idea-plugin/src/main/resources/META-INF/plugin.xml`：

```xml
<idea-plugin>
    <id>org.odyssey.ideaplugin</id>
    <name>Odyssey</name>
    <vendor>odyssey</vendor>
    <description>在 IDEA 侧边栏内嵌使用 Odyssey 系统（http://10.0.106.110:8787）</description>
    <depends>com.intellij.modules.platform</depends>
    <extensions defaultExtensionNs="com.intellij">
        <toolWindow id="Odyssey" anchor="right" icon="/icons/odysseyToolWindow.svg"
                    factoryClass="org.odyssey.ideaplugin.OdysseyToolWindowFactory"
                    canCloseContents="false"/>
    </extensions>
</idea-plugin>
```

`idea-plugin/src/main/resources/icons/odysseyToolWindow.svg`（13x13，工具栏图标规格，蓝色风格与系统一致）：

```svg
<svg width="13" height="13" viewBox="0 0 13 13" xmlns="http://www.w3.org/2000/svg">
  <circle cx="6.5" cy="6.5" r="5.5" fill="none" stroke="#3574F0" stroke-width="1.6"/>
  <circle cx="6.5" cy="6.5" r="2" fill="#3574F0"/>
</svg>
```

- [ ] **Step 3: 写最小 ToolWindowFactory（占位内容）**

`idea-plugin/src/main/java/org/odyssey/ideaplugin/OdysseyToolWindowFactory.java`：

```java
package org.odyssey.ideaplugin;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentFactory;
import javax.swing.JLabel;
import org.jetbrains.annotations.NotNull;

/**
 * Odyssey 工具窗口入口：注册在 IDEA 右侧边栏，点击图标打开。
 */
public final class OdysseyToolWindowFactory implements ToolWindowFactory {

    /** Odyssey 服务器地址（固定，无配置页） */
    public static final String SERVER_URL = "http://10.0.106.110:8787";

    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        // Task 1 为占位内容，Task 2 替换为 OdysseyPanel
        Content content = ContentFactory.getInstance()
                .createContent(new JLabel("Odyssey 加载中..."), "Odyssey", false);
        toolWindow.getContentManager().addContent(content);
    }
}
```

- [ ] **Step 4: 写 README.md（给同事的安装说明，中文）**

`idea-plugin/README.md` 内容要点（全文中文）：插件用途一句话；安装方法——`Settings → Plugins → ⚙ → Install Plugin from Disk` 选择 zip 后重启；要求 IDEA 2024.1 及以上；已知限制：使用不带 JCEF 的自定义 JRE 时会降级为外部浏览器打开。

- [ ] **Step 5: 验证构建出 zip**

Run: 在 `idea-plugin/` 目录执行 `gradle buildPlugin`（首次运行若提示无 wrapper，可先 `gradle wrapper --gradle-version 8.10` 生成 wrapper 后改用 `gradlew`；首次会下载 IDEA Community 发行版，约 1GB，耐心等待）
Expected: BUILD SUCCESSFUL，`build/distributions/odyssey-idea-plugin-*.zip` 生成

- [ ] **Step 6: 验证插件能加载**

Run: `gradle runIde`（会启动一个沙箱 IDEA）
Expected: 沙箱 IDEA 右侧边栏出现 Odyssey 图标，点开显示占位文字，无报错；确认后关闭沙箱

- [ ] **Step 7: 提交（用户手动执行）**

```bash
git add idea-plugin/
git commit -m "feat: IDEA 插件脚手架（Odyssey 工具窗口占位）"
```

---

### Task 2: JCEF 内嵌浏览器 + 工具栏 + 降级

**Files:**
- Create: `idea-plugin/src/main/java/org/odyssey/ideaplugin/OdysseyPanel.java`
- Modify: `idea-plugin/src/main/java/org/odyssey/ideaplugin/OdysseyToolWindowFactory.java`（占位 JLabel 换成 OdysseyPanel）

**Interfaces:**
- Consumes: `OdysseyToolWindowFactory.SERVER_URL`（String 常量，Task 1 定义）
- Produces: `OdysseyPanel(String url)`，公开方法 `JComponent getRoot()`（返回带工具栏的完整面板，供 Factory 放入 Content）

- [ ] **Step 1: 实现 OdysseyPanel**

`idea-plugin/src/main/java/org/odyssey/ideaplugin/OdysseyPanel.java`。签名与行为固定如下，面板布局实现者可自由组织：

```java
package org.odyssey.ideaplugin;

import com.intellij.ui.BrowserUtil;
import com.intellij.ui.jcef.JBCefApp;
import com.intellij.ui.jcef.JBCefBrowser;
import javax.swing.*;
import java.awt.*;

/**
 * Odyssey 工具窗口主面板：顶部工具栏（刷新/后退/前进/外部打开）+ JCEF 内嵌页面。
 * JCEF 不可用时（如自定义 JRE 不带 JCEF）降级为提示文字 + 外部打开按钮。
 */
public final class OdysseyPanel {

    private final JPanel root = new JPanel(new BorderLayout());

    public OdysseyPanel(String url) {
        if (JBCefApp.isSupported()) {
            JBCefBrowser browser = new JBCefBrowser(url);
            root.add(buildToolbar(browser, url), BorderLayout.NORTH);
            root.add(browser.getComponent(), BorderLayout.CENTER);
        } else {
            // 降级：JCEF 缺失时给出可操作的提示，而非空白
            JPanel fallback = new JPanel(new GridBagLayout());
            JLabel tip = new JLabel("当前 IDEA 运行时不支持内嵌浏览器（JCEF），请在外部浏览器中打开 Odyssey。");
            JButton open = new JButton("在外部浏览器打开");
            open.addActionListener(e -> BrowserUtil.browse(url));
            fallback.add(tip);
            fallback.add(open);
            root.add(fallback, BorderLayout.CENTER);
        }
    }

    /** 顶部工具栏：刷新、后退、前进、在外部浏览器打开，按钮文字用中文 */
    private JComponent buildToolbar(JBCefBrowser browser, String url) {
        // 刷新 -> browser.getCefBrowser().reload()
        // 后退 -> browser.getCefBrowser().goBack()
        // 前进 -> browser.getCefBrowser().goForward()
        // 外部打开 -> BrowserUtil.browse(url)
        // 后退/前进可用 JBButton 默认样式 + 文字按钮，放 FlowLayout 左对齐的 JPanel 中
        // 实现方式由实现者按上述行为补全，无额外算法
    }

    /** 供 ToolWindowFactory 放入 Content 的根组件 */
    public JComponent getRoot() {
        return root;
    }
}
```

- [ ] **Step 2: 替换 Factory 占位内容**

`OdysseyToolWindowFactory.createToolWindowContent` 中把 `new JLabel("Odyssey 加载中...")` 换成 `new OdysseyPanel(SERVER_URL).getRoot()`，其余不动。

- [ ] **Step 3: runIde 验证正常路径**

Run: `gradle runIde`
Expected: 沙箱 IDEA 右侧点开 Odyssey，显示 110 服务器登录页；能登录进入系统，页面操作流畅；四个工具栏按钮各自生效（刷新重载页面、后退/前进在页面历史内导航、外部打开调起系统浏览器）；对照 Review Focus 的「服务器不可达」（可临时改错 SERVER_URL 观察）与「登录态」（登录后刷新不丢登录）两条逐项确认

- [ ] **Step 4: runIde 验证降级路径**

临时把 `JBCefApp.isSupported()` 的调用点改为 `false` 强制走降级分支。
Expected: 窗口显示中文提示与「在外部浏览器打开」按钮，点击能打开系统；验证完改回
Run: `gradle runIde`
Expected: 同上

- [ ] **Step 5: 构建确认**

Run: `gradle buildPlugin`
Expected: BUILD SUCCESSFUL，zip 重新生成

- [ ] **Step 6: 提交（用户手动执行）**

```bash
git add idea-plugin/
git commit -m "feat: 工具窗口内嵌浏览器与工具栏，含 JCEF 缺失降级"
```

---

### Task 3: 分发验收

**Files:**
- Modify: `idea-plugin/README.md`（补充分发注意事项，若 Task 1 已覆盖则仅核对）

**Interfaces:**
- Consumes: Task 2 产出的 zip（`idea-plugin/build/distributions/odyssey-idea-plugin-*.zip`）

- [ ] **Step 1: 本机真实安装验证**

Run: 在用户当前 IDEA 中通过 `Settings → Plugins → ⚙ → Install Plugin from Disk` 安装 Task 2 的 zip 并重启
Expected: 右侧边栏出现 Odyssey 图标，窗口内容与 runIde 中一致，能在窗口内登录并使用系统

- [ ] **Step 2: 用户手动提交（如 README 有改动）**

```bash
git add idea-plugin/README.md
git commit -m "docs: 插件安装与分发说明"
```

- [ ] **Step 3: 移交 zip 给同事**

把 `build/distributions/` 下的 zip 按 README 的方式发给同事安装（微信/网盘/内网均可）。团队同事如遇 2026.x 版本安装报兼容问题，收集版本号反馈。
