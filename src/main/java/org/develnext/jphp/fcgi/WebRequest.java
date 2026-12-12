package org.develnext.jphp.fcgi;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 一次请求的输入：PARAMS 原样 + 请求体 + 派生出的 CGI 变量与超全局结构。 */
public final class WebRequest {

    /** nginx 发来的 FastCGI 参数，键按原样保留（大小写敏感）。 */
    public final Map<String, String> params;
    /** STDIN 记录拼出的请求体。 */
    public final byte[] body;
    /** 协议层的请求号，仅用于日志与回帧。 */
    public final int requestId;

    /** 安全闸门放行后的脚本绝对路径（尾斜杠场景已被回溯成真实文件）。 */
    public String scriptPath;
    /**
     * fpm 的 fix_pathinfo 分支派生的 PATH_TRANSLATED。<b>实测不是</b> "脚本 + 尾段"，
     * 而是原始 SCRIPT_FILENAME 去掉最后一段（{@code D/x.php/foo/bar} → {@code D/x.php/foo}，
     * {@code D/x.php/} → {@code D/x.php}）。null 表示没触发回溯，$_SERVER 里不能出现这个键。
     */
    public String pathTranslated;
    /** 同上场景下 fpm 派生的 ORIG_SCRIPT_FILENAME = 客户端原始给的 SCRIPT_FILENAME；未触发时为 null。 */
    public String origScriptFilename;
    /**
     * 交给脚本的 $_SERVER（宿主已补齐 FCGI_ROLE/PHP_SELF 等）。
     * 叶子一般是 String，但实测 fpm 的 {@code REQUEST_TIME} 是 integer、
     * {@code REQUEST_TIME_FLOAT} 是 double（gettype 取证），所以这里放 Object，
     * 由 {@link JphpBackend#toMemory} 按类型落成 LongMemory / DoubleMemory。
     */
    public final Map<String, Object> server = new LinkedHashMap<>();
    public Map<String, Object> query = new LinkedHashMap<>();
    public Map<String, Object> post = new LinkedHashMap<>();
    public Map<String, Object> cookie = new LinkedHashMap<>();
    public Map<String, Object> request = new LinkedHashMap<>();
    public Map<String, Object> files = new LinkedHashMap<>();
    /** 闸门拒绝时的响应（如 File not found.），非空表示不必进引擎。 */
    public HttpResponse blocked;

    public WebRequest(int requestId, Map<String, String> params, byte[] body) {
        this.requestId = requestId;
        this.params = params;
        this.body = body == null ? new byte[0] : body;
    }

    public String param(String name) {
        return params.get(name);
    }

    /** PARAMS 里 HTTP_ 前缀的键全部进 $_SERVER（不做白名单，存量代码读自定义头）。 */
    public List<String> httpParamNames() {
        List<String> r = new ArrayList<>();
        for (String k : params.keySet()) {
            if (k.startsWith("HTTP_")) {
                r.add(k);
            }
        }
        return r;
    }
}
