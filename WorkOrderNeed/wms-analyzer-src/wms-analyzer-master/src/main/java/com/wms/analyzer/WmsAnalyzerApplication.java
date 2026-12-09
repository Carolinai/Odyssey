package com.wms.analyzer;

import java.nio.file.Files;
import java.nio.file.Paths;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

import com.wms.analyzer.config.AppProperties;

/**
 * 多项目（后端 / PC / PDA）代码 + 日志 AI 分析平台。
 *
 * <p>安全边界：本服务对代码仓库<strong>只读</strong>，不提供任何修改、提交、推送、
 * 打包下载代码的能力。详见 {@code ReadOnlyGuardInterceptor} 与 {@code ToolService}。
 */
@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(AppProperties.class)
public class WmsAnalyzerApplication {

    public static void main(String[] args) {
        prepareDataDir();
        SpringApplication.run(WmsAnalyzerApplication.class, args);
    }

    /**
     * 先建好数据目录，避免 H2 在首次启动时因为父目录不存在而报错。
     * 如果你改了 {@code app.data-dir}，记得同步改 application.yml 里的 datasource url。
     */
    private static void prepareDataDir() {
        try {
            Files.createDirectories(Paths.get("./data/db"));
        } catch (Exception e) {
            System.err.println("[warn] 创建数据目录失败: " + e.getMessage());
        }
    }
}
