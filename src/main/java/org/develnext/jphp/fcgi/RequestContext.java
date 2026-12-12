package org.develnext.jphp.fcgi;

import php.runtime.env.Environment;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
 * 单请求的可变状态，挂在 {@link Environment#setUserValue(Object)} 上，供
 * {@link WebFunctions} 与 {@link RequestStream} 取用。
 *
 * <p>为什么要这个类：FastCGI 宿主里 {@code header()} 总得改到某处，而引擎递给函数的只有
 * 一个 {@code Environment}。JPHP 的每请求槽位就是 {@code userValues}
 * （{@code Environment.java:828-842}，没有 attribute API），一请求一 env，状态自然隔离。
 *
 * <p><b>不要用 {@code Environment.current()}</b>：它读 {@code Environment.java:145} 的
 * {@code static final ThreadLocal}，构造末尾无条件 {@code environment.set(this)}（{@code :336}），
 * 且全文件没有任何 {@code remove()}。同线程建第二个 env 会顶掉前一个绑定。
 */
public final class RequestContext {

    /**
     * 脚本 echo 的落点，同时充当 {@code Environment} 的 output：
     * 既是 {@code php://output}、{@code php://stdout} 的去处，也是最终 CGI 响应体。
     *
     * <p>包一层是为了拿到"输出已开始"这个时序信号——PHP 在头已发出后再调 {@code header()}
     * 会报 warning，缓冲式实现里唯一的等价判据就是这个标志。
     */
    public static final class BodySink extends OutputStream {
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream(4096);
        private boolean written;

        @Override
        public void write(int b) {
            written = true;
            buf.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            if (len > 0) {
                written = true;
            }
            buf.write(b, off, len);
        }

        @Override
        public void flush() throws IOException {
            // 目标在内存里，无须落盘；保留方法以免引擎调它时落到 OutputStream 的空实现
        }

        public boolean isWritten() {
            return written;
        }

        public byte[] toByteArray() {
            return buf.toByteArray();
        }
    }

    public final BodySink body = new BodySink();
    /**
     * 本请求的<b>宿主日志</b>缓冲：PHP 的 warning/notice、未捕获 fatal、脚本写 {@code php://stderr}
     * 的内容全落这里，请求结束时由 {@link FcgiConnection} 打到 JVM stderr。
     *
     * <p>这里刻意不发 FCGI_STDERR 帧。实测 php-fpm 8.5.12：
     * <ul>
     *   <li>{@code mixed.php}（{@code fwrite(php://stderr)} 与 echo 交错）——<b>零条 STDERR 记录</b>，
     *       脚本写的 stderr 进了 fpm 自己的 error_log，不进 CGI 通道；</li>
     *   <li>{@code fatal.php}（未捕获异常）——同样零条 STDERR，只有 {@code Status: 500} 和已有的 body。</li>
     * </ul>
     * 唯一会产出 STDERR 帧的是宿主的<b>安全闸门</b>（"Primary script unknown" 那两条），
     * 那是 fpm 在进引擎之前就拒绝，语义不同。
     */
    public final ByteArrayOutputStream log = new ByteArrayOutputStream(1024);

    public final WebRequest request;
    public final HttpResponse response;

    public RequestContext(WebRequest request) {
        this.request = request;
        this.response = new HttpResponse();
    }

    public static RequestContext of(Environment env) {
        return env.getUserValue(RequestContext.class);
    }

    public void install(Environment env) {
        env.setUserValue(this);
    }

    /** 是否已有字节进入响应体——header() 据此决定是否补 PHP 那条 warning。 */
    public boolean isBodyWritten() {
        return body.isWritten();
    }

    public byte[] bodyBytes() {
        return body.toByteArray();
    }

    public void logLine(String line) {
        try {
            log.write(line.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (!line.endsWith("\n")) {
                log.write('\n');
            }
        } catch (java.io.IOException ignore) {
            // ByteArrayOutputStream 不会抛
        }
    }

    public byte[] logBytes() {
        return log.toByteArray();
    }
}
