<?php
// 语料索引页：只用到已确认存在的函数（清单见 spike-jvm-exec/jphp-inv3.functions.txt，458 个）。
// 每个文件对应一条"和 php-fpm 逐字节比对"的行为，改这里要同步改 test/diff-against-fpm.sh。
$cases = [
    'server.php', 'get.php', 'post.php', 'header.php', 'status404.php',
    'exit.php', 'fatal.php', 'ob.php', 'stream.php', 'big.php',
];
echo "<h1>jphp fastcgi host demo</h1>\n";
echo "sapi=", php_sapi_name(), " php=", PHP_VERSION, "<br>\n";
echo "<ul>\n";
foreach ($cases as $c) {
    echo "<li><a href=\"$c\">$c</a></li>\n";
}
echo "</ul>\n";
