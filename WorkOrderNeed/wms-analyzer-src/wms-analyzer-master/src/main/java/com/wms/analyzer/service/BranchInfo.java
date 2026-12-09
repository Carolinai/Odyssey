package com.wms.analyzer.service;

import lombok.Getter;
import lombok.Setter;

/**
 * 分支信息（用于界面下拉与模糊搜索）。
 */
@Getter
@Setter
public class BranchInfo {

    /** 分支短名，例如 dev、feature/order-split。 */
    private String name;

    /** 分支最新提交 id。 */
    private String commitId;

    private String shortCommitId;

    private Long commitTime;

    private String author;

    private String subject;

    /** 是否是该项目的默认分支。 */
    private boolean defaultBranch;

    public BranchInfo() {
    }

    public BranchInfo(String name) {
        this.name = name;
    }
}
