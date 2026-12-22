package org.odyssey.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

import java.util.List;
import java.util.Map;

/**
 * 客户信息汇总：对应一个环境 YAML 文件（spec 第 4 节数据模型，2026-09-28 重构）。
 * 一个客户一条记录，内含测试/验证/生产三个环境块（可缺省）。
 * 所有字段均可选，null 字段序列化时省略。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class Environment {

    /** 客户名（搜索主键，唯一） */
    private String name;

    /** 别名/俗称，工单里常见的叫法 */
    private List<String> alias;

    /** 客户标签（名字 + 自选颜色） */
    private List<Tag> tags;

    /** 各环境块，key 固定为 test / validation / prod */
    private Map<String, EnvBlock> environments;

    /** 客户附件（VPN 软件、使用文档等），文件实体在 files/<客户名>/ 下 */
    private List<FileInfo> files;

    /** 创建时间（yyyy-MM-dd HH:mm） */
    private String createdAt;

    /** 更新时间（yyyy-MM-dd HH:mm），每次保存刷新，列表页按此倒序展示 */
    private String updatedAt;

    /** 客户类型（四期新增） */
    private String customerType;

    /** 部署版本（四期新增） */
    private String deployVersion;

    /** 产品类型（四期新增） */
    private List<String> productType;

    /** 项目状态（四期新增） */
    private String projectStatus;

    /** 项目经理（四期新增） */
    private String projectManager;

    /** 项目分支（四期新增） */
    private String projectBranch;

    /** 开发负责人（四期新增） */
    private String devOwner;

    /** 发布计划负责人（四期新增） */
    private String releasePlanOwner;

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public List<String> getAlias() {
        return alias;
    }

    public void setAlias(List<String> alias) {
        this.alias = alias;
    }

    public List<Tag> getTags() {
        return tags;
    }

    public void setTags(List<Tag> tags) {
        this.tags = tags;
    }

    public Map<String, EnvBlock> getEnvironments() {
        return environments;
    }

    public void setEnvironments(Map<String, EnvBlock> environments) {
        this.environments = environments;
    }

    public List<FileInfo> getFiles() {
        return files;
    }

    public void setFiles(List<FileInfo> files) {
        this.files = files;
    }

    public String getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(String createdAt) {
        this.createdAt = createdAt;
    }

    public String getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(String updatedAt) {
        this.updatedAt = updatedAt;
    }

    public String getCustomerType() {
        return customerType;
    }

    public void setCustomerType(String customerType) {
        this.customerType = customerType;
    }

    public String getDeployVersion() {
        return deployVersion;
    }

    public void setDeployVersion(String deployVersion) {
        this.deployVersion = deployVersion;
    }

    public List<String> getProductType() {
        return productType;
    }

    public void setProductType(List<String> productType) {
        this.productType = productType;
    }

    public String getProjectStatus() {
        return projectStatus;
    }

    public void setProjectStatus(String projectStatus) {
        this.projectStatus = projectStatus;
    }

    public String getProjectManager() {
        return projectManager;
    }

    public void setProjectManager(String projectManager) {
        this.projectManager = projectManager;
    }

    public String getProjectBranch() {
        return projectBranch;
    }

    public void setProjectBranch(String projectBranch) {
        this.projectBranch = projectBranch;
    }

    public String getDevOwner() {
        return devOwner;
    }

    public void setDevOwner(String devOwner) {
        this.devOwner = devOwner;
    }

    public String getReleasePlanOwner() {
        return releasePlanOwner;
    }

    public void setReleasePlanOwner(String releasePlanOwner) {
        this.releasePlanOwner = releasePlanOwner;
    }
}
