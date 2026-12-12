package org.develnext.jphp.fcgi;

import php.runtime.Memory;
import php.runtime.env.Environment;
import php.runtime.env.TraceInfo;
import php.runtime.ext.support.compile.FunctionsContainer;
import php.runtime.memory.LongMemory;
import php.runtime.memory.StringMemory;

/**
 * Web 上下文相关的引擎函数：{@code header / http_response_code / header_remove / php_sapi_name}。
 * JPHP 核心的 458 个函数里没有任何 header 系函数（已逐名核对
 * {@code spike-jvm-exec/jphp-inv3.functions.txt}），所以这三个必须宿主自带，
 * 否则 CGI 输出永远只有 200 + 默认 Content-type，存量 PHP 的跳转与状态码全废。
 *
 * <p>形参写法照 {@code jphp-runtime/.../core/OutputFunctions.java:71-81} 的 {@code ob_start} 四连重载：
 * {@code CompileFunction.addMethod} 按"非 Environment/TraceInfo 参数个数"把同名方法
 * 分派到不同 arity 槽位（{@code methods[count]}），所以可选参数用重载表达。
 * 不用 {@code Memory...} 是有意为之——{@code CompileFunction.Method.call} 里
 * {@code Memory[]} 的填充分支在非 {@code @Reference} 时写的是 {@code arg[i] = arguments[i]}
 * （下标应为 k 与 j+k，见 {@code CompileFunction.java:344-353}），实参会丢甚至越界；
 * 带 TraceInfo 的 varargs 还会整体错位一位。
 *
 * <p>响应状态从 {@link RequestContext} 取，不用 {@code Environment.current()}（理由见该类注释）。
 */
public class WebFunctions extends FunctionsContainer {

    /**
     * 本宿主对外宣称的 SAPI 名。{@code php_sapi_name()} 在 zend 兼容层里硬写了 {@code "cli"}
     * （{@code LangFunctions.java:43-44}），而存量 PHP 里大量代码按 SAPI 分支
     * （{@code if (php_sapi_name() !== 'cli')}），不覆盖就会一律走 CLI 分支。
     * 报 {@code fpm-fcgi} 是为了和迁移基线一致——{@code $_SERVER['FCGI_ROLE']=RESPONDER}
     * 才是这里的自证信息。
     */
    public static final String SAPI = "fpm-fcgi";

    /** header(string $header, bool $replace = true, int $http_response_code = 0): void */
    public static Memory header(Environment env, TraceInfo trace, String header) {
        return headerImpl(env, trace, header, true, 0);
    }

    public static Memory header(Environment env, TraceInfo trace, String header, boolean replace) {
        return headerImpl(env, trace, header, replace, 0);
    }

    public static Memory header(Environment env, TraceInfo trace, String header, boolean replace, int responseCode) {
        return headerImpl(env, trace, header, replace, responseCode);
    }

    private static Memory headerImpl(Environment env, TraceInfo trace, String header,
                                     boolean replace, int responseCode) {
        RequestContext ctx = RequestContext.of(env);
        if (ctx == null) {
            // 非 web 上下文（同一份 scope 跑 CLI 脚本）：PHP 在 cli 下也是静默忽略
            return Memory.NULL;
        }
        if (ctx.isBodyWritten()) {
            // 输出已进响应体，此时改头 PHP 会告警且不生效。措辞对齐 PHP；
            // "output started at" 的位置只能给脚本名——宿主缓冲里没有"第一次输出的行号"这个信息
            env.warning(trace, "Cannot modify header information - headers already sent by "
                    + "(output started at %s)", ctx.request.scriptPath);
            return Memory.NULL;
        }

        String line = header == null ? "" : header.trim();
        if (line.isEmpty()) {
            return Memory.NULL;
        }

        HttpResponse res = ctx.response;
        // 第 3 参优先：PHP 里 $http_response_code 非 0 时直接决定状态码
        if (responseCode != 0) {
            res.setStatus(responseCode);
        }

        if (line.regionMatches(true, 0, "HTTP/", 0, 5)) {
            // 实测 httpver.php：header("HTTP/1.1 418 Teapot") 出 "Status: 418 Teapot"，
            // 脚本写的短语被保留，且这一行本身不再作为普通头输出
            res.setStatusFromValue(line);
            return Memory.NULL;
        }

        res.header(line, replace);
        return Memory.NULL;
    }

    /** http_response_code(): int —— 无参读当前码。 */
    public static Memory http_response_code(Environment env, TraceInfo trace) {
        RequestContext ctx = RequestContext.of(env);
        return LongMemory.valueOf(ctx == null ? HttpResponse.STATUS_DEFAULT : ctx.response.status);
    }

    /** http_response_code(?int $response_code = null): int|false —— 返回设置前的状态码。 */
    public static Memory http_response_code(Environment env, TraceInfo trace, Memory code) {
        RequestContext ctx = RequestContext.of(env);
        int prev = ctx == null ? HttpResponse.STATUS_DEFAULT : ctx.response.status;
        if (ctx == null || code.isNull()) {
            return LongMemory.valueOf(prev);
        }
        if (!code.isNumber()) {
            // PHP 8 抛 TypeError；JPHP 的 TypeError 类不一定注册在核心 scope 里，
            // 用 env.exception(String) 走标准 BaseException，效果同样是请求 500
            env.exception(trace, "http_response_code(): Argument #1 ($response_code) must be of type ?int, "
                    + code.getRealType().toString() + " given");
            return Memory.NULL;
        }
        int value = code.toInteger();
        if (value < 100 || value > 599) {
            env.warning(trace, "http_response_code(): Response code must be 100 - 599");
            return Memory.FALSE;
        }
        ctx.response.setStatus(value);
        return LongMemory.valueOf(prev);
    }

    /** header_remove(): void —— 清掉全部头（已生效的状态码保留）。 */
    public static Memory header_remove(Environment env, TraceInfo trace) {
        RequestContext ctx = RequestContext.of(env);
        if (ctx != null) {
            ctx.response.headerRemove(null);
        }
        return Memory.NULL;
    }

    /** header_remove(?string $name = null): void */
    public static Memory header_remove(Environment env, TraceInfo trace, Memory name) {
        RequestContext ctx = RequestContext.of(env);
        if (ctx != null && !name.isNull()) {
            ctx.response.headerRemove(name.toString());
        }
        return Memory.NULL;
    }

    /** php_sapi_name(): string —— 覆盖 zend 层写死的 "cli"。 */
    public static Memory php_sapi_name(Environment env) {
        return StringMemory.valueOf(SAPI);
    }
}
