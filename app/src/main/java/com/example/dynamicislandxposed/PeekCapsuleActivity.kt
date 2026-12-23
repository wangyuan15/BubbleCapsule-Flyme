package com.example.dynamicislandxposed

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * 「呼出胶囊」快捷入口。
 *
 * 游戏/视频守护把花和小胶囊藏起来时，点这个入口临时解除 8 秒，
 * 并把收纳队列里最新一条重新弹出来；队列为空就只解隐藏。
 * 不画任何界面，所以用 Theme.NoDisplay，点完立刻 finish。
 *
 * 入口本身通过 activity-alias（PeekCapsuleShortcut）暴露成一个普通应用图标，
 * 可以加到桌面、Flyme 小窗的侧边栏菜单，或者游戏助手的快捷应用里。
 */
class PeekCapsuleActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        GameGuard.peek(8000L)
        val msg = IslandInbox.current()
        if (msg != null) {
            val i = Intent(this, IslandOverlayService::class.java).apply {
                action = IslandOverlayService.ACTION_SHOW_ISLAND
                putExtra(IslandOverlayService.EXTRA_TITLE, msg.title)
                putExtra(IslandOverlayService.EXTRA_TEXT, msg.text)
                putExtra(IslandOverlayService.EXTRA_PKG, msg.pkg)
                putExtra(IslandOverlayService.EXTRA_PREVIEW, false)
            }
            runCatching { startService(i) }
        } else {
            runCatching { IslandBridge.pingHost(this) }
        }
        finish()
        overridePendingTransition(0, 0)
    }
}
