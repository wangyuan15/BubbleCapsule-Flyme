package com.example.dynamicislandxposed

/**
 * 音乐大胶囊内各行的回缩/常驻规则表。
 *
 * 规则只描述「行当前是否在场」以及「该行是否单独常驻」；是否回缩仍由
 * MediaIslandView 的计时器和 [MediaIslandRowResidency.persistentPresent] 决定。
 * 除通话外，所有行都不挡自动回缩。
 */
object MediaIslandRowResidency {

    data class Rule(val label: String, val showing: Boolean, val persistentAlone: Boolean)

    fun rules(
        music: Boolean,
        message: Boolean,
        download: Boolean,
        nav: Boolean,
        call: Boolean
    ): List<Rule> = listOf(
        Rule("音乐", music, false),
        Rule("消息", message, false),
        Rule("下载", download, false),
        Rule("导航", nav, false),
        Rule("通话", call, true)
    )

    /** 常驻行在场：整块不自动回缩 */
    fun persistentPresent(rules: List<Rule>): Boolean =
        rules.any { it.showing && it.persistentAlone }

    /** 当前挡住回缩的行名（写进诊断日志） */
    fun blockingLabels(rules: List<Rule>): String =
        rules.filter { it.showing && it.persistentAlone }
            .joinToString("、") { it.label }
}