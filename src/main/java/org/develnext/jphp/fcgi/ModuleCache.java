package org.develnext.jphp.fcgi;

import php.runtime.env.CompileScope;
import php.runtime.env.Environment;
import php.runtime.reflection.ClassEntity;
import php.runtime.reflection.ModuleEntity;

import java.io.File;
import java.lang.reflect.Field;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * JPHP 的 {@code CompileScope.moduleMap} 层模块缓存（spec §8）。
 *
 * <p>形态：一个 volatile 指针指向<b>发布后只读</b>的 {@link Generation}；请求从代次派生自己的子 scope
 * 跑，跑完把新编译出来的模块 harvest 成下一代（copy-on-write，写侧单锁、读侧无锁）。
 *
 * <p>为什么代次必须不可变：{@code new CompileScope(parent)}（{@code CompileScope:82-135}）会对 parent 的
 * {@code classMap/functionMap/constantMap}（普通 {@code HashMap}）做 {@code putAll} 播种。允许边读边写就是
 * 并发 resize 竞态。JPHP 自己在 {@code Environment.importModule:1252} 也用 {@code synchronized(scope)}
 * 护住注册段，说明 scope 从没被设计成并发可写。
 *
 * <p>缓存只搬 {@code moduleMap/moduleIndexMap}：整个请求路径里唯一往 scope 写模块的地方是
 * {@code JvmCompiler:306 scope.addUserModule(module)}（spec §8.1 F3 实测复核），
 * 类/函数/常量是 {@code Environment.registerModule:1288-1322} 写进 <b>env 自己</b>的表的，
 * 所以复用同一份字节码不会跨请求 redeclare，也不需要按请求复位静态属性（F2 实测：类静态、函数
 * static、{@code define()} 全部按 env 复位）。
 *
 * <p>但"按 env 复位"不等于"按 env 释放"：{@code ClassEntity.__initProps}（{@code ClassEntity:891}）
 * 是一张 {@code Map<Environment, ArrayMemory>} <b>强</b>键表，实例化对象时（{@code BaseObject:24/36/56}）
 * 记一笔且全仓无人 remove。跨请求复用类实体就等于让常驻对象持有历史 env——
 * 每请求的 env/scope/loader 整包回收不掉（spec §8.9 F8，实测 470 KB/请求）。
 * 对策是 {@link #forgetEnvironment}：请求收尾摘掉本请求那个键，把生命周期还给它该有的样子。
 */
public final class ModuleCache {

    /** 一个缓存快照。字段构造完成后不再变化（{@link CachedScope} 会把它自己的 keySet 当只读视图持有）。 */
    static final class Generation {
        final long id;
        final CompileScope scope;
        final Map<String, ModuleEntity> modules;
        final Map<String, Stamp> stamps;

        Generation(long id, CompileScope scope, Map<String, ModuleEntity> modules, Map<String, Stamp> stamps) {
            this.id = id;
            this.scope = scope;
            this.modules = Collections.unmodifiableMap(modules);
            this.stamps = Collections.unmodifiableMap(stamps);
        }
    }

    /** 编译期真值：mtime 取字节码来源那一刻，size 收割时补 stat 兜同秒改动。 */
    static final class Stamp {
        final long mtime;
        final long size;

        Stamp(long mtime, long size) {
            this.mtime = mtime;
            this.size = size;
        }
    }

    /**
     * 每请求的派生 scope。唯一的行为差异是把 {@code ModuleManager.java:39} 那句
     * {@code env.scope.removeUserModule(path)} 在<b>代次播种进来的键</b>上变成空操作（spec §8.1 F4）：
     * {@code ModuleManager} 是每 env 一份且初始为空，请求里第一次 include 必然走它的 else 分支，
     * 不拦就等于把刚继承来的缓存条目当场打掉，include 链照旧每请求重编译。
     * 本请求内新编译的条目仍照原样放行，保持 JPHP 自己的失效语义。
     */
    static final class CachedScope extends CompileScope {
        private final Set<String> seeded;

        CachedScope(CompileScope parent, Set<String> seeded) {
            super(parent);
            this.seeded = seeded;
        }

        @Override
        public ModuleEntity removeUserModule(String name) {
            if (seeded.contains(name)) {
                return findUserModule(name);
            }
            return super.removeUserModule(name);
        }
    }

    private final CompileScope base;
    private final ClassLoader baseLoader;
    private final FcgiConfig config;

    private final Object writeLock = new Object();
    private volatile Generation generation;
    private long nextGenerationId;

    private final AtomicLong entryHits = new AtomicLong();
    private final AtomicLong entryMisses = new AtomicLong();
    private final AtomicLong moduleHits = new AtomicLong();
    private final AtomicLong invalidations = new AtomicLong();
    private final AtomicLong rotations = new AtomicLong();
    private final AtomicLong harvested = new AtomicLong();
    private final AtomicLong requests = new AtomicLong();
    /** 观测项：请求收尾从类实体上摘掉的 `__initProps` 键数（spec §8.9 F8）。 */
    private final AtomicLong purged = new AtomicLong();

    ModuleCache(CompileScope base, ClassLoader baseLoader, FcgiConfig config) {
        this.base = base;
        this.baseLoader = baseLoader;
        this.config = config;
        this.generation = newGeneration(new LinkedHashMap<String, ModuleEntity>(),
                new LinkedHashMap<String, Stamp>());
    }

    /** 代次 id 递增 + scope 重建；调用方保证 maps 之后不再改。 */
    private Generation newGeneration(Map<String, ModuleEntity> modules, Map<String, Stamp> stamps) {
        CompileScope scope = new CompileScope(base);
        // 每代一个独立 RuntimeClassLoader：§7.5 的结论——共用 base 的 loader 会把生成的类
        // 永久挂在进程级 loader 上。代次被换掉后，它持有的类随它一起变垃圾。
        scope.setNativeClassLoader(baseLoader);
        scope.moduleMap.putAll(modules);
        return new Generation(++nextGenerationId, scope, modules, stamps);
    }

    /**
     * 取本次请求可用的代次：先按 {@code --cache-validate} 校验，命中的过期条目单独摘除（不是整代清空，
     * 依据 F3——scope 层没有别的表引用旧模块），再检查轮换预算。
     */
    Generation acquire(String scriptPath) {
        requests.incrementAndGet();
        Generation g = generation;

        if (config.cacheRotateRequests > 0 && requests.get() % config.cacheRotateRequests == 0) {
            rotate("request-budget");
            g = generation;
        }

        if (g.modules.size() > config.cacheMaxModules) {
            rotate("overflow");
            g = generation;
        }

        if (g.modules.containsKey(scriptPath)) {
            entryHits.incrementAndGet();
        } else {
            entryMisses.incrementAndGet();
        }

        if (config.cacheValidate != CacheValidate.NONE) {
            Map<String, Stamp> stale = selectStale(g, scriptPath);
            if (!stale.isEmpty()) {
                invalidations.addAndGet(stale.size());
                g = drop(g, stale.keySet());
            }
        }
        return g;
    }

    private Map<String, Stamp> selectStale(Generation g, String scriptPath) {
        Map<String, Stamp> stale = null;
        if (config.cacheValidate == CacheValidate.ENTRY) {
            Stamp s = g.stamps.get(scriptPath);
            if (s != null && changed(s, scriptPath)) {
                stale = new HashMap<>();
                stale.put(scriptPath, s);
            }
            return stale == null ? Collections.<String, Stamp>emptyMap() : stale;
        }
        for (Map.Entry<String, Stamp> e : g.stamps.entrySet()) {
            if (changed(e.getValue(), e.getKey())) {
                if (stale == null) {
                    stale = new HashMap<>();
                }
                stale.put(e.getKey(), e.getValue());
            }
        }
        return stale == null ? Collections.<String, Stamp>emptyMap() : stale;
    }

    /**
     * mtime 为 0 = 这个 Context 建的时候没有文件信息（{@code Context:17,26}），JPHP 自己的
     * {@code ModuleManager:36} 也是同样判据跳过校验，这里保持一致：不校验，也不因为 stat 不到就作废。
     */
    private static boolean changed(Stamp stamp, String path) {
        if (stamp.mtime == 0) {
            return false;
        }
        File f = new File(path);
        long mtime = f.lastModified();
        if (mtime == 0L) {
            return !f.exists();      // 文件没了 → 条目作废；lastModified 拿不到但存在 → 看不见变化，保守放过
        }
        return mtime != stamp.mtime || f.length() != stamp.size;
    }

    /** 每请求一个派生 scope（带本代次的只读视图），loader 仍是每请求独立。 */
    CompileScope newRequestScope(Generation g) {
        CachedScope sub = new CachedScope(g.scope, g.modules.keySet());
        sub.setNativeClassLoader(baseLoader);
        return sub;
    }

    /**
     * 请求收尾：把本请求新编译出来的模块并进下一代。空新增直接返回（稳态即这条路，无锁无分配）。
     */
    void harvest(Generation used, CompileScope sub) {
        Map<String, ModuleEntity> fresh = null;
        for (Map.Entry<String, ModuleEntity> e : sub.moduleMap.entrySet()) {
            if (!used.modules.containsKey(e.getKey())) {
                if (fresh == null) {
                    fresh = new LinkedHashMap<>();
                }
                fresh.put(e.getKey(), e.getValue());
            } else {
                moduleHits.incrementAndGet();
            }
        }
        if (fresh == null) {
            maybeLogStats();
            return;
        }

        synchronized (writeLock) {
            Generation cur = generation;
            Map<String, ModuleEntity> modules = new LinkedHashMap<>(cur.modules);
            Map<String, Stamp> stamps = new LinkedHashMap<>(cur.stamps);
            boolean added = false;
            for (Map.Entry<String, ModuleEntity> e : fresh.entrySet()) {
                if (modules.containsKey(e.getKey())) {
                    continue;     // 别的请求先一步收割了同一文件，保留它那份（同源同字节码）
                }
                modules.put(e.getKey(), e.getValue());
                stamps.put(e.getKey(), stampOf(e.getValue(), e.getKey()));
                added = true;
            }
            if (!added) {
                maybeLogStats();
                return;
            }
            harvested.addAndGet(fresh.size());
            publish(newGeneration(modules, stamps), "harvest(+" + fresh.size() + ")");
        }
        maybeLogStats();
    }

    /**
     * {@code ClassEntity.__initProps} 的反射句柄。只解析一次；拿不到（引擎改了字段名）就返回 null，
     * 由 {@link #snapshot()} 如实报成 {@code purge=unavailable}，不静默当成"没有这个表"。
     */
    private static final Field INIT_PROPS = resolveInitProps();

    private static Field resolveInitProps() {
        try {
            Field f = ClassEntity.class.getDeclaredField("__initProps");
            f.setAccessible(true);
            return f;
        } catch (NoSuchFieldException | RuntimeException e) {
            return null;
        }
    }

    /**
     * 请求收尾摘 env 键（spec §8.9 F8）。摘的是本请求那一个键，不是整张表——
     * 同一代次此刻可能正被别的连接用，清表会把他们的静态属性快照打掉。
     *
     * <p>与读侧的并发是安全的：{@code getInitProperties:894} 的 {@code get} 在锁外，
     * 摘键与它竞态最坏是让对方 miss 一次、进 {@code synchronized(__initProps)} 重算，
     * 语义不受影响（props 是类的初始值快照，重算结果相同）。
     *
     * <p>{@code closures}/{@code generators} 也要摘：两者 {@code extends ClassEntity}，
     * 各自带同一张表，而闭包实体是随模块一起被缓存复用的。
     */
    void forgetEnvironment(Environment env, Collection<ModuleEntity> modules) {
        if (env == null || INIT_PROPS == null || modules == null) {
            return;
        }
        long removed = 0;
        for (ModuleEntity module : modules) {
            if (module == null) {
                continue;
            }
            removed += forgetClasses(env, module.getClasses());
            removed += forgetClasses(env, module.getClosures());
            removed += forgetClasses(env, module.getGenerators());
        }
        if (removed > 0) {
            purged.addAndGet(removed);
        }
    }

    private static long forgetClasses(Environment env, Collection<? extends ClassEntity> classes) {
        if (classes == null) {
            return 0;
        }
        long removed = 0;
        for (ClassEntity clazz : classes) {
            if (clazz == null) {
                continue;
            }
            Object table;
            try {
                table = INIT_PROPS.get(clazz);
            } catch (IllegalAccessException e) {
                return removed;   // setAccessible 之后仍不可达：这版引擎不该继续摘
            }
            if (!(table instanceof Map)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<Environment, ?> props = (Map<Environment, ?>) table;
            synchronized (props) {
                if (props.remove(env) != null) {
                    removed++;
                }
            }
        }
        return removed;
    }

    private static Stamp stampOf(ModuleEntity module, String path) {
        long mtime = module.getContext().getLastModified();
        return new Stamp(mtime, mtime == 0L ? 0L : new File(path).length());
    }

    /** 失效是"摘掉变过的条目"，整代保留其余缓存（COW 拷贝时跳过）。 */
    private Generation drop(Generation g, Set<String> keys) {
        synchronized (writeLock) {
            Generation cur = generation;
            Map<String, ModuleEntity> modules = new LinkedHashMap<>(cur.modules);
            Map<String, Stamp> stamps = new LinkedHashMap<>(cur.stamps);
            for (String k : keys) {
                modules.remove(k);
                stamps.remove(k);
            }
            Generation next = newGeneration(modules, stamps);
            publish(next, "invalidate(" + keys.size() + ")");
            return next;
        }
    }

    private void rotate(String reason) {
        synchronized (writeLock) {
            rotations.incrementAndGet();
            publish(newGeneration(new LinkedHashMap<String, ModuleEntity>(),
                    new LinkedHashMap<String, Stamp>()), "rotate:" + reason);
        }
    }

    /** 只在写锁内调用；换指针即发布，旧代次无人引用就可回收。 */
    private void publish(Generation next, String reason) {
        Generation old = generation;
        generation = next;
        System.out.println("[cache] gen " + old.id + "→" + next.id
                + " modules=" + next.modules.size() + " " + reason);
    }

    private void maybeLogStats() {
        long n = requests.get();
        if (n % config.cacheStatsEvery != 0) {
            return;
        }
        System.out.println("[cache] requests=" + n
                + " entryHits=" + entryHits.get() + " entryMiss=" + entryMisses.get()
                + " moduleHits=" + moduleHits.get() + " harvested=" + harvested.get()
                + " invalidated=" + invalidations.get() + " rotations=" + rotations.get()
                + " purged=" + purged.get()
                + " gen=" + generation.id + " modules=" + generation.modules.size());
    }

    /** 供 {@link Main} 打启动日志、以及测试脚本读当前规模。 */
    public String snapshot() {
        Generation g = generation;
        return "validate=" + config.cacheValidate.option()
                + " purge=" + (INIT_PROPS == null ? "unavailable" : "on")
                + " maxModules=" + config.cacheMaxModules
                + " rotateRequests=" + config.cacheRotateRequests
                + " gen=" + g.id + " modules=" + g.modules.size();
    }

    /** 测试用：强制整代清空（等价于部署后 bump）。 */
    public void invalidateAll() {
        rotate("manual");
    }
}
