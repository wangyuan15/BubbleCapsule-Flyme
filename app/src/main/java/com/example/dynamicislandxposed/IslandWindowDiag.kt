package com.example.dynamicislandxposed

/** 记录「自建窗口为什么没建成」，供通知诊断显示 */
object IslandWindowDiag {
    @Volatile
    var lastFailure: String = ""
        private set

    fun record(type: Int, error: Throwable?) {
        val name = error?.javaClass?.simpleName ?: "unknown"
        val msg = error?.message?.take(40).orEmpty()
        val item = "$type:$name${if (msg.isBlank()) "" else "($msg)"}"
        lastFailure = if (lastFailure.isBlank()) item else "$lastFailure,$item"
    }

    fun clear() {
        lastFailure = ""
    }
}
