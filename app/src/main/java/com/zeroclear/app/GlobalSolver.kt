package com.zeroclear.app

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Joint bounded-number planner.
 *
 * Every target is cleared by a multiset of available numbers whose signed sum is the
 * opposite of the target. All targets share the same remaining-use capacities, so the
 * search is performed over all targets together instead of solving them greedily one
 * by one. Tiles of equal value are aggregated for search and may be consumed in any
 * order afterwards.
 *
 * Objective, in order:
 *   1. clear as many targets as possible;
 *   2. use as few number tiles as possible (fewer operations);
 *   3. prefer consuming numbers with a larger remaining supply.
 */
object GlobalSolver {
    /** Auto mode does not read the tiny usage badges, so each tile is treated as abundant. */
    const val UNLIMITED = 999
    const val MAX_COMBO_ITEMS = 6
    const val MAX_COMBOS_PER_TARGET = 240
    const val DEFAULT_MAX_NODES = 800_000
    const val DEFAULT_TIME_LIMIT_MS = 1_800L

    data class ValueUse(val value: Int, val count: Int)

    data class RawStep(
        val targetId: String,
        val targetValue: Int,
        val uses: List<ValueUse>
    )

    data class RawResult(
        val status: PlanStatus,
        val steps: List<RawStep>,
        val uncovered: List<UncoveredTarget>,
        val nodes: Int,
        val truncated: Boolean,
        val elapsedMs: Long
    )

    private data class Group(val value: Int, val remaining: Int)

    private data class Combo(
        val uses: List<ValueUse>,
        val pieces: Int,
        val scarcity: Double
    )

    fun solve(
        options: List<BoardOption>,
        targets: List<BoardTarget>,
        maxNodes: Int = DEFAULT_MAX_NODES,
        timeLimitMs: Long = DEFAULT_TIME_LIMIT_MS
    ): RawResult {
        val started = System.nanoTime()
        fun elapsedMs(): Long = (System.nanoTime() - started) / 1_000_000L

        if (targets.isEmpty()) {
            return RawResult(PlanStatus.ALL_DONE, emptyList(), emptyList(), 0, false, elapsedMs())
        }

        val groups = options
            .filter { it.remaining > 0 && it.value != 0 }
            .groupBy { it.value }
            .map { (value, items) -> Group(value, items.sumOf { it.remaining }) }
            .sortedWith(compareByDescending<Group> { abs(it.value) }.thenBy { it.value })

        if (groups.isEmpty()) {
            return RawResult(
                status = PlanStatus.NONE,
                steps = emptyList(),
                uncovered = targets.map { UncoveredTarget(it.id, it.value) },
                nodes = 0,
                truncated = false,
                elapsedMs = elapsedMs()
            )
        }

        var truncated = false
        val deadline = started + timeLimitMs * 1_000_000L
        val combosByTarget = targets.map { target ->
            if (target.value == 0) {
                listOf(Combo(emptyList(), 0, 0.0))
            } else {
                val generated = generateCombos(groups, -target.value, deadline)
                truncated = truncated || generated.second
                generated.first
            }
        }

        // Scarce targets first reduces branching and finds full solutions quickly.
        val order = targets.indices.sortedWith(
            compareBy<Int> { combosByTarget[it].size }
                .thenByDescending { abs(targets[it].value) }
        )

        val valueIndex = groups.indices.associate { groups[it].value to it }
        val used = IntArray(groups.size)
        val chosen = arrayOfNulls<Combo>(targets.size)
        var bestChosen: Array<Combo?>? = null
        var bestCleared = -1
        var bestPieces = Int.MAX_VALUE
        var bestScarcity = Double.MAX_VALUE
        var nodes = 0
        var searchLimitHit = false

        fun consider(cleared: Int, pieces: Int, scarcity: Double) {
            val better = cleared > bestCleared ||
                (cleared == bestCleared && pieces < bestPieces) ||
                (cleared == bestCleared && pieces == bestPieces && scarcity < bestScarcity - 1e-12)
            if (better) {
                bestCleared = cleared
                bestPieces = pieces
                bestScarcity = scarcity
                bestChosen = chosen.copyOf()
            }
        }

        fun search(depth: Int, cleared: Int, pieces: Int, scarcity: Double) {
            if (searchLimitHit) return
            nodes++
            if (nodes > maxNodes || ((nodes and 1023) == 0 && System.nanoTime() > deadline)) {
                searchLimitHit = true
                return
            }

            val left = order.size - depth
            if (cleared + left < bestCleared) return
            if (cleared + left == bestCleared) {
                if (pieces > bestPieces) return
                if (pieces == bestPieces && scarcity >= bestScarcity - 1e-12) return
            }

            if (depth == order.size) {
                consider(cleared, pieces, scarcity)
                return
            }

            val ti = order[depth]
            for (combo in combosByTarget[ti]) {
                var fits = true
                for (use in combo.uses) {
                    val gi = valueIndex.getValue(use.value)
                    if (used[gi] + use.count > groups[gi].remaining) {
                        fits = false
                        break
                    }
                }
                if (!fits) continue

                var deltaScarcity = 0.0
                for (use in combo.uses) {
                    val gi = valueIndex.getValue(use.value)
                    val before = used[gi]
                    val after = before + use.count
                    deltaScarcity += ((after * after - before * before).toDouble()) / groups[gi].remaining
                    used[gi] = after
                }
                chosen[ti] = combo
                search(depth + 1, cleared + 1, pieces + combo.pieces, scarcity + deltaScarcity)
                chosen[ti] = null
                for (use in combo.uses) {
                    used[valueIndex.getValue(use.value)] -= use.count
                }
                if (searchLimitHit) return
            }

            // Leaving this target for the partial plan.
            search(depth + 1, cleared, pieces, scarcity)
        }

        search(0, 0, 0, 0.0)
        truncated = truncated || searchLimitHit

        val selected = bestChosen ?: arrayOfNulls(targets.size)
        val steps = mutableListOf<RawStep>()
        val uncovered = mutableListOf<UncoveredTarget>()
        targets.forEachIndexed { index, target ->
            val combo = selected[index]
            if (combo == null) {
                uncovered += UncoveredTarget(target.id, target.value)
            } else {
                steps += RawStep(target.id, target.value, combo.uses)
            }
        }

        val status = when {
            steps.size == targets.size -> PlanStatus.FULL
            steps.isEmpty() -> PlanStatus.NONE
            else -> PlanStatus.PARTIAL
        }
        return RawResult(
            status = status,
            steps = steps,
            uncovered = uncovered,
            nodes = nodes,
            truncated = truncated,
            elapsedMs = elapsedMs()
        )
    }

    /**
     * Enumerates bounded multisets by increasing item count. The first item-count
     * levels contain the shortest combinations; a hard cap keeps pathological inputs
     * bounded while [truncated] tells the UI that the result may not be exhaustive.
     */
    private fun generateCombos(
        groups: List<Group>,
        needed: Int,
        deadlineNanos: Long
    ): Pair<List<Combo>, Boolean> {
        val n = groups.size
        val values = IntArray(n) { groups[it].value }
        val caps = IntArray(n) { min(groups[it].remaining, MAX_COMBO_ITEMS) }
        val found = mutableListOf<Combo>()
        var truncated = false

        for (k in 1..MAX_COMBO_ITEMS) {
            val counts = IntArray(n)

            fun emit() {
                val uses = ArrayList<ValueUse>()
                var pieces = 0
                var scarcity = 0.0
                for (i in 0 until n) {
                    val c = counts[i]
                    if (c > 0) {
                        uses += ValueUse(values[i], c)
                        pieces += c
                        scarcity += c.toDouble() / groups[i].remaining
                    }
                }
                found += Combo(uses, pieces, scarcity)
            }

            fun dfs(start: Int, left: Int, sum: Long) {
                if (found.size >= MAX_COMBOS_PER_TARGET || System.nanoTime() > deadlineNanos) {
                    truncated = true
                    return
                }
                if (left == 0) {
                    if (sum == needed.toLong()) emit()
                    return
                }

                // Safe bound: enough capacity ignoring the shared item limit.
                var maxAdd = 0L
                var minAdd = 0L
                for (i in start until n) {
                    val slots = min(caps[i], left)
                    val value = values[i]
                    if (value > 0) maxAdd += value.toLong() * slots else minAdd += value.toLong() * slots
                }
                val diff = needed.toLong() - sum
                if (diff > maxAdd || diff < minAdd) return

                // Picking the first used group at i enumerates every multiset once.
                for (i in start until n) {
                    val value = values[i]
                    val maxCopies = min(caps[i], left)
                    for (c in 1..maxCopies) {
                        counts[i] = c
                        dfs(i + 1, left - c, sum + value.toLong() * c)
                        if (truncated) {
                            counts[i] = 0
                            return
                        }
                    }
                    counts[i] = 0
                }
            }

            dfs(0, k, 0L)
            if (truncated) break
            if (found.size >= MAX_COMBOS_PER_TARGET) {
                if (k < MAX_COMBO_ITEMS) truncated = true
                break
            }
        }

        found.sortWith(compareBy<Combo> { it.pieces }.thenBy { it.scarcity })
        return found to truncated
    }
}
