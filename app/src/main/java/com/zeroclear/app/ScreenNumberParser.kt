package com.zeroclear.app

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.text.Text
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Parser for the ZeroClear mini-game:
 *
 *  - the current target is the single giant number in the middle target band;
 *  - the top queue of small balls and the countdown are deliberately ignored;
 *  - available numbers are the big numbers in the bottom 2x4 tile grid;
 *  - the small usage-count badges at each tile's lower-right corner are ignored;
 *  - the sign comes from the surrounding red/purple or blue pixels, not from OCR
 *    guessing a minus sign.
 */
object ScreenNumberParser {
    data class RecognizedOption(
        val value: Int,
        val negative: Boolean,
        val confidence: Float,
        val box: Rect
    )

    data class RecognizedTarget(
        val value: Int,
        val negative: Boolean,
        val confidence: Float,
        val box: Rect
    )

    data class RecognitionFrame(
        val targets: List<RecognizedTarget>,
        val options: List<RecognizedOption>,
        val rawText: String,
        val warnings: List<String>
    )

    private data class Token(
        val digits: String,
        val value: Int,
        val box: Rect,
        val raw: String
    )

    private data class ColorVote(
        val negative: Boolean,
        val negativePixels: Int,
        val positivePixels: Int,
        val confidence: Float
    ) {
        val total: Int get() = negativePixels + positivePixels
    }

    private val pureNumber = Regex("[xX+\\-]?(\\d{1,4})")
    private val digitsOnly = Regex("\\d{1,4}")

    fun parse(
        bitmap: Bitmap,
        result: Text,
        settings: RecognitionSettings,
        overlayBounds: Rect? = null
    ): RecognitionFrame {
        val rawText = result.textBlocks.flatMap { it.lines }.joinToString("\n") { line ->
            val box = line.boundingBox
            val where = if (box == null) "" else "[${box.left},${box.top},${box.right},${box.bottom}] "
            where + line.text.trim()
        }
        val warnings = mutableListOf<String>()
        val tokens = extractTokens(result).toMutableList()
        val height = bitmap.height.toFloat()
        val width = bitmap.width.toFloat()

        fun usable(token: Token): Boolean {
            if (overlayBounds != null && Rect.intersects(token.box, overlayBounds)) return false
            val cx = token.box.centerX().toFloat()
            val cy = token.box.centerY().toFloat()
            return cx in 0f..width && cy in 0f..height
        }

        val targetTokens = tokens.filter { token ->
            usable(token) &&
                token.box.centerY() >= height * settings.targetBandTop &&
                token.box.centerY() <= height * settings.targetBandBottom &&
                token.box.height() >= height * 0.035f
        }
        val target = buildTarget(bitmap, targetTokens, warnings)

        val optionTokens = tokens.filter { token ->
            usable(token) &&
                token.box.centerY() >= height * settings.optionBandTop &&
                token.box.centerY() <= height * 0.995f
        }
        val options = buildOptions(bitmap, optionTokens, warnings)
        if (options.isEmpty() && optionTokens.isNotEmpty()) {
            warnings += "数字牌大号数字未识别出来"
        }

        return RecognitionFrame(
            targets = listOfNotNull(target),
            options = options,
            rawText = rawText,
            warnings = warnings.distinct()
        )
    }

    private fun buildTarget(
        bitmap: Bitmap,
        candidates: List<Token>,
        warnings: MutableList<String>
    ): RecognizedTarget? {
        if (candidates.isEmpty()) {
            warnings += "当前目标区域未找到大号数字"
            return null
        }
        val anchor = candidates.maxByOrNull { it.box.height() } ?: return null
        val anchorHeight = anchor.box.height().toFloat()

        // A glowing, giant number can arrive as several elements ("3" and "1").
        val parts = candidates.filter { token ->
            val h = max(anchorHeight, token.box.height().toFloat())
            token.box.height() >= anchorHeight * 0.55f &&
                abs(token.box.centerY() - anchor.box.centerY()) <= h * 0.55f &&
                abs(token.box.centerX() - anchor.box.centerX()) <= h * 3.2f
        }.sortedBy { it.box.left }
        val digits = parts.joinToString("") { it.digits }
        if (digits.isEmpty() || digits.length > 4) {
            warnings += "当前目标数字位数异常"
            return null
        }
        val value = digits.toIntOrNull() ?: return null
        val box = Rect(
            parts.minOf { it.box.left },
            parts.minOf { it.box.top },
            parts.maxOf { it.box.right },
            parts.maxOf { it.box.bottom }
        )
        val vote = classifyColor(bitmap, box)
        if (vote.total < 4) {
            warnings += "当前目标颜色无法判断（未检测到红/紫或蓝色）"
            return null
        }
        return RecognizedTarget(value, vote.negative, vote.confidence, box)
    }

    private fun buildOptions(
        bitmap: Bitmap,
        candidates: List<Token>,
        warnings: MutableList<String>
    ): List<RecognizedOption> {
        val deduped = dedupe(candidates)
        if (deduped.isEmpty()) return emptyList()
        val screenHeight = bitmap.height.toFloat()
        val maxHeight = deduped.maxOf { it.box.height() }.toFloat()
        // Big tile numbers are ~8-10% of the screen height; badge digits are far smaller.
        val mainMinHeight = max(maxHeight * 0.55f, screenHeight * 0.026f)
        val main = deduped.filter { it.box.height() >= mainMinHeight }
        if (main.isEmpty()) {
            warnings += "底部未找到大号数字牌"
            return emptyList()
        }

        val votes = main.map { classifyColor(bitmap, it.box) }

        // Row-major ordering gives stable plan/overlay ordering for the 2x4 grid.
        val rowBucket = bitmap.height * 0.050f
        val indices = main.indices.sortedWith(
            compareBy<Int> { (main[it].box.centerY() / rowBucket).toInt() }
                .thenBy { main[it].box.centerX() }
        )

        val result = mutableListOf<RecognizedOption>()
        for (index in indices) {
            val token = main[index]
            val vote = votes[index]
            if (vote.total < 3) {
                warnings += "数字 ${token.value} 的牌面颜色无法判断，已忽略"
                continue
            }
            val signedValue = if (vote.negative) -token.value else token.value
            result += RecognizedOption(
                value = signedValue,
                negative = vote.negative,
                confidence = vote.confidence,
                box = Rect(token.box)
            )
        }
        return result
    }

    /**
     * ML Kit lines are ideal for standalone numbers. If a line contains extra
     * characters or several numbers, its elements give us the individual boxes.
     */
    private fun extractTokens(result: Text): List<Token> {
        val out = mutableListOf<Token>()
        for (line in result.textBlocks.flatMap { it.lines }) {
            val lineText = line.text.trim()
            if (lineText.none { it.isDigit() }) continue
            val lineBox = line.boundingBox ?: continue
            val pure = pureNumber.matchEntire(lineText)
            if (pure != null) {
                val digits = pure.groupValues[1]
                addToken(out, Token(digits, digits.toInt(), Rect(lineBox), lineText))
                continue
            }

            val numericElements = line.elements.filter { it.text.any(Char::isDigit) }
            if (numericElements.isNotEmpty()) {
                for (element in numericElements) {
                    val elementBox = element.boundingBox ?: continue
                    val matches = digitsOnly.findAll(element.text).toList()
                    for (match in matches) {
                        val box = if (matches.size == 1) {
                            Rect(elementBox)
                        } else {
                            subRect(elementBox, element.text, match.range.first, match.range.last + 1)
                        }
                        val digits = match.value
                        addToken(out, Token(digits, digits.toInt(), box, element.text))
                    }
                }
                continue
            }

            val matches = digitsOnly.findAll(lineText).toList()
            for (match in matches) {
                val box = if (matches.size == 1) {
                    Rect(lineBox)
                } else {
                    subRect(lineBox, lineText, match.range.first, match.range.last + 1)
                }
                val digits = match.value
                addToken(out, Token(digits, digits.toInt(), box, lineText))
            }
        }
        return out
    }

    private fun addToken(out: MutableList<Token>, token: Token) {
        if (token.box.width() <= 0 || token.box.height() <= 0) return
        val duplicate = out.any { existing ->
            existing.value == token.value && overlapFraction(existing.box, token.box) > 0.72f
        }
        if (!duplicate) out.add(token)
    }

    private fun dedupe(tokens: List<Token>): List<Token> {
        val result = mutableListOf<Token>()
        for (token in tokens.sortedByDescending { it.box.height() }) {
            if (result.none { overlapFraction(it.box, token.box) > 0.65f }) result += token
        }
        return result
    }

    private fun overlapFraction(a: Rect, b: Rect): Float {
        val left = max(a.left, b.left)
        val top = max(a.top, b.top)
        val right = min(a.right, b.right)
        val bottom = min(a.bottom, b.bottom)
        if (right <= left || bottom <= top) return 0f
        val intersection = (right - left).toLong() * (bottom - top)
        val smaller = min(a.width().toLong() * a.height(), b.width().toLong() * b.height())
        return if (smaller <= 0) 0f else intersection.toFloat() / smaller.toFloat()
    }

    private fun subRect(box: Rect, text: String, start: Int, end: Int): Rect {
        val length = text.length.coerceAtLeast(1)
        val left = box.left + (box.width() * (start.toFloat() / length)).toInt()
        val right = box.left + (box.width() * (end.toFloat() / length)).toInt()
        return Rect(left.coerceAtMost(right - 1), box.top, right.coerceAtLeast(left + 1), box.bottom)
    }

    /**
     * Samples the expanded box around a number and counts red/purple vs blue pixels.
     * The expansion reaches the colored bubble/tile area even when the digit glyphs
     * themselves are white.
     */
    private fun classifyColor(bitmap: Bitmap, box: Rect): ColorVote {
        val padX = max(12f, min(box.width() * 0.38f, box.height() * 0.65f))
        val padY = max(12f, box.height() * 0.28f)
        val left = (box.left - padX).toInt().coerceIn(0, bitmap.width - 1)
        val right = (box.right + padX).toInt().coerceIn(1, bitmap.width)
        val top = (box.top - padY).toInt().coerceIn(0, bitmap.height - 1)
        val bottom = (box.bottom + padY).toInt().coerceIn(1, bitmap.height)
        val step = max(1, bitmap.height / 760)

        var negativePixels = 0
        var positivePixels = 0
        var y = top
        while (y < bottom) {
            var x = left
            while (x < right) {
                val color = bitmap.getPixel(x, y)
                val r = (color shr 16) and 0xFF
                val g = (color shr 8) and 0xFF
                val b = color and 0xFF
                val high = max(r, max(g, b))
                if (high >= 70) {
                    // Red / magenta / purple first: high red with low green. Blue tiles
                    // have low red, while cyan-blue tiles still pass the positive test.
                    if (r > 95 && r > g + 32 && r > b * 0.68f) {
                        negativePixels++
                    } else if (b > 95 && b > g + 24 && b > r + 22) {
                        positivePixels++
                    }
                }
                x += step
            }
            y += step
        }
        val total = negativePixels + positivePixels
        val confidence = if (total == 0) 0f else abs(negativePixels - positivePixels).toFloat() / total
        return ColorVote(negativePixels >= positivePixels, negativePixels, positivePixels, confidence)
    }
}
