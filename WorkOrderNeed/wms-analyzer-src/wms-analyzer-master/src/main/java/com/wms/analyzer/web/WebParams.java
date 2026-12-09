package com.wms.analyzer.web;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import com.wms.analyzer.util.TextUtil;

/** 从 {@code Map<String,Object>} 请求体里安全地取字段的小工具，省得每个控制器都写一遍转换。 */
public final class WebParams {

    private WebParams() {
    }

    public static String str(Object body, String key) {
        if (!(body instanceof java.util.Map)) {
            return null;
        }
        Object v = ((java.util.Map<?, ?>) body).get(key);
        return v == null ? null : String.valueOf(v);
    }

    public static String trimmed(Object body, String key) {
        return TextUtil.trimToNull(str(body, key));
    }

    public static Long id(Object body, String key) {
        String s = TextUtil.trimToNull(str(body, key));
        if (s == null) {
            return null;
        }
        try {
            return Long.valueOf(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("参数 " + key + " 不是合法编号: " + s);
        }
    }

    public static Integer integer(Object body, String key) {
        String s = TextUtil.trimToNull(str(body, key));
        if (s == null) {
            return null;
        }
        try {
            return Integer.valueOf(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("参数 " + key + " 不是整数: " + s);
        }
    }

    public static Boolean bool(Object body, String key) {
        if (!(body instanceof java.util.Map)) {
            return null;
        }
        Object v = ((java.util.Map<?, ?>) body).get(key);
        if (v == null) {
            return null;
        }
        if (v instanceof Boolean) {
            return (Boolean) v;
        }
        String s = String.valueOf(v).trim().toLowerCase();
        if ("true".equals(s) || "1".equals(s) || "yes".equals(s) || "on".equals(s)) {
            return Boolean.TRUE;
        }
        if ("false".equals(s) || "0".equals(s) || "no".equals(s) || "off".equals(s)) {
            return Boolean.FALSE;
        }
        return null;
    }

    /** 取 [{1,2,3}] 形态的编号数组。 */
    public static List<Long> longList(Object body, String key) {
        List<Long> out = new ArrayList<Long>();
        if (!(body instanceof java.util.Map)) {
            return out;
        }
        Object v = ((java.util.Map<?, ?>) body).get(key);
        if (v == null) {
            return out;
        }
        if (v instanceof Collection) {
            for (Object o : (Collection<?>) v) {
                if (o != null && TextUtil.trimToNull(String.valueOf(o)) != null) {
                    out.add(Long.valueOf(String.valueOf(o).trim()));
                }
            }
            return out;
        }
        // 也接受 "1,2,3" 这种写法
        for (String part : String.valueOf(v).split(",")) {
            String s = TextUtil.trimToNull(part);
            if (s != null) {
                out.add(Long.valueOf(s));
            }
        }
        return out;
    }
}
