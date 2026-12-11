package org.odyssey.security;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 权限点注册表（用户体系 Task 1）：权限点 = 页面级 key（与前端菜单 key 同源），
 * 全部 20 个页面权限点在此定义常量清单，T3 拦截器按「API 前缀→权限点」映射拦截、
 * T4/T5 用户与角色管理页复用本清单做下拉与勾选矩阵。
 *
 * 三内置角色的默认权限集口径（计划 Global Constraints）：
 * - super_admin：全部 20 个权限点（含 users/roles），写死为代码常量，不落库、不可修改；
 * - admin：全部页面权限点，不含 users/roles（18 个）；
 * - member：业务面清单（12 个），不含 jenkins/rsa/audit/config/group-management/menus/users/roles。
 */
public final class PermissionRegistry {

    private PermissionRegistry() {
        // 纯静态工具类，不实例化
    }

    /** 全部页面权限点（20 个），顺序与前端菜单展示顺序一致 */
    public static final List<String> ALL_PAGE_KEYS = Collections.unmodifiableList(Arrays.asList(
            "support",              // 智能支持
            "support-dashboard",    // 支持看板
            "knowledge",            // 排查知识库
            "ticket-insights",      // 解决经验
            "ticket-dashboard",     // 工单看板
            "ticket-reports",       // 工单报告
            "ticket-prepair",       // 预修复单
            "ticket-qa",            // 工单问答
            "ticket-sync",          // 工单同步
            "env",                  // 环境管理
            "build-info",           // 构建信息
            "jenkins",              // Jenkins 视图
            "rsa",                  // RSA 解密工具
            "feedback",             // 反馈
            "audit",                // 审计日志
            "config",               // 系统配置
            "group-management",     // 项目组管理
            "menus",                // 菜单管理
            "users",                // 用户管理（仅 super_admin）
            "roles"                 // 角色管理（仅 super_admin）
    ));

    /** super_admin 权限集：恒为全部页面权限点（写死常量，setRolePermissions 拒绝修改） */
    public static final Set<String> SUPER_ADMIN_PERMISSIONS =
            Collections.unmodifiableSet(new LinkedHashSet<>(ALL_PAGE_KEYS));

    /** member 默认权限集（业务面）：业务页面可看，运维/系统面一律不含 */
    public static List<String> defaultPermissionsOfMember() {
        return Arrays.asList(
                "support",
                "support-dashboard",
                "knowledge",
                "ticket-insights",
                "ticket-dashboard",
                "ticket-reports",
                "ticket-prepair",
                "ticket-qa",
                "ticket-sync",
                "env",
                "build-info",
                "feedback");
    }

    /** admin 默认权限集：全部页面权限点，不含 users/roles（用户/角色管理仅 super_admin） */
    public static List<String> defaultPermissionsOfAdmin() {
        List<String> keys = new ArrayList<>(ALL_PAGE_KEYS);
        keys.remove("users");
        keys.remove("roles");
        return keys;
    }

    /**
     * 按角色 key 返回默认权限集：super_admin → 全部；admin/member → 各自默认集；
     * 未知角色返回空列表（自建角色初始化为无权限，由角色管理页勾选授予）。
     */
    public static List<String> defaultPermissionsFor(String roleKey) {
        if ("super_admin".equals(roleKey)) {
            return new ArrayList<>(SUPER_ADMIN_PERMISSIONS);
        }
        if ("admin".equals(roleKey)) {
            return defaultPermissionsOfAdmin();
        }
        if ("member".equals(roleKey)) {
            return defaultPermissionsOfMember();
        }
        return Collections.emptyList();
    }

    // ========== API 前缀→权限点映射（用户体系 Task 3） ==========

    /**
     * API 前缀→权限点映射表（显式列举，Task 3 拦截器用）。
     * 前缀已逐一核对各 @RestController 的实际 @RequestMapping 路径；
     * 匹配规则为「最长前缀优先」：/api/support/knowledge 命中 knowledge，
     * 其余 /api/support/** 落到 support（详见 permissionFor）。
     *
     * 未登记的 API 一律「登录即可访问」，包括：
     * - /api/tasks：后台任务进度轮询（经验/报告/预修复/同步等多个页面共用，无法归入单一权限点）；
     * - /api/images：图片上传/读取（智能支持与环境管理页共用）；
     * - /api/user-config：个人 UI 配置；
     * - /api/menus：读取（GET）走 GET 白名单登录即可（全站侧栏数据源），保存/删除走 menus 权限点。
     */
    private static final Map<String, String> API_PERMISSION_MAP;

    static {
        Map<String, String> map = new LinkedHashMap<>();
        // 页面前缀更具体（更长）的先登记仅便于阅读，实际匹配按前缀长度倒序（见 API_PERMISSION_ENTRIES）
        map.put("/api/support/knowledge", "knowledge");        // 排查知识库
        map.put("/api/support/playbooks", "knowledge");        // 处理套路：排查知识域（无独立前端页面）
        map.put("/api/support/stats", "support-dashboard");    // 支持看板
        map.put("/api/support", "support");                    // 智能支持（sessions/asks/附件/转派等）
        map.put("/api/tickets/insights", "ticket-insights");   // 解决经验
        map.put("/api/tickets/prepair", "ticket-prepair");     // 预修复单
        map.put("/api/tickets/report", "ticket-reports");      // 工单报告
        map.put("/api/tickets/stats", "ticket-dashboard");     // 工单看板
        map.put("/api/tickets/sync", "ticket-sync");           // 工单同步
        map.put("/api/qa", "ticket-qa");                       // 工单问答
        map.put("/api/environments", "env");                   // 环境管理
        map.put("/api/project-groups", "group-management");    // 项目组管理
        map.put("/api/jenkins", "jenkins");                    // Jenkins 视图（含 /api/jenkins/views 等）
        map.put("/api/decrypt", "rsa");                        // RSA 解密工具（POST /api/decrypt）
        map.put("/api/feedbacks", "feedback");                 // 反馈（控制器为复数 feedbacks）
        map.put("/api/audit", "audit");                        // 审计日志
        map.put("/api/config", "config");                      // 系统配置
        map.put("/api/menus", "menus");                        // 菜单管理（保存/删除；GET 走白名单）
        map.put("/api/users", "users");                        // 用户管理（仅 super_admin；me/permissions 白名单例外）
        map.put("/api/roles", "roles");                        // 角色管理（仅 super_admin）
        map.put("/api/build-info", "build-info");              // 构建信息
        API_PERMISSION_MAP = Collections.unmodifiableMap(map);
    }

    /** 按前缀长度倒序排列的映射快照（最长前缀优先匹配，启动时排好序避免每请求排序） */
    private static final List<Map.Entry<String, String>> API_PERMISSION_ENTRIES;

    static {
        List<Map.Entry<String, String>> entries = new ArrayList<>(API_PERMISSION_MAP.entrySet());
        Collections.sort(entries, new Comparator<Map.Entry<String, String>>() {
            @Override
            public int compare(Map.Entry<String, String> a, Map.Entry<String, String> b) {
                // 长前缀在前
                return Integer.compare(b.getKey().length(), a.getKey().length());
            }
        });
        API_PERMISSION_ENTRIES = Collections.unmodifiableList(entries);
    }

    /**
     * 请求路径→权限点：按前缀长度倒序匹配（最长前缀优先），前缀须完整命中
     * （等于前缀或以前缀 + "/" 开头，避免 /api/usersX 误配 /api/users）。
     * 未登记的路径返回 null（拦截器按「登录即可」放行）。
     */
    public static String permissionFor(String path) {
        if (path == null || path.isEmpty()) {
            return null;
        }
        for (Map.Entry<String, String> entry : API_PERMISSION_ENTRIES) {
            String prefix = entry.getKey();
            if (path.equals(prefix) || path.startsWith(prefix + "/")) {
                return entry.getValue();
            }
        }
        return null;
    }

    /**
     * 登录即可访问的白名单（仍走登录拦截，仅免权限点校验）：
     * - /api/users/me/permissions：本人权限查询，任何角色都要能查（Task 6 菜单过滤的数据源），
     *   它比 /api/users 前缀更具体，须先于权限映射判断。
     */
    private static final List<String> LOGIN_ONLY_PREFIXES = Collections.unmodifiableList(Arrays.asList(
            "/api/users/me/permissions"
    ));

    /**
     * 仅 GET 放行的白名单（写方法仍按权限点拦截）：
     * - /api/menus 读取是全站侧栏的数据源，任何登录角色都要能拉；
     *   保存/删除（PUT/DELETE）不在白名单内，照常命中 menus 权限点。
     */
    private static final List<String> GET_ONLY_PREFIXES = Collections.unmodifiableList(Arrays.asList(
            "/api/menus"
    ));

    /** 请求路径是否命中「登录即可」白名单（最长前缀优先语义与 permissionFor 一致） */
    public static boolean isLoginOnly(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        for (String prefix : LOGIN_ONLY_PREFIXES) {
            if (path.equals(prefix) || path.startsWith(prefix + "/")) {
                return true;
            }
        }
        return false;
    }

    /** 带 HTTP 方法的白名单判断：GET 额外命中 GET_ONLY_PREFIXES（读侧栏菜单全局配置用） */
    public static boolean isLoginOnly(String path, String method) {
        if (path != null && "GET".equalsIgnoreCase(method)) {
            for (String prefix : GET_ONLY_PREFIXES) {
                if (path.equals(prefix) || path.startsWith(prefix + "/")) {
                    return true;
                }
            }
        }
        return isLoginOnly(path);
    }
}
