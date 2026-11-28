package com.example.dynamicislandxposed

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * 通话音频路由（听筒 ⇄ 免提）。
 *
 * Android 12 起，「改一通别人正在进行的通话的路由」被系统收紧了：
 * 普通应用调 `setCommunicationDevice` / `setSpeakerphoneOn` 基本拿不到效果——
 * 路由归属通话客户端（电话进程 / 微信），第三方点火只是改自己的通信路由。
 * 真正能覆盖整通电话的只有老的全局开关 `AudioSystem.setForceUse(FOR_COMMUNICATION, …)`，
 * 它是隐藏 API，普通应用进程会被非 SDK 限制挡住，只有在系统上下文（system_server / SystemUI）
 * 里调才生效——所以这个方法由 App 广播给钩子进程执行，App 自己调只是兜底。
 */
internal object CallAudioRoute {

    /** FOR_COMMUNICATION */
    private const val FOR_COMMUNICATION = 0
    /** FORCE_NONE / FORCE_SPEAKER */
    private const val FORCE_NONE = 0
    private const val FORCE_SPEAKER = 1

    /**
     * 尽力把通话路由切到目标设备，返回一段可读的执行经过（写进诊断）。
     * 不抛异常：任何一步失败都只记在返回值里。
     */
    fun apply(context: Context?, on: Boolean): String {
        val steps = StringBuilder()

        // ① 全局 force use：只在系统上下文里能成
        val forced = runCatching {
            val cls = Class.forName("android.media.AudioSystem")
            val m = cls.getDeclaredMethod(
                "setForceUse", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
            )
            m.isAccessible = true
            m.invoke(null, FOR_COMMUNICATION, if (on) FORCE_SPEAKER else FORCE_NONE)
            true
        }.getOrElse { e ->
            steps.append("forceUse不可用(${e.javaClass.simpleName}) ")
            false
        }
        if (forced) steps.append("forceUse=OK ")

        val am = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am == null) {
            steps.append("无AudioManager")
            return steps.toString().trim()
        }

        // ② Android 12+ 通信设备
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                val want = if (on) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                else AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                val dev = am.availableCommunicationDevices.firstOrNull { it.type == want }
                if (dev != null && am.setCommunicationDevice(dev)) {
                    steps.append("commDev=OK ")
                } else {
                    steps.append("commDev=拒绝 ")
                }
            }.onFailure { steps.append("commDev抛${it.javaClass.simpleName} ") }
        }

        // ③ 老接口
        runCatching {
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = on
            @Suppress("DEPRECATION")
            steps.append("spkOn读回=${am.isSpeakerphoneOn} ")
        }.onFailure { steps.append("spkOn抛${it.javaClass.simpleName} ") }

        return steps.toString().trim()
    }
}
