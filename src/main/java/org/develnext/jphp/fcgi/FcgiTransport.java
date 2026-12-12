package org.develnext.jphp.fcgi;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 一条物理连接上的 FastCGI 收发端。一个实例只服务一条 TCP 连接，
 * 因此内部状态无需并发保护（见 spec D1：一连接一线程）。
 */
public final class FcgiTransport implements AutoCloseable {

    private final DataInputStream in;
    private final OutputStream out;

    public FcgiTransport(java.net.Socket socket) throws IOException {
        this(new DataInputStream(new java.io.BufferedInputStream(socket.getInputStream())),
                new BufferedOutputStream(socket.getOutputStream()));
    }

    public FcgiTransport(DataInputStream in, OutputStream out) {
        this.in = in;
        this.out = out;
    }

    public FcgiFrame read() throws IOException {
        return FcgiFrame.read(in);
    }

    /** 发 STDOUT：负载按 {@link FcgiProtocol#OUT_CHUNK}（实测 fpm 的 8184）自动切成多条记录。 */
    public void stdout(int requestId, byte[] data) throws IOException {
        stdout(requestId, data, 0, data == null ? 0 : data.length);
    }

    /** 零拷贝入口：给自带缓冲的输出汇用（当前是 {@link RequestContext#body} 的分段读出）。 */
    public void stdout(int requestId, byte[] data, int off, int len) throws IOException {
        writeChunked(FcgiProtocol.Type.STDOUT, requestId, data, off, len);
    }

    public void stderr(int requestId, byte[] data) throws IOException {
        writeChunked(FcgiProtocol.Type.STDERR, requestId, data, 0, data == null ? 0 : data.length);
    }

    /**
     * 按 {@link FcgiProtocol#OUT_CHUNK} 分片写记录。
     * 实测 php-fpm 8.5.12 在成功路径上**不发空 STDOUT 结束记录**，也不发空 STDERR——
     * 一段输出结束就是 END_REQUEST，所以这里 len&lt;=0 时直接什么都不写。
     */
    private void writeChunked(FcgiProtocol.Type type, int requestId, byte[] data, int off, int len) throws IOException {
        if (data == null || len <= 0) {
            return;                            // 空内容不发记录，由 END_REQUEST 收尾（实测行为）
        }
        int end = off + len;
        while (off < end) {
            int n = Math.min(FcgiProtocol.OUT_CHUNK, end - off);
            new FcgiFrame(type, requestId, java.util.Arrays.copyOfRange(data, off, off + n)).write(out);
            off += n;
        }
    }

    /**
     * END_REQUEST：appStatus UInt32 + protocolStatus UInt16 + 2 字节 reserved，len 恒为 8。
     */
    public void endRequest(int requestId, int appStatus, FcgiProtocol.ProtoStatus protoStatus) throws IOException {
        byte[] b = new byte[8];
        b[0] = (byte) ((appStatus >>> 24) & 0xff);
        b[1] = (byte) ((appStatus >>> 16) & 0xff);
        b[2] = (byte) ((appStatus >>> 8) & 0xff);
        b[3] = (byte) (appStatus & 0xff);
        b[4] = (byte) ((protoStatus.value() >>> 8) & 0xff);
        b[5] = (byte) (protoStatus.value() & 0xff);
        new FcgiFrame(FcgiProtocol.Type.END_REQUEST, requestId, b).write(out);
        out.flush();
    }

    /**
     * 应答一条 GET_VALUES 查询。实测 php-fpm 8.5.12 的口径：
     * 一问一答（每条查询回一条 GET_VALUES_RESULT），且**只回它认得的键**——
     * 问 FCGI_MAX_CONNS / FCGI_MAX_PROCS 时回的是 len=0 的空记录，
     * 只有 FCGI_MPXS_CONNS 带值（且是 "0"：一条连接同一时刻只跑一个请求）。
     *
     * <p>宿主不必和 fpm 报同样的数字（连接数由 {@link FcgiConfig#maxConcurrentConnections}
     * 决定，nginx 也不会据此改行为），但「只回认识的键」这条要照做：
     * 差分脚本按记录序列比对，多回两条键会立刻变成假性差异。
     */
    public void getValuesResult(byte[] queryContent) throws IOException {
        java.util.Map<String, String> asked = new java.util.LinkedHashMap<>();
        FcgiFrame.readPairs(queryContent, asked);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        if (asked.containsKey(FcgiProtocol.ManagedValue.FCGI_MPXS_CONNS.name())) {
            FcgiFrame.writePair(bo, FcgiProtocol.ManagedValue.FCGI_MPXS_CONNS.name(), "0");
        }
        new FcgiFrame(FcgiProtocol.Type.GET_VALUES_RESULT, 0, bo.toByteArray()).write(out);
        out.flush();
    }

    /** 未知记录类型：负载首字节回原 type，requestId 按协议置 0。 */
    public void unknownType(int rawType) throws IOException {
        new FcgiFrame(FcgiProtocol.Type.UNKNOWN_TYPE, 0, new byte[]{(byte) rawType}).write(out);
        out.flush();
    }

    /** 把 CGI 参数表编成若干条 PARAMS 记录发出去（测试客户端与自检用）。 */
    public void writeParams(int requestId, Map<String, String> params) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        for (Map.Entry<String, String> e : params.entrySet()) {
            FcgiFrame.writePair(bo, e.getKey(), e.getValue());
            if (bo.size() > 32768) {          // 留足余量，单条不超过 64KB
                new FcgiFrame(FcgiProtocol.Type.PARAMS, requestId, bo.toByteArray()).write(out);
                bo.reset();
            }
        }
        if (bo.size() > 0) {
            new FcgiFrame(FcgiProtocol.Type.PARAMS, requestId, bo.toByteArray()).write(out);
        }
        new FcgiFrame(FcgiProtocol.Type.PARAMS, requestId, new byte[0]).write(out);  // 空记录 = 参数结束
    }

    public void writeStdin(int requestId, byte[] body) throws IOException {
        writeChunked(FcgiProtocol.Type.STDIN, requestId, body, 0, body == null ? 0 : body.length);
        new FcgiFrame(FcgiProtocol.Type.STDIN, requestId, new byte[0]).write(out);   // 空记录 = 体结束
    }

    public void flush() throws IOException {
        out.flush();
    }

    public static byte[] utf8(String s) {
        return s == null ? new byte[0] : s.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        try {
            out.flush();
        } catch (IOException ignore) {
            // 连接可能已被对端关闭
        }
        try {
            in.close();
        } catch (IOException ignore) {
        }
        try {
            out.close();
        } catch (IOException ignore) {
        }
    }
}
