package com.example.dynamicislandxposed

import android.content.Context

/**
 * 承载路由：所有“这条消息该由谁画”的判断都从这里出。
 *
 * 以前每个入口各写一份：无面板新消息只判宿主注入、点花只判 panel、测试台再判一次，
 * 结果大面板已经开着时还会另开宿主 2038。这里先把“当前有没有 App 大面板”
 * 收成一个事实，后续宿主/状态栏/旧窗的承载判断也往这里并。
 */
internal object CapsuleRouter {

    /** 宿主注入这条通路在不在（系统界面作用域 + 10 分钟内有回执） */
    fun hostAvailable(context: Context): Boolean =
        IslandPrefs.systemUiHost(context) && IslandPrefs.hostInjected(context)

    /** App 进程里的大面板根窗是否真的在屏上（不是花态、不是退场中） */
    fun appBigPanelActive(): Boolean =
        BigCapsulePanelHost.peek()?.hasWindow() == true

    /** 当前大胶囊承载：APP_BIG / HOST / NONE，诊断和路由共用 */
    fun bigCarrier(context: Context): String = when {
        appBigPanelActive() -> "APP_BIG"
        hostAvailable(context) -> "HOST"
        else -> "NONE"
    }

    /** 路由决策：有 App 大面板就追加行，没有才允许另开宿主/API 单条窗 */
    fun shouldAppendBigPanel(): Boolean = appBigPanelActive()

    /** 诊断用：当前登记表里各角色的承载数量 */
    fun registrySummary(): String = RowWindowRegistry.roleSummary()
}
