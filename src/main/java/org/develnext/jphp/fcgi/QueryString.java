package org.develnext.jphp.fcgi;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 复刻 PHP 的 parse_str()/$_GET 键解析。
 * 规则不是照抄文档，而是用本机 php 跑 oracle 逐条对齐出来的（/tmp/qs_oracle*.php，
 * 3 轮共 57 个用例），关键几条：
 * <ul>
 *   <li>{@code .} 与空格只在**首个 '[' 之前的顶层名**里替换成 {@code _}；括号内的键原样保留（{@code a[b.c]} -> "b.c"）</li>
 *   <li>括号内容两端空白裁掉，裁完为空即「追加」语义（{@code a[]}、{@code a[ ]}、{@code a[]b} 都是追加）</li>
 *   <li>方括号不闭合时整串退化成一个普通键（{@code a[b} -> {@code a_b}，{@code a[} -> {@code a_}）</li>
 *   <li>顶层名以 '[' 开头则整条丢弃（{@code []=v}、{@code [a]=v} 都得空）</li>
 *   <li>标量与数组冲突时**后写的直接覆盖**（{@code p=1&p[0]=2} -> {"0":"2"}；{@code p[0]=2&p=1} -> "1"）</li>
 *   <li>{@code ]} 之后的杂字符忽略（{@code a[b]c=1} -> {"b":"1"}）</li>
 *   <li>规范十进制整数键（无前置 0、非负）按整型键处理，{@code 01}、{@code -1}、{@code 1.5} 都是字符串键</li>
 *   <li>**键在 NUL 处截断，值保留 NUL**——fpm 实测 {@code nul%00o=v} 得到键 {@code nul}，
 *       而 {@code v=1%002} 的 {@code strlen} 是 3（%00 在值里是真字节）</li>
 *   <li>顶层名的**前导空格被删除**（{@code "  k2"} → {@code k2}），其余空格和 {@code .} 才换算子线；
 *       全是空格的键截完为空 → 整条丢弃</li>
 *   <li>没有 {@code =} 的 token 仍进结果，值是空串（{@code k2} → {@code ""}），
 *       但 {@code [x]=1} 和 {@code =nv}（键为空）整条丢弃</li>
 * </ul>
 * 结构统一用 LinkedHashMap 表达（值要么是 String 要么是 Map），
 * 因为 PHP 数组本质是有序哈希表，"列表"只是键恰好 0..n-1 的情形——
 * 这样 {@code a[]=1&b=2&a[]=3} 这类交错顺序也能自然对上。
 */
public final class QueryString {

    private QueryString() {
    }

    public static Map<String, Object> parse(String raw) {
        Map<String, Object> root = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) {
            return root;
        }
        for (String token : raw.split("&")) {
            if (token.isEmpty()) {
                continue;
            }
            int eq = token.indexOf('=');
            String key = eq < 0 ? token : token.substring(0, eq);
            String val = eq < 0 ? "" : token.substring(eq + 1);
            key = urldecode(key);
            val = urldecode(val);
            int nul = key.indexOf('\0');       // 实测：键在 NUL 处截断（nul%00o → "nul"），值保留 NUL（v=1%002 是 3 字节）
            if (nul >= 0) {
                key = key.substring(0, nul);
            }
            register(root, key, val);
        }
        return root;
    }

    /** 把一个（可能带方括号的）键写进容器。 */
    private static void register(Map<String, Object> root, String rawKey, String value) {
        if (rawKey.isEmpty()) {
            return;                            // 键为空整条丢弃
        }
        int br = rawKey.indexOf('[');

        if (br < 0) {                          // 无括号：普通赋值
            String k = mangleTopName(rawKey);
            if (!k.isEmpty()) {
                root.put(k, value);
            }
            return;
        }

        String top = mangleTopName(rawKey.substring(0, br));
        if (top.isEmpty()) {
            return;                            // "[]=v" / "[a]=v"
        }

        java.util.List<String> segs = new java.util.ArrayList<>(2);
        int p = br;
        boolean unterminated = false;
        while (p < rawKey.length()) {
            int rb = rawKey.indexOf(']', p + 1);
            if (rb < 0) {
                unterminated = true;
                break;
            }
            segs.add(rawKey.substring(p + 1, rb).trim());
            int nb = rawKey.indexOf('[', rb + 1);   // ']' 与下一个 '[' 之间的杂字符忽略
            if (nb < 0) {
                break;
            }
            p = nb;
        }
        if (unterminated) {                    // 方括号不闭合 -> 退化成普通键
            String k = mangleTopName(rawKey);
            if (!k.isEmpty()) {
                root.put(k, value);
            }
            return;
        }

        Map<String, Object> cur = childMap(root, top);
        for (int i = 0; i < segs.size(); i++) {
            String seg = segs.get(i);
            boolean last = i == segs.size() - 1;
            if (seg.isEmpty()) {               // 追加语义
                String nextKey = String.valueOf(nextAppendIndex(cur));
                if (last) {
                    cur.put(nextKey, value);
                } else {
                    cur = childMap(cur, nextKey);
                }
            } else if (last) {
                cur.put(seg, value);
            } else {
                cur = childMap(cur, seg);
            }
        }
    }

    /** 取/建子容器；已有值不是 Map（标量或不存在）时按 PHP 语义直接换成新数组。 */
    private static Map<String, Object> childMap(Map<String, Object> parent, String key) {
        Object have = parent.get(key);
        if (have instanceof Map) {
            return (Map<String, Object>) have;
        }
        Map<String, Object> created = new LinkedHashMap<>();
        parent.put(key, created);              // 标量被数组覆盖，与 parse_str 一致
        return created;
    }

    /** 数组追加用的下一个整数键 = 现有最大非负整数键 + 1。 */
    private static long nextAppendIndex(Map<String, Object> m) {
        long max = -1;
        for (String k : m.keySet()) {
            Long v = canonicalInt(k);
            if (v != null && v >= 0 && v > max) {
                max = v;
            }
        }
        return max + 1;
    }

    /** PHP 的规范整数键：可选符号? 不，实测 -1 与 01 都是字符串键，所以只接受无符号无前置 0。 */
    private static Long canonicalInt(String k) {
        if (k.isEmpty()) {
            return null;
        }
        if (k.length() > 1 && k.charAt(0) == '0') {
            return null;
        }
        if (k.charAt(0) == '-') {
            return null;
        }
        long v = 0;
        for (int i = 0; i < k.length(); i++) {
            char c = k.charAt(i);
            if (c < '0' || c > '9') {
                return null;
            }
            v = v * 10 + (c - '0');
            if (v > Integer.MAX_VALUE) {
                return null;
            }
        }
        return v;
    }

    /**
     * 顶层名：{@code '.'} 与空格替换为 {@code '_'}（括号内的键不做此处理）。
     *
     * <p>**前导空格是删掉而不是换掉**——fpm 实测 {@code "  k2"} → {@code k2}、纯空格键整条丢弃；
     * 前导点仍然换算子线（{@code "._x"} → {@code "__x"}、{@code "..k"} → {@code "__k"}），
     * 前导下划线原样保留（{@code "__auto"}）。
     */
    private static String mangleTopName(String name) {
        int start = 0;
        while (start < name.length() && name.charAt(start) == ' ') {
            start++;
        }
        StringBuilder sb = new StringBuilder(name.length() - start);
        for (int i = start; i < name.length(); i++) {
            char c = name.charAt(i);
            sb.append(c == '.' || c == ' ' ? '_' : c);
        }
        return sb.toString();
    }

    /**
     * %XX 解码（非法的 % 原样保留），'+' 视为空格。
     * 必须按**字节**扫，否则已经解码成代理对的中文会被逐 char 重新编码而损坏。
     */
    public static String urldecode(String s) {
        if (s.indexOf('%') < 0 && s.indexOf('+') < 0) {
            return s;
        }
        byte[] in = s.getBytes(StandardCharsets.UTF_8);
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(in.length);
        for (int i = 0; i < in.length; i++) {
            byte b = in[i];
            if (b == '+') {
                bo.write(' ');
            } else if (b == '%' && i + 2 < in.length) {
                int hi = Character.digit((char) in[i + 1], 16);
                int lo = Character.digit((char) in[i + 2], 16);
                if (hi >= 0 && lo >= 0) {
                    bo.write((hi << 4) | lo);
                    i += 2;
                } else {
                    bo.write('%');
                }
            } else {
                bo.write(b);
            }
        }
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }
}
