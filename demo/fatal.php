<?php
// 未捕获异常：实测 fpm 发 "Status: 500 Internal Server Error"，保留已 echo 的部分，
// 且不产生任何 FCGI_STDERR 帧（错误进 pool 的 error_log，display_errors 关闭）。
echo "pre-fatal\n";
throw new Exception('boom');
