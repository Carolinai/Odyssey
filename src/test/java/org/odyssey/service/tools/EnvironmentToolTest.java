package org.odyssey.service.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.odyssey.model.AccessEntry;
import org.odyssey.model.Account;
import org.odyssey.model.AdminAccount;
import org.odyssey.model.ClientInfo;
import org.odyssey.model.CodeEntry;
import org.odyssey.model.EnvBlock;
import org.odyssey.model.Environment;
import org.odyssey.store.EnvironmentStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 环境信息工具测试（spec-smart-support-m1 Task 7）：
 * - 按客户名命中：输出含 prod 块的代码分支、管理员密码（Q17=B 不脱敏）与 quirks
 * - 按别名命中：客户名不出现在查询里，别名出现即命中
 * - 不存在的客户：返回全部客户名列表供 AI 纠错
 * 全量上下文加载（@SpringBootTest），数据目录用 @TempDir 隔离。
 */
@SpringBootTest
class EnvironmentToolTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private EnvironmentTool environmentTool;

    @Autowired
    private EnvironmentStore environmentStore;

    /** 组工具入参（Java 8 无 Map.of） */
    private static Map<String, Object> args(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    /** 造一个含完整 prod 块（code/clients/adminAccount/access/quirks）的环境；已存在则跳过，
     *  保证各用例不依赖执行顺序（JUnit 默认方法顺序不保证） */
    private void createFullEnvironment(String name, List<String> alias) {
        if (environmentStore.exists(name)) {
            return;
        }
        Environment env = new Environment();
        env.setName(name);
        env.setAlias(alias);

        // prod 环境块
        EnvBlock prod = new EnvBlock();

        CodeEntry code = new CodeEntry();
        code.setProject("vp_gate");
        code.setBranch("release/3.2-hotfix");
        prod.setCode(new ArrayList<>(Arrays.asList(code)));

        Account serverAccount = new Account();
        serverAccount.setUser("root");
        serverAccount.setPassword("Srv#2026");
        ClientInfo client = new ClientInfo();
        client.setName("app-01");
        client.setIp("10.20.30.40");
        client.setAccount(serverAccount);
        prod.setClients(new ArrayList<>(Arrays.asList(client)));

        AdminAccount admin = new AdminAccount();
        admin.setUser("sysadmin");
        admin.setPassword("Adm!Pass9");
        prod.setAdminAccount(admin);

        AccessEntry access = new AccessEntry();
        access.setMethod("SSH");
        access.setTarget("10.20.30.40");
        access.setVia("堡垒机 10.20.30.1");
        access.setId("ops");
        access.setPassword("Ops$Pass7");
        prod.setAccess(new ArrayList<>(Arrays.asList(access)));

        prod.setQuirks("生产库只读账号需走审批，勿直连");

        Map<String, EnvBlock> environments = new LinkedHashMap<>();
        environments.put("prod", prod);
        env.setEnvironments(environments);

        environmentStore.create(env);
    }

    @Test
    void 按客户名命中输出分支密码与备注() {
        createFullEnvironment("星河银行", null);

        String out = environmentTool.execute("tester", null, 0L,
                args("customer", "星河银行的生产环境登录不上，帮忙看看"));
        assertTrue(out.contains("星河银行"), "输出应含客户名，实际：" + out);
        assertTrue(out.contains("release/3.2-hotfix"), "应含 prod 代码分支，实际：" + out);
        assertTrue(out.contains("app-01"), "应含服务器清单，实际：" + out);
        assertTrue(out.contains("sysadmin"), "应含管理员账号，实际：" + out);
        assertTrue(out.contains("Adm!Pass9"), "管理员密码应完整输出（Q17=B 不脱敏），实际：" + out);
        assertTrue(out.contains("生产库只读账号需走审批"), "应含 quirks 备注，实际：" + out);
        assertTrue(out.contains("堡垒机 10.20.30.1"), "应含到达路径 via，实际：" + out);
    }

    @Test
    void 按别名命中() {
        createFullEnvironment("银河证券", new ArrayList<>(Arrays.asList("银河", "YH Sec")));

        // 查询里只出现别名，不含正式客户名
        String out = environmentTool.execute("tester", null, 0L,
                args("customer", "银河那边生产环境部署卡住了"));
        assertTrue(out.contains("银河证券"), "别名命中应输出正式客户名，实际：" + out);
        assertTrue(out.contains("release/3.2-hotfix"), "别名命中应输出环境详情，实际：" + out);

        // 英文别名同样命中
        String out2 = environmentTool.execute("tester", null, 0L,
                args("customer", "YH Sec 验证环境连不上"));
        assertTrue(out2.contains("银河证券"), "英文别名应命中，实际：" + out2);
    }

    @Test
    void 不存在的客户返回全部客户名列表() {
        // 确保候选客户存在（不依赖其他用例先执行）
        createFullEnvironment("星河银行", null);
        createFullEnvironment("银河证券", new ArrayList<>(Arrays.asList("银河", "YH Sec")));

        String out = environmentTool.execute("tester", null, 0L,
                args("customer", "不存在客户某某"));
        assertTrue(out.contains("未找到匹配的客户"), "不命中应返回纠错文案，实际：" + out);
        // 已由前两个用例造出的客户都应出现在候选列表里
        assertTrue(out.contains("星河银行"), "候选列表应含已有客户名，实际：" + out);
        assertTrue(out.contains("银河证券"), "候选列表应含已有客户名，实际：" + out);
        assertFalse(out.contains("── "), "不命中时不应输出任何环境块详情，实际：" + out);
    }

    @Test
    void 缺参返回参数错误() {
        String out = environmentTool.execute("tester", null, 0L, args());
        assertTrue(out.contains("customer 不能为空"), "缺 customer 应返回参数提示，实际：" + out);
    }
}
