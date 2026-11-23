package org.odyssey.ideaplugin;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentFactory;
import org.jetbrains.annotations.NotNull;

/**
 * Odyssey 工具窗口入口：注册在 IDEA 右侧边栏，点击图标打开。
 */
public final class OdysseyToolWindowFactory implements ToolWindowFactory {

    /** Odyssey 服务器地址（固定，无配置页） */
    public static final String SERVER_URL = "http://10.0.106.110:8787";

    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        Content content = ContentFactory.getInstance()
                .createContent(new OdysseyPanel(SERVER_URL).getRoot(), "Odyssey", false);
        toolWindow.getContentManager().addContent(content);
    }
}
