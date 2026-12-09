package com.wms.analyzer.web;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.wms.analyzer.config.AppProperties;
import com.wms.analyzer.domain.AppUser;
import com.wms.analyzer.domain.GitProject;
import com.wms.analyzer.repository.GitProjectRepository;
import com.wms.analyzer.repository.ProjectRepoRepository;
import com.wms.analyzer.service.BranchInfo;
import com.wms.analyzer.service.GitService;
import com.wms.analyzer.util.CryptoUtil;
import com.wms.analyzer.util.TextUtil;

/**
 * 仓库注册表：登记本平台能读的那些 GitLab 仓库（后端 / PC / PDA …），并负责拉取本地镜像。
 *
 * <p>这里只管「仓库本身」；某个业务项目用哪个仓库、允许哪些分支，在「项目与分支」里绑定。
 * 只有系统管理员能改仓库地址与凭据。
 */
@RestController
@RequestMapping("/api/repos")
public class RepoController {

    private static final Logger log = LoggerFactory.getLogger(RepoController.class);

    private final GitProjectRepository repoRepository;
    private final ProjectRepoRepository projectRepoRepository;
    private final GitService gitService;
    private final AppProperties props;
    private final SessionSupport sessionSupport;

    public RepoController(GitProjectRepository repoRepository,
                          ProjectRepoRepository projectRepoRepository,
                          GitService gitService,
                          AppProperties props,
                          SessionSupport sessionSupport) {
        this.repoRepository = repoRepository;
        this.projectRepoRepository = projectRepoRepository;
        this.gitService = gitService;
        this.props = props;
        this.sessionSupport = sessionSupport;
    }

    @GetMapping
    public List<Map<String, Object>> list(HttpServletRequest request) {
        sessionSupport.require(request);
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (GitProject p : repoRepository.findAllByOrderBySortOrderAscIdAsc()) {
            out.add(describe(p));
        }
        return out;
    }

    @PostMapping
    public Map<String, Object> save(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        Long id = WebParams.id(body, "id");
        boolean isNew = id == null;
        GitProject p = id == null ? new GitProject()
                : repoRepository.findById(id).orElseThrow(() -> new IllegalArgumentException("仓库不存在"));

        String key = TextUtil.trimToNull(WebParams.str(body, "projectKey"));
        if (key == null) {
            throw new IllegalArgumentException("仓库标识不能为空（backend / pc / pda）");
        }
        p.setProjectKey(key.toLowerCase());
        p.setDisplayName(orDefault(WebParams.str(body, "displayName"), key));
        String repoUrl = orDefault(WebParams.str(body, "repoUrl"), "");
        GitService.validateRepoUrl(repoUrl); // 只允许 https://，SSH / http 在这里就被拦住
        p.setRepoUrl(repoUrl);
        p.setUsername(orDefault(WebParams.str(body, "username"), props.getGit().getDefaultUsername()));
        p.setDefaultBranch(orDefault(WebParams.str(body, "defaultBranch"), "master"));
        p.setIncludePaths(WebParams.str(body, "includePaths"));
        if (WebParams.bool(body, "enabled") != null) {
            p.setEnabled(WebParams.bool(body, "enabled"));
        }
        if (WebParams.integer(body, "sortOrder") != null) {
            p.setSortOrder(WebParams.integer(body, "sortOrder"));
        }
        // 空的密码字段表示“不改动已保存的凭据”
        String password = TextUtil.trimToNull(WebParams.str(body, "password"));
        if (password != null) {
            p.setPasswordEnc(CryptoUtil.encrypt(props.getSecurity().getSecret(), password));
        }
        GitProject saved = repoRepository.save(p);
        // 谁在什么时候改了哪个仓库的地址 / 默认分支 / 凭据：事后只能靠这一行。
        // 凭据本身不记内容，只说"这次有没有重设"；拉取账号（username）也不进日志。
        log.info("账号 {}「{}」{}仓库注册：id={}、标识={}、名称={}、地址={}、默认分支={}、启用={}、{}",
                admin.getId(), admin.getUsername(), isNew ? "新建" : "更新",
                saved.getId(), saved.getProjectKey(), saved.getDisplayName(), saved.getRepoUrl(),
                saved.getDefaultBranch(), saved.getEnabled(),
                password == null ? "凭据未变" : "凭据已更新");
        Map<String, Object> out = describe(saved);
        if (TextUtil.isBlank(saved.getPasswordEnc())) {
            out.put("warning", "已保存，但还没有填「密码 / Access Token」——没有凭据，拉取代码一定会 401。"
                    + "请点该仓库的「配置」补上 GitLab Access Token（勾 read_repository 即可）。");
        }
        return out;
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable Long id, HttpServletRequest request) {
        AppUser admin = sessionSupport.requireSystemAdmin(request);
        GitProject p = repoRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("仓库不存在"));
        int bound = projectRepoRepository.findByRepoKey(p.getProjectKey()).size();
        if (bound > 0) {
            throw new IllegalStateException("仓库「" + p.getDisplayName() + "」还被 " + bound
                    + " 个项目绑定着，请先在「项目与分支」里解绑再删。");
        }
        repoRepository.delete(p);
        // 删完就查不到这条注册了，留在日志里的是"谁在什么时候把哪个仓库注销掉的"
        log.info("账号 {}「{}」删除仓库注册：id={}、标识={}、名称={}、地址={}",
                admin.getId(), admin.getUsername(), id, p.getProjectKey(), p.getDisplayName(), p.getRepoUrl());
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("success", Boolean.TRUE);
        return m;
    }

    /** 拉取代码：把远端仓库同步到本地镜像（所有分支）。 */
    @PostMapping("/{id}/sync")
    public Map<String, Object> sync(@PathVariable Long id, HttpServletRequest request) {
        AppUser user = sessionSupport.require(request);
        GitProject p = repoRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("仓库不存在"));
        long t0 = System.currentTimeMillis();
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        try {
            int branches = gitService.syncMirror(p);
            p.setLastSyncTime(new Date());
            p.setLastSyncMessage("同步成功，本地共有 " + branches + " 个分支");
            repoRepository.save(p);
            // 谁在什么时候拉过哪个仓库、拉到几个分支、这次同步花了多久。
            // 失败路径不在这里重复记：异常会被 GlobalExceptionHandler 记成一行带原因的 WARN。
            log.info("账号 {}「{}」拉取仓库代码成功：仓库 {}「{}」、本地分支 {} 个、镜像同步耗时 {} ms",
                    user.getId(), user.getUsername(), p.getProjectKey(), p.getDisplayName(),
                    branches, System.currentTimeMillis() - t0);
            result.put("success", Boolean.TRUE);
            result.put("branchCount", branches);
            result.put("message", p.getLastSyncMessage());
        } catch (Exception e) {
            String msg = GitService.rootMessage(e);
            p.setLastSyncTime(new Date());
            p.setLastSyncMessage("同步失败: " + msg);
            repoRepository.save(p);
            throw new IllegalStateException("拉取代码失败: " + msg + syncFailureHint(msg), e);
        }
        return result;
    }

    /** 仓库真实分支清单：只有系统管理员能看全量（其余人只该看到项目绑定的那些）。 */
    @GetMapping("/{key}/branches")
    public Map<String, Object> branches(@PathVariable String key,
                                        @RequestParam(value = "keyword", required = false) String keyword,
                                        @RequestParam(value = "limit", required = false, defaultValue = "50") int limit,
                                        HttpServletRequest request) throws Exception {
        sessionSupport.requireSystemAdmin(request);
        GitProject p = repoRepository.findByProjectKey(key)
                .orElseThrow(() -> new IllegalArgumentException("仓库不存在: " + key));
        List<BranchInfo> list = gitService.listBranches(p.getProjectKey(), keyword, limit);
        List<Map<String, Object>> items = new ArrayList<Map<String, Object>>();
        for (BranchInfo b : list) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("name", b.getName());
            m.put("commitId", b.getShortCommitId());
            m.put("commitTime", b.getCommitTime());
            m.put("author", b.getAuthor());
            m.put("subject", b.getSubject());
            m.put("defaultBranch", b.isDefaultBranch());
            items.add(m);
        }
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("items", items);
        result.put("hasLocalMirror", Files.exists(gitService.mirrorDir(p.getProjectKey()).resolve("HEAD")));
        result.put("defaultBranch", p.getDefaultBranch());
        return result;
    }

    // ------------------------------------------------------------ 工具方法

    /** 把最常见的两类拉取失败翻译成“下一步该做什么”。 */
    private String syncFailureHint(String message) {
        if (message == null) {
            return "";
        }
        String m = message.toLowerCase();
        if (m.contains("401") || m.contains("403") || m.contains("unauthorized")
                || m.contains("not authorized") || m.contains("authentication")) {
            return "（认证失败：检查「拉取账号」和「密码 / Access Token」是否已填写，"
                    + "Token 是否勾选了 read_repository、是否已过期）";
        }
        if (m.contains("certification path") || m.contains("pkix") || m.contains("ssl")
                || m.contains("certificate")) {
            return "（HTTPS 证书不受信任：把 GitLab 的证书导入本服务所用 JDK 的信任库后重启服务。"
                    + "本服务正在用的信任库是 " + trustStorePath() + "，详细步骤见 README 常见问题）";
        }
        return "";
    }

    /**
     * 当前 JVM 实际使用的信任库路径。
     *
     * <p>JDK 8 的 {@code java.home} 指向 {@code .../jre}，JDK 9+ 指向 JDK 根目录，
     * 两种情况下 {@code java.home/lib/security/cacerts} 都拼得对。
     */
    private static String trustStorePath() {
        String home = System.getProperty("java.home");
        if (home == null || home.trim().isEmpty()) {
            return "<JAVA_HOME>/lib/security/cacerts";
        }
        String sep = java.io.File.separator;
        return home + sep + "lib" + sep + "security" + sep + "cacerts";
    }

    private Map<String, Object> describe(GitProject p) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", p.getId());
        m.put("projectKey", p.getProjectKey());
        m.put("displayName", p.getDisplayName());
        m.put("repoUrl", p.getRepoUrl());
        m.put("username", p.getUsername());
        m.put("hasPassword", !TextUtil.isBlank(p.getPasswordEnc()));
        m.put("defaultBranch", p.getDefaultBranch());
        m.put("enabled", p.getEnabled());
        m.put("sortOrder", p.getSortOrder());
        m.put("includePaths", p.getIncludePaths());
        m.put("lastSyncTime", p.getLastSyncTime());
        m.put("lastSyncMessage", p.getLastSyncMessage());
        m.put("mirrorReady", Files.exists(gitService.mirrorDir(p.getProjectKey()).resolve("HEAD")));
        return m;
    }

    private static String orDefault(String v, String def) {
        return TextUtil.isBlank(v) ? def : v.trim();
    }
}
