<?php
// $_SERVER 装配是否和 fpm 一致：键集合、顺序、合成项。
// 差分时 REQUEST_TIME / REQUEST_TIME_FLOAT / REMOTE_PORT 是会变的，脚本这里只输出"形状"，
// 真值交给 test/diff-against-fpm.sh 去规范化后比。
$keys = [
    'DOCUMENT_ROOT', 'REQUEST_METHOD', 'QUERY_STRING', 'REQUEST_URI', 'SCRIPT_NAME',
    'SCRIPT_FILENAME', 'DOCUMENT_URI', 'CONTENT_TYPE', 'CONTENT_LENGTH', 'SERVER_PROTOCOL',
    'GATEWAY_INTERFACE', 'SERVER_NAME', 'SERVER_PORT', 'REMOTE_ADDR', 'SERVER_SOFTWARE',
    'REQUEST_SCHEME', 'FCGI_ROLE', 'PHP_SELF', 'REDIRECT_STATUS', 'USER', 'HOME',
    'HTTP_HOST', 'HTTP_USER_AGENT', 'HTTP_ACCEPT', 'HTTP_COOKIE',
    'HTTP_CONTENT_TYPE', 'HTTP_CONTENT_LENGTH', 'PATH_INFO', 'PATH_TRANSLATED',
];
echo "count=", count($_SERVER), "\n";
foreach ($keys as $k) {
    echo $k, '=', isset($_SERVER[$k]) ? $_SERVER[$k] : '(unset)', "\n";
}
// 时间戳只报位数，不报值：fpm 的 REQUEST_TIME_FLOAT 是 16 位微秒，宿主不能差一位
echo "t_digits=", strlen((string) $_SERVER['REQUEST_TIME']), '/', strlen((string) $_SERVER['REQUEST_TIME_FLOAT']), "\n";
// $_SERVER 的键插入序（fpm 基线是 USER/HOME 在最前，PARAMS 原序其后）
$i = 0;
foreach ($_SERVER as $k => $v) {
    if ($i++ >= 4) { break; }
    echo "head[$i]=", $k, "\n";
}

// 全键序取证：fpm 的 $_SERVER 是 PARAMS 的**逆序**（--extra 乱序验证过），
// 宿主按同规则装配，这条线在 diff 里必须逐字符相同。
echo "order=", implode(',', array_keys($_SERVER)), "\n";
// 时间两项的类型与位数：fpm 实测 REQUEST_TIME 是 integer（10 位）、REQUEST_TIME_FLOAT 是 double
// （如 1796988822.8954，15 位）。宿主早期给的是字符串，已按实测改成 LongMemory / DoubleMemory，
// 所以这两行的**类型词**在 diff 里必须逐字符相同
echo "rt=", $_SERVER['REQUEST_TIME'], ' ', gettype($_SERVER['REQUEST_TIME']), "\n";
echo "rtf=", $_SERVER['REQUEST_TIME_FLOAT'], ' ', gettype($_SERVER['REQUEST_TIME_FLOAT']), "\n";
