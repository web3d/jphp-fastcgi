package org.develnext.jphp.fcgi;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 宿主入口：监听 TCP，一条连接一个线程，请求交给 {@link FcgiConnection}。
 *
 * <p>选型说明（spec D1）：JPHP 的 {@code Environment} 把请求状态绑在 ThreadLocal 与
 * 每实例的 {@code userValues} 上，虚拟线程/线程池复用都会让上一个请求的绑定漏给下一个。
 * P0 用"连接即线程"把这条风险压成零，代价是并发上限必须显式设死
 * （{@link FcgiConfig#maxConcurrentConnections}），不能像 fpm 那样靠进程数横向铺。
 */
public final class Main {

    private final FcgiConfig cfg;
    private final CgiEnv cgiEnv;
    private final EngineBackend engine;
    private final Semaphore connections;
    private final Set<Socket> live = ConcurrentHashMap.newKeySet();
    private volatile ServerSocket server;
    private volatile boolean stopping;

    public Main(FcgiConfig cfg, CgiEnv cgiEnv, EngineBackend engine) {
        this.cfg = cfg;
        this.cgiEnv = cgiEnv;
        this.engine = engine;
        this.connections = new Semaphore(Math.max(1, cfg.maxConcurrentConnections));
    }

    public static void main(String[] args) throws Exception {
        FcgiConfig cfg = FcgiConfig.parse(args);
        if (cfg.documentRoots.isEmpty()) {
            // 没有围栏 = 任何 SCRIPT_FILENAME 都放行，等于把宿主变成任意文件读。
            // 自测可以，但必须先吼一声（fcgi-client.cjs 会显式传 --docroot，正常路径不受影响）
            System.err.println("[host] 警告：未指定 --docroot，目录围栏关闭，仅可用于本机自测");
        }
        if (cfg.poweredBy == null) {
            // 跟引擎自报的 PHP 版本走，而不是抄基线的 "PHP/8.5.12"——
            // 差分脚本本来就按名字忽略这个头，宿主伪造一个不存在的版本只会误导排查
            cfg.poweredBy = "PHP/" + php.runtime.Information.LIKE_PHP_VERSION;
        }
        JphpBackend jphp = new JphpBackend(cfg);
        System.out.println("[host] engine=" + jphp.describe()
                + " extensions=" + jphp.extensionCount()
                + " likePhp=" + php.runtime.Information.LIKE_PHP_VERSION
                + " core=" + php.runtime.Information.CORE_VERSION
                + " cache=" + jphp.cacheInfo());
        new Main(cfg, CgiEnv.fromConfig(cfg), jphp).serve();
    }

    public void serve() throws IOException {
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(cfg.listenHost, cfg.listenPort), 128);
        System.out.println("[host] listening " + cfg.listenHost + ":" + cfg.listenPort
                + " docroots=" + cfg.documentRoots + " max-conns=" + cfg.maxConcurrentConnections
                + " max-requests=" + cfg.maxRequestsPerConnection + " idle-timeout=" + cfg.idleTimeoutMs + "ms");

        Runtime.getRuntime().addShutdownHook(new Thread(this::shutdown, "fcgi-shutdown"));

        ThreadFactory threads = new ThreadFactory() {
            private final AtomicInteger n = new AtomicInteger(1);

            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "fcgi-conn-" + n.getAndIncrement());
                t.setDaemon(false);
                return t;
            }
        };
        ExecutorService pool = Executors.newCachedThreadPool(threads);
        try {
            while (!stopping) {
                Socket socket;
                try {
                    socket = server.accept();
                } catch (IOException e) {
                    if (stopping) {
                        break;                       // shutdownHook 关掉了监听套接字，正常收尾
                    }
                    throw e;
                }
                // 满了就排队而不是拒绝：nginx 看到的是连接变慢，不是 502（fpm 的 pm 满时会直接断）
                connections.acquire();
                if (stopping) {
                    connections.release();
                    closeQuietly(socket);
                    break;
                }
                socket.setTcpNoDelay(true);          // CGI 是小包多次写，Nagle 会把 END_REQUEST 挤到下一个 RTT
                live.add(socket);
                pool.execute(() -> {
                    try {
                        new FcgiConnection(socket, cfg, cgiEnv, engine).run();
                    } finally {
                        live.remove(socket);
                        closeQuietly(socket);
                        connections.release();
                    }
                });
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            pool.shutdown();
            try {
                pool.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** SIGTERM：先停止接新连接，再拆在途连接，最后释放引擎。 */
    private void shutdown() {
        stopping = true;
        System.err.println("[host] shutdown: live=" + live.size());
        ServerSocket s = server;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignore) {
            }
        }
        for (Socket sk : live) {
            closeQuietly(sk);
        }
        engine.dispose();
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignore) {
        }
    }
}
