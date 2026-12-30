package com.example.dynamicislandxposed

/**
 * dev-1299：面板下拉 / 实况展开期间，禁止任何大小胶囊重新弹回。
 * 只守「展开的胶囊」，不碰花/胶囊盒；由 IslandOverlayService 按 LiveReserve 翻转置位。
 */
internal object CapsuleInterruptHold {
    @Volatile private var panelOpen = false
    @Volatile private var liveOpen = false

    fun active(): Boolean = panelOpen || liveOpen

    fun setPanel(open: Boolean) { panelOpen = open }

    fun setLive(open: Boolean) { liveOpen = open }

    fun stateText(): String = "面板=${if (panelOpen) "开" else "关"} 实况=${if (liveOpen) "开" else "关"}"

    fun reset() {
        panelOpen = false
        liveOpen = false
    }
}