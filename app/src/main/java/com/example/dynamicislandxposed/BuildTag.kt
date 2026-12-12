package com.example.dynamicislandxposed

/**
 * 诊断里显示的构建标记。
 *
 * 1.05.16 这一版出了 dev-519…530 十来个测包，versionName/versionCode 都没变，
 * 只看「App 版本：1.05.16（vc516）」分不清装的到底是哪一个（已经因此误读过两次诊断）。
 * 每次出包改这里，诊断第一行就会写清楚。
 */
object BuildTag {
    const val DIAG_BUILD = "dev-586"
}
