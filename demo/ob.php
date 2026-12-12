<?php
// 输出缓冲：ob_start 之后的 echo 不该直接落到响应体，ob_get_clean 取回后原样再发一次。
// 宿主的实现是"默认缓冲 implicit flush + 用户缓冲栈"，所以这条同时验证缓冲没被弹过头。
ob_start();
echo 'buffered';
$captured = ob_get_clean();
echo 'len=', strlen($captured), "\n";
echo $captured, "\n";
ob_start();
echo 'second';
echo 'nested-len=', (string) ob_get_length(), "\n";
ob_end_clean();
echo "after-clean-should-be-last-line\n";
