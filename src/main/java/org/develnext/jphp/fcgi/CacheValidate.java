package org.develnext.jphp.fcgi;

/**
 * 模块缓存的失效校验范围（spec §8.3）。用枚举而不是裸字符串，是因为它是业务语义常量：
 * 三种取值分别对应 php-fpm opcache 的三种配置形态，差分口径要能说清"我们在模拟哪一个"。
 */
public enum CacheValidate {

    /** 每请求 stat 代次内所有已缓存路径 ≈ {@code validate_timestamps=1, revalidate_freq=0}。缺省。 */
    ALL("all"),

    /** 只 stat 入口脚本；include 链上的改动看不见，部署后要靠轮换/重启生效。 */
    ENTRY("entry"),

    /** 不 stat ≈ {@code validate_timestamps=0}。 */
    NONE("none");

    private final String option;

    CacheValidate(String option) {
        this.option = option;
    }

    public String option() {
        return option;
    }

    /** 非法取值返回 null，由调用方决定怎么报错（这里不做静默兜底）。 */
    public static CacheValidate of(String value) {
        if (value == null) {
            return null;
        }
        for (CacheValidate v : values()) {
            if (v.option.equalsIgnoreCase(value)) {
                return v;
            }
        }
        return null;
    }
}
