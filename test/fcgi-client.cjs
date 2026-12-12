// 裸 FastCGI 客户端：一条请求进、帧序列出，用于和 php-fpm 做逐字节差分。
//
// 为什么不用 curl：差分要看的是 FCGI 记录层（记录类型、id、分片尺寸、END 的 app_status），
// nginx 会把这些全抹平；只有直连才能验证宿主协议层写没写错。
// 两个传输端都支持：--sock /run/php-fpm/www.sock（基线，需要 root）或 --host/--port（宿主）。
//
// 用法：
//   node fcgi-client.cjs --sock /run/php-fpm/www.sock --script /var/www/a.php [--qs a=1] [--body x=1]
//   node fcgi-client.cjs --port 9100 --script /var/www/a.php --dump /tmp/a.bin
//   可选：--flags 1 --id 1 --begin-len 8 --extra '{"PATH_INFO":"/x"}' --no-params-end --no-stdin-end
const net = require('net');

const TYPES = {
  1: 'BEGIN', 2: 'ABORT', 3: 'END', 4: 'PARAMS', 5: 'STDIN', 6: 'STDOUT',
  7: 'STDERR', 8: 'DATA', 9: 'GET_VALUES', 10: 'GV_RESULT', 11: 'UNKNOWN',
};

function argv() {
  const a = { flags: 1, id: 1, beginLen: 8, host: '127.0.0.1', port: '9100', method: 'GET' };
  const s = process.argv.slice(2);
  for (let i = 0; i < s.length; i++) {
    const k = s[i];
    if (!k.startsWith('--')) continue;
    const name = k.slice(2);
    if (['no-params-end', 'no-stdin-end', 'raw-stdout'].includes(name)) { a[name] = true; continue; }
    a[name.replace(/-([a-z])/g, (m, c) => c.toUpperCase())] = s[++i];
  }
  return a;
}

function rec(type, id, body) {
  body = body || Buffer.alloc(0);
  const h = Buffer.alloc(8);
  h[0] = 1; h[1] = type; h.writeUInt16BE(id, 2); h.writeUInt16BE(body.length, 4);
  h[6] = (8 - (body.length % 8)) % 8;
  return Buffer.concat([h, body, Buffer.alloc(h[6])]);
}

/** FastCGI 1.5 的长度前缀：<128 用 1 字节，否则 4 字节且首字节最高位置 1。 */
function lenBytes(l) {
  return l < 128 ? Buffer.from([l])
    : Buffer.from([0x80 | ((l >>> 24) & 0x7f), (l >>> 16) & 0xff, (l >>> 8) & 0xff, l & 0xff]);
}
function nv(k, v) {
  const kb = Buffer.from(k), vb = Buffer.from(String(v));
  return Buffer.concat([lenBytes(kb.length), lenBytes(vb.length), kb, vb]);
}

function cgiParams(o) {
  const script = o.script;
  const docroot = o.docroot || script.slice(0, script.lastIndexOf('/'));
  const name = script.slice(docroot.length) || '/';
  const qs = o.qs || '';
  const body = Buffer.from(o.body || '');
  const P = {
    DOCUMENT_ROOT: docroot,
    SCRIPT_FILENAME: script,
    SCRIPT_NAME: name,
    DOCUMENT_URI: name,
    REQUEST_URI: qs ? name + '?' + qs : name,
    REQUEST_METHOD: o.method || 'GET',
    QUERY_STRING: qs,
    CONTENT_LENGTH: body.length ? String(body.length) : (o.contentLength !== undefined ? o.contentLength : '0'),
    CONTENT_TYPE: o.ct === undefined ? 'application/x-www-form-urlencoded' : o.ct,
    SERVER_PROTOCOL: 'HTTP/1.1',
    GATEWAY_INTERFACE: 'CGI/1.1',
    SERVER_NAME: 'localhost',
    SERVER_PORT: '8100',
    REMOTE_ADDR: '127.0.0.1',
    REMOTE_PORT: '5555',
    SERVER_ADDR: '127.0.0.1',
    SERVER_SOFTWARE: 'fcgi-client',
    REQUEST_SCHEME: 'http',
    REDIRECT_STATUS: '200',
    HTTP_HOST: 'localhost:8100',
    HTTP_USER_AGENT: 'fcgi-client',
    HTTP_ACCEPT: '*/*',
    HTTP_COOKIE: o.cookie || '',
    HTTP_CONTENT_TYPE: o.ct === undefined ? 'application/x-www-form-urlencoded' : o.ct,
    HTTP_CONTENT_LENGTH: body.length ? String(body.length) : '0',
  };
  if (o.extra) Object.assign(P, JSON.parse(o.extra));
  let pb = Buffer.alloc(0);
  for (const k in P) pb = Buffer.concat([pb, nv(k, P[k])]);
  return { pb, body };
}

function build(o) {
  const { pb, body } = cgiParams(o);
  const beginBody = Buffer.alloc(Math.max(0, o.beginLen));
  if (o.beginLen >= 8) {
    beginBody[1] = o.role ? Number(o.role) : 1;   // role u16 BE：1=RESPONDER
    beginBody[2] = Number(o.flags);
  }
  const frames = [rec(1, o.id, beginBody), rec(4, o.id, pb)];
  if (!o.noParamsEnd) frames.push(rec(4, o.id));
  if (body.length) frames.push(rec(5, o.id, body));
  if (!o.noStdinEnd) frames.push(rec(5, o.id));
  return Buffer.concat(frames);
}

function dump(a, b, dropVolatile) {
  let i = 0, n = 0;
  const lines = [];
  const concat = [];
  const errs = [];
  while (i + 8 <= b.length) {
    const t = b[i + 1], id = b.readUInt16BE(i + 2), len = b.readUInt16BE(i + 4), pad = b[i + 6];
    const c = b.slice(i + 8, i + 8 + len);
    let note = '';
    if (t === 3 && len >= 8) {
      // protocol_status 与尾部 2 字节在 fpm 里是未初始化内存，永远不参与比较
      note = ' appStatus=' + c.readUInt32BE(0);
    } else if (t === 6) {
      concat.push(c);
      note = '';
    } else if (t === 7) {
      errs.push(c);
    }
    lines.push('#' + (n++) + ' ' + (TYPES[t] || 'type' + t) + ' id=' + id
      // 归一模式下 STDOUT/STDERR 的字节数不可比：分片边界取决于内容长度，而内容里必然带
      // docroot 路径和引擎版本串。帧序列（类型、顺序、分片个数）仍然逐帧比，长度交给下面的正文 diff。
      + (dropVolatile && (t === 6 || t === 7) ? ' len=(masked)' : ' len=' + len) + note);
    i += 8 + len + pad;
  }
  if (b.length !== i) lines.push('! trailing bytes ' + (b.length - i));
  let out = lines.join('\n') + '\n';
  // 只有闸门会发 STDERR（实测：脚本的 php://stderr、warning、fatal 全不进这条通道），
  // 内容是带绝对路径的 fpm 原文，所以路径必须抹平后才可比
  if (errs.length) {
    out += 'STDERR-CHUNKS=' + errs.length + '\n---- STDERR ----\n' + mask(Buffer.concat(errs).toString('utf8'), a, dropVolatile) + '\n';
  }
  if (concat.length) {
    const body = Buffer.concat(concat);
    out += 'STDOUT-CHUNKS=' + concat.length
      + (dropVolatile ? '' : ' sizes=' + concat.map(x => x.length).join(',')) + '\n';
    out += '---- STDOUT ----\n' + mask(body.toString('utf8'), a, dropVolatile) + '\n';
  }
  return out;
}

/** 抹掉两侧必然不同的字段；a.script 的目录整体替换，路径差异（含闸门消息正文）一次解决。 */
function mask(text, a, dropVolatile) {
  if (!dropVolatile) return text;
  const dir = String(a.script).replace(/\/[^/]*$/, '');
  return text
    .split(dir).join('(docroot)')
    .replace(/^X-Powered-By:.*$/m, 'X-Powered-By: (masked)')
    // USER/HOME 取自 fpm pool 的运行环境（本机是 apache），宿主侧只能是 JVM 的用户。
    // 键的存在与位置是对齐点（参与 order= 比较），值属部署差异。
    .replace(/^(USER|HOME)(: |=).*$/gm, '$1=(masked)')
    // 路径类字段既可能以 "K: v"（CGI 头）也可能以 "K=v"（脚本自己打印）出现
    .replace(/^(SERVER_SOFTWARE|REQUEST_URI|SCRIPT_NAME|SCRIPT_FILENAME|DOCUMENT_ROOT|DOCUMENT_URI|PATH_TRANSLATED|PHP_SELF)(: |=).*$/gm, '$1=(masked)')
    // 引擎版本必然不同：fpm 是 PHP 8.5.12，JPHP 自称 7.1.99。sapi 不屏蔽，那正是对齐点
    .replace(/(php=)[^\s<]+/, '$1(masked)')
    .replace(/^t_digits=\d+\/\d+$/m, 't_digits=(masked)')
    // 时间值必然不同（两侧调用相差数秒），但**类型后缀**要留下比对：fpm 是 integer / double，
    // 宿主若退化成 string 正是这里暴露
    .replace(/^(rt|rtf)=[\d.]+( integer| double)?$/gm, '$1=(time)$2')
    .replace(/^head\[\d+\]=(REQUEST_TIME|REQUEST_TIME_FLOAT)$/gm, 'head[n]=(time)');
}

(async () => {
  const a = argv();
  if (!a.script) {
    console.error('need --script /abs/path.php');
    process.exit(2);
  }
  const target = a.sock ? { path: a.sock } : { host: a.host, port: Number(a.port) };
  const sock = net.connect(target);
  let acc = Buffer.alloc(0);
  let done = false;
  const finish = (why) => {
    if (done) return;
    done = true;
    if (a.dump) require('fs').writeFileSync(a.dump, acc);
    console.log(dump(a, acc, !!a.normalize));
    // 归一模式下不报原始字节总数：它等于各帧内容长度之和，docroot 与引擎版本串不同就必然不同。
    // 帧序列和掩蔽后的正文已经覆盖了可比部分。
    console.log('[' + why + ']' + (a.normalize ? '' : ' total=' + acc.length));
    sock.destroy();
    process.exit(why === 'error' ? 1 : 0);
  };
  sock.on('connect', () => sock.write(build(a)));
  sock.on('data', d => { acc = Buffer.concat([acc, d]); });
  sock.on('close', () => finish('closed'));
  sock.on('error', e => finish('error ' + e.code));
  setTimeout(() => finish('timeout' + (sock.readable ? ' (still open)' : ' (peer EOF)')), Number(a.wait || 4000));
})();
