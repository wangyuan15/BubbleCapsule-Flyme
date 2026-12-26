package com.example.dynamicislandxposed

import android.content.Context

/**
 * 音乐大胶囊渲染链路的异常诊断格式。
 *
 * 只统一异常类名、message 截断和上报字段；是否吞异常、是否回退会话由各调用点保持原顺序。
 */
object MediaRenderDiagnostics {

    fun record(
        context: Context,
        category: String,
        scene: String,
        error: Throwable,
        suffix: String = ""
    ) {
        IslandTapDiag.recordEvent(
            context,
            category,
            "大胶囊面板",
            "MediaIslandView",
            "$scene：${error.javaClass.simpleName}:${error.message.orEmpty().take(60)}$suffix"
        )
    }
}
