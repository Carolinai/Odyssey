package org.odyssey.api;

import org.odyssey.store.MenuConfigStore;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 全局菜单配置 REST 接口（菜单全局化：管理员编辑一份，所有用户按此渲染侧栏）：
 * - GET    /api/menus  读取全局菜单；未配置返回 items=null，前端回退内置默认菜单。
 *   读取是全站侧栏的数据源，任何登录角色可访问（PermissionRegistry 中 GET 白名单，
 *   写方法不在此列）；结构为 {items: [...]} 或 {items: null}。
 * - PUT    /api/menus  整体保存（权限点 menus，见 /api/menus 前缀映射）；
 *   请求体 {items: [...]}，两级结构：平铺项 {key?, label, url}、组 {key, label, children: [...]}。
 * - DELETE /api/menus  清除配置，恢复内置默认（权限点 menus）。
 */
@RestController
@RequestMapping("/api/menus")
public class MenuAdminController {

    /** 顶层菜单项数量上限：防止误提交超大结构（正常菜单远小于此） */
    private static final int MAX_TOP_ITEMS = 100;
    /** 组内子项数量上限 */
    private static final int MAX_CHILD_ITEMS = 50;
    /** 名称/地址字段长度上限 */
    private static final int MAX_LABEL_LEN = 50;
    private static final int MAX_URL_LEN = 300;

    private final MenuConfigStore store;

    public MenuAdminController(MenuConfigStore store) {
        this.store = store;
    }

    @GetMapping
    public Map<String, Object> get() {
        return Collections.singletonMap("items", store.load());
    }

    @PutMapping
    public Map<String, Object> update(@RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("items");
        if (!(raw instanceof List)) {
            throw new IllegalArgumentException("items 必须为数组");
        }
        List<Map<String, Object>> items = validate(raw);
        store.save(items);
        return Collections.singletonMap("items", items); // 返回校验后的结果，前端据此刷新
    }

    @DeleteMapping
    public Map<String, Object> reset() {
        store.delete();
        return Collections.singletonMap("items", null);
    }

    /**
     * 菜单结构校验（不重建对象，原样保留 key/visible 等附加字段，仅做必填与长度把关）：
     * 平铺项须有非空 label 与 url；组须有非空 label 与 children 数组（可为空组），
     * 组内子项同平铺项；校验失败抛 IllegalArgumentException（统一映射 400）。
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> validate(Object raw) {
        List<?> list = (List<?>) raw;
        if (list.size() > MAX_TOP_ITEMS) {
            throw new IllegalArgumentException("菜单项数量超出上限（" + MAX_TOP_ITEMS + "）");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map)) {
                throw new IllegalArgumentException("菜单项必须为对象");
            }
            Map<String, Object> item = (Map<String, Object>) o;
            requireLen(str(item.get("label")), MAX_LABEL_LEN, "菜单名称");
            Object children = item.get("children");
            if (children instanceof List) {
                List<?> kids = (List<?>) children;
                if (kids.size() > MAX_CHILD_ITEMS) {
                    throw new IllegalArgumentException("组内子菜单数量超出上限（" + MAX_CHILD_ITEMS + "）");
                }
                for (Object k : kids) {
                    if (!(k instanceof Map)) {
                        throw new IllegalArgumentException("组内子菜单必须为对象");
                    }
                    Map<String, Object> kid = (Map<String, Object>) k;
                    requireLen(str(kid.get("label")), MAX_LABEL_LEN, "子菜单名称");
                    requireLen(str(kid.get("url")), MAX_URL_LEN, "子菜单地址");
                }
            } else {
                requireLen(str(item.get("url")), MAX_URL_LEN, "菜单地址");
                item.remove("children"); // 平铺项不允许带 children（组必须有 children 数组）
            }
            out.add(item);
        }
        return out;
    }

    /** 值转非空字符串；null/空白视为非法（返回 null，由 requireLen 统一报错） */
    private static String str(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : s;
    }

    /** 必填 + 长度校验：缺失/空白/超长均报错 */
    private static void requireLen(String value, int max, String field) {
        if (value == null) {
            throw new IllegalArgumentException(field + "不能为空");
        }
        if (value.length() > max) {
            throw new IllegalArgumentException(field + "长度超出上限（" + max + " 字）");
        }
    }
}
