package com.wms.analyzer.repository;

import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.wms.analyzer.domain.AskRecord;

/**
 * 提问统计记录。
 *
 * <p>聚合一律走 SQL：报表要按项目 / 按人 / 按天分组，把明细捞到内存里再算，
 * 用量一大就会变成"打开统计页要等十几秒"。
 *
 * <p>可选的筛选条件用<b>布尔开关</b>（{@code :allProjects} / {@code :allUsers}）而不是哨兵值，
 * 这一点是踩过坑才定下来的：原来写 {@code (:projectId = -1 or a.projectId = :projectId)}，
 * Hibernate 会拿字面量 {@code -1} 去推断参数类型 —— 推断成 Integer，而 Java 侧传的是 {@code long}（Long），
 * 运行时直接报 {@code Parameter value [-1] did not match expected type [java.lang.Integer]}。
 * 改成 {@code :allProjects = true} 之后，参数类型只有一个来源（另一侧的实体属性），不再有歧义。
 *
 * <p>关键词那边保留 {@code :keyword = ''} 的写法：两侧都是字符串，不存在类型推断问题。
 */
public interface AskRecordRepository extends JpaRepository<AskRecord, Long> {

    /**
     * "不限项目 / 不限人"的哨兵值。
     *
     * <p>它只用来在 service 里判断"用户没选筛选条件"，<b>不再参与 SQL 比较</b>。
     */
    long ALL_ID = -1L;

    /**
     * 一次提问的**有效标注**（SQL 版）：标过的按标的值算；没标过的，**拿到了结论**算 {@code resolved}，
     * **没拿到结论（失败 / 空中止）算"没有这一档"**（{@code null}）。
     *
     * <p>失败或空中止为什么不算"未解决"：那个数字本来是"提问人看过之后说这事还没解决"，
     * 而它们压根没给出结论、没人有机会判断解决没解决 —— 把它算成未解决，等于用"模型跑挂了"
     * 冒充"问题没解决"，未解决数被灌水、解决率被低估。所以它**不进三档、也不进解决率的分母**，
     * 统计页上就只是一条没算进来的提问（成功 / 失败那一栏照旧能看到它失败了）。
     * 真要看那一问成不成，提问人照样可以手动标一个 —— 显式值永远优先。
     *
     * <p>它是 {@link com.wms.analyzer.domain.AskMark#defaultCode(boolean)} 的孪生兄弟：
     * 默认值这条口径只有这一处（Java）
     * 和这一处（SQL）说了算，<b>改一边必须改另一边</b>，否则页面上的默认值会和报表对不上。
     */
    String EFFECTIVE_MARK =
            "coalesce(a.markStatus, case when a.ok = true then 'resolved' else null end)";

    /** 这一问的回答消息 → 它的统计行（页面点标注时按它找回来）。 */
    Optional<AskRecord> findByAnswerMessageId(Long answerMessageId);

    /** 同一人同一项目最近的一条提问（用于"1 小时内重问"这种隐式负反馈，只记日志）。 */
    AskRecord findFirstByUserIdAndProjectIdAndCreatedAtAfterOrderByCreatedAtDesc(
            Long userId, Long projectId, Date after);

    /**
     * 一段日期内、若干人的统计行**定位信息**（不含回答正文），给「操作审计」页把一行审计记录
     * 对回它的统计行用（页面据此知道"这一条有没有问答可下载"、以及下载时该取哪一行）。
     *
     * <p>为什么按「人 + 日期」捞一批、而不是逐行按判重键查：审计页一页 100 行，
     * 逐行查就是 100 次往返；而"某人某天的提问"本来就不多（索引 {@code idx_ask_user_day}），
     * 一次取回来在内存里按 {@code AskStatsService.dedupeKey} 对上即可。
     *
     * <p>为什么用构造表达式而不是实体查询：实体上挂着 200 万字的回答快照（{@code answerSnapshot}），
     * 实体查询会把它整列读进内存，而我们只要 id 与判重键那几个字段（判空在 SQL 侧做完）。
     *
     * @param users 审计页这一页里出现过的提问人 id（空集合请调用方先挡掉，别发出一句 {@code in ()}）
     */
    @Query("select new com.wms.analyzer.repository.AskRecordKey(a.id, a.createdAt, a.userId, a.sessionKey, "
            + "a.toolCalls, a.elapsedMs, case when a.answerSnapshot is null then false else true end) "
            + "from AskRecord a where a.userId in :users and a.askDay >= :fromDay and a.askDay <= :toDay")
    List<AskRecordKey> transcriptKeys(@Param("users") Collection<Long> users,
                                      @Param("fromDay") String fromDay,
                                      @Param("toDay") String toDay);

    /** 一批回答消息 → 它们的统计行（会话消息列表一次取全，别在循环里逐条查库）。 */
    List<AskRecord> findByAnswerMessageIdIn(Collection<Long> answerMessageIds);

    /**
     * 汇总：提问数、去重人数、去重项目数、成功数、平均耗时、平均工具调用数、最近一次时间、答案总字数，
     * 末尾三列是解决标注的三档计数（按 {@link #EFFECTIVE_MARK} 算）。
     *
     * @return 单行 Object[]，字段顺序与下面的 select 一致
     */
    @Query("select count(a), count(distinct a.userId), count(distinct a.projectId), "
            + "sum(case when a.ok = true then 1 else 0 end), avg(a.elapsedMs), avg(a.toolCalls), "
            + "max(a.createdAt), sum(a.answerChars), "
            + "sum(case when " + EFFECTIVE_MARK + " = 'resolved' then 1 else 0 end), "
            + "sum(case when " + EFFECTIVE_MARK + " = 'unresolved' then 1 else 0 end), "
            + "sum(case when " + EFFECTIVE_MARK + " = 'not_an_issue' then 1 else 0 end) "
            + "from AskRecord a where a.askDay >= :fromDay and a.askDay <= :toDay "
            + "and (:allProjects = true or a.projectId = :projectId) "
            + "and (:allUsers = true or a.userId = :userId) "
            + "and (:keyword = '' or lower(a.userName) like lower(concat(concat('%', :keyword), '%')))")
    List<Object[]> summary(@Param("fromDay") String fromDay, @Param("toDay") String toDay,
                           @Param("allProjects") boolean allProjects, @Param("projectId") long projectId,
                           @Param("allUsers") boolean allUsers, @Param("userId") long userId,
                           @Param("keyword") String keyword);

    /** 按项目聚合：提问数从多到少；末尾三列是解决标注的三档计数。 */
    @Query("select a.projectId, a.projectKey, a.projectName, count(a), count(distinct a.userId), "
            + "sum(case when a.ok = true then 1 else 0 end), avg(a.elapsedMs), max(a.createdAt), "
            + "sum(case when " + EFFECTIVE_MARK + " = 'resolved' then 1 else 0 end), "
            + "sum(case when " + EFFECTIVE_MARK + " = 'unresolved' then 1 else 0 end), "
            + "sum(case when " + EFFECTIVE_MARK + " = 'not_an_issue' then 1 else 0 end) "
            + "from AskRecord a where a.askDay >= :fromDay and a.askDay <= :toDay "
            + "and (:allProjects = true or a.projectId = :projectId) "
            + "and (:allUsers = true or a.userId = :userId) "
            + "and (:keyword = '' or lower(a.userName) like lower(concat(concat('%', :keyword), '%'))) "
            + "group by a.projectId, a.projectKey, a.projectName order by count(a) desc")
    List<Object[]> byProject(@Param("fromDay") String fromDay, @Param("toDay") String toDay,
                             @Param("allProjects") boolean allProjects, @Param("projectId") long projectId,
                             @Param("allUsers") boolean allUsers, @Param("userId") long userId,
                             @Param("keyword") String keyword);

    /** 按人聚合：提问数从多到少；末尾三列是解决标注的三档计数。 */
    @Query("select a.userId, a.userName, count(a), count(distinct a.projectId), "
            + "sum(case when a.ok = true then 1 else 0 end), avg(a.elapsedMs), max(a.createdAt), "
            + "sum(case when " + EFFECTIVE_MARK + " = 'resolved' then 1 else 0 end), "
            + "sum(case when " + EFFECTIVE_MARK + " = 'unresolved' then 1 else 0 end), "
            + "sum(case when " + EFFECTIVE_MARK + " = 'not_an_issue' then 1 else 0 end) "
            + "from AskRecord a where a.askDay >= :fromDay and a.askDay <= :toDay "
            + "and (:allProjects = true or a.projectId = :projectId) "
            + "and (:allUsers = true or a.userId = :userId) "
            + "and (:keyword = '' or lower(a.userName) like lower(concat(concat('%', :keyword), '%'))) "
            + "group by a.userId, a.userName order by count(a) desc")
    List<Object[]> byUser(@Param("fromDay") String fromDay, @Param("toDay") String toDay,
                          @Param("allProjects") boolean allProjects, @Param("projectId") long projectId,
                          @Param("allUsers") boolean allUsers, @Param("userId") long userId,
                          @Param("keyword") String keyword);

    /** 按天聚合（趋势用），日期升序。 */
    @Query("select a.askDay, count(a), count(distinct a.userId), "
            + "sum(case when a.ok = true then 1 else 0 end) "
            + "from AskRecord a where a.askDay >= :fromDay and a.askDay <= :toDay "
            + "and (:allProjects = true or a.projectId = :projectId) "
            + "and (:allUsers = true or a.userId = :userId) "
            + "and (:keyword = '' or lower(a.userName) like lower(concat(concat('%', :keyword), '%'))) "
            + "group by a.askDay order by a.askDay")
    List<Object[]> byDay(@Param("fromDay") String fromDay, @Param("toDay") String toDay,
                         @Param("allProjects") boolean allProjects, @Param("projectId") long projectId,
                         @Param("allUsers") boolean allUsers, @Param("userId") long userId,
                         @Param("keyword") String keyword);

    /** 明细（最近若干条），筛选条件同上。 */
    @Query("select a from AskRecord a where a.askDay >= :fromDay and a.askDay <= :toDay "
            + "and (:allProjects = true or a.projectId = :projectId) "
            + "and (:allUsers = true or a.userId = :userId) "
            + "and (:keyword = '' or lower(a.userName) like lower(concat(concat('%', :keyword), '%'))) "
            + "order by a.createdAt desc, a.id desc")
    List<AskRecord> recent(@Param("fromDay") String fromDay, @Param("toDay") String toDay,
                           @Param("allProjects") boolean allProjects, @Param("projectId") long projectId,
                           @Param("allUsers") boolean allUsers, @Param("userId") long userId,
                           @Param("keyword") String keyword,
                           org.springframework.data.domain.Pageable pageable);

    /** 某一天已有的记录（导入历史时用来判重）。 */
    List<AskRecord> findByAskDay(String askDay);

    /**
     * 窗口内**被人标过**的统计行（{@code mark_status} 非空），按判重键索引由调用方自己建。
     *
     * <p>「操作审计」页靠它把「解决情况」摊到审计行上：审计文件里只有"这次提问发生了"这件事，
     * 而标注是人事后改的、只存在这张表里（见 {@code AskMarkService.markedByKey}）。
     *
     * <p>刻意**只取标过的**：没人标过的按默认值算，而默认值只看审计行自己的 status 列
     * （{@code ok} → 已解决）就能推出来 —— 把窗口内全部提问都拉进内存的那一半才是会随体量涨的。
     * 也不设条数上限：{@code mark_status} 非空的行只可能是"有人手动点过"的，数量天然被人的动作限住。
     *
     * @param allDays 不限日期（审计页没填日期时传 true）
     */
    @Query("select a from AskRecord a where a.markStatus is not null "
            + "and (:allDays = true or (a.askDay >= :fromDay and a.askDay <= :toDay))")
    List<AskRecord> marked(@Param("allDays") boolean allDays, @Param("fromDay") String fromDay,
                           @Param("toDay") String toDay);

    /** 报表里显示"数据从哪天开始"，用来提示还有多少历史可以导入。 */
    @Query("select min(a.askDay), max(a.askDay), count(a) from AskRecord a")
    List<Object[]> coverage();
}
