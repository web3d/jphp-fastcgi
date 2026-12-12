<?php
// 脚本自己发 404：实测 fpm 输出 "Status: 404 Not Found"（带短语）+ 正常 body，app_status 仍是 0。
http_response_code(404);
echo "script says no\n";
