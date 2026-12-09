package com.wms.analyzer.util;

import java.util.UUID;

import org.slf4j.MDC;

/**
 * 一次提问的关联 id（{@code askId}）。
 *
 * <p>同一个项目可以多人同时提问，服务端又是多线程的：一条提问的日志会散在
 * {@code AnalysisService}、{@code DshAgentEngine}、{@code DshAcpClient}、工具层好几个类里，
 * 中间还夹着别人的提问。没有关联 id 时，"这行日志是哪一次提问的"只能靠时间猜。
 *
 * <p>做法是把它放进 {@link MDC}（SLF4J 的线程局部变量），日志格式里用 {@code %X{askId:-}}
 * 取出来打在最前面（见 {@code application.yml} 的 {@code logging.pattern}）。
 * 所以**每条日志不用自己写这个 id**，只要所在线程绑过就行：
 * <ul>
 *   <li>分析线程（{@code analysisExecutor}）与看门线程（{@code dsh-watch}）在入口绑定；</li>
 *   <li>MCP 工具调用线程（Tomcat 线程）在 {@code McpToolController} 里绑定；</li>
 *   <li>内核通知的分发线程在处理回调前绑定 —— 那一层拿得到这次提问的会话。</li>
 * </ul>
 *
 * <p><b>线程是复用的</b>（Tomcat 线程池、分析线程池），所以绑定之后必须在
 * {@code finally} 里 {@link #clear()}：不清会把上一条提问的 id 带到下一条的日志上，
 * 那比没有 id 更难查。
 */
public final class AskId {

    /**
     * MDC 里的键名。
     *
     * <p>{@code application.yml} 里 {@code logging.pattern} 的 {@code %X{askId:-}} 与它对应，
     * 改这里要一起改。
     */
    public static final String MDC_KEY = "askId";

    private AskId() {
    }

    /**
     * 生成一个新的关联 id。
     *
     * <p>8 位十六进制：短到能一眼读完、能在电话里念清楚，又足够散（同时提问撞号概率可忽略）；
     * 只做日志关联用，不参与任何鉴权判断。
     */
    public static String next() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    /** 把 id 绑到当前线程；传空等于解绑。 */
    public static void bind(String askId) {
        if (askId == null || askId.isEmpty()) {
            MDC.remove(MDC_KEY);
        } else {
            MDC.put(MDC_KEY, askId);
        }
    }

    /** 解绑；只能放在 {@code finally} 里，理由见类注释。 */
    public static void clear() {
        MDC.remove(MDC_KEY);
    }

    /** 当前线程绑的 id；没绑返回 {@code null}。 */
    public static String current() {
        return MDC.get(MDC_KEY);
    }
}
