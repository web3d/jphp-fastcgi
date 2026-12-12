<?php
// 模块缓存验收语料（spec §8）：入口 require 三个文件，其中 heavy.php 400 函数
require_once __DIR__ . '/inc/lib.php';
require_once __DIR__ . '/inc/heavy.php';
require __DIR__ . '/inc/leaf.php';
require __DIR__ . '/inc/leaf.php';

echo 'tag=' . INC_TAG
   . ' hits=' . IncCounter::hit() . ',' . IncCounter::hit() . ',' . IncCounter::hit()
   . ' fnStatic=' . inc_add(1, 2)
   . ' leaf=' . $GLOBALS['leaf']
   . ' libLoaded=' . $GLOBALS['inc_loaded']
   . ' heavy=' . h_fn_399(1)
   . ' hc=' . (new HC3())->run(2)
   . "\n";
