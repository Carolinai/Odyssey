package org.odyssey.store;

import org.odyssey.config.OdysseyProperties;
import org.odyssey.service.OnesClient;
import org.odyssey.service.TicketImageStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 存储层 Bean 装配：EnvironmentStore 等需要在单测中用临时目录构造，故不直接标注 @Component。
 */
@Configuration
public class StoreConfig {

    /** 环境数据根目录：{data-dir} 本身（环境 YAML 在其 data/ 子目录下） */
    @Bean
    public Path dataRoot(OdysseyProperties properties) {
        return Paths.get(properties.getDataDir()).toAbsolutePath().normalize();
    }

    @Bean
    public EnvironmentStore environmentStore(Path dataRoot) {
        return new EnvironmentStore(dataRoot.resolve("data"));
    }

    @Bean
    public GlobalConfigStore globalConfigStore(Path dataRoot) {
        return new GlobalConfigStore(dataRoot);
    }

    /** 全局菜单配置（菜单全局化）：管理员编辑一份，所有用户侧栏按此渲染 */
    @Bean
    public MenuConfigStore menuConfigStore(Path dataRoot) {
        return new MenuConfigStore(dataRoot);
    }

    @Bean
    public UserConfigStore userConfigStore(Path dataRoot) {
        return new UserConfigStore(dataRoot);
    }

    /** 工单图片缓存（服务层包，与 ONES 客户端同处 org.odyssey.service） */
    @Bean
    public TicketImageStore ticketImageStore(Path dataRoot, OnesClient onesClient) {
        return new TicketImageStore(dataRoot, onesClient);
    }

    @Bean
    public AuditStore auditStore(Path dataRoot) {
        return new AuditStore(dataRoot);
    }

    @Bean
    public FeedbackStore feedbackStore(JdbcTemplate jdbcTemplate) {
        return new FeedbackStore(jdbcTemplate);
    }

    /** 构建信息扫描历史（主记录 + 有响应明细） */
    @Bean
    public BuildInfoScanStore buildInfoScanStore(JdbcTemplate jdbcTemplate) {
        return new BuildInfoScanStore(jdbcTemplate);
    }

    @Bean
    public SessionStore sessionStore(Path dataRoot) {
        return new SessionStore(dataRoot);
    }

    /**
     * SQLite 数据源：单文件库 {data-dir}/odyssey.db，随数据目录一起挂卷迁移。
     * 手动装配（不用 Boot 自动配置）：建库前先确保数据目录存在；
     * SQLiteDataSource 不带连接池，每次操作独立连接，规避 SQLITE_BUSY 锁问题，
     * 本项目单实例、查询量级下开销可忽略。
     */
    @Bean
    public DataSource dataSource(Path dataRoot) {
        try {
            Files.createDirectories(dataRoot);
        } catch (IOException e) {
            throw new UncheckedIOException("创建数据目录失败：" + dataRoot, e);
        }
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dataRoot.resolve("odyssey.db"));
        // WAL 模式：写事务进行时读不阻塞（全量同步落库期间页面查询不再受影响）；
        // busy_timeout：仍遇锁时等待最多 30 秒而非直接报 SQLITE_BUSY
        // （生产实发：预修复单生成期间写锁竞争，10 秒不够排队等待，多接口连环 500）
        SQLiteConfig config = new SQLiteConfig();
        config.setJournalMode(SQLiteConfig.JournalMode.WAL);
        config.setBusyTimeout(30_000);
        ds.setConfig(config);
        return ds;
    }

    @Bean
    public JdbcTemplate jdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    /**
     * 事务管理器（用户体系 Task 5）：RoleStore 的「DELETE 全量替换 + 逐条 INSERT」
     * 需要原子性（勾选保存中途失败不得清空角色权限），手工装配数据源故在此显式注册。
     * JdbcTemplate 经 DataSourceUtils 取连接，事务进行中会自动复用绑定的同一连接。
     */
    @Bean
    public PlatformTransactionManager transactionManager(DataSource dataSource) {
        return new DataSourceTransactionManager(dataSource);
    }

    /**
     * 编程式事务模板（用户体系 Task 5）：项目未启用 @EnableTransactionManagement，
     * @Transactional 不生效；存储层统一用 TransactionTemplate 显式包事务（更稳）。
     */
    @Bean
    public TransactionTemplate transactionTemplate(PlatformTransactionManager transactionManager) {
        return new TransactionTemplate(transactionManager);
    }

    /** 启动时幂等建表（DDL 见 TicketSchemaInitializer） */
    @Bean
    public TicketSchemaInitializer ticketSchemaInitializer(JdbcTemplate jdbcTemplate) {
        return new TicketSchemaInitializer(jdbcTemplate);
    }

    /** 工单语义检索向量存储（issue 27，表结构由 TicketSchemaInitializer 建好） */
    @Bean
    public EmbeddingStore embeddingStore(JdbcTemplate jdbcTemplate) {
        return new EmbeddingStore(jdbcTemplate);
    }
}
