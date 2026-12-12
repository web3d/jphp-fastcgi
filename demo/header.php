<?php
// header() 的三条实测语义：默认替换（连 Set-Cookie 也替换，dup.php）、显式累积、状态码。
header('Content-Type: text/plain; charset=UTF-8');
header('X-Test: one');
header('X-Test: two');            // replace 默认 true → 只剩 two
header('X-Multi: a', false);
header('X-Multi: b', false);      // 显式 false → 两行都留
header('Set-Cookie: c1=1');
header('Set-Cookie: c2=2');       // 实测 fpm 默认也替换，只剩 c2
http_response_code(201);
echo "body\n";
