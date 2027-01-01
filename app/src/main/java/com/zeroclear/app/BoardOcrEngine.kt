package com.zeroclear.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.google.mlkit.vision.text.Text
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Recognition pipeline calibrated to the current ZeroClear mini-game:
 *
 *  1. Crop the giant current target and the eight fixed 2x4 tile positions.
 *  2. Build a color mask using local contrast, then keep only glyph-sized connected
 *     components. Tile borders, glow, count badges and decorative lines are discarded.
 *  3. Compose the nine clean black-on-white crops into one 3x3 contact sheet and run
 *     ML Kit once. This is dramatically more reliable than OCR on the neon full frame.
 *  4. Decide the sign from relative red-vs-green and blue-vs-green channel votes in
 *     the original crop. No fixed brightness or saturation threshold is required.
 *
 * The small remaining-use badges are deliberately cropped out and never read.
 */
object BoardOcrEngine {
    const val SHEET_COLUMNS = 3
    const val SHEET_ROWS = 3
    const val SHEET_CELL_WIDTH = 360
    const val SHEET_CELL_HEIGHT = 220
    const val EXPECTED_OPTIONS = 8

    enum class Kind { TARGET, OPTION }

    data class CellSpec(
        val index: Int,
        val kind: Kind,
        val slotRow: Int,
        val slotColumn: Int,
        val crop: Rect,
        val negative: Boolean,
        val colorConfidence: Float,
        val hasGlyphs: Boolean
    )

    data class ContactSheet(
        val rows: List<Bitmap>,
        val cells: List<CellSpec>,
        val rowWidth: Int,
        val rowHeight: Int,
        val summary: String
    )

    private data class CropDraft(
        val index: Int,
        val kind: Kind,
        val slotRow: Int,
        val slotColumn: Int,
        val crop: Rect
    )

    private data class ColorVote(
        val negative: Boolean,
        val confidence: Float,
        val negativeVotes: Int,
        val positiveVotes: Int
    )

    private data class RawToken(val digits: String, val box: Rect)

    private val pureNumber = Regex("[xX+\\-]?(\\d{1,4})")
    private val digitsOnly = Regex("\\d{1,4}")

    fun build(
        source: Bitmap,
        settings: RecognitionSettings,
        overlayBounds: Rect?
    ): ContactSheet? {
        return try {
            val width = source.width
            val height = source.height
            if (width <= 0 || height <= 0) return null

            val targetTop = (settings.targetBandTop + 0.02f).coerceIn(0f, settings.targetBandBottom)
            val targetBottom = (settings.targetBandBottom - 0.02f).coerceAtLeast(targetTop + 0.05f)

            fun rect(x0: Float, y0: Float, x1: Float, y1: Float): Rect = Rect(
                (x0 * width).roundToInt().coerceIn(0, width - 1),
                (y0 * height).roundToInt().coerceIn(0, height - 1),
                (x1 * width).roundToInt().coerceIn(1, width),
                (y1 * height).roundToInt().coerceIn(1, height)
            )

            val drafts = ArrayList<CropDraft>(9)
            drafts += CropDraft(0, Kind.TARGET, 0, 0, rect(0.24f, targetTop, 0.76f, targetBottom))
            // Calibrated row centres from the real game (fractions of screen height).
            // The grid does not fill the rest of the screen uniformly: the last row
            // ends above the navigation area, so deriving equally spaced rows from
            // the option band bottom would cut the fourth row in half.
            val rowCentres = floatArrayOf(0.744f, 0.813f, 0.881f, 0.950f)
            val gridShift = settings.optionBandTop - 0.70f
            val rowHalf = 0.030f
            for (row in 0..3) {
                val center = rowCentres[row] + gridShift
                drafts += CropDraft(
                    1 + row * 2, Kind.OPTION, row, 0,
                    rect(0.12f, center - rowHalf, 0.41f, center + rowHalf)
                )
                drafts += CropDraft(
                    2 + row * 2, Kind.OPTION, row, 1,
                    rect(0.59f, center - rowHalf, 0.88f, center + rowHalf)
                )
            }

            // Three horizontal strips (one per row) are recognized separately.
            // A single 3x3 sheet made ML Kit treat rows as a table and stop after the
            // first row; a single vertical column made it misread glyphs as letters.
            val rowWidth = SHEET_COLUMNS * SHEET_CELL_WIDTH
            val rowHeight = SHEET_CELL_HEIGHT
            val rows = List(SHEET_ROWS) {
                Bitmap.createBitmap(rowWidth, rowHeight, Bitmap.Config.ARGB_8888)
            }
            val canvases = rows.map { rowBitmap ->
                Canvas(rowBitmap).apply { drawColor(Color.WHITE) }
            }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            val cells = ArrayList<CellSpec>(9)
            val summary = StringBuilder()

            for (draft in drafts) {
                val crop = draft.crop
                val cropWidth = crop.width()
                val cropHeight = crop.height()
                val pixels = IntArray(cropWidth * cropHeight)
                source.getPixels(pixels, 0, cropWidth, crop.left, crop.top, cropWidth, cropHeight)
                val vote = voteColor(pixels, cropWidth, cropHeight, crop.left, crop.top, overlayBounds)
                val clean = extractGlyphs(pixels, cropWidth, cropHeight, crop.left, crop.top, draft.kind, height, overlayBounds)
                val bbox = boundingBox(clean, cropWidth, cropHeight)
                val hasGlyphs = bbox != null

                if (bbox != null) {
                    val glyphW = bbox.width()
                    val glyphH = bbox.height()
                    val glyphPixels = IntArray(glyphW * glyphH)
                    for (y in 0 until glyphH) {
                        val srcRow = (bbox.top + y) * cropWidth + bbox.left
                        val outRow = y * glyphW
                        for (x in 0 until glyphW) {
                            glyphPixels[outRow + x] = if (clean[srcRow + x]) Color.BLACK else Color.WHITE
                        }
                    }
                    val glyph = Bitmap.createBitmap(glyphW, glyphH, Bitmap.Config.ARGB_8888)
                    glyph.setPixels(glyphPixels, 0, glyphW, 0, 0, glyphW, glyphH)

                    val maxW = SHEET_CELL_WIDTH - 40
                    val maxH = SHEET_CELL_HEIGHT - 40
                    val scale = min(maxW.toFloat() / glyphW, maxH.toFloat() / glyphH)
                    val destW = (glyphW * scale).roundToInt().coerceIn(1, maxW)
                    val destH = (glyphH * scale).roundToInt().coerceIn(1, maxH)
                    val sheetCol = draft.index % SHEET_COLUMNS
                    val sheetRow = draft.index / SHEET_COLUMNS
                    val left = sheetCol * SHEET_CELL_WIDTH + (SHEET_CELL_WIDTH - destW) / 2
                    val top = (SHEET_CELL_HEIGHT - destH) / 2
                    canvases[sheetRow].drawBitmap(
                        glyph,
                        null,
                        Rect(left, top, left + destW, top + destH),
                        paint
                    )
                    glyph.recycle()
                }

                cells += CellSpec(
                    index = draft.index,
                    kind = draft.kind,
                    slotRow = draft.slotRow,
                    slotColumn = draft.slotColumn,
                    crop = Rect(crop),
                    negative = vote.negative,
                    colorConfidence = vote.confidence,
                    hasGlyphs = hasGlyphs
                )
                val label = if (draft.kind == Kind.TARGET) "target" else "r${draft.slotRow}c${draft.slotColumn}"
                summary.append(label).append('=').append(if (hasGlyphs) bbox!!.toShortString() else "empty").append("; ")
            }
            ContactSheet(rows, cells, rowWidth, rowHeight, summary.toString())
        } catch (_: Throwable) {
            null
        }
    }

    fun parse(sheet: ContactSheet, rowResults: List<Text>): ScreenNumberParser.RecognitionFrame {
        val byCell = HashMap<Int, MutableList<RawToken>>()
        val cellW = sheet.rowWidth / SHEET_COLUMNS
        rowResults.forEachIndexed { row, result ->
            for (token in extractTokens(result)) {
                val col = (token.box.centerX() / cellW).coerceIn(0, SHEET_COLUMNS - 1)
                byCell.getOrPut(row * SHEET_COLUMNS + col) { mutableListOf() } += token
            }
        }

        val targets = mutableListOf<ScreenNumberParser.RecognizedTarget>()
        val options = mutableListOf<Triple<CellSpec, ScreenNumberParser.RecognizedOption, Int>>()
        val warnings = mutableListOf<String>()
        val expectedOptions = sheet.cells.count { it.kind == Kind.OPTION }

        for (cell in sheet.cells) {
            if (!cell.hasGlyphs) continue
            val cellTokens = byCell[cell.index]?.sortedBy { it.box.left }.orEmpty()
            val digits = cellTokens.joinToString("") { it.digits }
            val numeric = if (digits.isNotEmpty() && digits.length <= 4) digits.toIntOrNull() else null
            if (numeric == null) {
                val label = if (cell.kind == Kind.TARGET) "当前目标" else "数字牌"
                warnings += "$label 未读出数字"
                continue
            }
            if (cell.kind == Kind.TARGET) {
                targets += ScreenNumberParser.RecognizedTarget(
                    value = numeric,
                    negative = cell.negative,
                    confidence = cell.colorConfidence,
                    box = Rect(cell.crop)
                )
            } else {
                if (numeric == 0) continue
                val signed = if (cell.negative) -numeric else numeric
                val option = ScreenNumberParser.RecognizedOption(
                    value = signed,
                    negative = cell.negative,
                    confidence = cell.colorConfidence,
                    box = Rect(cell.crop)
                )
                options += Triple(cell, option, numeric)
            }
        }

        val orderedOptions = options
            .sortedWith(compareBy<Triple<CellSpec, ScreenNumberParser.RecognizedOption, Int>> { it.first.slotRow }
                .thenBy { it.first.slotColumn })
            .map { it.second }

        if (targets.isEmpty()) warnings += "未识别出当前目标数字"
        if (orderedOptions.size < expectedOptions) {
            warnings += "底部数字牌识别到 ${orderedOptions.size}/$expectedOptions 个"
        }

        val rawText = rowResults.flatMap { result ->
            result.textBlocks.flatMap { it.lines }
        }.joinToString("\n") { line ->
            val b = line.boundingBox
            val where = if (b == null) "" else "[${b.left},${b.top},${b.right},${b.bottom}] "
            where + line.text.trim()
        }

        return ScreenNumberParser.RecognitionFrame(
            targets = targets,
            options = orderedOptions,
            rawText = rawText,
            warnings = warnings.distinct()
        )
    }

    /**
     * Relative channel voting. Red/purple is distinguished from blue by comparing
     * red-green and blue-green surplus, so dimming or fading the game does not flip
     * the sign until the pixels become essentially neutral gray.
     */
    private fun voteColor(
        pixels: IntArray,
        width: Int,
        height: Int,
        originX: Int,
        originY: Int,
        overlay: Rect?
    ): ColorVote {
        var negativeVotes = 0
        var positiveVotes = 0
        for (y in 0 until height) {
            val screenY = originY + y
            for (x in 0 until width) {
                val screenX = originX + x
                if (overlay != null && screenX >= overlay.left && screenX < overlay.right &&
                    screenY >= overlay.top && screenY < overlay.bottom
                ) continue
                val color = pixels[y * width + x]
                val r = (color shr 16) and 0xFF
                val g = (color shr 8) and 0xFF
                val b = color and 0xFF
                if (max(r, max(g, b)) < 35) continue
                val red = r - g
                val blue = b - g
                if (red >= 14 && red >= blue * 0.55f && r >= b * 0.62f) {
                    negativeVotes++
                } else if (blue >= 14 && blue > red * 1.15f) {
                    positiveVotes++
                }
            }
        }
        val total = negativeVotes + positiveVotes
        val confidence = if (total == 0) 0f else abs(negativeVotes - positiveVotes).toFloat() / total
        return ColorVote(negativeVotes >= positiveVotes, confidence, negativeVotes, positiveVotes)
    }

    private fun extractGlyphs(
        pixels: IntArray,
        width: Int,
        height: Int,
        originX: Int,
        originY: Int,
        kind: Kind,
        screenHeight: Int,
        overlay: Rect?
    ): BooleanArray {
        val count = width * height
        val histogram = IntArray(256)
        val highValues = IntArray(count)
        var histogramCount = 0
        for (y in 0 until height) {
            val screenY = originY + y
            for (x in 0 until width) {
                val screenX = originX + x
                val index = y * width + x
                if (overlay != null && screenX >= overlay.left && screenX < overlay.right &&
                    screenY >= overlay.top && screenY < overlay.bottom
                ) {
                    highValues[index] = 0
                    continue
                }
                val color = pixels[index]
                val r = (color shr 16) and 0xFF
                val g = (color shr 8) and 0xFF
                val b = color and 0xFF
                val high = max(r, max(g, b))
                highValues[index] = high
                histogram[high]++
                histogramCount++
            }
        }
        if (histogramCount == 0) return BooleanArray(count)

        // Adaptive threshold relative to the local bright tail. Dimmer game themes
        // lower the tail, so glyphs stay detectable without a fixed neon brightness.
        var cumulative = 0
        var p99 = 0
        val targetCount = (histogramCount * 0.99f).toInt().coerceAtLeast(1)
        for (value in 0..255) {
            cumulative += histogram[value]
            if (cumulative >= targetCount) {
                p99 = value
                break
            }
        }
        val threshold = max(35, (p99 * 0.30f).toInt())

        val active = BooleanArray(count)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val index = row + x
                val high = highValues[index]
                if (high < threshold) continue
                val color = pixels[index]
                val r = (color shr 16) and 0xFF
                val g = (color shr 8) and 0xFF
                val b = color and 0xFF
                val chroma = high - min(r, min(g, b))
                if (chroma >= max(16, high / 8)) active[index] = true
            }
        }

        val minHeight: Int
        val maxHeight: Int
        val minArea: Int
        if (kind == Kind.TARGET) {
            minHeight = (screenHeight * 0.040f).toInt().coerceAtLeast(24)
            maxHeight = (screenHeight * 0.140f).toInt().coerceAtLeast(minHeight + 1)
            minArea = 300
        } else {
            minHeight = (screenHeight * 0.022f).toInt().coerceAtLeast(16)
            maxHeight = (screenHeight * 0.065f).toInt().coerceAtLeast(minHeight + 1)
            minArea = 100
        }

        return keepGlyphComponents(active, width, height, minHeight, maxHeight, minArea)
    }

    /**
     * Keeps connected components whose aspect ratio and height look like one or more
     * adjacent digits. Long thin tile borders and small badge glyphs are rejected.
     */
    private fun keepGlyphComponents(
        active: BooleanArray,
        width: Int,
        height: Int,
        minHeight: Int,
        maxHeight: Int,
        minArea: Int
    ): BooleanArray {
        val count = width * height
        val visited = BooleanArray(count)
        val kept = BooleanArray(count)
        val queue = IntArray(count)
        val points = IntArray(count)

        for (start in 0 until count) {
            if (!active[start] || visited[start]) continue
            var head = 0
            var tail = 0
            var pointCount = 0
            var minX = width
            var maxX = 0
            var minY = height
            var maxY = 0
            queue[tail++] = start
            visited[start] = true
            while (head < tail) {
                val index = queue[head++]
                points[pointCount++] = index
                val x = index % width
                val y = index / width
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                val yStart = max(0, y - 1)
                val yEnd = min(height - 1, y + 1)
                val xStart = max(0, x - 1)
                val xEnd = min(width - 1, x + 1)
                for (ny in yStart..yEnd) {
                    val base = ny * width
                    for (nx in xStart..xEnd) {
                        val n = base + nx
                        if (active[n] && !visited[n]) {
                            visited[n] = true
                            queue[tail++] = n
                        }
                    }
                }
            }
            val boxWidth = maxX - minX + 1
            val boxHeight = maxY - minY + 1
            val aspect = boxWidth.toFloat() / boxHeight.toFloat()
            if (boxHeight in minHeight..maxHeight && aspect in 0.16f..2.6f && pointCount >= minArea) {
                for (i in 0 until pointCount) kept[points[i]] = true
            }
        }
        return kept
    }

    private fun boundingBox(mask: BooleanArray, width: Int, height: Int): Rect? {
        var minX = width
        var maxX = -1
        var minY = height
        var maxY = -1
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                if (mask[row + x]) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        return if (maxX < minX || maxY < minY) null else Rect(minX, minY, maxX + 1, maxY + 1)
    }

    private fun extractTokens(result: Text): List<RawToken> {
        val out = mutableListOf<RawToken>()
        for (line in result.textBlocks.flatMap { it.lines }) {
            val lineText = line.text.trim()
            if (lineText.none { it.isDigit() }) continue
            val lineBox = line.boundingBox ?: continue
            val pure = pureNumber.matchEntire(lineText)
            if (pure != null) {
                addToken(out, RawToken(pure.groupValues[1], Rect(lineBox)))
                continue
            }
            val numericElements = line.elements.filter { it.text.any(Char::isDigit) }
            if (numericElements.isNotEmpty()) {
                for (element in numericElements) {
                    val box = element.boundingBox ?: continue
                    val matches = digitsOnly.findAll(element.text).toList()
                    for (match in matches) {
                        val tokenBox = if (matches.size == 1) {
                            Rect(box)
                        } else {
                            subRect(box, element.text, match.range.first, match.range.last + 1)
                        }
                        addToken(out, RawToken(match.value, tokenBox))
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
                addToken(out, RawToken(match.value, box))
            }
        }
        return out
    }

    private fun addToken(out: MutableList<RawToken>, token: RawToken) {
        if (token.box.width() <= 0 || token.box.height() <= 0) return
        val duplicate = out.any { existing ->
            existing.digits == token.digits && overlapFraction(existing.box, token.box) > 0.7f
        }
        if (!duplicate) out.add(token)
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
}
