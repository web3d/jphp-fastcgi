<?php
// Location 相关的三条实测语义，HTTP 层差分用例（test/diff-against-fpm-http.sh 的 loc/loc301）：
//   1) 只发 Location 不发 Status → 隐式 302，短语是 Found
//   2) Location 不会被 nginx 绝对化（fpm 侧原样透传，宿主必须一致）
//   3) 302 之后脚本继续执行，body 照发（不是"发完头就截断"）
if (isset($_GET['code'])) {
    http_response_code((int) $_GET['code']);
}
header('Location: /target.php?x=1');
echo "after-location\n";
