package com.zeroclear.app

/**
 * A playable tile. The sign is part of [value]; [remaining] is the small badge count.
 */
data class BoardOption(
    val id: String,
    val value: Int,
    val remaining: Int
)

/**
 * One number which still has to be reduced to zero. Completed targets are moved to
 * an archive so the plan list can show their finished state.
 */
data class BoardTarget(
    val id: String,
    val value: Int
)

data class CompletedTarget(
    val id: String,
    val targetId: String,
    val targetValue: Int,
    val clearedAt: Long
)

data class PlannedUse(
    val value: Int,
    val count: Int,
    val remainingBefore: Int,
    val remainingAfter: Int
)

data class PlanStep(
    val targetId: String,
    val targetValue: Int,
    val uses: List<PlannedUse>
)

data class UncoveredTarget(
    val targetId: String,
    val targetValue: Int
)

enum class PlanStatus {
    WAITING,
    FULL,
    PARTIAL,
    NONE,
    ALL_DONE
}

data class PlanResult(
    val status: PlanStatus = PlanStatus.WAITING,
    val steps: List<PlanStep> = emptyList(),
    val uncovered: List<UncoveredTarget> = emptyList(),
    val nodes: Int = 0,
    val truncated: Boolean = false,
    val elapsedMs: Long = 0
)

data class HistoryRecord(
    val id: String,
    val createdAt: Long,
    val source: String,
    val options: List<BoardOption>,
    val targets: List<BoardTarget>,
    val result: PlanResult,
    val completedCount: Int,
    val signature: String
)

/**
 * Layout values are fractions of the captured screen height. The defaults match the
 * supplied ZeroClear mini-game: the current target is the giant number between the
 * countdown and the 2x4 tile board.
 */
data class RecognitionSettings(
    val targetBandTop: Float = 0.52f,
    val targetBandBottom: Float = 0.70f,
    val optionBandTop: Float = 0.70f,
    val stableFrames: Int = 2,
    val scanIntervalMs: Long = 1_200L
) {
    fun summary(): String =
        "目标 ${(targetBandTop * 100).toInt()}%–${(targetBandBottom * 100).toInt()}% · " +
            "数字牌 ≥${(optionBandTop * 100).toInt()}% · 稳定 ${stableFrames} 帧 · ${scanIntervalMs}ms"
}

data class AppUiState(
    val options: List<BoardOption> = emptyList(),
    val targets: List<BoardTarget> = emptyList(),
    val plan: PlanResult = PlanResult(),
    val computing: Boolean = false,
    val capturing: Boolean = false,
    val paused: Boolean = false,
    val overlayRunning: Boolean = false,
    val manualOverride: Boolean = false,
    val boardSource: String = "none",
    val scanStatus: String = "等待授权并开始识别",
    val lastScanAt: Long = 0L,
    val completedArchive: List<CompletedTarget> = emptyList(),
    val history: List<HistoryRecord> = emptyList(),
    val settings: RecognitionSettings = RecognitionSettings()
) {
    val pendingCount: Int get() = targets.size

    fun aggregateRemaining(value: Int): Int =
        options.filter { it.value == value }.sumOf { it.remaining.coerceAtLeast(0) }

    fun boardSignature(): String = buildString {
        targets.forEach { append("T:").append(it.id).append(':').append(it.value).append(';') }
        append('|')
        options.forEach {
            append("O:").append(it.id).append(':').append(it.value).append(':')
                .append(it.remaining).append(';')
        }
    }
}

fun signed(value: Int): String = if (value > 0) "+$value" else value.toString()
