package org.odyssey.security;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 密码哈希薄封装（用户体系 Task 1）：BCrypt 哈希与校验的唯一入口。
 * password_hash 为 NULL 表示不可本地登录（Jenkins 同源账号），verify 恒返回 false；
 * 哈希串格式非法（如历史脏数据）同样按校验失败处理而非抛异常。
 */
@Component
public class PasswordHasher {

    /** BCrypt 默认成本（10 轮），无需额外配置 */
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

    /** 对明文密码做 BCrypt 哈希（每次生成随机盐，同明文哈希不同） */
    public String hash(String raw) {
        if (raw == null || raw.isEmpty()) {
            throw new IllegalArgumentException("密码不能为空");
        }
        return encoder.encode(raw);
    }

    /**
     * 校验明文与哈希是否匹配：raw 为空、hash 为 NULL/空、或哈希串格式非法 → 一律 false。
     */
    public boolean verify(String raw, String hash) {
        if (raw == null || raw.isEmpty() || hash == null || hash.isEmpty()) {
            return false;
        }
        try {
            return encoder.matches(raw, hash);
        } catch (IllegalArgumentException e) {
            // 哈希串不是合法 BCrypt 格式，按校验失败处理
            return false;
        }
    }
}
