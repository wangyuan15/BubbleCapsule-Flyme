package com.example.dynamicislandxposed

/**
 * 主胶囊核心执行模块的统一入口。
 *
 * 建窗/收起/手势三个大模块只持有同一个 [MediaIslandView] 宿主的引用，
 * 状态唯一归属主类；这里统一管理它们的实例生命周期，避免主类继续膨胀懒加载字段。
 */
internal class MediaCoreModules(private val view: MediaIslandView) {
    val hideController: MediaHideController by lazy { MediaHideController(view) }
    val windowFactory: MediaWindowFactory by lazy { MediaWindowFactory(view) }
    val swipeDismiss: MediaSwipeDismiss by lazy { MediaSwipeDismiss(view) }
}
