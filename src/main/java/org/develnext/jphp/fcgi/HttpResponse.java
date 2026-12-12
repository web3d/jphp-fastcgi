package org.develnext.jphp.fcgi;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 脚本侧 {@code header()} 攒出来的响应，最终以一段 CGI 流（头与体同流）发出。
 *
 * <p>头按<b>原始整行</b>存，不按 name/value 拆。理由是实测出来的两条反直觉行为：
 * <ul>
 *   <li>{@code header("403 Forbidden")}（无冒号）在 PHP 里不是错误，也不改状态码，
 *       而是<b>原样</b>当成一行发出去（nocolon.php：流里有 {@code 403 Forbidden\r\n}，状态仍 200）；</li>
 *   <li>{@code header("Status: 404 Not Found")} 由脚本决定位置，发在 X-Powered-By 之后
 *       （statushdr.php），并且<b>不会</b>再被宿主补一条合成状态行。</li>
 * </ul>
 * 拆成 name/value 的模型表达不了第一条，所以保留整行、需要时才现算名字。
 */
public final class HttpResponse {

    public static final int STATUS_DEFAULT = 200;

    /** {@code X-Powered-By} 由 SAPI 注入，脚本可用 {@code header_remove} 摘掉。 */
    public static final String POWERED_BY = "X-Powered-By";
    /** 实测 php-fpm 的默认 Content-Type，注意是小写 t——脚本自己写时是大写 T（ctype.php）。 */
    public static final String DEFAULT_CONTENT_TYPE = "Content-type: text/html; charset=UTF-8";

    /** 一条头，存原始行；name 在无冒号时为 null。 */
    public static final class Header {
        public final String raw;
        public final String name;

        Header(String raw, String name) {
            this.raw = raw;
            this.name = name;
        }

        boolean sameName(String other) {
            return name != null && name.equalsIgnoreCase(other);
        }
    }

    public final List<Header> headers = new ArrayList<>(8);
    public int status = STATUS_DEFAULT;
    /**
     * 脚本用 {@code header("HTTP/1.1 418 Teapot")} 之类的状态行自定义过短语时为 {@code "418 Teapot"}。
     * 实测：httpver.php 发出的是 {@code Status: 418 Teapot}（保留脚本写的短语），
     * 而 {@code http_response_code(418)} 只发 {@code Status: 418}——两条路径不能混为一谈。
     */
    public String statusLine;

    /** 宿主注入的 X-Powered-By 值；null 表示本响应不发这个头（闸门外的常规路径由 Main 填）。 */
    public String poweredBy;
    private boolean poweredBySuppressed;

    public byte[] body = new byte[0];
    /**
     * FCGI_STDERR 帧的内容。<b>只有闸门拒绝时非空</b>——实测 php://stderr 与 PHP warning
     * 都不会产生 STDERR 帧（mixed.php、fatal.php 全程零条 STDERR 记录），
     * 它们属于宿主日志，不属于 CGI 流。
     */
    public byte[] stderr = new byte[0];
    /**
     * 本请求产生的 PHP 诊断（warning / notice / fatal / 脚本写的 php://stderr），
     * 由连接层在响应发完后整块打到 JVM stderr。与 {@link #stderr} 分开是实测要求：
     * fpm 把这些写进 pool 的 error_log，而不是回给 Web 服务器。
     */
    public byte[] log = new byte[0];

    /**
     * 闸门响应用它：一段<b>已经拼好的 CGI 流</b>，非空时 {@link #toCgiStream()} 直接返回原字节，
     * 不再由宿主重新组装，以保证与 php-fpm 逐字节一致。
     */
    public byte[] rawCgiStream;

    public boolean isRaw() {
        return rawCgiStream != null;
    }

    /**
     * 对齐 PHP {@code header()} 的替换语义：{@code replace=true}（默认）时同名只留最后一条。
     * 实测 Set-Cookie 也一样被替换（dup.php 两条 Set-Cookie 只剩 b=2），别按"cookie 可累积"想当然。
     */
    public void header(String line, boolean replace) {
        if (line == null) {
            return;
        }
        String raw = line.trim();
        if (raw.isEmpty()) {
            return;
        }
        int colon = raw.indexOf(':');
        String name = colon < 0 ? null : raw.substring(0, colon).trim();
        if (name != null && name.isEmpty()) {
            // ":value" 这种畸形行照 PHP 原样发，只是不参与任何名字匹配
            name = null;
        }

        if (name != null && "status".equalsIgnoreCase(name)) {
            // 记录状态但保留整行：实测这条就是最终发出去的那一行，位置在脚本写入处
            setStatusFromValue(raw.substring(colon + 1));
            if (replace) {
                removeByName(name);
            }
            headers.add(new Header(raw, name));
            return;
        }
        if (name != null && POWERED_BY.equalsIgnoreCase(name)) {
            // 脚本自己写了 X-Powered-By，就不再由宿主注入（否则同名两行）
            poweredBySuppressed = true;
            if (replace) {
                removeByName(name);
            }
            headers.add(new Header(raw, name));
            return;
        }
        if (name != null && replace) {
            removeByName(name);
        }
        headers.add(new Header(raw, name));
        // CGI/1.1：Location/URI 存在且状态仍是默认 200 时隐式 302（实测 hdrexit.php 出 Status: 302 Found）
        if (status == STATUS_DEFAULT && statusLine == null
                && ("location".equalsIgnoreCase(name) || "uri".equalsIgnoreCase(name))) {
            status = 302;
        }
    }

    private void removeByName(String name) {
        headers.removeIf(h -> h.sameName(name));
    }

    /** 解析 "404 Not Found" / "302" / "HTTP/1.1 418 Teapot"，并把短语记进 {@link #statusLine}。 */
    public void setStatusFromValue(String value) {
        String v = value == null ? "" : value.trim();
        if (v.startsWith("HTTP/")) {
            String[] parts = v.split("\\s+", 3);
            if (parts.length >= 2) {
                v = v.substring(parts[0].length()).trim();
            }
        }
        int code = 0;
        int i = 0;
        while (i < v.length() && v.charAt(i) >= '0' && v.charAt(i) <= '9') {
            code = code * 10 + (v.charAt(i) - '0');
            i++;
        }
        if (code < 100 || code > 599) {
            return;                            // 越界就当没这句（PHP 也不改状态）
        }
        status = code;
        String rest = v.substring(i).trim();
        // 空短语不置 statusLine：http_response_code 路径要靠"无自定义短语"回落短语表
        statusLine = rest.isEmpty() ? null : rest;
    }

    /** {@code http_response_code(int)}：只改码，自定义短语作废（实测 418 走的是裸数字）。 */
    public void setStatus(int code) {
        if (code >= 100 && code <= 599) {
            status = code;
            statusLine = null;
        }
    }

    /** header_remove(name)：删全部同名；name 为 null 时清全部头（状态码本身保留）。 */
    public void headerRemove(String name) {
        if (name == null) {
            headers.clear();
            return;
        }
        removeByName(name);
        if (POWERED_BY.equalsIgnoreCase(name)) {
            // 实测 rmpower.php：header_remove("X-Powered-By") 后这一行彻底消失
            poweredBySuppressed = true;
        }
    }

    /**
     * 组装 CGI 流。行的次序按实测：{@code Status}（合成时）→ X-Powered-By → 脚本头（原序）
     * → 默认 Content-type → 空行 → 体。
     */
    public byte[] toCgiStream() {
        if (rawCgiStream != null) {
            return rawCgiStream;               // 闸门响应已是 fpm 同字节流，原样发出
        }
        StringBuilder sb = new StringBuilder(128 + body.length);
        boolean hasExplicitStatus = false;
        for (Header h : headers) {
            if (h.sameName("status")) {
                hasExplicitStatus = true;
                break;
            }
        }
        // 实测：状态 200 时永不发 Status 行，哪怕脚本显式 http_response_code(200)（code200.php）
        if (status != STATUS_DEFAULT && !hasExplicitStatus) {
            sb.append("Status: ");
            if (statusLine != null) {
                sb.append(statusLine);
            } else {
                sb.append(status);
                String phrase = HttpStatus.phrase(status);
                if (phrase != null) {
                    sb.append(' ').append(phrase);
                }
            }
            sb.append("\r\n");
        }
        boolean hasContentType = false;
        if (poweredBy != null && !poweredBySuppressed) {
            sb.append(POWERED_BY).append(": ").append(poweredBy).append("\r\n");
        }
        for (Header h : headers) {
            if (h.name != null && "content-type".equalsIgnoreCase(h.name)) {
                hasContentType = true;
            }
            sb.append(h.raw).append("\r\n");
        }
        if (!hasContentType) {
            sb.append(DEFAULT_CONTENT_TYPE).append("\r\n");
        }
        sb.append("\r\n");
        byte[] head = sb.toString().getBytes(StandardCharsets.UTF_8);
        byte[] all = new byte[head.length + body.length];
        System.arraycopy(head, 0, all, 0, head.length);
        System.arraycopy(body, 0, all, head.length, body.length);
        return all;
    }
}
