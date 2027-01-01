package com.zeroclear.app

/**
 * Manual-entry helpers. The four fields contain magnitudes for readability; for
 * example entering 42 in "negative options" produces the actual value -42.
 */
object BoardParser {
    data class ParsedBoard(
        val options: List<BoardOption>,
        val targets: List<BoardTarget>,
        val warning: String? = null
    )

    private val signedNumber = Regex("[+-]?\\d+")
    private val unsignedNumber = Regex("\\d+")

    fun parseValues(text: String): List<Int> =
        signedNumber.findAll(text).mapNotNull { it.value.toIntOrNull() }.toList()

    fun buildBoard(
        negativeOptions: String,
        positiveOptions: String,
        negativeTargets: String,
        positiveTargets: String,
        countsText: String = ""
    ): ParsedBoard {
        val negOptions = parseValues(negativeOptions).map { -kotlin.math.abs(it) }.filter { it != 0 }
        val posOptions = parseValues(positiveOptions).map { kotlin.math.abs(it) }.filter { it != 0 }
        val negTargets = parseValues(negativeTargets).map { -kotlin.math.abs(it) }
        val posTargets = parseValues(positiveTargets).map { kotlin.math.abs(it) }

        val values = negOptions + posOptions
        val counts = unsignedNumber.findAll(countsText).mapNotNull { it.value.toIntOrNull() }.toList()
        val options = values.mapIndexed { index, value ->
            BoardOption(
                id = "manual-o-$index",
                value = value,
                remaining = (counts.getOrNull(index) ?: GlobalSolver.UNLIMITED).coerceIn(0, GlobalSolver.UNLIMITED)
            )
        }
        val targets = buildList {
            negTargets.forEachIndexed { index, value ->
                add(BoardTarget("manual-nt-$index", value))
            }
            posTargets.forEachIndexed { index, value ->
                add(BoardTarget("manual-pt-$index", value))
            }
        }

        val warning = when {
            values.isEmpty() && targets.isEmpty() -> "没有可用的输入数字"
            counts.isNotEmpty() && counts.size != values.size ->
                "次数有 ${counts.size} 项、可用数字有 ${values.size} 项；未对应的数字按充足次数处理"
            else -> null
        }
        return ParsedBoard(options, targets, warning)
    }

    /** Fields show magnitudes; the interface label/sign supplies the meaning. */
    fun negativeOptionsText(options: List<BoardOption>): String =
        options.filter { it.value < 0 }.joinToString(" ") { kotlin.math.abs(it.value).toString() }

    fun positiveOptionsText(options: List<BoardOption>): String =
        options.filter { it.value > 0 }.joinToString(" ") { it.value.toString() }

    fun negativeTargetsText(targets: List<BoardTarget>): String =
        targets.filter { it.value < 0 }.joinToString(" ") { kotlin.math.abs(it.value).toString() }

    fun positiveTargetsText(targets: List<BoardTarget>): String =
        targets.filter { it.value > 0 }.joinToString(" ") { it.value.toString() }

    fun countsText(options: List<BoardOption>): String =
        options.joinToString(" ") { it.remaining.toString() }
}
