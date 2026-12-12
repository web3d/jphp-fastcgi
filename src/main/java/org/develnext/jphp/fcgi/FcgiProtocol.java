package org.develnext.jphp.fcgi;

/**
 * FastCGI 协议常量（全部枚举化，禁止裸整型散落）。
 * 取值来自本机 php-cgi 8.5.12 的实测应答，见 docs/jvm-php-fastcgi-design.md 第 3 节。
 */
public final class FcgiProtocol {

    /** 协议版本，实测恒为 1。 */
    public static final int VERSION = 1;

    /** 记录头长度（version/type/requestId/contentLen/padLen/reserved2）。 */
    public static final int HEADER_LEN = 8;

    /** 单条记录负载上限（contentLen 是 UInt16）。 */
    public static final int MAX_CONTENT = 0xffff;

    /**
     * 输出记录的分片大小，对齐实测 php-fpm 8.5.12：107 KB 响应切成 13×8184 + 566。
     * 8184 = 8192 − {@link #HEADER_LEN}，即 fpm 按「8K 写缓冲扣掉头」定长分片。
     * 协议允许到 {@link #MAX_CONTENT}，但分片尺寸与基线一致能让差分抓到真正的字节差异，
     * 而不是把「记录边界不同」误报成「输出不同」。
     */
    public static final int OUT_CHUNK = 8184;

    /** BEGIN_REQUEST.flags —— 保持连接。 */
    public static final int FLAG_KEEP_CONN = 1;

    /** PARAMS/GET_VALUES 中长度字段的最高位标记（>=128 时改用 4 字节大端）。 */
    public static final int LENGTH_OF_BIG_ENDIAN = 0x80000000;

    private FcgiProtocol() {
    }

    /** 记录类型。 */
    public enum Type {
        BEGIN_REQUEST(1),
        ABORT_REQUEST(2),
        END_REQUEST(3),
        PARAMS(4),
        STDIN(5),
        STDOUT(6),
        STDERR(7),
        DATA(8),
        GET_VALUES(9),
        GET_VALUES_RESULT(10),
        UNKNOWN_TYPE(11);

        private final int value;

        Type(int value) {
            this.value = value;
        }

        public int value() {
            return value;
        }

        /** 未知类型返回 null，由调用方回 UNKNOWN_TYPE。 */
        public static Type of(int value) {
            for (Type t : values()) {
                if (t.value == value) {
                    return t;
                }
            }
            return null;
        }
    }

    /** 角色，本宿主只实现 RESPONDER。 */
    public enum Role {
        RESPONDER(1),
        AUTHORIZER(2),
        FILTER(3);

        private final int value;

        Role(int value) {
            this.value = value;
        }

        public int value() {
            return value;
        }

        public static Role of(int value) {
            for (Role r : values()) {
                if (r.value == value) {
                    return r;
                }
            }
            return null;
        }
    }

    /** END_REQUEST 的协议层状态。 */
    public enum ProtoStatus {
        REQUEST_COMPLETE(0),
        CANT_MPX_CONN(1),
        OVERLOADED(2),
        UNKNOWN_ROLE(3);

        private final int value;

        ProtoStatus(int value) {
            this.value = value;
        }

        public int value() {
            return value;
        }
    }

    /** GET_VALUES 应答里上报的键。 */
    public enum ManagedValue {
        FCGI_MAX_CONNS,
        FCGI_MAX_PROCS,
        FCGI_MPXS_CONNS
    }
}
