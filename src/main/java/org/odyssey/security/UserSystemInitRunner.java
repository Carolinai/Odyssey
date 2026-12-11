package org.odyssey.security;

import org.odyssey.store.OdysseyUserStore;
import org.odyssey.store.RoleStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;

/**
 * 用户体系启动初始化（用户体系 Task 1）：排 TicketSchemaInitializer（HIGHEST_PRECEDENCE，
 * 建表）之后执行，保证 odyssey_user/role/role_permission 三表已就绪。
 *
 * 口径（计划 Global Constraints）：
 * - RoleStore.initBuiltIns()：三内置角色与默认权限集（幂等，role 表空才写）；
 * - odyssey_user 表空 → 创建初始超级管理员 chouhp，初始密码随机 16 位，
 *   以 WARN 级打印到启动日志一次（首登后请尽快修改）；表非空则不重复创建
 *   （chouhp 已存在也不动，不重置密码不改角色）。
 */
@Component
public class UserSystemInitRunner implements ApplicationRunner, Ordered {

    private static final Logger log = LoggerFactory.getLogger(UserSystemInitRunner.class);

    /** 初始超级管理员账号（计划指定） */
    public static final String INITIAL_ACCOUNT = "chouhp";

    /** 初始密码长度（计划指定 16 位） */
    private static final int INITIAL_PASSWORD_LENGTH = 16;

    /**
     * 随机密码字符集：去除易混淆字符（0/O/1/l/I/o），便于从日志手工抄录输入
     */
    private static final String PASSWORD_CHARS =
            "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";

    private final RoleStore roleStore;
    private final OdysseyUserStore userStore;
    private final PasswordHasher passwordHasher;

    public UserSystemInitRunner(RoleStore roleStore, OdysseyUserStore userStore,
                                PasswordHasher passwordHasher) {
        this.roleStore = roleStore;
        this.userStore = userStore;
        this.passwordHasher = passwordHasher;
    }

    @Override
    public void run(ApplicationArguments args) {
        // 先保证三内置角色就绪（用户表校验角色存在性依赖 role 表有数据）
        roleStore.initBuiltIns();
        if (userStore.countUsers() == 0) {
            String rawPassword = randomPassword(INITIAL_PASSWORD_LENGTH);
            userStore.create(INITIAL_ACCOUNT, passwordHasher.hash(rawPassword),
                    INITIAL_ACCOUNT, RoleStore.SUPER_ADMIN, false);
            // WARN 级一次性打印初始密码：仅表空首启出现，管理员取后应尽快登录修改
            log.warn("已自动创建初始超级管理员账号 {}，初始密码：{}（仅打印一次，请尽快登录修改）",
                    INITIAL_ACCOUNT, rawPassword);
        }
    }

    /** 生成指定长度的随机密码（SecureRandom，字符集去易混淆字符）；包外测试复用 */
    public static String randomPassword(int length) {
        SecureRandom random = new SecureRandom();
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(PASSWORD_CHARS.charAt(random.nextInt(PASSWORD_CHARS.length())));
        }
        return sb.toString();
    }

    /** 排在建表 initializer（HIGHEST_PRECEDENCE）之后即可，取最低优先级 */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
