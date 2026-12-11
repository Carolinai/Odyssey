package org.odyssey.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 全局配置（服务级，全站共享）：包含「远程方式 → 唤起链接」映射
 * （如 向日葵 → sunlogin://，唤起走自定义 URL 协议，由访问者本机的
 * 协议注册唤起对应应用，与服务部署位置无关）、工单定时同步的开关与频率、
 * GitLab（预修复单）与 AI 网关（服务器专用 Key，全站所有 AI 调用统一走此配置，
 * 不再按个人配置，见 AiGatewayClient）。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class GlobalConfig {

    /** 远程方式名 → 唤起链接（URL 协议，如 sunlogin://）；用 LinkedHashMap 保持配置顺序 */
    private Map<String, String> launchers = new LinkedHashMap<>();

    // ---- AI 网关（服务器专用 Key，全站共用；由管理员在本页维护） ----

    /** AI 网关地址（如 http://aikeyhub.gateway.mdzy/api） */
    private String aiBaseUrl;

    /** AI 网关 API Key（服务器专用虚拟 Key，绑定服务器 IP） */
    private String aiApiKey;

    /** 主模型名（如 glm-5.3-flash） */
    private String aiModel;

    /** 摘要模型（可选；定时摘要/报告/预修复单/问答生成等密集语料场景的覆盖模型，防思考失控） */
    private String aiSummaryModel;

    /**
     * 智能支持 per-ask 模型选项（可选；YAML ai_model_options）：提问时可指定其中的模型
     * 覆盖全局主模型（经 chatRound extraBody 透传网关）；null/空 = 仅全局 aiModel 可用，
     * 前端隐藏切换器（优化轮 Task 4）
     */
    private List<String> aiModelOptions;

    /** 聚类模型（可选；AI 报告相似工单簇批次用） */
    private String aiClusterModel;

    /** 思考预算 tokens（智能支持 agent 工具轮封顶 glm 思考篇幅防失控；null/小于 1024 = 不启用） */
    private Integer aiThinkingBudget;

    /** AI 调用间隔毫秒（批量任务限速防打爆网关；null 走默认 1000） */
    private Integer aiCallIntervalMs;

    /** 单次请求读超时毫秒（null 走默认 180000） */
    private Integer aiTimeoutMs;

    /** 失败重试次数（null 走默认 2） */
    private Integer aiMaxRetries;

    /** 是否按自定义间隔自动同步工单；null 视为关闭 */
    private Boolean ticketAutoSyncEnabled;

    /** 自定义自动同步间隔（分钟），最小 1 */
    private Integer ticketAutoSyncIntervalMinutes;

    /** 工单同步完成后自动提炼「解决经验」（原个人配置，三期改造迁入全局；null 视为关闭，
     * 存量兼容：全局未设置时回退查任一用户的个人开关） */
    private Boolean insightAutoEnabled;

    /** GitLab 服务地址（如 http://gitlab2.mingdutech），预修复单分支对比用；留空 = 未配置（功能降级） */
    private String gitlabBaseUrl;

    /** GitLab API Token（Personal Access Token，read_api 权限）；由使用者自行维护 */
    private String gitlabApiToken;

    /** ONES Cookie（服务级统一账号身份，工单同步拉取共用；原个人配置，三期改造全局化优先，
     * 个人 UserConfig.onesCookie 仅作存量回退）；敏感项，保存留空不动旧值（照 aiApiKey 口径） */
    private String onesCookie;

    /** 环境数据 project 名 → GitLab 仓库路径 的映射（如 qdt=mdzy-qdt/mdzy-qdt-service-qdtms） */
    private Map<String, String> gitlabProjectMapping = new LinkedHashMap<>();

    /** 每日同步完成后对新增工单自动生成预修复单；null/false 视为关闭（默认关，issue 19） */
    private Boolean preRepairAutoEnabled;

    public Map<String, String> getLaunchers() {
        return launchers;
    }

    public void setLaunchers(Map<String, String> launchers) {
        this.launchers = launchers;
    }

    public Boolean getTicketAutoSyncEnabled() {
        return ticketAutoSyncEnabled;
    }

    public void setTicketAutoSyncEnabled(Boolean ticketAutoSyncEnabled) {
        this.ticketAutoSyncEnabled = ticketAutoSyncEnabled;
    }

    public Integer getTicketAutoSyncIntervalMinutes() {
        return ticketAutoSyncIntervalMinutes;
    }

    public Boolean getInsightAutoEnabled() {
        return insightAutoEnabled;
    }

    public void setInsightAutoEnabled(Boolean insightAutoEnabled) {
        this.insightAutoEnabled = insightAutoEnabled;
    }

    public void setTicketAutoSyncIntervalMinutes(Integer ticketAutoSyncIntervalMinutes) {
        this.ticketAutoSyncIntervalMinutes = ticketAutoSyncIntervalMinutes;
    }

    public String getGitlabBaseUrl() {
        return gitlabBaseUrl;
    }

    public void setGitlabBaseUrl(String gitlabBaseUrl) {
        this.gitlabBaseUrl = gitlabBaseUrl;
    }

    public String getGitlabApiToken() {
        return gitlabApiToken;
    }

    public void setGitlabApiToken(String gitlabApiToken) {
        this.gitlabApiToken = gitlabApiToken;
    }

    public Map<String, String> getGitlabProjectMapping() {
        return gitlabProjectMapping;
    }

    public void setGitlabProjectMapping(Map<String, String> gitlabProjectMapping) {
        this.gitlabProjectMapping = gitlabProjectMapping;
    }

    public String getOnesCookie() {
        return onesCookie;
    }

    public void setOnesCookie(String onesCookie) {
        this.onesCookie = onesCookie;
    }

    public Boolean getPreRepairAutoEnabled() {
        return preRepairAutoEnabled;
    }

    public void setPreRepairAutoEnabled(Boolean preRepairAutoEnabled) {
        this.preRepairAutoEnabled = preRepairAutoEnabled;
    }

    public String getAiBaseUrl() {
        return aiBaseUrl;
    }

    public void setAiBaseUrl(String aiBaseUrl) {
        this.aiBaseUrl = aiBaseUrl;
    }

    public String getAiApiKey() {
        return aiApiKey;
    }

    public void setAiApiKey(String aiApiKey) {
        this.aiApiKey = aiApiKey;
    }

    public String getAiModel() {
        return aiModel;
    }

    public void setAiModel(String aiModel) {
        this.aiModel = aiModel;
    }

    public String getAiSummaryModel() {
        return aiSummaryModel;
    }

    public List<String> getAiModelOptions() {
        return aiModelOptions;
    }

    public void setAiModelOptions(List<String> aiModelOptions) {
        this.aiModelOptions = aiModelOptions;
    }

    public void setAiSummaryModel(String aiSummaryModel) {
        this.aiSummaryModel = aiSummaryModel;
    }

    public String getAiClusterModel() {
        return aiClusterModel;
    }

    public Integer getAiThinkingBudget() {
        return aiThinkingBudget;
    }

    public void setAiThinkingBudget(Integer aiThinkingBudget) {
        this.aiThinkingBudget = aiThinkingBudget;
    }

    public void setAiClusterModel(String aiClusterModel) {
        this.aiClusterModel = aiClusterModel;
    }

    public Integer getAiCallIntervalMs() {
        return aiCallIntervalMs;
    }

    public void setAiCallIntervalMs(Integer aiCallIntervalMs) {
        this.aiCallIntervalMs = aiCallIntervalMs;
    }

    public Integer getAiTimeoutMs() {
        return aiTimeoutMs;
    }

    public void setAiTimeoutMs(Integer aiTimeoutMs) {
        this.aiTimeoutMs = aiTimeoutMs;
    }

    public Integer getAiMaxRetries() {
        return aiMaxRetries;
    }

    public void setAiMaxRetries(Integer aiMaxRetries) {
        this.aiMaxRetries = aiMaxRetries;
    }
}
