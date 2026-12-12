package org.develnext.jphp.fcgi;

import php.runtime.Memory;
import php.runtime.env.Environment;
import php.runtime.ext.core.classes.stream.MemoryStream;
import php.runtime.ext.core.classes.stream.MiscStream;
import php.runtime.ext.core.classes.stream.WrapIOException;
import php.runtime.memory.BinaryMemory;
import php.runtime.memory.LongMemory;
import php.runtime.reflection.ClassEntity;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;

import static php.runtime.annotation.Reflection.Arg;
import static php.runtime.annotation.Reflection.Name;
import static php.runtime.annotation.Reflection.Optional;
import static php.runtime.annotation.Reflection.Signature;

/**
 * 接管 {@code php://} 协议的流实现。JPHP 核心只认 4 条路径
 * （{@code MiscStream.java:80-88}），且缺了 web 场景最关键的两条：
 *
 * <pre>
 *   php://memory  有                    → 沿用
 *   php://stdout  有，但写 System.out    ← 常驻服务里等于把响应体打进 JVM 控制台
 *   php://stdin   有，但读 System.in     ← 常驻服务里会阻塞住
 *   php://stderr  有，写 System.err      ← 应改成每请求的宿主日志（实测 fpm 不发 STDERR 帧）
 *   php://output  无                    → file_put_contents('php://output') 直接抛异常
 *   php://input   无                    → 读原始请求体的标准姿势，存量 PHP 大量在用
 * </pre>
 *
 * <p>接管机制已在源码核实：{@code Stream.of}（{@code Stream.java:218}）读
 * {@code env.getUserValue(Stream.class.getName() + "#" + protocol)}，
 * {@code Stream.registerProtocol}（{@code :343}）写同一个槽位——槽位是 <b>每 env</b> 的，
 * 不污染全局。{@link JphpBackend} 在建好 env 后立刻覆盖 {@code php}，而不是放进
 * {@code WebCompatExtension.onLoad}：核心 {@code CoreExtension.onLoad:141} 也会把 {@code php}
 * 设成 MiscStream，靠扩展注册顺序决胜太脆。
 *
 * <p>顺带修掉核心那个反写的判断：{@code MiscStream.java:82} 写的是
 * {@code "stdout".endsWith(path)}，于是 {@code php://t}、{@code php://ut} 也会命中 stdout。
 * 本类一律用 {@code equals}（switch 分派）。
 */
@Name("php\\io\\FcgiStream")
public class RequestStream extends MiscStream {

    /** php://output 专用：写走 {@code Environment.echo}，从而受 ob_start 链管辖。 */
    private static final class EchoSink extends OutputStream {
        private final Environment env;

        EchoSink(Environment env) {
            this.env = env;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            try {
                env.echo(b, len);
            } catch (RuntimeException e) {
                throw e;
            } catch (Throwable t) {
                throw new IOException(String.valueOf(t.getMessage()), t);
            }
        }
        // 故意不覆盖 flush()：输出层的冲刷归 ob_*/SAPI 管，一次流冲刷不该把用户缓冲弹空
    }

    public RequestStream(Environment env, ClassEntity clazz) {
        super(env, clazz);
    }

    @Override
    @Signature({@Arg("path"), @Arg(value = "mode", optional = @Optional("r"))})
    public Memory __construct(Environment env, Memory... args) throws IOException {
        String raw = args[0].toString();
        RequestContext ctx = RequestContext.of(env);
        if (ctx == null) {
            // 没有 web 上下文（同一份 scope 被 CLI 脚本复用）时退回核心行为，
            // 保证 spike 那套 JphpRun* 用法不受影响
            return super.__construct(env, args);
        }

        // Stream.of 会剥掉 "php://"，但 new php\io\FcgiStream('php://stdout') 也合法，两种写法都吃下
        String path = stripProtocol(raw);
        String mode = args.length > 1 && args[1].isNotNull() ? args[1].toString() : "r";

        setPath(raw);
        setMode(mode);

        switch (path) {
            case "memory":
            case "temp":
                // PHP 的 php://temp 超过 2MB 会落盘；P0 只做内存版，够读写定位语义
                memoryStream = new MemoryStream();
                break;
            case "output":
                outputStream = new EchoSink(env);
                break;
            case "stdout":
                // 绕过 ob_*：直落响应缓冲。PHP 里 stdout 是已打开的 fd，不受输出缓冲影响，
                // 用 ctx.body 而不是 env.echo 正是为了保住这条区别
                outputStream = ctx.body;
                break;
            case "stderr":
                // 实测 fpm 不会为脚本的 php://stderr 发 FCGI_STDERR 帧（mixed.php 零条 STDERR），
                // 它进的是 pool 的 error_log；宿主等价物是请求日志，不是 CGI 通道
                outputStream = ctx.log;
                break;
            case "input":
            case "stdin":
                // CGI 语义下 stdin 就是请求体；绝不读 System.in，常驻进程会挂在那儿
                inputStream = new ByteArrayInputStream(ctx.request.body);
                break;
            default:
                env.exception(WrapIOException.class, "Unknown type stream - %s", raw);
        }

        return Memory.NULL;
    }

    private static String stripProtocol(String path) {
        int pos = path.indexOf("://");
        return pos < 0 ? path : path.substring(pos + 3);
    }

    @Override
    @Signature({@Arg("value"), @Arg(value = "length", optional = @Optional("NULL"))})
    public Memory write(Environment env, Memory... args) throws IOException {
        if (memoryStream != null) {
            // 核心的 memoryStream 分支只推进 MemoryStream 自己的游标，不回填 MiscStream.position
            // （MiscStream.java:105-108），而 ftell 读的是后者 —— 宿主侧补上，否则 php://memory
            // 上 fwrite 之后 ftell 永远是 0
            Memory written = super.write(env, args);
            if (written.isNumber()) {
                position += written.toInteger();
            }
            return written;
        }
        if (outputStream == null) {
            if (inputStream != null) {
                env.exception(WrapIOException.class, "Cannot write to input stream");
                return Memory.CONST_INT_0;
            }
            env.exception(WrapIOException.class, "Cannot write to closed stream");
            return Memory.CONST_INT_0;
        }

        byte[] bytes = args[0].getBinaryBytes(env.getDefaultCharset());
        int len = args.length > 1 ? args[1].toInteger() : 0;
        len = (len <= 0 || len > bytes.length) ? bytes.length : len;

        eof = false;
        outputStream.write(bytes, 0, len);
        position += len;
        inputStream = null;
        return LongMemory.valueOf(len);
    }

    /**
     * fclose() 不得关掉本请求共用的响应缓冲，也不得关掉 stderr：
     * 核心实现会一路 {@code close()} 到底层流，而底层流的生命周期归连接管。
     */
    @Override
    @Signature
    public Memory close(Environment env, Memory... args) {
        if (memoryStream != null) {
            memoryStream.close();
            return Memory.NULL;
        }
        if (inputStream != null) {
            return Memory.NULL;          // ByteArrayInputStream，无须关闭
        }
        if (outputStream != null) {
            try {
                outputStream.flush();
            } catch (IOException e) {
                return Memory.FALSE;
            }
        }
        return Memory.NULL;
    }

    /** 对只写流给出明确异常，而不是父类那句裸 IOException。 */
    @Override
    @Signature({@Arg("length")})
    public Memory read(Environment env, Memory... args) throws IOException {
        if (inputStream == null && memoryStream == null) {
            env.exception(WrapIOException.class, "Cannot read from output stream");
            return Memory.FALSE;
        }
        if (!canRead) {
            return Memory.FALSE;
        }
        Memory out = super.read(env, args);
        // 同 write：核心的 memoryStream 读取分支不推进 ftell 用的 position（MiscStream.java:127-133）
        if (memoryStream != null && out instanceof BinaryMemory) {
            position += ((BinaryMemory) out).getBinaryBytes(env.getDefaultCharset()).length;
        }
        return out;
    }

    /**
     * {@code stream_get_contents()} 走这条路径，核心同样不回填 ftell 用的 position
     * （{@code MiscStream.java:146-168}），这里一并补齐。
     */
    @Override
    @Signature
    public Memory readFully(Environment env, Memory... args) throws IOException {
        Memory out = super.readFully(env, args);
        if (out instanceof BinaryMemory) {
            position += ((BinaryMemory) out).getBinaryBytes(env.getDefaultCharset()).length;
        }
        return out;
    }
}
