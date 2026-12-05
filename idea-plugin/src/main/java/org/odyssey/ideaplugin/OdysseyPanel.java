package org.odyssey.ideaplugin;

import com.intellij.ide.BrowserUtil;
import com.intellij.ui.jcef.JBCefApp;
import com.intellij.ui.jcef.JBCefBrowser;
import com.intellij.util.ui.JBUI;

import javax.swing.*;
import java.awt.*;

/**
 * Odyssey 工具窗口主面板：顶部工具栏（刷新/后退/前进/外部打开）+ JCEF 内嵌页面。
 * JCEF 不可用时（如自定义 JRE 不带 JCEF）降级为提示文字 + 外部打开按钮。
 */
public final class OdysseyPanel {

    private final JPanel root = new JPanel(new BorderLayout());

    public OdysseyPanel(String url) {
        if (jcefSupported()) {
            JBCefBrowser browser = new JBCefBrowser(url);
            root.add(buildToolbar(browser, url), BorderLayout.NORTH);
            root.add(browser.getComponent(), BorderLayout.CENTER);
        } else {
            // 降级：JCEF 缺失时给出可操作的提示，而非空白
            JPanel fallback = new JPanel();
            fallback.setLayout(new BoxLayout(fallback, BoxLayout.Y_AXIS));
            JLabel tip = new JLabel("当前 IDEA 运行时不支持内嵌浏览器（JCEF），请在外部浏览器中打开 Odyssey。");
            tip.setAlignmentX(Component.CENTER_ALIGNMENT);
            JButton open = new JButton("在外部浏览器打开");
            open.setAlignmentX(Component.CENTER_ALIGNMENT);
            open.addActionListener(e -> BrowserUtil.browse(url));
            fallback.add(Box.createVerticalGlue());
            fallback.add(tip);
            fallback.add(Box.createVerticalStrut(JBUI.insets(8).top));
            fallback.add(open);
            fallback.add(Box.createVerticalGlue());
            root.add(fallback, BorderLayout.CENTER);
        }
    }

    /** 顶部工具栏：刷新、后退、前进、在外部浏览器打开，按钮文字用中文 */
    private JComponent buildToolbar(JBCefBrowser browser, String url) {
        JPanel toolbar = new JPanel(new FlowLayout(FlowLayout.LEFT, JBUI.insets(2).left, JBUI.insets(2).top));

        JButton reload = new JButton("刷新");
        reload.addActionListener(e -> browser.getCefBrowser().reload());

        JButton back = new JButton("后退");
        back.addActionListener(e -> browser.getCefBrowser().goBack());

        JButton forward = new JButton("前进");
        forward.addActionListener(e -> browser.getCefBrowser().goForward());

        JButton openExternal = new JButton("在外部浏览器打开");
        openExternal.addActionListener(e -> BrowserUtil.browse(url));

        toolbar.add(reload);
        toolbar.add(back);
        toolbar.add(forward);
        toolbar.add(openExternal);
        return toolbar;
    }

    /**
     * JCEF 可用性检测：类缺失（模块未加载/自定义 JRE 不带 JCEF）时抛 NoClassDefFoundError，
     * 捕获后走降级界面，避免工具窗口直接崩溃
     */
    private static boolean jcefSupported() {
        try {
            return JBCefApp.isSupported();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 供 ToolWindowFactory 放入 Content 的根组件 */
    public JComponent getRoot() {
        return root;
    }
}
