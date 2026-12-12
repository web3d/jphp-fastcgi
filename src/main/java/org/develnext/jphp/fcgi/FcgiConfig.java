package org.develnext.jphp.fcgi;

import java.util.ArrayList;
import java.util.List;

/** 宿主运行参数（全部来自命令行，缺省值见字段初始化）。 */
public final class FcgiConfig {

    public String listenHost = "127.0.0.1";
    public int listenPort = 9100;
    /** 空表示不做目录围栏（仅开发自测用）；非空则 SCRIPT_FILENAME 必须落在其中之一内。 */
    public List<String> documentRoots = new ArrayList<>();
    public String serverSoftware = "jphp-fcgi-host/0.1";
    /**
     * 空闲读超时：两条记录之间对端不再发字节的最长等待。
     *
     * <p>这里<b>没有</b>"单请求墙钟上限"这个开关，是有意的：JVM 线程跑着 PHP 的
     * {@code while(true)} 时既不能被中断也无处检查标志，硬做个定时器只能"放弃线程 + 断连接"，
     * 而连接断了 nginx 就报 502——和让 nginx 的 {@code fastcgi_read_timeout} 直接超时相比没有任何增益。
     * 真要限死，得先给 JPHP 加执行步数/时间片钩子，那是 L2 的活。
     */
    public long idleTimeoutMs = 60_000L;
    /** 一条连接最多处理多少请求后主动断开，对应 fpm 的 pm.max_requests。 */
    public int maxRequestsPerConnection = 500;
    public int maxConcurrentConnections = 8;
    /**
     * 闸门与常规响应里的 {@code X-Powered-By}。null 表示未指定，由 {@link Main} 按引擎
     * 自报的版本补上（{@code PHP/} + {@code Information.LIKE_PHP_VERSION}）。
     */
    public String poweredBy;
    public String docrootOption;

    /**
     * 模块缓存总开关（spec §8）。关闭 = 退回 §7.5 的"每请求重编译"形态，语义与 fpm 关掉 opcache 一致，
     * 留这个开关是为了差分验收能把"缓存引入的行为差异"和"引擎本身的行为"分开判。
     */
    public boolean moduleCache = true;
    /** 失效校验范围，缺省 {@link CacheValidate#ALL}：改 include 链上任何文件下一请求就生效。 */
    public CacheValidate cacheValidate = CacheValidate.ALL;
    /** 代次条目上限；超限整代清空（不是 LRU），防止无界目录把 Metaspace 吃穿。 */
    public int cacheMaxModules = 4096;
    /** 每 N 个请求主动整代轮换，治 spec §8.1 F6 的 {@code CallCache} 行只增不删；0 = 不轮换。 */
    public int cacheRotateRequests = 20_000;
    /** 每 N 个请求打一行缓存统计。 */
    public int cacheStatsEvery = 200;

    /** 解析 --listen/--docroot/--powered-by/--max-requests/--timeout/--idle-timeout/--port/--module-cache/--cache-*。 */
    public static FcgiConfig parse(String[] args) {
        FcgiConfig c = new FcgiConfig();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            String v = i + 1 < args.length ? args[i + 1] : null;
            switch (a) {
                case "--listen":
                    requireValue(a, v);
                    if (v.contains(":")) {
                        int at = v.lastIndexOf(':');
                        c.listenHost = v.substring(0, at);
                        c.listenPort = Integer.parseInt(v.substring(at + 1));
                    } else {
                        c.listenPort = Integer.parseInt(v);
                    }
                    i++;
                    break;
                case "--docroot":
                    requireValue(a, v);
                    c.documentRoots.add(v);
                    c.docrootOption = v;
                    i++;
                    break;
                case "--powered-by":
                    requireValue(a, v);
                    c.poweredBy = v;
                    i++;
                    break;
                case "--max-requests":
                    requireValue(a, v);
                    c.maxRequestsPerConnection = Integer.parseInt(v);
                    i++;
                    break;
                case "--max-conns":
                    requireValue(a, v);
                    c.maxConcurrentConnections = Integer.parseInt(v);
                    i++;
                    break;
                case "--idle-timeout":
                    requireValue(a, v);
                    c.idleTimeoutMs = Long.parseLong(v);
                    i++;
                    break;
                case "--module-cache":
                    requireValue(a, v);
                    c.moduleCache = parseSwitch(a, v);
                    i++;
                    break;
                case "--cache-validate": {
                    requireValue(a, v);
                    CacheValidate mode = CacheValidate.of(v);
                    if (mode == null) {
                        System.err.println("[host] " + a + " ∈ {all,entry,none}，收到: " + v);
                        usage();
                        System.exit(2);
                    }
                    c.cacheValidate = mode;
                    i++;
                    break;
                }
                case "--cache-max-modules":
                    requireValue(a, v);
                    c.cacheMaxModules = Integer.parseInt(v);
                    i++;
                    break;
                case "--cache-rotate-requests":
                    requireValue(a, v);
                    c.cacheRotateRequests = Integer.parseInt(v);
                    i++;
                    break;
                case "--cache-stats-every":
                    requireValue(a, v);
                    c.cacheStatsEvery = Math.max(1, Integer.parseInt(v));
                    i++;
                    break;
                case "--help":
                    usage();
                    System.exit(0);
                    break;
                default:
                    System.err.println("[host] unknown option: " + a);
                    usage();
                    System.exit(2);
            }
        }
        return c;
    }

    private static void requireValue(String opt, String v) {
        if (v == null) {
            System.err.println("[host] " + opt + " needs a value");
            usage();
            System.exit(2);
        }
    }

    /** on/off/true/false/1/0；其它写法直接拒，不猜。 */
    private static boolean parseSwitch(String opt, String v) {
        if ("on".equalsIgnoreCase(v) || "true".equalsIgnoreCase(v) || "1".equals(v)) {
            return true;
        }
        if ("off".equalsIgnoreCase(v) || "false".equalsIgnoreCase(v) || "0".equals(v)) {
            return false;
        }
        System.err.println("[host] " + opt + " ∈ {on,off}，收到: " + v);
        usage();
        System.exit(2);
        return false;
    }

    public static void usage() {
        System.err.println("usage: Main --listen 127.0.0.1:9100 --docroot /path/to/webroot "
                + "[--powered-by STR] [--max-requests N] [--max-conns N] [--idle-timeout ms] "
                + "[--module-cache on|off] [--cache-validate all|entry|none] "
                + "[--cache-max-modules N] [--cache-rotate-requests N] [--cache-stats-every N]");
    }
}
