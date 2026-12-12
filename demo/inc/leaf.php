<?php
// 不带 once 的 require：同一请求内被 include.php require 两次，脚本体必须执行两次
// （ModuleManager 的 env 级缓存只影响"重编译"，不该影响"重复执行"）
$GLOBALS['leaf'] = isset($GLOBALS['leaf']) ? $GLOBALS['leaf'] + 1 : 1;
