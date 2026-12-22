package com.wms.analyzer.config;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 把老库上残留的「已删除字段」列清掉。
 *
 * <p>{@code ddl-auto: update} 只加列、不删列，也不放宽列上的约束 —— 于是早先版本里
 * {@code t_ai_model.param_style} / {@code supports_tools} 这两列（建模时是 {@code NOT NULL} 且无默认值）
 * 会一直留在库上，而实体早已不再映射它们：Hibernate 的 INSERT 语句里没有这两列，
 * H2 只能给它们填 NULL，于是「模型配置」页一保存就报
 * {@code NULL not allowed for column "PARAM_STYLE"}（{@code [23502-214]}）。
 * 报错停在 {@code param_style} 只是因为它是第一条撞上的非空列，后面还有 {@code supports_tools}。
 *
 * <p>这三列没有任何代码读（见 AGENTS.md「已删除的失效配置项」），所以直接删列；
 * 删完 {@code update} 也不会再把它们加回来（实体里没有对应字段）。
 * 判定先查 {@code information_schema} 再动手，重启多少次都只会在第一次留下一条 INFO。
 *
 * <p>清列失败不让服务起不来：保存模型配置会是坏的，但别的功能照常 —— 所以记 ERROR 带堆栈，
 * 人看日志才知道该手工执行 {@code ALTER TABLE t_ai_model DROP COLUMN param_style}。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class LegacySchemaFixup implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(LegacySchemaFixup.class);

    /** 已经没有任何代码读的列；前两列是 NOT NULL，正是保存失败的直接原因。 */
    private static final String[] DEAD_AI_MODEL_COLUMNS = {"param_style", "supports_tools", "temperature"};

    private final JdbcTemplate jdbc;

    public LegacySchemaFixup(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            List<String> present = jdbc.queryForList(
                    "select column_name from information_schema.columns where table_name = 'T_AI_MODEL'",
                    String.class);
            for (String column : DEAD_AI_MODEL_COLUMNS) {
                if (!containsIgnoreCase(present, column)) {
                    continue;
                }
                jdbc.execute("alter table t_ai_model drop column " + column);
                log.info("已清理 t_ai_model 上的失效列 {}（老库升级残留，实体已不再映射）", column);
            }
        } catch (RuntimeException e) {
            log.error("清理 t_ai_model 失效列失败，保存模型配置可能仍会报 NULL not allowed", e);
        }
    }

    private boolean containsIgnoreCase(List<String> names, String wanted) {
        for (String name : names) {
            if (name != null && name.equalsIgnoreCase(wanted)) {
                return true;
            }
        }
        return false;
    }
}
