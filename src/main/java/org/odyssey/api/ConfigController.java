package org.odyssey.api;

import org.odyssey.model.GlobalConfig;
import org.odyssey.service.AiGatewayClient;
import org.odyssey.service.GitLabClient;
import org.odyssey.store.GlobalConfigStore;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 全局配置 REST 接口：读取 / 整体保存（保存以请求体为准，全量覆盖）。
 * 仅系统级配置（远程方式映射、定时同步开关与频率、GitLab、AI 服务器专用 Key）；
 * 工单助手的个人配置（ONES Cookie 等）见 {@link UserConfigController}。
 */
@RestController
@RequestMapping("/api/config")
public class ConfigController {

    private final GlobalConfigStore store;
    private final GitLabClient gitLabClient;
    private final AiGatewayClient aiGatewayClient;

    public ConfigController(GlobalConfigStore store, GitLabClient gitLabClient,
                            AiGatewayClient aiGatewayClient) {
        this.store = store;
        this.gitLabClient = gitLabClient;
        this.aiGatewayClient = aiGatewayClient;
    }

    @GetMapping
    public GlobalConfig get() {
        return store.get();
    }

    @PutMapping
    public GlobalConfig update(@RequestBody GlobalConfig config) {
        store.save(config);
        return store.get(); // 返回归一化后的结果，前端据此刷新
    }

    /** GitLab 连通性测试（测的是已保存的配置；前端先保存再调用） */
    @PostMapping("/gitlab/test")
    public Map<String, Object> testGitlab() {
        return gitLabClient.testConnectivity();
    }

    /** AI 连通性测试（测已保存的全局 AI 配置，服务器专用 Key；前端先保存再调用） */
    @PostMapping("/ai/test")
    public Map<String, Object> testAi() {
        GlobalConfig cfg = store.get();
        return aiGatewayClient.testConnectivity(cfg.getAiBaseUrl(), cfg.getAiApiKey(), cfg.getAiModel());
    }
}
