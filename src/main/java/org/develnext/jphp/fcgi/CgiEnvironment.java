package org.develnext.jphp.fcgi;

import php.runtime.env.CompileScope;
import php.runtime.env.Context;
import php.runtime.env.Environment;
import php.runtime.reflection.ModuleEntity;

import java.io.IOException;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * 每请求一个，唯一职责：让同一请求内对同一模块的第二次导入变成幂等返回（spec §8.8 F7）。
 *
 * <p>为什么需要它：{@code Environment.registerModule:1293-1295} 的重复声明检查只看类名
 * （{@code classMap.put(lower) != null} 就报 {@code Cannot redeclare class}），不比较模块身份。
 * 缓存开着且文件已改时，{@code ModuleManager.fetchModule:33-35} 的 mtime 比对必然失败，
 * 于是同一个 env 会对同一个 {@code ModuleEntity} 调两次 {@code importModule → registerModule}
 * ——冷编译路径靠 {@code ModuleManager} 的 per-env 短路躲过了这一步，我们躲不过（F4 的拦截
 * 正是为了不让它逐出重编）。实测现象：TC-85 的第二次请求 500，日志
 * {@code Cannot redeclare class CtCounter}，而 {@code validate=all} 与 {@code --module-cache=off}
 * 两个实例同语料都是 200。
 *
 * <p>副作用是白送的性质：一个请求看到的是同一模块的同一份字节码，即便脚本运行期间文件被改、
 * 或同一个文件经两个别名路径被 include 两次——请求级快照，与 fpm 的 opcache 行为一致。
 * 脚本体照样重跑（{@code Environment.__import:1385-1412} 拿到 module 后照常 include），
 * 少掉的只是一次必然误判的重复注册。
 */
final class CgiEnvironment extends Environment {

    /** 键 = {@code Context.getModuleName()}，与 {@code Environment.importModule:1247} 同一口径。 */
    private final Map<String, ModuleEntity> imported = new HashMap<>();

    CgiEnvironment(CompileScope scope, OutputStream output) {
        super(scope, output);
    }

    @Override
    public ModuleEntity importModule(Context context) throws Throwable {
        String name = moduleName(context);
        if (name != null) {
            ModuleEntity known = imported.get(name);
            if (known != null) {
                return known;
            }
        }
        ModuleEntity module = super.importModule(context);
        if (name != null && module != null) {
            imported.put(name, module);
        }
        return module;
    }

    /** getModuleName 会抛 IOException；取不到名字就当没这个名字，退化成"不去重"，不比现状差。 */
    private static String moduleName(Context context) {
        try {
            return context.getModuleName();
        } catch (IOException e) {
            return null;
        }
    }
}
