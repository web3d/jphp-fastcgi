<?php
// 表单体：$_POST 解析 + php://input 原始体（CGI 语义下 STDIN 就是请求体）。
// 实测三条齐备才有 $_POST：CONTENT_LENGTH、CONTENT_TYPE=form-urlencoded、STDIN 非空。
ksort($_POST);
foreach ($_POST as $k => $v) {
    echo 'P ', $k, '=', (is_array($v) ? implode(',', $v) : $v), "\n";
}
echo 'postc=', count($_POST), "\n";
echo 'raw=', file_get_contents('php://input'), "\n";
echo 'rawlen=', strlen(file_get_contents('php://input')), "\n";
echo 'ctype=', $_SERVER['CONTENT_TYPE'], "\n";
