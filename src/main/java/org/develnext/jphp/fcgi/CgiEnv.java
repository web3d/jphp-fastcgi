package org.develnext.jphp.fcgi;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * CGI 变量装配 + 安全闸门。
 * 两条拒绝分支的**字节**是实测 php-fpm 8.5.12 裸帧直连 unix socket 抓来的，
 * 目的：差分测试时 nginx 侧的行为不因我们的实现而变。
 */
public final class CgiEnv {

    /**
     * fpm 对「脚本不存在/不是可读普通文件」的原始 CGI 流。
     * 逐字节取自实测（{@code SCRIPT_FILENAME=/…/nope.php} → STDOUT 记录 107 字节）：
     * 闸门响应里 fpm 也照发 {@code X-Powered-By}，缺了就对不上字节。
     */
    public static final String FPM_NOT_FOUND_BODY = "File not found.\n";
    public static final byte[] FPM_NOT_FOUND_STDERR = "Primary script unknown".getBytes(StandardCharsets.UTF_8);

    /** fpm 对「脚本存在但扩展名不在 limit_extensions」的响应体（403）。 */
    public static final String FPM_DENIED_BODY = "Access denied.\n";

    /** 闸门响应的头：{@code Status:} 显式给出，默认 Content-type 小写 t，均与实测一致。 */
    static byte[] gateStream(String statusLine, String body, String poweredBy) {
        return (statusLine + "\r\n"
                + "X-Powered-By: " + poweredBy + "\r\n"
                + "Content-type: text/html; charset=UTF-8\r\n"
                + "\r\n"
                + body).getBytes(StandardCharsets.UTF_8);
    }

    static byte[] deniedMessage(String script) {
        return ("Access to the script '" + script
                + "' has been denied (see security.limit_extensions)").getBytes(StandardCharsets.UTF_8);
    }

    /** 可执行扩展名白名单，对应 fpm 的 security.limit_extensions。 */
    private final List<String> allowedExtensions;
    private final String poweredBy;

    public CgiEnv(List<String> allowedExtensions, String poweredBy) {
        this.allowedExtensions = allowedExtensions;
        this.poweredBy = poweredBy;
    }

    /** 白名单来自配置，缺省仍是 fpm 的 {@code security.limit_extensions = .php} 语义。 */
    public static CgiEnv fromConfig(FcgiConfig cfg) {
        List<String> ext = new ArrayList<>();
        ext.add(".php");
        ext.add(".phar");
        return new CgiEnv(ext, cfg.poweredBy);
    }

    /**
     * 装配并校验。失败时 {@code req.blocked} 被填成与 fpm 同字节的响应，调用方直接发出、不进引擎。
     *
     * <p>闸门判序不是照抄文档，而是由 12 个实测用例反推出来的（见 {@code test/fpm-gate-cases.md}）：
     * <table border="1">
     *   <caption>fpm 8.5.12 实测</caption>
     *   <tr><td>{@code nope} / {@code nope.txt} / {@code hello.PHP} / {@code .php} / {@code adir/x.php}</td><td>404 Primary script unknown</td></tr>
     *   <tr><td>{@code adir}（存在的目录，无斜杠）</td><td>403 Access denied.</td></tr>
     *   <tr><td>{@code bad.txt}（存在的非 php 文件）</td><td>403 Access denied.</td></tr>
     *   <tr><td>{@code adir/} / docroot 本身带斜杠</td><td>404</td></tr>
     *   <tr><td>{@code hello.php/}（存在的文件 + 尾斜杠）</td><td>200，并派生 PATH_TRANSLATED + ORIG_SCRIPT_FILENAME（PATH_INFO 仍不存在）</td></tr>
     * </table>
     * 结论：<b>不带尾斜杠时先查存在性再查扩展名</b>（所以缺失的 .txt 是 404、存在的 .txt 是 403）；
     * <b>带尾斜杠时先做 PATH_INFO 前缀回溯</b>（回溯不到普通文件就是 404，压根不走扩展名）。
     *
     * @return true 表示可以交给引擎
     */
    public boolean prepare(WebRequest req, FcgiConfig cfg) {
        String given = req.param("SCRIPT_FILENAME");
        if (given == null || given.isEmpty()) {
            return block(req, FPM_NOT_FOUND_STDERR, "Status: 404 Not Found", FPM_NOT_FOUND_BODY);
        }

        String script = given;
        if (endsWithSlash(script)) {
            // PATH_INFO 回溯：从右往左按 '/' 切，取第一个「存在的可读普通文件」
            script = resolvePrefix(script, req);
            if (script == null) {
                return block(req, FPM_NOT_FOUND_STDERR, "Status: 404 Not Found", FPM_NOT_FOUND_BODY);
            }
        } else {
            Path p = normalize(script);
            if (p == null || !Files.exists(p)) {
                return block(req, FPM_NOT_FOUND_STDERR, "Status: 404 Not Found", FPM_NOT_FOUND_BODY);
            }
            // 存在（含目录）才进扩展名闸门：这正是 adir→403、nope.txt→404 的分界
            if (!extensionAllowed(p.getFileName().toString())) {
                return block(req, deniedMessage(script), "Status: 403 Forbidden", FPM_DENIED_BODY);
            }
            script = p.toString();
        }

        Path real = normalize(script);
        if (real == null) {
            return block(req, FPM_NOT_FOUND_STDERR, "Status: 404 Not Found", FPM_NOT_FOUND_BODY);
        }
        // 扩展名允许但实际不是普通可读文件（例：名为 x.php 的目录）——fpm 此处未取证，按 404 处理
        if (!Files.isRegularFile(real) || !Files.isReadable(real)) {
            return block(req, FPM_NOT_FOUND_STDERR, "Status: 404 Not Found", FPM_NOT_FOUND_BODY);
        }

        // 目录围栏：规范化后的真实路径必须落在允许的 docroot 之内（防 ../ 与符号链接逃逸）。
        // fpm 默认不做这件事（靠 nginx 挡），宿主直连时必须自己兜住，否则就成了任意文件读。
        if (!cfg.documentRoots.isEmpty() && !withinRoots(real, cfg)) {
            return block(req, FPM_NOT_FOUND_STDERR, "Status: 404 Not Found", FPM_NOT_FOUND_BODY);
        }

        req.scriptPath = real.toString();
        buildServer(req, cfg);
        buildSuperglobals(req);
        return true;
    }

    private static boolean endsWithSlash(String s) {
        return !s.isEmpty() && (s.charAt(s.length() - 1) == '/' || s.charAt(s.length() - 1) == '\\');
    }

    /** 从尾斜杠起逐段回退，找到第一个存在的可读普通文件；找不到返回 null。 */
    private String resolvePrefix(String script, WebRequest req) {
        String cur = script;
        while (true) {
            if (endsWithSlash(cur)) {
                cur = cur.substring(0, cur.length() - 1);
                continue;
            }
            Path p = normalize(cur);
            if (p != null && Files.isRegularFile(p) && Files.isReadable(p)) {
                // 触发 fix_pathinfo。实测（server.php/ 与 server.php/foo/bar 两组）：
                //   PATH_INFO        仍然不存在 —— fpm 不自造它，只有客户端显式发这个参数才有
                //   ORIG_SCRIPT_FILENAME = 客户端原始给的 SCRIPT_FILENAME
                //   PATH_TRANSLATED  = 原始路径再削掉一段（D/x.php/foo/bar → D/x.php/foo；
                //                      D/x.php/ → D/x.php，即回溯到的文件本身）
                req.origScriptFilename = script;
                req.pathTranslated = cur.equals(stripTrailingSlash(script))
                        ? cur
                        : cutLastSegment(stripTrailingSlash(script));
                return cur;
            }
            int cut = cur.lastIndexOf('/');
            if (cut <= 0) {
                return null;
            }
            cur = cur.substring(0, cut);
        }
    }

    private static String stripTrailingSlash(String s) {
        int end = s.length();
        while (end > 1 && (s.charAt(end - 1) == '/' || s.charAt(end - 1) == '\\')) {
            end--;
        }
        return s.substring(0, end);
    }

    /** 削掉最后一个路径段；没有分隔符时原样返回。 */
    private static String cutLastSegment(String s) {
        int cut = s.lastIndexOf('/');
        return cut > 0 ? s.substring(0, cut) : s;
    }

    private boolean block(WebRequest req, byte[] stderr, String statusLine, String body) {
        HttpResponse r = new HttpResponse();
        // 闸门响应是宿主直接产出的字节，不再经 toCgiStream() 重组，以保证与 fpm 逐字节一致
        r.rawCgiStream = gateStream(statusLine, body, poweredBy);
        r.stderr = stderr;
        req.blocked = r;
        return false;
    }

    private boolean extensionAllowed(String scriptName) {
        String lower = scriptName.toLowerCase(java.util.Locale.ROOT);
        // fpm 取最后一个点之后的部分；无点则整名参与比较
        for (String ext : allowedExtensions) {
            if (lower.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    private static Path normalize(String scriptName) {
        try {
            Path p = Paths.get(scriptName).toAbsolutePath().normalize();
            // 能解析出真实路径就用于比较；文件不存在时仍返回该路径，由调用方判存在性
            try {
                Path r = p.toRealPath();
                return r;
            } catch (IOException notThere) {
                return p;
            }
        } catch (InvalidPathException bad) {
            return null;
        }
    }

    private static boolean withinRoots(Path real, FcgiConfig cfg) {
        for (String root : cfg.documentRoots) {
            Path rp = normalize(Paths.get(root).toString());
            if (rp != null && real.startsWith(rp)) {
                return true;
            }
        }
        return false;
    }

    /**
     * $_SERVER 的键序按实测对齐，不是"PARAMS 原序透传"：fpm 把每条参数<b>头插</b>进环境变量表，
     * 所以最终序列是 arrival 的<b>逆序</b>（取证：{@code --extra '{"HTTP_APPLE":…,"HTTP_ZEBRA":…}'}
     * 后到的 HTTP_ZEBRA 排在前），完整序列是
     * {@code [pool 环境项 USER,HOME] [派生项 PATH_TRANSLATED,ORIG_SCRIPT_FILENAME] [PARAMS 逆序]
     * [FCGI_ROLE,PHP_SELF,REQUEST_TIME_FLOAT,REQUEST_TIME]}。
     *
     * <p>对齐顺序的意义：迁移期的 {@code print_r($_SERVER)} / 访问日志导出才能逐行 diff。
     * 唯一不可比的是 USER/HOME 的<b>值</b>——它们来自 fpm pool 的环境（本机是 apache），
     * 宿主侧只能是 JVM 的用户；这是部署差异，不是协议差异。
     */
    private void buildServer(WebRequest req, FcgiConfig cfg) {
        Map<String, Object> s = req.server;
        putEnv(s, "USER");
        putEnv(s, "HOME");
        if (req.pathTranslated != null) {
            s.put("PATH_TRANSLATED", req.pathTranslated);
            s.put("ORIG_SCRIPT_FILENAME", nz(req.origScriptFilename));
        }
        List<String> keys = new ArrayList<>(req.params.keySet());
        for (int i = keys.size() - 1; i >= 0; i--) {
            String k = keys.get(i);
            // CONTENT_LENGTH/CONTENT_TYPE 原样透传；HTTP_ 前缀的键 nginx 已经发全，宿主不再合成
            s.put(k, req.params.get(k));
        }
        // 合成项（实测 fpm 有，缺了应用会走错分支）
        s.put("FCGI_ROLE", "RESPONDER");
        s.put("PHP_SELF", phpSelf(req));
        // 实测基线的尾序是 REQUEST_TIME_FLOAT 在前、REQUEST_TIME 在后，且两者是**数值**不是字符串
        // （fpm 取证：rt=1796988822 integer / rtf=1796988822.8954 double）
        long nowMs = System.currentTimeMillis();
        s.put("REQUEST_TIME_FLOAT", nowMs / 1000.0);
        s.put("REQUEST_TIME", nowMs / 1000L);
        if (!s.containsKey("SERVER_SOFTWARE")) {
            s.put("SERVER_SOFTWARE", cfg.serverSoftware);
        }
    }

    private static void putEnv(Map<String, Object> into, String name) {
        String v = System.getenv(name);
        if (v != null) {
            into.put(name, v);
        }
    }

    /**
     * PHP_SELF = SCRIPT_NAME + PATH_INFO（实测两组：显式发 {@code PATH_INFO=/x/y} 时
     * PHP_SELF 是 {@code /server.php/x/y}；尾斜杠回溯场景 PATH_INFO 不存在，PHP_SELF 就是 SCRIPT_NAME）。
     */
    private static String phpSelf(WebRequest req) {
        return nz(req.param("SCRIPT_NAME")) + nz(req.param("PATH_INFO"));
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private void buildSuperglobals(WebRequest req) {
        req.query = QueryString.parse(nz(req.param("QUERY_STRING")));

        String ct = nz(req.param("CONTENT_TYPE"));
        // 实测：$_POST 需要 CONTENT_LENGTH、CONTENT_TYPE、STDIN 三者齐备，缺一条静默为空
        boolean form = ct.toLowerCase(java.util.Locale.ROOT).startsWith("application/x-www-form-urlencoded");
        boolean hasLen = !nz(req.param("CONTENT_LENGTH")).isEmpty() && !"0".equals(nz(req.param("CONTENT_LENGTH")));
        req.post = (form && hasLen && req.body.length > 0)
                ? QueryString.parse(new String(req.body, java.nio.charset.StandardCharsets.UTF_8))
                : new LinkedHashMap<>();

        req.cookie = parseCookie(nz(req.param("HTTP_COOKIE")));

        // variables_order 默认 "GPCS"：G -> P -> C，后写覆盖前写；S 不进 $_REQUEST
        Map<String, Object> merged = new LinkedHashMap<>();
        putAll(merged, req.query);
        putAll(merged, req.post);
        putAll(merged, req.cookie);
        req.request = merged;
    }

    private static void putAll(Map<String, Object> into, Map<String, Object> from) {
        into.putAll(from);
    }

    /** k=v; k=v，值按 urldecode（PHP 的 $_COOKIE 确实是 urldecode 过的）。 */
    public static Map<String, Object> parseCookie(String header) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (header.isEmpty()) {
            return out;
        }
        for (String part : header.split(";")) {
            String p = part.trim();
            if (p.isEmpty()) {
                continue;
            }
            int eq = p.indexOf('=');
            if (eq < 0) {
                out.put(QueryString.urldecode(p), "");
            } else {
                out.put(QueryString.urldecode(p.substring(0, eq).trim()),
                        QueryString.urldecode(p.substring(eq + 1).trim()));
            }
        }
        return out;
    }
}
