package org.develnext.jphp.fcgi;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一条物理连接上的 FastCGI 状态机：读记录、攒请求、交给闸门与引擎、回帧。
 *
 * <p>本类只做协议与生命周期，不认识 JPHP（引擎侧只隔着一个 {@link EngineBackend}），
 * 也不做并发——{@link Main} 给每条连接单独一个线程，所以实例内状态无须加锁（spec D1）。
 *
 * <p>下面每个"看着别扭"的细节都是 2026-12-11 直连 {@code /run/php-fpm/www.sock}
 * 实测出来的，不是照抄 RFC：见 {@code docs/jvm-php-fastcgi-contract.md}。
 * <ol>
 *   <li><b>BEGIN_REQUEST 体必须正好 8 字节</b>——0/2/4/6/7/9/10/11/12/16 全部被 fpm 直接 RST，
 *       一个字节都不回。RFC 里写的 8 或 11 字节（带 role 数组）在这里行不通。</li>
 *   <li><b>回帧序是 STDERR → STDOUT → END</b>，成功路径没有 STDERR，也<b>没有</b>空 STDOUT 结束记录。</li>
 *   <li><b>END_REQUEST 的 app_status 恒为 0</b>：{@code exit(1)}、未捕获 fatal、404、403
 *       五条路径实测全是 0。抬成非 0 会让 nginx 直接 502，等于把 PHP 的正常输出判死。</li>
 *   <li><b>protocol_status 与尾部 2 字节是 fpm 的未初始化内存</b>（抓到过 {@code " t"}、
 *       {@code "nt"}、{@code "\np"}），差分时一律不比较，宿主自己发固定值。</li>
 * </ol>
 */
public final class FcgiConnection implements Runnable {

    /** 实测唯一被接受的 BEGIN_REQUEST 体长（role u16 + flags u8 + reserved 5）。 */
    private static final int BEGIN_BODY_LEN = 8;

    private final Socket socket;
    private final FcgiConfig cfg;
    private final CgiEnv cgiEnv;
    private final EngineBackend engine;

    private FcgiTransport transport;

    /** 当前正在攒的请求；-1 表示连接空闲。MPXS_CONNS 报 0，所以同一时刻最多一个。 */
    private int pendingId = -1;
    private Map<String, String> params;
    private ByteArrayOutputStream stdinBuf;
    private boolean keepConn;
    private int served;
    /** 对端把 BEGIN_REQUEST 写坏了：按 fpm 的做法不回应答、直接复位连接。 */
    private boolean forceReset;

    public FcgiConnection(Socket socket, FcgiConfig cfg, CgiEnv cgiEnv, EngineBackend engine) {
        this.socket = socket;
        this.cfg = cfg;
        this.cgiEnv = cgiEnv;
        this.engine = engine;
    }

    @Override
    public void run() {
        String peer = String.valueOf(socket.getRemoteSocketAddress());
        try {
            // 唯一的超时：记录之间的空闲。请求执行本身不限时（见 FcgiConfig.idleTimeoutMs 的说明）
            socket.setSoTimeout(cfg.idleTimeoutMs > 0 && cfg.idleTimeoutMs < Integer.MAX_VALUE
                    ? (int) cfg.idleTimeoutMs : 0);
            transport = new FcgiTransport(socket);
            FcgiFrame frame;
            while ((frame = transport.read()) != null) {
                if (!dispatch(frame)) {
                    break;
                }
            }
            if (pendingId >= 0) {
                // 半路 EOF：请求没收齐，按协议 nothing to do，丢掉即可
                System.err.println("[host] peer " + peer + " closed mid-request id=" + pendingId);
            }
        } catch (IOException e) {
            // nginx 主动断开、超时、畸形帧都落这里——是连接级事件，不该影响进程
            System.err.println("[host] " + peer + " " + e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            closeQuietly();
        }
    }

    /** @return true 表示继续读下一条记录，false 表示本连接该收尾。 */
    private boolean dispatch(FcgiFrame frame) throws IOException {
        FcgiProtocol.Type type = frame.type;
        if (type == null) {
            // 实测 fpm 对未知类型（发过 type=99）是静默忽略；宿主按 RFC 回 UNKNOWN_TYPE，
            // 这是有意分歧，见 README
            transport.unknownType(frame.rawType);
            return true;
        }
        switch (type) {
            case BEGIN_REQUEST:
                return onBeginRequest(frame);
            case PARAMS:
                if (owns(frame)) {
                    if (!frame.isEmpty()) {
                        FcgiFrame.readPairs(frame.content, params);   // 空记录 = 参数段结束，无须额外状态
                    }
                }
                return true;
            case STDIN:
                return onStdin(frame);
            case DATA:
                // 实测 fpm 收到请求中段的 DATA 也静默忽略；我们从不下发 DATA，所以同样丢弃
                return true;
            case ABORT_REQUEST:
                if (frame.requestId == pendingId) {
                    System.err.println("[host] ABORT_REQUEST id=" + frame.requestId
                            + " (单线程宿主只在记录边界看得见它，请求已开始跑就无从打断)");
                    pendingId = -1;
                }
                return true;
            case GET_VALUES:
                transport.getValuesResult(frame.content);
                return true;
            default:
                // STDOUT/STDERR/END_REQUEST/GET_VALUES_RESULT 是应答方向，客户端发过来属于协议错
                transport.unknownType(frame.rawType);
                return true;
        }
    }

    private boolean onBeginRequest(FcgiFrame frame) throws IOException {
        if (frame.content.length != BEGIN_BODY_LEN) {
            System.err.println("[host] BEGIN_REQUEST contentLen=" + frame.content.length
                    + " != " + BEGIN_BODY_LEN + " -> 不回应答，复位连接（fpm 实测同此）");
            forceReset = true;
            return false;
        }
        int role = ((frame.content[0] & 0xff) << 8) | (frame.content[1] & 0xff);
        int flags = frame.content[2] & 0xff;
        keepConn = (flags & FcgiProtocol.FLAG_KEEP_CONN) != 0;

        if (FcgiProtocol.Role.of(role) != FcgiProtocol.Role.RESPONDER) {
            // 实测 fpm 会无视 role 照常响应（AUTHORIZER 也当 RESPONDER 跑）。
            // 宿主按 RFC 拒绝且不拆连接：把"角色没实现"和"脚本没跑"混在一起更难排查。
            System.err.println("[host] role=" + role + " 不是 RESPONDER -> UNKNOWN_ROLE（与 fpm 的有意分歧）");
            transport.endRequest(frame.requestId, 0, FcgiProtocol.ProtoStatus.UNKNOWN_ROLE);
            return true;
        }
        if (pendingId >= 0) {
            // 我们上报 FCGI_MPXS_CONNS=0，所以对端不该并发复用同一请求号段
            System.err.println("[host] BEGIN id=" + frame.requestId + " 撞上未完成 id=" + pendingId
                    + " -> CANT_MPX_CONN");
            transport.endRequest(frame.requestId, 0, FcgiProtocol.ProtoStatus.CANT_MPX_CONN);
            return true;
        }
        pendingId = frame.requestId;
        params = new LinkedHashMap<>();
        stdinBuf = new ByteArrayOutputStream();
        return true;
    }

    private boolean onStdin(FcgiFrame frame) throws IOException {
        if (!owns(frame)) {
            return true;
        }
        if (!frame.isEmpty()) {
            stdinBuf.write(frame.content);
            return true;
        }
        // 空 STDIN = 请求体结束，可以跑了
        int id = pendingId;
        pendingId = -1;
        serve(id);
        served++;
        if (!keepConn) {
            return false;          // 实测 flags=0 时 fpm 发完 END 就关连接
        }
        if (cfg.maxRequestsPerConnection > 0 && served >= cfg.maxRequestsPerConnection) {
            System.out.println("[host] served=" + served + " 达到 max-requests，关连接让 nginx 重连");
            return false;
        }
        return true;
    }

    /** 记录是不是当前待处理请求发来的（无主记录按实测口径忽略）。 */
    private boolean owns(FcgiFrame frame) {
        if (pendingId < 0 || frame.requestId != pendingId) {
            System.err.println("[host] 收到无主 " + frame.type + " id=" + frame.requestId
                    + "（pending=" + pendingId + "），忽略");
            return false;
        }
        return true;
    }

    /** 闸门 + 引擎 + 回帧。异常一律在内部收口，连接活不到最后也算失败但不外抛。 */
    private void serve(int id) throws IOException {
        WebRequest request = new WebRequest(id, params, stdinBuf.toByteArray());
        long start = System.nanoTime();
        HttpResponse res;
        try {
            if (cgiEnv.prepare(request, cfg)) {
                res = engine.handle(request);
            } else {
                res = request.blocked;
            }
        } catch (Throwable t) {
            // EngineBackend 承诺不外抛；真抛了就是引擎的 bug，就地变成 500，别把连接或进程带走
            res = new HttpResponse();
            res.status = 500;
            res.log = ("jphp: engine threw " + t.getClass().getName() + ": " + t.getMessage() + "\n")
                    .getBytes(StandardCharsets.UTF_8);
            t.printStackTrace();
        }

        if (res.log != null && res.log.length > 0) {
            System.err.write(res.log, 0, res.log.length);
            System.err.flush();
        }
        // 顺序实测：STDERR → STDOUT → END；成功路径没有 STDERR，也没有空 STDOUT 结束记录
        if (res.stderr != null && res.stderr.length > 0) {
            transport.stderr(id, res.stderr);
        }
        byte[] stream = res.toCgiStream();
        transport.stdout(id, stream);
        transport.endRequest(id, 0, FcgiProtocol.ProtoStatus.REQUEST_COMPLETE);

        System.out.println("req=" + id
                + " script=" + lastSegment(request.param("SCRIPT_FILENAME"))
                + " status=" + res.status
                + " bytes=" + stream.length
                + " ms=" + ((System.nanoTime() - start) / 1_000_000L));
    }

    private static String lastSegment(String path) {
        if (path == null || path.isEmpty()) {
            return "-";
        }
        int cut = path.lastIndexOf('/');
        return cut < 0 ? path : path.substring(cut + 1);
    }

    private void closeQuietly() {
        try {
            if (forceReset) {
                // 尽量贴近 fpm 的"直接 RST"。内核是否真发 RST 取决于接收缓冲里有没有未读数据，
                // 所以这里只保证"不回应答、立即拆连接"这个可观察行为
                socket.setSoLinger(true, 0);
            } else if (transport != null) {
                transport.close();
            }
        } catch (IOException ignore) {
            // 已经要关了，无须再报
        }
        try {
            socket.close();
        } catch (IOException ignore) {
        }
    }
}
