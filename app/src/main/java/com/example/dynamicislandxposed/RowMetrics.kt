package com.example.dynamicislandxposed

/**
 * 行几何与排版的唯一出处（统一后端 · 渲染层第一步）。
 *
 * 大胶囊的行和小面板的行本来就是同一个东西：58dp 高、左右内边距一档、一枚图标 + 一行标题 +（可选）一行副标题。
 * 但这些数字以前散在两个文件里各写一遍（`MediaIslandView.HEIGHT_DP`、`AppRowPanel.CAPSULE_H`、
 * 各处 `textSize = 15f` / `setPadding(dp(10), 0, dp(14), 0)`），改一处忘一处，行高和内边距就会慢慢走偏。
 *
 * 现在两边都读这里；下一步把「图标 + 标题 + 副标题」这套排版抽成共用的行 View，
 * 两个面板只决定往里塞什么内容，不再各自摆一遍。
 */
object RowMetrics {

    /** 行高（dp）：大胶囊四行、小面板四行都是这个值 */
    const val ROW_H_DP = 58

    /** 同一面板内相邻两行之间的缝（dp） */
    const val ROW_GAP_DP = 6

    /** 行内左内边距（dp）：图标到行左缘 */
    const val PAD_LEFT_DP = 10

    /** 行内右内边距（dp）：右侧计数 / 时间到行右缘 */
    const val PAD_RIGHT_DP = 14

    /** 行内图标边长（dp） */
    const val ICON_DP = 24

    /** 标题字号（sp） */
    const val TITLE_SP = 16f

    /** 副标题 / 次字号（sp） */
    const val SUB_SP = 12.5f

    /** 大胶囊消息行口径（比自己那一档略大一点，主内容要醒目） */
    const val CAPSULE_MSG_TITLE_SP = 16f
    const val CAPSULE_MSG_SUB_SP = 12.5f

    /** 胶囊圆角：行高一半，两个面板同一口径（模糊盘跟窗走，圆角必须一致） */
    const val CORNER_DP = ROW_H_DP / 2

    /** 一行占的高度（含缝），用来算槽位 y */
    const val SLOT_DP = ROW_H_DP + ROW_GAP_DP
}
