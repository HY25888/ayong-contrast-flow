package io.github.hy25888.ayong.contrast

/*
 * Derived from Xime's "N-gram 啊勇对照流" implementation.
 * Original project: https://github.com/ximeiorg/Xime
 * License: GNU GPL v3 (see LICENSE and NOTICE).
 */

/**
 * 词库校验接口。
 *
 * 对照流本身的联想来自“上次上屏单元 → 本次上屏单元”的学习数据；
 * 词库只用于判断多个单元自动组合后的文本是否成立，不负责常规候选词。
 */
fun interface WordValidator {
    fun contains(word: String): Boolean
}

/**
 * 一次联想结果。
 *
 * score 仅用于表达排序名次，当前实现沿用 Xime 的 1000 - index 规则。
 */
data class Prediction(
    val text: String,
    val score: Float,
)

/**
 * 单次学习配置。
 *
 * 默认值与 Xime 当前实现一致：
 * - 上下文组合开启；
 * - 全局组合关闭；
 * - 组合阈值 2；
 * - 不传 validator 时使用 [ContrastFlow.lexicon]。
 */
data class LearnOptions @JvmOverloads constructor(
    val combineContextEnabled: Boolean = true,
    val combineGlobalEnabled: Boolean = false,
    val combineThreshold: Int = ContrastFlow.DEFAULT_COMBINE_THRESHOLD,
    val validator: WordValidator? = null,
)
