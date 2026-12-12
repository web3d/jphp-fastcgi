package org.develnext.jphp.fcgi;

/**
 * 把"执行一个 PHP 脚本"这件事抽象出来，让协议层不绑定具体引擎。
 *
 * <p>抽象只到这一步就够了：FastCGI 侧真正需要的只是"给我一个已装配好 CGI 变量的请求，
 * 还我一份 CGI 响应"。换 Quercus、换 GraalPHP，改的都是实现类，
 * {@link FcgiConnection} 一行不用动。
 */
public interface EngineBackend {

    /** 供日志与 {@code $_SERVER["SERVER_SOFTWARE"]} 使用。 */
    String describe();

    /**
     * 执行一个请求。实现必须保证：
     * <ul>
     *   <li>任何脚本侧异常都在内部消化成 {@code Status: 500} + 日志，绝不漂到引擎的进程级
     *       未捕获处理（JPHP 的 {@code catchUncaught}）；</li>
     *   <li>脚本产生的字节只进 {@code response.body}，不得写 JVM 的 {@code System.out}；</li>
     *   <li>{@code exit} / {@code die} 属正常路径：实测 fpm 对 {@code exit(1)} 仍回
     *       {@code app_status=0}，实现不得把退出码抬成协议层错误；</li>
     *   <li>{@code response.stderr} 留给闸门用，引擎路径应保持为空（实测 fpm 不为
     *       warning / {@code php://stderr} 发 FCGI_STDERR 帧）。</li>
     * </ul>
     */
    HttpResponse handle(WebRequest request);

    /** 进程退出时调用，释放编译器等常驻资源。 */
    void dispose();
}
