<?php
// php:// 各路径的落点。宿主接管协议后这里应该全部可用：
//   php://memory  写后 fseek 回读
//   php://output  走 env.echo，受 ob_* 管辖
//   php://stdout  绕过 ob_*，直落响应体（PHP 里 stdout 是已打开的 fd，不受缓冲影响）
//   php://input   原始请求体，可重复读
//   php://stderr  宿主日志，不进 CGI 流（实测 fpm 也不发 FCGI_STDERR 帧）
$m = fopen('php://memory', 'w+');
fwrite($m, 'mem-data');
fseek($m, 0);
echo 'memory=', fread($m, 16), "\n";
echo 'memory-pos=', ftell($m), "\n";
fclose($m);

file_put_contents('php://output', "via-output\n");

ob_start();
fwrite(fopen('php://output', 'w'), "output-buffered");
echo 'ob-has-output=', strlen(ob_get_contents()) ? "yes\n" : "no\n";
ob_end_flush();

$in = fopen('php://input', 'r');
echo 'input=', fread($in, 4096), "\n";
fclose($in);

$e = fopen('php://stderr', 'w');
fwrite($e, "script-stderr-goes-to-log\n");
fclose($e);
