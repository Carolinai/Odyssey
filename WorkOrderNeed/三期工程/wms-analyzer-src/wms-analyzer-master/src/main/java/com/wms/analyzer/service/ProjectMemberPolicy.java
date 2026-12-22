package com.wms.analyzer.service;

/**
 * 项目成员的权限判据（纯逻辑，不依赖 Spring，便于单独验证）。
 *
 * <p>「谁能管哪个项目」这条在 {@link AccountService#canManageProjectBranches}（系统管理员，或本项目的项目经理），
 * 由 {@code ProjectController} 统一收口；这里只管判完之后的几条附加约束：
 *
 * <ul>
 *   <li>项目经理<b>改不了系统管理员账号</b>的绑定 —— 系统管理员本来就能进全部项目，改它既没意义又容易被误解成提权；</li>
 *   <li>项目经理<b>不能把自己移出</b>正在管的项目 —— 那不是"减员"，是把自己锁在门外；</li>
 *   <li>已停用的账号不往项目里加 —— 加进去也进不来，只会让人以为配好了。</li>
 * </ul>
 *
 * <p>结论分两类：权限不足（接口回 403）与参数问题（回 400），前端提示语不同。
 */
public final class ProjectMemberPolicy {

    private ProjectMemberPolicy() {
    }

    /** 检查结论。 */
    public static class Verdict {

        private final boolean allowed;
        private final boolean byAuthority;
        private final String message;

        private Verdict(boolean allowed, boolean byAuthority, String message) {
            this.allowed = allowed;
            this.byAuthority = byAuthority;
            this.message = message;
        }

        public boolean isAllowed() {
            return allowed;
        }

        /** true 表示权限不足（403），false 表示参数问题（400）。 */
        public boolean isByAuthority() {
            return byAuthority;
        }

        /** 放行时为 null。 */
        public String getMessage() {
            return message;
        }
    }

    private static final Verdict ALLOW = new Verdict(true, false, null);

    private static Verdict denyByAuthority(String message) {
        return new Verdict(false, true, message);
    }

    private static Verdict denyByArgument(String message) {
        return new Verdict(false, false, message);
    }

    /**
     * 加入成员前的检查。
     *
     * @param meAdmin       调用者是不是系统管理员
     * @param targetAdmin   被加入的账号是不是系统管理员
     * @param targetEnabled 被加入的账号是否启用
     */
    public static Verdict checkAdd(boolean meAdmin, boolean targetAdmin, boolean targetEnabled) {
        if (targetAdmin && !meAdmin) {
            return denyByAuthority("系统管理员账号的项目绑定只有系统管理员能改");
        }
        if (!targetEnabled) {
            // 这里的措辞是要接在「账号「xxx」」后面的
            return denyByArgument("已停用，请先在「用户与角色」里启用它再绑定");
        }
        return ALLOW;
    }

    /**
     * 移出成员前的检查。
     *
     * @param meAdmin     调用者是不是系统管理员
     * @param targetAdmin 被移出的账号是不是系统管理员
     * @param isSelf      被移出的是不是调用者自己
     */
    public static Verdict checkRemove(boolean meAdmin, boolean targetAdmin, boolean isSelf) {
        if (targetAdmin && !meAdmin) {
            return denyByAuthority("系统管理员账号的项目绑定只有系统管理员能改");
        }
        if (isSelf && !meAdmin) {
            return denyByAuthority("不能把自己移出这个项目：移出后你会立刻失去它的访问权，需要的话请找系统管理员");
        }
        return ALLOW;
    }

    /** 前端照着这个显示/禁用「移出」按钮（服务端保存时还会再拦一次）。 */
    public static boolean canRemove(boolean meAdmin, boolean targetAdmin, boolean isSelf) {
        return meAdmin || (!targetAdmin && !isSelf);
    }

    /** 不能移出时，按钮上给的悬停说明。 */
    public static String removeHint(boolean meAdmin, boolean targetAdmin, boolean isSelf) {
        if (canRemove(meAdmin, targetAdmin, isSelf)) {
            return "";
        }
        return targetAdmin ? "系统管理员账号的绑定只有系统管理员能改" : "不能把自己移出项目";
    }
}
