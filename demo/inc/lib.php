<?php
// 被 inc.php 首次 require_once —— 缓存正确性的三个取证点都落在这个文件里：
//   1) 类静态属性 / 函数 static 变量必须按请求重置（跨请求复用 ModuleEntity 的最大风险）
//   2) define() 的常量不能跨请求残留，也不能触发 redeclare
//   3) 改这个文件（INC_TAG 递增）后，两侧都必须立刻看到新值——include 链上的失效
class IncCounter
{
    public static $hits = 0;

    public static function hit()
    {
        self::$hits = self::$hits + 1;
        return self::$hits;
    }
}

function inc_add($a, $b)
{
    static $calls = 0;
    $calls = $calls + 1;
    return $a + $b + $calls * 0;
}

$GLOBALS['inc_loaded'] = isset($GLOBALS['inc_loaded']) ? $GLOBALS['inc_loaded'] + 1 : 1;

if (!defined('INC_TAG')) {
    define('INC_TAG', 'inc-v1');
}
