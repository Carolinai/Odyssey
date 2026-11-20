package org.odyssey.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 全局配置（服务级，全站共享）：包含「远程方式 → 唤起链接」映射
 * （如 向日葵 → sunlogin://，唤起走自定义 URL 协议，由访问者本机的
 * 协议注册唤起对应应用，与服务部署位置无关），以及工单定时同步的
 * 开关与频率（同步使用的 ONES Cookie、AI 配置为个人配置，见 UserConfig）。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class GlobalConfig {

    /** 远程方式名 → 唤起链接（URL 协议，如 sunlogin://）；用 LinkedHashMap 保持配置顺序 */
    private Map<String, String> launchers = new LinkedHashMap<>();

    /** 是否按自定义间隔自动同步工单；null 视为关闭 */
    private Boolean ticketAutoSyncEnabled;

    /** 自定义自动同步间隔（分钟），最小 1 */
    private Integer ticketAutoSyncIntervalMinutes;

    /** GitLab 服务地址（如 http://gitlab2.mingdutech），预修复单分支对比用；留空 = 未配置（功能降级） */
    private String gitlabBaseUrl;

    /** GitLab API Token（Personal Access Token，read_api 权限）；由使用者自行维护 */
    private String gitlabApiToken;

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

    public Boolean getPreRepairAutoEnabled() {
        return preRepairAutoEnabled;
    }

    public void setPreRepairAutoEnabled(Boolean preRepairAutoEnabled) {
        this.preRepairAutoEnabled = preRepairAutoEnabled;
    }
}
