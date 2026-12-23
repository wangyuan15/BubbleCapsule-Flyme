package com.example.dynamicislandxposed

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

/**
 * dev-835：纯保活用的无障碍服务。
 *
 * 起因很具体：诊断里出现 `reason=13（REASON_FREEZER）`，而同一时刻
 * 「前台服务=已立住 ｜ 渠道=LOW」—— 说明前台服务不是失败，是 Flyme 的速冻
 * 根本不认前台服务。这类系统级冻结，普通 App 拿不到任何豁免接口。
 *
 * 唯一被系统长期绑定的组件就是无障碍服务：它由系统 bind，冻结策略一般不碰它。
 * 所以这里挂一个「什么都不做」的无障碍服务，只为让进程不被丢进 cached 队列。
 *
 * 刻意关掉所有能看东西的能力（见 res/xml/keeper_a11y.xml）：
 * 不读窗口内容、不截屏、不注入手势、不收任何有内容的事件。
 */
class KeeperA11yService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        alive = true
        runCatching {
            IslandTapDiag.recordEvent(this, "KEEP", "保活服务", "App", "已连接")
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 什么都不做：这个服务存在本身就是全部作用
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        alive = false
        super.onDestroy()
    }

    companion object {
        @Volatile var alive: Boolean = false
            private set

        fun text(): String = if (alive) "开" else "关"
    }
}
