<?php
// exit(1) 的实测口径：已输出的 body 保留，END_REQUEST 的 app_status 仍是 0。
// （非 0 的 app_status 会让 nginx 直接 502，所以宿主不能把退出码抬上去）
echo "before-exit\n";
exit(1);
echo "unreachable\n";
