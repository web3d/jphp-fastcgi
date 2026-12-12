<?php
// 查询串解析：urldecode、+ 号、同名多次、空值、方括号键。
ksort($_GET);
foreach ($_GET as $k => $v) {
    echo 'G ', $k, '=', (is_array($v) ? implode(',', $v) : $v), "\n";
}
ksort($_REQUEST);
foreach ($_REQUEST as $k => $v) {
    echo 'R ', $k, '=', (is_array($v) ? implode(',', $v) : $v), "\n";
}
echo 'qs=', $_SERVER['QUERY_STRING'], "\n";
echo 'argc=', count($_GET), "\n";
