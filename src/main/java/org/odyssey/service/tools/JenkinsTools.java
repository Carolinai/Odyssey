package org.odyssey.service.tools;

import org.odyssey.service.JenkinsService;
import org.odyssey.service.SupportTool;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Jenkins 查询工具集（spec-smart-support-m1 Task 9）：3 个工具，每个是独立 SupportTool bean
 * （静态嵌套类由组件扫描注册）。
 *
 * 与 GitLab 工具不同：Jenkins 走「当前提问用户自己的凭据」（Basic Auth），
 * credential 经 SupportTool.execute 参数传入，工具层拼成「用户名:凭据」组合串传给
 * {@link JenkinsService}。baseUrl 未配置 / 认证失败 / 404 等均转友好中文文本，不向外抛。
 */
public class JenkinsTools {

    private JenkinsTools() {
    }

    /** jenkins_builds 默认返回条数 */
    private static final int BUILDS_DEFAULT_MAX = 10;
    /** jenkins_console 默认尾行数 */
    private static final int CONSOLE_DEFAULT_TAIL = 200;

    // ---- 三个工具的公共基类 ----

    abstract static class Base implements SupportTool {

        protected final JenkinsService jenkins;

        protected Base(JenkinsService jenkins) {
            this.jenkins = jenkins;
        }

        /** credential 参数为空提示：Jenkins 类工具必须带用户自己的凭据 */
        protected String noCredential() {
            return "缺少 Jenkins 凭据，请重新登录后再试";
        }

        /**
         * 统一异常转文本：JenkinsService 的 IllegalStateException 消息本身已是
         * 友好中文（「Jenkins 未配置」「任务不存在…」），原样返回；其余转通用失败文案。
         */
        protected String friendly(Exception e) {
            if (e instanceof IllegalStateException && e.getMessage() != null) {
                return e.getMessage();
            }
            return "工具执行失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
        }

        /** 从工具入参取字符串：AI 传 JSON 时值可能不是 String，统一 String.valueOf 并校验空 */
        protected static String strArg(Map<String, Object> args, String key) {
            if (args == null || !args.containsKey(key) || args.get(key) == null) {
                return null;
            }
            String s = String.valueOf(args.get(key)).trim();
            return s.isEmpty() || "null".equals(s) ? null : s;
        }

        /** 从工具入参取整数：支持 JSON 数字/字符串两种形态，解析失败回默认，最后收敛到 [min, max] */
        protected static int intArg(Map<String, Object> args, String key, int def, int min, int max) {
            int v = def;
            if (args != null && args.get(key) != null) {
                try {
                    v = (int) Double.parseDouble(String.valueOf(args.get(key)).trim());
                } catch (NumberFormatException e) {
                    v = def; // 模型传了非数字，回默认值
                }
            }
            return Math.max(min, Math.min(max, v));
        }

        // ---- JSON Schema 组装辅助 ----

        protected static Map<String, Object> strProp(String desc) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", "string");
            m.put("description", desc);
            return m;
        }

        protected static Map<String, Object> intProp(String desc) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", "integer");
            m.put("description", desc);
            return m;
        }

        protected static Map<String, Object> schema(Map<String, Object> properties, String... required) {
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", "object");
            schema.put("properties", properties);
            java.util.List<String> req = new java.util.ArrayList<>();
            java.util.Collections.addAll(req, required);
            schema.put("required", req);
            return schema;
        }
    }

    // ---- jenkins_jobs ----

    /** 列出 Jenkins 任务名，支持关键字过滤 */
    @Service
    public static class JobsTool extends Base {

        public JobsTool(JenkinsService jenkins) {
            super(jenkins);
        }

        @Override
        public String name() {
            return "jenkins_jobs";
        }

        @Override
        public String description() {
            return "列出 Jenkins 任务（job）名，支持按关键字模糊过滤（大小写不敏感）。"
                    + "查构建历史或控制台日志前，可先用本工具确认任务的准确名称。";
        }

        @Override
        public Map<String, Object> inputSchema() {
            Map<String, Object> props = new LinkedHashMap<>();
            props.put("keyword", strProp("任务名关键字（可选，模糊匹配，不传则列出全部）"));
            props.put("max", intProp("最多返回条数（可选，默认 10，最大 30）"));
            return schema(props);
        }

        @Override
        public String execute(String user, String credential, long sessionId, Map<String, Object> args) {
            try {
                if (credential == null || credential.trim().isEmpty()) {
                    return noCredential();
                }
                List<String> jobs = jenkins.listJobs(user + ":" + credential,
                        strArg(args, "keyword"), intArg(args, "max", BUILDS_DEFAULT_MAX, 1, 30));
                if (jobs.isEmpty()) {
                    return "未找到匹配的 Jenkins 任务";
                }
                return String.join("\n", jobs);
            } catch (Exception e) {
                return friendly(e);
            }
        }
    }

    // ---- jenkins_builds ----

    /** 列出任务的最近构建记录 */
    @Service
    public static class BuildsTool extends Base {

        public BuildsTool(JenkinsService jenkins) {
            super(jenkins);
        }

        @Override
        public String name() {
            return "jenkins_builds";
        }

        @Override
        public String description() {
            return "列出指定 Jenkins 任务的最近构建记录，每条格式「#构建号 构建中/结果 构建时间」。"
                    + "先用 jenkins_jobs 确认任务名，再看构建记录定位失败构建号，最后用 jenkins_console 看日志。";
        }

        @Override
        public Map<String, Object> inputSchema() {
            Map<String, Object> props = new LinkedHashMap<>();
            props.put("job", strProp("Jenkins 任务名（如 capsapi；文件夹任务写 folder/job）"));
            props.put("max", intProp("最多返回条数（可选，默认 10，最大 20）"));
            return schema(props, "job");
        }

        @Override
        public String execute(String user, String credential, long sessionId, Map<String, Object> args) {
            try {
                if (credential == null || credential.trim().isEmpty()) {
                    return noCredential();
                }
                String job = strArg(args, "job");
                if (job == null) {
                    return "参数错误：job 不能为空";
                }
                List<String> builds = jenkins.listBuilds(user + ":" + credential, job,
                        intArg(args, "max", BUILDS_DEFAULT_MAX, 1, 20));
                if (builds.isEmpty()) {
                    return "该任务暂无构建记录";
                }
                return String.join("\n", builds);
            } catch (Exception e) {
                return friendly(e);
            }
        }
    }

    // ---- jenkins_console ----

    /** 读取构建控制台日志末尾 N 行 */
    @Service
    public static class ConsoleTool extends Base {

        public ConsoleTool(JenkinsService jenkins) {
            super(jenkins);
        }

        @Override
        public String name() {
            return "jenkins_console";
        }

        @Override
        public String description() {
            return "读取指定 Jenkins 构建的控制台日志末尾若干行（缺省 200 行，最大 500 行），"
                    + "用于分析构建失败原因。日志报错通常在末尾，无需读全文。";
        }

        @Override
        public Map<String, Object> inputSchema() {
            Map<String, Object> props = new LinkedHashMap<>();
            props.put("job", strProp("Jenkins 任务名（如 capsapi；文件夹任务写 folder/job）"));
            props.put("build", intProp("构建号（如 123，不带 # 号）"));
            props.put("tailLines", intProp("返回末尾行数（可选，默认 200，最大 500）"));
            return schema(props, "job", "build");
        }

        @Override
        public String execute(String user, String credential, long sessionId, Map<String, Object> args) {
            try {
                if (credential == null || credential.trim().isEmpty()) {
                    return noCredential();
                }
                String job = strArg(args, "job");
                if (job == null) {
                    return "参数错误：job 不能为空";
                }
                int build = intArg(args, "build", 0, 0, Integer.MAX_VALUE);
                if (build <= 0) {
                    return "参数错误：build 不能为空且须为正整数";
                }
                int tailLines = intArg(args, "tailLines", CONSOLE_DEFAULT_TAIL, 1, 500);
                // JenkinsService.consoleText 内部已兜底，任何失败均返回友好文本
                return jenkins.consoleText(user + ":" + credential, job, build, tailLines);
            } catch (Exception e) {
                return friendly(e);
            }
        }
    }
}
