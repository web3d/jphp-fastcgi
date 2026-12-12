<?php
// 大响应：验证 STDOUT 分片。实测 php-fpm 8.5.12 按 8184 字节切
// （107KB 输出 = 13×8184 + 566），宿主用同一个尺寸，差分比的是记录边界而不是内容。
$total = 0;
for ($i = 0; $i < 3000; $i++) {
    $line = str_repeat('x', 36);
    $total += strlen($line) + 1;
    echo $line, "\n";
}
echo "total=", $total, "\n";
