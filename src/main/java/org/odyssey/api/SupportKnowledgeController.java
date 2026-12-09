package org.odyssey.api;

import org.odyssey.service.AuditService;
import org.odyssey.service.AuthService;
import org.odyssey.store.SupportKnowledgeStore;
import org.odyssey.store.UserNameStore;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import javax.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 排查知识库接口（智能支持 m2 T3）：AI 提炼（source=session，经 resolve 联动）与
 * 手动增编（source=manual）共用的知识条目 CRUD；前端 T6 消费。
 * - GET    /api/support/knowledge?q=   检索（q 命中 title 或 content_md；缺省全量，最近更新在前）
 * - POST   /api/support/knowledge      手动新增 {title?, contentMd, sessionId?}（contentMd ≤2000 字）
 * - PUT    /api/support/knowledge/{id} 编辑 {title?, contentMd}
 * - DELETE /api/support/knowledge/{id} 删除
 * 写操作审计（target=智能支持，module=知识库）；登录态由全局拦截器保证。
 */
@RestController
@RequestMapping("/api/support/knowledge")
public class SupportKnowledgeController {

    /** 手动增编正文上限（字） */
    private static final int CONTENT_MAX = 2000;
    /** 标题缺省时从正文首行截取的长度（字） */
    private static final int TITLE_MAX = 30;
    /** 手动增编来源标记 */
    private static final String SOURCE_MANUAL = "manual";

    private final SupportKnowledgeStore knowledgeStore;
    private final AuthService authService;
    private final AuditService auditService;
    private final UserNameStore userNameStore;

    public SupportKnowledgeController(SupportKnowledgeStore knowledgeStore,
                                      AuthService authService, AuditService auditService,
                                      UserNameStore userNameStore) {
        this.knowledgeStore = knowledgeStore;
        this.authService = authService;
        this.auditService = auditService;
        this.userNameStore = userNameStore;
    }

    /**
     * 知识检索：q 可选（命中 title 或 content_md），空/缺省为全量列表。
     * 姓名映射旁注（优化轮 Task 5）：每条 created_by 旁附 createdByName，
     * 映射缺失回显账号兜底。
     */
    @GetMapping
    public Map<String, Object> list(@RequestParam(required = false) String q,
                                    HttpServletRequest request) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", withCreatorNames(knowledgeStore.list(q)));
        return result;
    }

    /** 每条知识条目的 created_by 旁附 createdByName（映射缺失回显账号） */
    private List<Map<String, Object>> withCreatorNames(List<Map<String, Object>> items) {
        for (Map<String, Object> item : items) {
            Object createdBy = item.get("created_by");
            if (createdBy == null) {
                item.put("createdByName", null);
                continue;
            }
            String name = userNameStore.nameOf(String.valueOf(createdBy));
            item.put("createdByName",
                    name == null ? String.valueOf(createdBy) : name);
        }
        return items;
    }

    /**
     * 手动新增知识条目：contentMd 必填且 ≤2000 字；title 缺省取正文首行截 30 字；
     * sessionId 可选（关联来源支持会话，缺省 NULL）。
     */
    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body,
                                      HttpServletRequest request) {
        String user = authService.currentUser(request);
        String contentMd = body.get("contentMd") == null
                ? "" : String.valueOf(body.get("contentMd"));
        if (contentMd.trim().isEmpty()) {
            throw new IllegalArgumentException("知识内容不能为空");
        }
        if (contentMd.length() > CONTENT_MAX) {
            throw new IllegalArgumentException("知识内容不能超过 2000 字");
        }
        String title = body.get("title") == null
                ? "" : String.valueOf(body.get("title")).trim();
        if (title.isEmpty()) {
            title = truncate(firstLine(contentMd));
        }
        Long sessionId = body.get("sessionId") == null
                ? null : Long.valueOf(String.valueOf(body.get("sessionId")));
        long id = knowledgeStore.create(sessionId, title, contentMd, SOURCE_MANUAL, user);
        auditService.record(user, authService.currentUserName(request),
                "智能支持", AuditService.EVENT_CREATE, "#" + id, "知识库",
                "手动新增知识条目：" + title);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        result.put("title", title);
        result.put("contentMd", contentMd);
        result.put("source", SOURCE_MANUAL);
        return result;
    }

    /**
     * 编辑知识条目：title/contentMd 均可选，缺省字段保持原值；contentMd 提供时同样 ≤2000 字。
     * 不存在的条目 404。
     */
    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable long id,
                                      @RequestBody Map<String, Object> body,
                                      HttpServletRequest request) {
        String user = authService.currentUser(request);
        Map<String, Object> row = knowledgeStore.get(id);
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "知识条目不存在");
        }
        // contentMd：提供则校验并用新值；未提供保持原值
        String contentMd = body.get("contentMd") == null
                ? String.valueOf(row.get("content_md")) : String.valueOf(body.get("contentMd"));
        if (contentMd.trim().isEmpty()) {
            throw new IllegalArgumentException("知识内容不能为空");
        }
        if (contentMd.length() > CONTENT_MAX) {
            throw new IllegalArgumentException("知识内容不能超过 2000 字");
        }
        // title：提供且非空用新值，否则保持原值
        String title = body.get("title") == null
                ? "" : String.valueOf(body.get("title")).trim();
        if (title.isEmpty()) {
            title = row.get("title") == null ? "" : String.valueOf(row.get("title"));
        }
        knowledgeStore.update(id, title, contentMd);
        auditService.record(user, authService.currentUserName(request),
                "智能支持", AuditService.EVENT_UPDATE, "#" + id, "知识库",
                "修改知识条目：" + title);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        result.put("title", title);
        result.put("contentMd", contentMd);
        result.put("source", row.get("source"));
        return result;
    }

    /** 删除知识条目：不存在的条目 404；删除后审计（event=删除） */
    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable long id, HttpServletRequest request) {
        String user = authService.currentUser(request);
        Map<String, Object> row = knowledgeStore.get(id);
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "知识条目不存在");
        }
        knowledgeStore.delete(id);
        auditService.record(user, authService.currentUserName(request),
                "智能支持", AuditService.EVENT_DELETE, "#" + id, "知识库",
                "删除知识条目：" + row.get("title"));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("deleted", true);
        return result;
    }

    /** 截断标题（超出补省略号） */
    private static String truncate(String s) {
        String t = s == null ? "" : s.trim();
        return t.length() <= TITLE_MAX ? t : t.substring(0, TITLE_MAX) + "…";
    }

    /** 取文本首行（标题不换行） */
    private static String firstLine(String s) {
        String t = s == null ? "" : s.trim();
        int nl = t.indexOf('\n');
        return nl >= 0 ? t.substring(0, nl).trim() : t;
    }
}
