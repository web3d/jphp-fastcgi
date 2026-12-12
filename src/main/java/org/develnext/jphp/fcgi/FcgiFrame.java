package org.develnext.jphp.fcgi;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 一条 FastCGI 记录：8 字节头 + contentLen 字节负载（+ padLen 补齐到 8 的倍数）。
 * 协议层只认 byte[]，不知道 JPHP 存在。
 */
public final class FcgiFrame {

    public static final int HEADER_LEN = 8;

    public final int rawType;
    /** 未知类型时为 null，由连接层回 UNKNOWN_TYPE。 */
    public final FcgiProtocol.Type type;
    public final int requestId;
    public final byte[] content;

    public FcgiFrame(FcgiProtocol.Type type, int requestId, byte[] content) {
        this(type.value(), type, requestId, content);
    }

    public FcgiFrame(int rawType, FcgiProtocol.Type type, int requestId, byte[] content) {
        this.rawType = rawType;
        this.type = type;
        this.requestId = requestId;
        this.content = content == null ? new byte[0] : content;
    }

    /** 从流里读一条记录；连接干净关闭（两条记录之间遇到 EOF）返回 null。 */
    public static FcgiFrame read(DataInputStream in) throws IOException {
        int version;
        try {
            version = in.readUnsignedByte();
        } catch (EOFException eof) {
            return null;                       // 对端在记录边界关闭：正常
        }
        if (version != FcgiProtocol.VERSION) {
            throw new IOException("bad FastCGI version: " + version);
        }
        int rawType = in.readUnsignedByte();
        int requestId = in.readUnsignedShort();
        int contentLen = in.readUnsignedShort();
        int padLen = in.readUnsignedByte();
        in.readUnsignedByte();                 // reserved2

        byte[] content = new byte[contentLen];
        in.readFully(content);                 // 声明长度超过实际 -> EOFException，调用方按半包丢弃
        if (padLen > 0) {
            in.skipBytes(padLen);
        }
        return new FcgiFrame(rawType, FcgiProtocol.Type.of(rawType), requestId, content);
    }

    /** 把记录写到流上，自动补 pad。负载超过 64KB 必须由调用方先切分。 */
    public void write(OutputStream out) throws IOException {
        int len = content.length;
        if (len > FcgiProtocol.MAX_CONTENT) {
            throw new IOException("content too long for one record: " + len);
        }
        int pad = (8 - (len & 7)) & 7;
        out.write(FcgiProtocol.VERSION);
        out.write(rawType);
        out.write((requestId >> 8) & 0xff);
        out.write(requestId & 0xff);
        out.write((len >> 8) & 0xff);
        out.write(len & 0xff);
        out.write(pad);
        out.write(0);
        out.write(content);
        if (pad > 0) {
            out.write(new byte[pad]);
        }
    }

    /** content 是否是「空负载」——空 PARAMS / 空 STDIN 表示该段结束。 */
    public boolean isEmpty() {
        return content.length == 0;
    }

    // ---- PARAMS / GET_VALUES 的键值编码 ----
    //
    // 帧内一对的布局是 **两个长度在前、两段数据在后**：nameLen, valueLen, name, value。
    // 这点容易记反（我第一版就写成了 len+data 交替），拿实测帧验证最靠得住：
    // fpm 对 GET_VALUES(FCGI_MPXS_CONNS) 的应答体是
    //     0f 01 46 43 47 49 ... ("FCGI_MPXS_CONNS") 30
    // 即 nameLen=15、valueLen=1，两个长度字节紧挨着。

    /**
     * 写一个长度前缀。FastCGI 1.5：{@code <128} 用 1 字节；否则 4 字节——
     * 首字节最高位置 1、低 7 位是长度最高 7 位，后接 3 字节大端。
     * （spec §2.1 早先写的「双字节」是口误，nginx/php-cgi 都是 4 字节。）
     */
    public static void writeLength(ByteArrayOutputStream out, int len) {
        if (len < 128) {
            out.write(len);
        } else {
            out.write(0x80 | ((len >>> 24) & 0x7f));
            out.write((len >> 16) & 0xff);
            out.write((len >> 8) & 0xff);
            out.write(len & 0xff);
        }
    }

    public static void writePair(ByteArrayOutputStream out, String name, String value) {
        byte[] n = bytes(name);
        byte[] v = bytes(value);
        writeLength(out, n.length);
        writeLength(out, v.length);
        out.writeBytes(n);
        out.writeBytes(v);
    }

    /** 解析一条 PARAMS（或 GET_VALUES）记录里的全部键值；尾部残缺时按已读部分宽松接受。 */
    public static void readPairs(byte[] content, Map<String, String> into) {
        int p = 0;
        while (p < content.length) {
            int[] nr = readLength(content, p);
            if (nr == null) {
                return;
            }
            p = nr[0];
            int[] vr = readLength(content, p);
            if (vr == null) {
                return;
            }
            p = vr[0];
            int nameLen = nr[1];
            int valLen = vr[1];
            if (p + nameLen + valLen > content.length) {
                return;                        // 声明长度超出记录体：按已读部分接受，不猜
            }
            String name = new String(content, p, nameLen, StandardCharsets.UTF_8);
            p += nameLen;
            into.put(name, new String(content, p, valLen, StandardCharsets.UTF_8));
            p += valLen;
        }
    }

    /** 返回 {新位置, 长度}，越界返回 null。 */
    private static int[] readLength(byte[] b, int p) {
        if (p >= b.length) {
            return null;
        }
        int first = b[p] & 0xff;
        if ((first & 0x80) == 0) {
            return new int[]{p + 1, first};
        }
        if (p + 4 > b.length) {
            return null;
        }
        int len = ((first & 0x7f) << 24)
                | ((b[p + 1] & 0xff) << 16)
                | ((b[p + 2] & 0xff) << 8)
                | (b[p + 3] & 0xff);
        return new int[]{p + 4, len};
    }

    private static byte[] bytes(String s) {
        return s == null ? new byte[0] : s.getBytes(StandardCharsets.UTF_8);
    }
}
