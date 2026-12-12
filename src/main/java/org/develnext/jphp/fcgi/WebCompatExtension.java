package org.develnext.jphp.fcgi;

import php.runtime.env.CompileScope;
import php.runtime.ext.support.Extension;
import php.runtime.memory.StringMemory;
import php.runtime.reflection.ConstantEntity;

/**
 * 宿主自带的"最小 web 兼容层"：{@link WebFunctions} 那四个函数，加 {@link RequestStream} 类。
 *
 * <p>刻意保持最小。PHP 标准库的整体补齐属于 L2（标准库兼容层），是下一个 spec 的决策范围；
 * P0 只要协议跑通、这层能出一份自造 demo 的 CGI 响应即可。
 *
 * <p>注册顺序是这套兼容层的胜负手：{@code CompileScope.registerExtension}（{@code :360-376}）
 * 对同名函数是 {@code functionMap.put}，<b>后注册覆盖前注册、不报冲突</b>。
 * {@link JphpBackend} 因此把本扩展放在 zend/json 之后，覆盖才会生效。
 *
 * <p>{@code php://} 协议接管 <b>不</b>放在 {@code onLoad} 里，而是由 {@link JphpBackend}
 * 在建好 env 后显式调用 {@code Stream.registerProtocol}：
 * 核心 {@code CoreExtension.onLoad:141} 同样会把 {@code php} 注册成 MiscStream，
 * 两者都写"每 env 槽位"，胜负取决于 {@code Environment.java:299} 那个扩展遍历顺序。
 * 让宿主代码在扩展循环之外最后执行，才是确定性的。
 */
public class WebCompatExtension extends Extension {

    @Override
    public Status getStatus() {
        return Status.EXPERIMENTAL;
    }

    @Override
    public void onRegister(CompileScope scope) {
        registerFunctions(new WebFunctions());
        // Stream extends BaseObject（Stream.java:36），不是 BaseWrapper，
        // 所以走 registerClass；用 registerWrapperClass 会被 Extension.java:88 的断言拦下
        registerClass(scope, RequestStream.class);
        // PHP_SAPI 常量：JPHP 全仓没有定义过（已 grep 核实），存量代码 `PHP_SAPI === 'cli'` 会踩未定义常量
        scope.registerConstant(new ConstantEntity("PHP_SAPI", StringMemory.valueOf(WebFunctions.SAPI), true));
    }
}
