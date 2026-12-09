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
        IslandPrefs.uiCarrierAllowed(context) && IslandPrefs.hostInjected(context)

    /**
     * App 进程里的大面板根窗是否真的在屏上（不是花态、不是退场中）。
     * 路由事实以登记表为准：`BIG_PANEL/APP_API` 必须在册，再看窗口实际存活。
     * 以前只问 `BigCapsulePanelHost.peek()?.hasWindow()`，登记表只是账本，
     * 出现“表里没有、路由却认为大面板还在”时就无法统一清退。
     */
    fun appBigPanelActive(): Boolean =
        RowWindowRegistry.has("BIG_PANEL", "APP_API") &&
            BigCapsulePanelHost.peek()?.hasWindow() == true

    /**
     * 生命周期/让位用的“App 侧大承载是否还在”：除了 APP_API 大面板，也算本地旧岛窗
     * （BIG_PANEL/APP_LEGACY）。旧岛窗不是可以追加行的 App 大面板，所以
     * [shouldAppendBigPanel] 仍只认 APP_API；这里只给 close/host-closed 的回声判断用。
     */
    fun legacyBigActive(): Boolean =
        RowWindowRegistry.has("BIG_PANEL", "APP_LEGACY") &&
            CarrierState.appBigBottom() > 0

    fun appBigCarrierActive(): Boolean =
        appBigPanelActive() || legacyBigActive()

    /** 当前大胶囊承载：APP_BIG / HOST / NONE，诊断和路由共用 */
    fun bigCarrier(context: Context): String = when {
        appBigCarrierActive() -> "APP_BIG"
        hostAvailable(context) -> "HOST"
        else -> "NONE"
    }

    /**
     * 路由决策：只有 APP_API 大面板能追加行。
     * APP_LEGACY 是单窗旧岛，不能追加；调用方在 API 失败时应回到旧岛窗更新当前条，
     * 不能因为“大承载还在”就再开一扇宿主 2038。
     */
    fun shouldAppendBigPanel(): Boolean = appBigPanelActive()

    /**
     * 单条消息也不再单独走宿主 2038：先归 App 大面板（单条就是一块只有一行的面板），
     * 只有 App API 画不出来时才回落宿主。这样单条和音乐/多行共用同一套入场、计时和退场。
     */
    fun preferUnifiedBigPanelForMessage(): Boolean = true

    /** 诊断用：当前登记表里各角色的承载数量 */
    fun registrySummary(): String = RowWindowRegistry.roleSummary()
}
