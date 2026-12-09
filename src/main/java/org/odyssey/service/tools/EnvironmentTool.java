package org.odyssey.service.tools;

import org.odyssey.model.AccessEntry;
import org.odyssey.model.Account;
import org.odyssey.model.AdminAccount;
import org.odyssey.model.Bastion;
import org.odyssey.model.ClientInfo;
import org.odyssey.model.CodeEntry;
import org.odyssey.model.EnvBlock;
import org.odyssey.model.Environment;
import org.odyssey.model.FileInfo;
import org.odyssey.model.Recovery;
import org.odyssey.model.Sunlogin;
import org.odyssey.model.Vpn;
import org.odyssey.service.SupportTool;
import org.odyssey.store.EnvironmentStore;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 环境信息工具（spec-smart-support-m1，name=query_environment）：
 * 按客户名/别名子串匹配环境库（EnvironmentStore），把命中客户的各环境块
 * （测试/验证/生产）序列化为模型可读文本：代码分支、服务器清单、管理员账号、
 * 到达路径、VPN/堡垒机/向日葵、quirks、附件备注。
 *
 * 注意：本系统不脱敏（用户决策 Q17=B），管理员密码等敏感字段完整输出是需求而非 bug。
 */
@Service
public class EnvironmentTool implements SupportTool {

    /** 单次最多输出的客户数，命中更多时截断并注明 */
    private static final int MAX_CUSTOMERS = 3;

    /** 环境块的固定输出顺序（Map 里的 key 可能乱序或缺省） */
    private static final String[] BLOCK_ORDER = {"test", "validation", "prod"};

    /** 环境块的中文标签 */
    private static final Map<String, String> BLOCK_LABELS = new LinkedHashMap<>();

    static {
        BLOCK_LABELS.put("test", "测试");
        BLOCK_LABELS.put("validation", "验证");
        BLOCK_LABELS.put("prod", "生产");
    }

    private final EnvironmentStore environmentStore;

    public EnvironmentTool(EnvironmentStore environmentStore) {
        this.environmentStore = environmentStore;
    }

    @Override
    public String name() {
        return "query_environment";
    }

    @Override
    public String description() {
        return "查询客户的环境连接信息。按客户名或别名模糊匹配（客户名出现在查询文本中即命中），"
                + "返回该客户各环境（测试/验证/生产）的代码分支、服务器清单、管理员账号（含密码）、"
                + "到达路径、VPN/堡垒机/向日葵、环境备注与附件说明。"
                + "排查部署、登录、连通性问题前应先用本工具确认环境细节。";
    }

    @Override
    public Map<String, Object> inputSchema() {
        Map<String, Object> customer = new LinkedHashMap<>();
        customer.put("type", "string");
        customer.put("description", "客户名或别名的模糊描述，客户名出现在该文本中即命中");
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("customer", customer);
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        List<String> required = new ArrayList<>();
        required.add("customer");
        schema.put("required", required);
        return schema;
    }

    @Override
    public String execute(String user, String credential, long sessionId, Map<String, Object> args) {
        try {
            // AI 传 JSON 时值可能不是 String，统一 String.valueOf 并校验空
            String query = strArg(args, "customer");
            if (query == null) {
                return "参数错误：customer 不能为空";
            }
            List<Environment> all = environmentStore.list();
            if (all.isEmpty()) {
                return "环境库为空，尚未录入任何客户的环境信息";
            }
            // 子串匹配：客户名或任一别名出现在 query 中即命中（与 QaService 客户信号同款）
            List<Environment> hits = new ArrayList<>();
            for (Environment env : all) {
                if (matches(env, query)) {
                    hits.add(env);
                }
            }
            if (hits.isEmpty()) {
                // 不命中时列出全部客户名，供模型纠错后重试
                StringBuilder sb = new StringBuilder("未找到匹配的客户，可选客户名：");
                for (int i = 0; i < all.size(); i++) {
                    if (i > 0) {
                        sb.append('、');
                    }
                    sb.append(all.get(i).getName());
                }
                return sb.toString();
            }
            StringBuilder sb = new StringBuilder();
            boolean truncated = hits.size() > MAX_CUSTOMERS;
            int limit = Math.min(hits.size(), MAX_CUSTOMERS);
            for (int i = 0; i < limit; i++) {
                if (i > 0) {
                    sb.append("\n\n");
                }
                sb.append(renderEnvironment(hits.get(i)));
            }
            if (truncated) {
                sb.append("\n\n（共命中 ").append(hits.size())
                        .append(" 个客户，仅输出前 ").append(limit)
                        .append(" 个：");
                for (int i = limit; i < hits.size(); i++) {
                    sb.append(hits.get(i).getName());
                    if (i < hits.size() - 1) {
                        sb.append('、');
                    }
                }
                sb.append('）');
            }
            return sb.toString();
        } catch (Exception e) {
            // 工具异常不外抛，转文本交给模型处理
            return "工具执行失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    // ---- 匹配 ----

    /** 客户名出现在 query 中即命中；别名同样规则 */
    private static boolean matches(Environment env, String query) {
        String name = env.getName();
        if (name != null && query.contains(name.trim())) {
            return true;
        }
        if (env.getAlias() != null) {
            for (String alias : env.getAlias()) {
                if (alias != null && query.contains(alias.trim())) {
                    return true;
                }
            }
        }
        return false;
    }

    // ---- 序列化 ----

    /** 渲染一个客户：头部（名称/别名/附件）+ 各环境块 */
    private static String renderEnvironment(Environment env) {
        StringBuilder sb = new StringBuilder();
        sb.append("【客户】").append(env.getName());
        if (env.getAlias() != null && !env.getAlias().isEmpty()) {
            sb.append("（别名：").append(join(env.getAlias(), "、")).append('）');
        }
        if (env.getFiles() != null && !env.getFiles().isEmpty()) {
            sb.append("\n附件：");
            boolean first = true;
            for (FileInfo f : env.getFiles()) {
                if (f == null || isBlank(f.getName())) {
                    continue;
                }
                if (!first) {
                    sb.append("；");
                }
                first = false;
                sb.append(f.getName());
                if (!isBlank(f.getNote())) {
                    sb.append("（").append(f.getNote()).append('）');
                }
            }
        }
        if (env.getEnvironments() == null || env.getEnvironments().isEmpty()) {
            sb.append("\n（该客户暂无任何环境块）");
            return sb.toString();
        }
        // 按 test → validation → prod 固定顺序输出，乱序/缺省均安全
        for (String key : BLOCK_ORDER) {
            EnvBlock block = env.getEnvironments().get(key);
            if (block != null) {
                sb.append("\n\n").append(renderBlock(BLOCK_LABELS.get(key), block));
            }
        }
        // 固定顺序之外可能还有自定义 key，兜底输出
        for (Map.Entry<String, EnvBlock> e : env.getEnvironments().entrySet()) {
            if (!isFixedKey(e.getKey())) {
                sb.append("\n\n").append(renderBlock(e.getKey(), e.getValue()));
            }
        }
        return sb.toString();
    }

    private static boolean isFixedKey(String key) {
        for (String k : BLOCK_ORDER) {
            if (k.equals(key)) {
                return true;
            }
        }
        return false;
    }

    /** 渲染单个环境块：代码分支 → 服务器清单 → 管理员账号 → 到达路径 → VPN/堡垒机/向日葵 → 备注 */
    private static String renderBlock(String label, EnvBlock block) {
        StringBuilder sb = new StringBuilder("── ").append(label).append("环境 ──");
        // 代码分支
        if (block.getCode() != null && !block.getCode().isEmpty()) {
            sb.append("\n代码分支：");
            boolean first = true;
            for (CodeEntry c : block.getCode()) {
                if (c == null) {
                    continue;
                }
                if (!first) {
                    sb.append("；");
                }
                first = false;
                sb.append(orDash(c.getProject())).append('@').append(orDash(c.getBranch()));
            }
        }
        // 服务器清单（含账号密码，不脱敏）
        if (block.getClients() != null && !block.getClients().isEmpty()) {
            sb.append("\n服务器清单：");
            for (ClientInfo c : block.getClients()) {
                if (c == null) {
                    continue;
                }
                sb.append("\n- ").append(orDash(c.getName()))
                        .append(" ").append(orDash(c.getIp()));
                String acct = accountText(c.getAccount());
                if (!acct.isEmpty()) {
                    sb.append("｜账号 ").append(acct);
                }
            }
        }
        // 系统管理员账号（含密码与找回流程，不脱敏）
        AdminAccount admin = block.getAdminAccount();
        if (admin != null) {
            sb.append("\n管理员账号：").append(orDash(admin.getUser()))
                    .append("/").append(orDash(admin.getPassword()));
            Recovery rec = admin.getRecovery();
            if (rec != null) {
                String recText = recoveryText(rec);
                if (!recText.isEmpty()) {
                    sb.append("（找回：").append(recText).append('）');
                }
            }
        }
        // 到达路径（含账号密码，不脱敏）
        if (block.getAccess() != null && !block.getAccess().isEmpty()) {
            sb.append("\n到达路径：");
            for (AccessEntry a : block.getAccess()) {
                if (a == null) {
                    continue;
                }
                sb.append("\n- ").append(orDash(a.getMethod())).append(" → ")
                        .append(orDash(a.getTarget()));
                if (!isBlank(a.getVia())) {
                    sb.append("（经 ").append(a.getVia().trim()).append('）');
                }
                String acct = accessAccountText(a);
                if (!acct.isEmpty()) {
                    sb.append("｜账号 ").append(acct);
                }
            }
        }
        // VPN / 堡垒机 / 向日葵
        Vpn vpn = block.getVpn();
        if (vpn != null) {
            sb.append("\nVPN：").append(orDash(vpn.getHow()));
            if (!isBlank(vpn.getEntry())) {
                sb.append("｜入口 ").append(vpn.getEntry().trim());
            }
            String acct = accountText(vpn.getAccount());
            if (!acct.isEmpty()) {
                sb.append("｜账号 ").append(acct);
            }
            if (!isBlank(vpn.getNotes())) {
                sb.append("｜").append(vpn.getNotes().trim());
            }
        }
        Bastion bastion = block.getBastion();
        if (bastion != null) {
            sb.append("\n堡垒机：").append(orDash(bastion.getType()));
            if (!isBlank(bastion.getEntry())) {
                sb.append("｜入口 ").append(bastion.getEntry().trim());
            }
            String acct = accountText(bastion.getAccount());
            if (!acct.isEmpty()) {
                sb.append("｜账号 ").append(acct);
            }
            if (!isBlank(bastion.getNotes())) {
                sb.append("｜").append(bastion.getNotes().trim());
            }
        }
        Sunlogin sunlogin = block.getSunlogin();
        if (sunlogin != null) {
            sb.append("\n向日葵：").append(orDash(sunlogin.getType()))
                    .append("｜ID ").append(orDash(sunlogin.getId()))
                    .append("/").append(orDash(sunlogin.getPassword()));
            if (!isBlank(sunlogin.getNotes())) {
                sb.append("｜").append(sunlogin.getNotes().trim());
            }
        }
        // 环境特有备注
        if (!isBlank(block.getQuirks())) {
            sb.append("\n备注：").append(block.getQuirks().trim());
        }
        return sb.toString();
    }

    /** AccessEntry 的账号文本：优先直接 id/password 字段，否则用关联 Account */
    private static String accessAccountText(AccessEntry a) {
        if (!isBlank(a.getId()) || !isBlank(a.getPassword())) {
            return orDash(a.getId()) + "/" + orDash(a.getPassword());
        }
        return accountText(a.getAccount());
    }

    /** Account 的完整文本（user/password/otp/key，空字段省略，不脱敏） */
    private static String accountText(Account account) {
        if (account == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        if (!isBlank(account.getUser())) {
            sb.append(account.getUser().trim());
        }
        if (!isBlank(account.getPassword())) {
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(account.getPassword().trim());
        }
        if (!isBlank(account.getOtp())) {
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append("OTP:").append(account.getOtp().trim());
        }
        if (!isBlank(account.getKey())) {
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append("KEY:").append(account.getKey().trim());
        }
        return sb.toString();
    }

    /** 密码找回流程文本（lookup/sql/keyFile，空字段省略） */
    private static String recoveryText(Recovery rec) {
        StringBuilder sb = new StringBuilder();
        if (!isBlank(rec.getLookup())) {
            sb.append("查询 ").append(rec.getLookup().trim());
        }
        if (!isBlank(rec.getSql())) {
            if (sb.length() > 0) {
                sb.append("；");
            }
            sb.append("SQL ").append(rec.getSql().trim());
        }
        if (!isBlank(rec.getKeyFile())) {
            if (sb.length() > 0) {
                sb.append("；");
            }
            sb.append("密钥文件 ").append(rec.getKeyFile().trim());
        }
        return sb.toString();
    }

    // ---- 通用辅助 ----

    /** 从工具入参取字符串：值可能不是 String，统一 String.valueOf 并校验空 */
    private static String strArg(Map<String, Object> args, String key) {
        if (args == null || !args.containsKey(key) || args.get(key) == null) {
            return null;
        }
        String s = String.valueOf(args.get(key)).trim();
        return s.isEmpty() || "null".equals(s) ? null : s;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String orDash(String s) {
        return isBlank(s) ? "-" : s.trim();
    }

    private static String join(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (String s : list) {
            if (isBlank(s)) {
                continue;
            }
            if (!first) {
                sb.append(sep);
            }
            first = false;
            sb.append(s.trim());
        }
        return sb.toString();
    }
}
