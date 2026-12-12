<?php
// 键规范化的取证语料（差分用例 qkeys）：
//   NUL 截断只作用于**键**（nul%00o → nul），值里的 NUL 是真字节（v=1%002 的 strlen 是 3）
//   前导空格删除（"  k2" → k2），其余空格与 '.' 换算子线（.l → _l、k3␠ → k3_）
//   空键整条丢弃（[x]=1 顶层名为空、=nv 键为空），无 '=' 的 token 值为空串（k2）
//   前导下划线保留（__auto），tab 原样进键（"\tt"）
ksort($_GET);
foreach ($_GET as $k => $v) {
    if (is_array($v)) {
        echo "[", $k, "]=(", implode(",", $v), ") klen=", strlen($k), "\n";
    } else {
        // preg_quote 之外无处理：NUL 直接进响应体，两侧帧里逐字节可比
        echo "[", $k, "]=", $v, " klen=", strlen($k), " vlen=", strlen($v), "\n";
    }
}
echo "argc=", count($_GET), "\n";
