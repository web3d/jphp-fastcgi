// 模块缓存压测驱动（spec §8.6 TC-87 的取数侧）。
//
// 和 fcgi-client.cjs 分开写，是为了不动那个差分闸门：差分要的是"一条请求进、帧序列出"，
// 这里要的是"一条连接上打一千次"。复用连接的副作用正是 TC-87 想压的东西——
// CallCache 的 rows 按 env.id 堆叠（spec §8.1 F6），只有请求数上去才看得见它涨不涨。
//
// 用法：node fcgi-soak.cjs --port 9100 --script /abs/path.php --n 1000 [--conns 4]
// 输出：一行 [soak] …；有请求没拿到 END_REQUEST 就以退出码 1 结束。
const net = require('net');

const a = { host: '127.0.0.1', port: '9100', n: '1000', conns: '4', flags: '1' };
{
  const s = process.argv.slice(2);
  for (let i = 0; i < s.length; i++) {
    if (!s[i].startsWith('--')) continue;
    const k = s[i].slice(2).replace(/-([a-z])/g, (m, c) => c.toUpperCase());
    a[k] = s[++i];
  }
}
if (!a.script) { console.error('need --script /abs/path.php'); process.exit(2); }

function rec(type, id, body) {
  body = body || Buffer.alloc(0);
  const h = Buffer.alloc(8);
  h[0] = 1; h[1] = type; h.writeUInt16BE(id, 2); h.writeUInt16BE(body.length, 4);
  h[6] = (8 - (body.length % 8)) % 8;
  return Buffer.concat([h, body, Buffer.alloc(h[6])]);
}
function lenBytes(l) {
  return l < 128 ? Buffer.from([l])
    : Buffer.from([0x80 | ((l >>> 24) & 0x7f), (l >>> 16) & 0xff, (l >>> 8) & 0xff, l & 0xff]);
}
function nv(k, v) {
  const kb = Buffer.from(k), vb = Buffer.from(String(v));
  return Buffer.concat([lenBytes(kb.length), lenBytes(vb.length), kb, vb]);
}

const docroot = a.script.slice(0, a.script.lastIndexOf('/'));
const name = a.script.slice(docroot.length) || '/';
const P = {
  DOCUMENT_ROOT: docroot,
  SCRIPT_FILENAME: a.script,
  SCRIPT_NAME: name,
  DOCUMENT_URI: name,
  REQUEST_URI: name,
  REQUEST_METHOD: 'GET',
  QUERY_STRING: '',
  CONTENT_LENGTH: '0',
  CONTENT_TYPE: 'application/x-www-form-urlencoded',
  SERVER_PROTOCOL: 'HTTP/1.1',
  GATEWAY_INTERFACE: 'CGI/1.1',
  SERVER_NAME: 'localhost',
  SERVER_PORT: a.port,
  REMOTE_ADDR: '127.0.0.1',
  REMOTE_PORT: '5555',
  SERVER_ADDR: '127.0.0.1',
  SERVER_SOFTWARE: 'fcgi-soak',
  REQUEST_SCHEME: 'http',
  REDIRECT_STATUS: '200',
  HTTP_HOST: 'localhost:' + a.port,
  HTTP_USER_AGENT: 'fcgi-soak',
  HTTP_ACCEPT: '*/*',
  HTTP_CONTENT_TYPE: 'application/x-www-form-urlencoded',
  HTTP_CONTENT_LENGTH: '0',
};
let pb = Buffer.alloc(0);
for (const k in P) pb = Buffer.concat([pb, nv(k, P[k])]);

const beginBody = Buffer.alloc(8);
beginBody[1] = 1;                       // role = RESPONDER（u16 BE 的高字节位在第 0 槽）
beginBody[2] = Number(a.flags);         // 1 = FCGI_KEEP_ALIVE

/**
 * 单连接串行流水：一次只有一个请求在飞，收到 END_REQUEST 才发下一个。
 * 每请求换新 id，避免"这个 END 属于哪个 BEGIN"含混。
 */
function pipeline(share) {
  return new Promise((resolve) => {
    const sock = net.connect({ host: a.host, port: Number(a.port) });
    let buf = Buffer.alloc(0);
    let sent = 0;
    let waiting = null;                 // 当前在飞请求的 resolve
    let dead = false;
    const pump = () => {
      while (buf.length >= 8) {
        const type = buf[1];
        const len = buf.readUInt16BE(4);
        const pad = buf[6];
        if (buf.length < 8 + len + pad) return;
        buf = buf.slice(8 + len + pad);
        if (type === 3 && waiting) { const w = waiting; waiting = null; w(); }
      }
    };
    const next = () => {
      if (dead) return;
      if (sent >= share) {
        dead = true;
        if (!sock.destroyed) sock.destroy();
        resolve(sent);
        return;
      }
      const id = ++seq;
      sent++;
      waiting = () => next();
      sock.write(Buffer.concat([rec(1, id, beginBody), rec(4, id, pb), rec(4, id), rec(5, id)]));
    };
    sock.on('connect', next);
    sock.on('data', (d) => { buf = Buffer.concat([buf, d]); if (waiting) pump(); });
    sock.on('close', () => { dead = true; resolve(sent); });   // 中途被掐：只算已完成的
    sock.on('error', () => { /* close 会跟进 */ });
  });
}

let seq = 0;
const total = Number(a.n);
const nconn = Math.max(1, Number(a.conns));
const shares = [];
for (let i = 0; i < nconn; i++) shares.push(Math.floor(total / nconn) + (i < total % nconn ? 1 : 0));

(async () => {
  const t0 = Date.now();
  const done = await Promise.all(shares.map(pipeline));
  const ms = Date.now() - t0;
  const got = done.reduce((x, y) => x + y, 0);
  const fail = total - got;
  console.log('[soak] script=' + a.script.split('/').pop() + ' port=' + a.port
    + ' conns=' + nconn + ' target=' + total + ' done=' + got + ' fail=' + fail
    + ' ids=' + seq + ' ms=' + ms + ' rps=' + Math.round(got * 1000 / Math.max(1, ms)));
  process.exit(fail > 0 ? 1 : 0);
})();
