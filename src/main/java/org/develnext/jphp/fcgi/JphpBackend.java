package org.develnext.jphp.fcgi;

import php.runtime.Memory;
import php.runtime.env.CompileScope;
import php.runtime.env.Context;
import php.runtime.env.DieException;
import php.runtime.env.Environment;
import php.runtime.env.handler.ErrorReportHandler;
import php.runtime.env.message.SystemMessage;
import php.runtime.exceptions.support.ErrorException;
import php.runtime.ext.core.classes.stream.Stream;
import php.runtime.lang.exception.BaseBaseException;
import php.runtime.memory.ArrayMemory;
import php.runtime.memory.DoubleMemory;
import php.runtime.memory.LongMemory;
import php.runtime.memory.StringMemory;
import php.runtime.reflection.ModuleEntity;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * JPHP 执行体。P0 走冷建路径：每请求 {@code new Environment(scope, body)} + 一次
 * {@code importModule} 编译。预热（fork 模板 env）需要 {@code Environment.java:210} 那行补丁，
 * 已挪到 spec §6 第 7 步，且要先有"冷建 vs fork"的耗时对比数据才决定做不做。
 *
 * <p>每请求一个 env 的另一个理由是隔离边界：脚本写坏的_globals、{@code php://} 协议槽位、
 * 输出缓冲栈，全在 env 上，请求结束即可丢。
 */
public final class JphpBackend implements EngineBackend {

    /** 脚本要读的六个超全局（{@code _ENV} 由 CompileScope 默认带上，见下方说明）。 */
    private static final String[] SUPER_GLOBALS = {
            "_SERVER", "_GET", "_POST", "_COOKIE", "_REQUEST", "_FILES"
    };

    private final CompileScope scope;
    /**
     * 宿主应用类加载器（{@code RuntimeClassLoader} 的 parent）。每请求的子 scope 用它**新建**一个
     * {@code RuntimeClassLoader}，而不是沿用父 scope 的那个 —— 理由见 spec §7.5：
     * {@code new CompileScope(parent)} 在 :85 直接共享 parent 的 loader，而 loader 的
     * {@code internalClasses/internalModules/internalFunctions}（RuntimeClassLoader:20-22）是常驻表，
     * 加上 JvmCompiler 生成的类名带随机 UUID，"每请求重编译"就会把每次 new 出来的类永久挂在这个
     * 进程级 loader 上（实测 3000 请求后 Metaspace +8MB/千请求且 Full GC 不回收）。
     * 请求结束子 scope 连同它的 loader 一起变垃圾，类才能随 loader 卸载；活跃 loader 上界=并发连接数。
     */
    private final ClassLoader baseLoader;
    private final FcgiConfig config;
    /** null = {@code --module-cache=off}，每次请求都从空模块表开始。 */
    private final ModuleCache cache;

    public JphpBackend(FcgiConfig config) {
        this.config = config;
        this.scope = new CompileScope();
        this.baseLoader = scope.getClassLoader().getParent();

        for (String sg : SUPER_GLOBALS) {
            scope.superGlobals.add(sg);
        }

        // 兼容扩展是"有则用"：缺 jar 时退化为纯核心函数集，宿主仍应能起来，
        // 由 capgate 报出语料超集，而不是启动即崩
        registerIfPresent("org.develnext.jphp.zend.ext.ZendExtension");
        registerIfPresent("org.develnext.jphp.json.JsonExtension");

        // 放最后：同名函数 CompileScope 是后注册覆盖前注册（functionMap.put），
        // 保证宿主的 header() 语义赢过任何兼容层实现
        scope.registerExtension(new WebCompatExtension());

        this.cache = config.moduleCache ? new ModuleCache(scope, baseLoader, config) : null;
    }

    private void registerIfPresent(String extClass) {
        try {
            scope.registerExtension(extClass);
        } catch (RuntimeException e) {
            if (!(e.getCause() instanceof ClassNotFoundException)) {
                throw e;
            }
            System.err.println("[jphp] extension not on classpath, skipped: " + extClass);
        }
    }

    @Override
    public String describe() {
        return "jphp/" + php.runtime.Information.CORE_VERSION;
    }

    @Override
    public HttpResponse handle(WebRequest request) {
        RequestContext ctx = new RequestContext(request);
        ctx.response.poweredBy = config.poweredBy;
        Environment env = null;
        ModuleCache.Generation used = null;
        CompileScope perRequest = null;

        try {
            // 每请求一个子 CompileScope（parent 只装扩展）。直接共用一个 scope 时
            // importModule 会命中 moduleMap（键 = 传进去的原始路径串，见 spec §8.1 F1 对
            // Context.getModuleName:81-96 的修正），于是改过的 .php 永远跑旧字节码，
            // 脚本自己声明的函数/常量还会跨请求残留 ——
            // 实测：给 server.php 追加一行 echo，进程不重启就看不到输出。
            // 子 scope 的构造是纯 map putAll（CompileScope:82-135），代价见 README 的耗时对比，
            // 换来的是 fpm 关掉 opcache 的语义：文件即真源。
            // 但 :85 会共享 parent 的 classLoader，所以必须换掉它，否则 loader 的常驻注册表 = Metaspace 泄漏（spec §7.5）
            if (cache != null) {
                // spec §8：代次里已编译的模块直接继承（跳过编译），本请求新编译的在收尾 harvest 回代次。
                // "文件即真源"由 ModuleCache 的 (mtime,size) 校验保证，而不是靠每请求重编译。
                used = cache.acquire(request.scriptPath);
                perRequest = cache.newRequestScope(used);
            } else {
                perRequest = new CompileScope(scope);
                perRequest.setNativeClassLoader(baseLoader);
            }
            // CgiEnvironment 不是装饰：缓存复用同一 ModuleEntity 时，同请求的第二次导入会撞
            // registerModule 的名称查重（Environment:1293），必须在那里吃掉（spec §8.8 F7）
            env = new CgiEnvironment(perRequest, ctx.body);
            // 让 echo 直接落进 ctx.body，不做二次缓冲：响应体是否成形由 body.isWritten() 反映
            env.getDefaultBuffer().setImplicitFlush(true);
            ctx.install(env);

            // 接管 php://（放在扩展循环之外，理由见 WebCompatExtension 注释）
            Stream.registerProtocol(env, "php", RequestStream.class);

            // warning/notice 进宿主日志（实测 fpm 不走 FCGI_STDERR，见 RequestContext.log 注释）
            env.setErrorReportHandler(new LogReporter(ctx));

            injectRequest(env, request);

            ModuleEntity module;
            try (FileInputStream in = new FileInputStream(request.scriptPath)) {
                module = env.importModule(new Context(in, request.scriptPath, StandardCharsets.UTF_8));
            }
            module.include(env);

        } catch (DieException die) {
            // exit/die 是正常路径。实测 fpm 对 exit(1) 仍回 appStatus=0（exit1.php 取证），
            // 所以不把退出码带进 END_REQUEST——非 0 的 app_status 会让 nginx 直接判 502
        } catch (Throwable t) {
            // 到这里必须挡住：JPHP 的未捕获异常会走 Environment.addThreadSupport 注册的
            // 线程级 handler（catchUncaught），那是进程级出口，绝不能让它替我们决定连接生死
            ctx.response.setStatus(500);   // 实测 fatal.php：Status: 500 + 保留已输出的 body
            reportFatal(ctx, env, t);
        } finally {
            if (env != null) {
                try {
                    // 脚本里 ob_start() 没配对时，PHP 在请求收尾统一冲刷；env.flushAll()
                    // 弹到 root 就停（popOutputBuffer 遇 isRoot 返回 null），不会关掉默认缓冲
                    env.flushAll();
                } catch (Throwable t) {
                    ctx.response.setStatus(500);
                    reportFatal(ctx, env, t);
                }
            }
            if (cache != null && used != null) {
                try {
                    // 本请求编译出来的模块并进代次；脚本抛致命错误也照样收割——
                    // 字节码是编译期产物，运行期炸不炸不影响它能被复用
                    cache.harvest(used, perRequest);
                } catch (Throwable t) {
                    System.err.println("[cache] harvest failed: " + t);
                }
            }
            if (cache != null && perRequest != null) {
                try {
                    // spec §8.9 F8：跨请求复用的 ClassEntity.__initProps 是以 env 为**强**键的表，
                    // 不摘掉本请求这个键，env 连同它的 CachedScope / loader / 各张浅拷贝表
                    // 就全被常驻代次钉住（实测每请求 ≈470 KB 回收不掉）。
                    // 放在 harvest 之后：新并进代次的模块同样带这份污染。
                    cache.forgetEnvironment(env, perRequest.moduleMap.values());
                } catch (Throwable t) {
                    System.err.println("[cache] purge failed: " + t);
                }
            }
        }

        ctx.response.body = ctx.bodyBytes();
        ctx.response.log = ctx.logBytes();
        // response.stderr 留空：除闸门外没有任何路径该发 FCGI_STDERR（见 RequestContext.log 的实测说明）
        return ctx.response;
    }

    /**
     * 未捕获致命错误的日志行，对齐 fpm error_log 的一行格式：
     * {@code PHP Fatal error:  Uncaught <类名>: <消息> in <文件>:<行>}。
     *
     * <p>不能直接用 {@code Throwable.getMessage()}：JPHP 把用户态异常本身抛成 Java throwable
     * （{@code BaseBaseException extends RuntimeException}），消息存在对象的 props 里，
     * Java 侧的 message 恒为 null。取值器要 env，所以这里把它传进来。
     *
     * <p>fpm 在这行之后还会跟一段 "Stack trace:"；我们不复制——引擎的栈帧结构和 PHP 不同，
     * 拼出来的东西既对不上 fpm 基线也没有诊断价值，留到 L2 连同异常对象一起决策。
     */
    private void reportFatal(RequestContext ctx, Environment env, Throwable t) {
        if (env != null && t instanceof BaseBaseException) {
            BaseBaseException e = (BaseBaseException) t;
            try {
                String cls = e.getReflection() == null ? simpleType(t) : e.getReflection().getName();
                ctx.logLine("PHP Fatal error:  Uncaught " + cls + ": " + firstLine(e.getMessage(env).toString())
                        + " in " + e.getFile(env).toString() + ":" + e.getLine(env).toLong());
                return;
            } catch (RuntimeException ignored) {
                // mock 类（clazz==null）的取值器会炸，退回 Java 侧信息
            }
        }
        ctx.logLine("PHP Fatal error:  " + simpleType(t) + ": " + firstLine(String.valueOf(t.getMessage()))
                + " in " + ctx.request.scriptPath);
    }

    private static String firstLine(String s) {
        int nl = s.indexOf('\n');
        return nl >= 0 ? s.substring(0, nl) : s;
    }

    private static String simpleType(Throwable t) {
        String n = t.getClass().getSimpleName();
        return n.startsWith("Wrap") ? n.substring(4) : n;
    }

    /** 非致命信息（warning/notice）→ 每请求的宿主日志。 */
    private static final class LogReporter extends ErrorReportHandler {
        private final RequestContext ctx;

        LogReporter(RequestContext ctx) {
            this.ctx = ctx;
        }

        @Override
        public boolean onError(SystemMessage error) {
            ctx.logLine("PHP " + lower(error.getType().getTypeName()) + ":  " + error.getDebugMessage());
            return true;
        }

        @Override
        public boolean onFatal(ErrorException error) {
            return false;   // 交回 JPHP 抛出，由 handle() 的 Throwable 分支统一记账
        }

        private static String lower(String s) {
            return s == null ? "warning" : s.toLowerCase();
        }
    }

    private void injectRequest(Environment env, WebRequest req) {
        ArrayMemory globals = env.getGlobals();

        globals.put("_SERVER", toMemory(req.server));
        globals.put("_GET", toMemory(req.query));
        globals.put("_POST", toMemory(req.post));
        globals.put("_COOKIE", toMemory(req.cookie));
        globals.put("_REQUEST", toMemory(req.request));
        globals.put("_FILES", toMemory(req.files));

        // 实测 fpm 基线 variables_order="GPCS"，$_ENV 是空数组；JPHP 默认把 $_ENV 绑到
        // JVM 进程环境（Environment.java:207），不覆盖会让差分在 _ENV 上必然不一致
        globals.put("_ENV", new ArrayMemory());

        // $GLOBALS 无需手工回填：Environment 构造时把 globals 自己放进了 GLOBALS
        // （Environment.java:205），超全局写进 globals 就同时可见于 $GLOBALS
    }

    /**
     * {@code Map<String,Object>}（叶子是 String，节点是 Map）→ ArrayMemory。
     *
     * <p>规范整型键（{@code 0}、{@code 12}）必须走 {@code put(long, Memory)}：
     * {@code ArrayMemory.put(Object,Memory)} 对 String 键不做数字归一（见
     * {@code ArrayMemory.java:646-654}），而 PHP 的 {@code $a['0']=1} 等价于 {@code $a[0]=1}，
     * 用字符串键会让 {@code $b[0]} 取不到值。
     */
    static Memory toMemory(Map<String, ?> map) {
        ArrayMemory out = new ArrayMemory();
        for (Map.Entry<String, ?> e : map.entrySet()) {
            String key = e.getKey();
            Memory m = leaf(e.getValue());
            Long canonical = canonicalIntKey(key);
            if (canonical != null) {
                out.put(canonical.longValue(), m);
            } else {
                out.put(key, m);
            }
        }
        return out;
    }

    /**
     * 叶子值的类型映射。PHP 的超全局不是「全是字符串」：$_SERVER 的两个时间项是
     * integer / double（实测 gettype），其余 CGI 变量是字符串，所以这里按 Number 分派，
     * 而不是无脑 String.valueOf() 把类型拍平。
     */
    private static Memory leaf(Object value) {
        if (value instanceof Map) {
            return toMemory(asMap(value));
        }
        if (value instanceof Long || value instanceof Integer
                || value instanceof Short || value instanceof Byte) {
            return LongMemory.valueOf(((Number) value).longValue());
        }
        if (value instanceof Number) {
            return DoubleMemory.valueOf(((Number) value).doubleValue());
        }
        return StringMemory.valueOf(String.valueOf(value));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    /** PHP 的键归一：只接受无符号多余的十进制整数，且在 32 位有符号范围内。 */
    private static Long canonicalIntKey(String key) {
        if (key == null || key.isEmpty()) {
            return null;
        }
        char first = key.charAt(0);
        if (first != '0' && (first < '1' || first > '9')) {
            return null;
        }
        long v = 0;
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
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

    @Override
    public void dispose() {
        // CompileScope 没有显式释放入口；进程退出即回收
    }

    /** 供 {@link Main} 打启动日志。 */
    public int extensionCount() {
        return scope.getExtensions().size();
    }

    /** 缓存配置 + 当前代次规模；{@code --module-cache=off} 时回 "off"。 */
    public String cacheInfo() {
        return cache == null ? "off" : cache.snapshot();
    }
}
