package org.odyssey.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 项目组存储测试（智能支持优化轮 Task 2）：
 * 建组/重名拦截/加成员/同组成员唯一/优先接收人唯一（setPriority 挤旧）/移除成员/改组名/删组级联。
 * 全量上下文加载（@SpringBootTest），两表 DDL 由 ProjectGroupStore 启动时幂等自建。
 */
@SpringBootTest
class ProjectGroupStoreTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("odyssey.data-dir", () -> tempDir.toString());
    }

    @Autowired
    private ProjectGroupStore groupStore;

    /** 找成员列表中指定账号的行 */
    private Map<String, Object> findMember(List<Map<String, Object>> members, String user) {
        for (Map<String, Object> m : members) {
            if (user.equals(m.get("user"))) {
                return m;
            }
        }
        return null;
    }

    @Test
    void 建组与重名拦截() {
        long id = groupStore.createGroup("采集服务支持组", "tester");
        assertTrue(id > 0, "建组返回自增 id");

        // findGroupByName 定位；created_by 落库
        Map<String, Object> group = groupStore.findGroupByName("采集服务支持组");
        assertNotNull(group, "按名称可定位到新建组");
        assertEquals(id, ((Number) group.get("id")).longValue());
        assertEquals("tester", group.get("created_by"));
        assertNotNull(group.get("created_at"));

        // 重名建组抛 IAE（全局处理器转 400）
        assertThrows(IllegalArgumentException.class, () -> groupStore.createGroup("采集服务支持组", "tester"),
                "重名建组应被拦截");

        // 名称前后空白归一后同样拦重名
        assertThrows(IllegalArgumentException.class, () -> groupStore.createGroup(" 采集服务支持组 ", "tester"),
                "空白归一后的重名建组应被拦截");

        // 空名/超长名拒绝
        assertThrows(IllegalArgumentException.class, () -> groupStore.createGroup("   ", "tester"),
                "空白组名应被拦截");
        assertThrows(IllegalArgumentException.class,
                () -> groupStore.createGroup("名称超长xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx", "tester"),
                "超过 50 字的组名应被拦截");

        // 不存在的组返回 null
        assertNull(groupStore.findGroupByName("不存在的组XYZ"));
    }

    @Test
    void 加成员与同组成员唯一() {
        long id = groupStore.createGroup("成员唯一组", "tester");
        groupStore.addMember(id, "zhang", false);
        groupStore.addMember(id, "li", false);

        List<Map<String, Object>> members = groupStore.getMembers(id);
        assertEquals(2, members.size(), "两成员均在组内");
        assertEquals(0, ((Number) findMember(members, "zhang").get("isPriority")).intValue(),
                "默认非优先接收人");

        // 同组重复添加同一账号 → IAE（库内 (group_id, user) 唯一索引兜底）
        assertThrows(IllegalArgumentException.class, () -> groupStore.addMember(id, "zhang", false),
                "同组重复成员应被拦截");

        // 账号空白拒绝；组不存在拒绝
        assertThrows(IllegalArgumentException.class, () -> groupStore.addMember(id, "  ", false),
                "空白账号应被拦截");
        assertThrows(IllegalArgumentException.class, () -> groupStore.addMember(-1, "zhang", false),
                "不存在的组添加成员应被拦截");

        // 前后空白账号归一后入组
        long id2 = groupStore.createGroup("空白归一组", "tester");
        groupStore.addMember(id2, " wang ", false);
        assertNotNull(findMember(groupStore.getMembers(id2), "wang"), "账号应去首尾空白后入库");
    }

    @Test
    void 优先接收人同组唯一_setPriority挤旧() {
        long id = groupStore.createGroup("优先人唯一组", "tester");
        groupStore.addMember(id, "a", true);   // a 以优先身份入组
        groupStore.addMember(id, "b", false);

        assertEquals(1, ((Number) findMember(groupStore.getMembers(id), "a").get("isPriority")).intValue(),
                "以优先身份入组即成为优先接收人");

        // 新成员 c 以优先身份入组 → a 被挤成 0（同组 is_priority=1 至多一人）
        groupStore.addMember(id, "c", true);
        assertEquals(0, ((Number) findMember(groupStore.getMembers(id), "a").get("isPriority")).intValue(),
                "旧优先接收人应被新优先成员挤成普通成员");
        assertEquals(1, ((Number) findMember(groupStore.getMembers(id), "c").get("isPriority")).intValue());

        // 已存在成员重复添加 → IAE（优先身份也不例外，改优先应走 setPriority）
        assertThrows(IllegalArgumentException.class, () -> groupStore.addMember(id, "c", true),
                "已存在成员重复添加（含优先身份）应被拦截");

        // setPriority 把已有成员 b 设为优先 → c 被挤掉
        groupStore.setPriority(id, "b");
        List<Map<String, Object>> members = groupStore.getMembers(id);
        assertEquals(1, ((Number) findMember(members, "b").get("isPriority")).intValue());
        assertEquals(0, ((Number) findMember(members, "c").get("isPriority")).intValue());
        // 全组仅一人 isPriority=1
        long priorityCount = members.stream()
                .filter(m -> ((Number) m.get("isPriority")).intValue() == 1).count();
        assertEquals(1, priorityCount, "同组 isPriority=1 应至多一人");

        // setPriority 指定不存在的成员 → IAE（仅对已存在成员生效）
        assertThrows(IllegalArgumentException.class, () -> groupStore.setPriority(id, "不存在的成员"),
                "setPriority 指定不存在的成员应被拦截");

        // 移除优先人后组内无优先人（转派端点负责 400 提示，本层允许无优先人状态存在）
        groupStore.removeMember(id, "b");
        long count = groupStore.getMembers(id).stream()
                .filter(m -> ((Number) m.get("isPriority")).intValue() == 1).count();
        assertEquals(0, count, "优先人被移除后允许组内无优先接收人");
    }

    @Test
    void 移除成员与改组名() {
        long id = groupStore.createGroup("移除与改组名", "tester");
        groupStore.addMember(id, "zhang", false);
        groupStore.addMember(id, "li", false);

        // 移除后成员消失；重复移除 → IAE
        groupStore.removeMember(id, "zhang");
        assertNull(findMember(groupStore.getMembers(id), "zhang"), "移除后成员不再在组内");
        assertThrows(IllegalArgumentException.class, () -> groupStore.removeMember(id, "zhang"),
                "重复移除不存在的成员应被拦截");

        // 改名生效
        groupStore.updateGroupName(id, "改后的组名");
        assertEquals("改后的组名", groupStore.findGroupByName("改后的组名").get("name"));
        assertNull(groupStore.findGroupByName("移除与改组名"), "旧名不再可定位");

        // 改成与其他组重名 → IAE
        long other = groupStore.createGroup("别的组", "tester");
        assertThrows(IllegalArgumentException.class, () -> groupStore.updateGroupName(other, "改后的组名"),
                "改成其他组重名应被拦截");

        // 改成自身当前名（幂等）不报错
        groupStore.updateGroupName(id, "改后的组名");

        // 组不存在改名 → IAE；空白/超长 → IAE
        assertThrows(IllegalArgumentException.class, () -> groupStore.updateGroupName(-1, "任意名"),
                "不存在的组改名应被拦截");
        assertThrows(IllegalArgumentException.class, () -> groupStore.updateGroupName(id, "  "),
                "空白组名应被拦截");
    }

    @Test
    void 删组级联成员() {
        long id = groupStore.createGroup("待删组", "tester");
        groupStore.addMember(id, "zhang", true);
        groupStore.addMember(id, "li", false);
        assertEquals(2, groupStore.getMembers(id).size(), "删除前组内两成员");

        groupStore.deleteGroup(id);

        // 组与成员一并消失
        assertNull(groupStore.findGroupByName("待删组"), "删组后按名称不可再定位");
        assertNull(groupStore.getGroup(id), "删组后按 id 不可再定位");
        assertTrue(groupStore.getMembers(id).isEmpty(), "成员随组级联删除");

        // listGroups 含成员嵌套且只含现存组
        long kept = groupStore.createGroup("留存组", "tester");
        groupStore.addMember(kept, "wang", true);
        List<Map<String, Object>> groups = groupStore.listGroups();
        boolean found = false;
        for (Map<String, Object> g : groups) {
            if (((Number) g.get("id")).longValue() == kept) {
                found = true;
                assertNotNull(g.get("members"), "listGroups 每组应嵌 members");
                assertEquals(1, ((List<?>) g.get("members")).size(), "嵌套成员数正确");
            }
        }
        assertTrue(found, "listGroups 应含留存组");
    }
}
