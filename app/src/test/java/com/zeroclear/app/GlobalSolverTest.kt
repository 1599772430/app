package com.zeroclear.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlobalSolverTest {
    private fun options(vararg pairs: Pair<Int, Int>): List<BoardOption> =
        pairs.mapIndexed { index, (value, remaining) -> BoardOption("o$index", value, remaining) }

    private fun targets(vararg values: Int): List<BoardTarget> =
        values.mapIndexed { index, value -> BoardTarget("t$index", value) }

    private fun fullGameOptions(): List<BoardOption> = options(
        -22 to 999, -16 to 999, -12 to 999, -44 to 999,
        11 to 999, 23 to 999, 31 to 999, 37 to 999
    )

    private fun verifyPlan(
        options: List<BoardOption>,
        targets: List<BoardTarget>,
        result: GlobalSolver.RawResult
    ) {
        val caps = options.groupBy { it.value }.mapValues { (_, list) -> list.sumOf { it.remaining } }
        val used = mutableMapOf<Int, Int>()
        result.steps.forEach { step ->
            val target = targets.first { it.id == step.targetId }
            val sum = step.uses.sumOf { it.value * it.count }
            assertEquals("step must clear its target", 0, target.value + sum)
            step.uses.forEach { use ->
                used[use.value] = (used[use.value] ?: 0) + use.count
            }
        }
        used.forEach { (value, count) ->
            assertTrue("value $value used $count but cap is ${caps[value]}", count <= (caps[value] ?: 0))
        }
    }

    @Test
    fun currentGameTargetMinus31UsesSinglePlus31Tile() {
        val result = GlobalSolver.solve(fullGameOptions(), targets(-31))
        assertEquals(PlanStatus.FULL, result.status)
        assertEquals(1, result.steps.size)
        val uses = result.steps.single().uses
        assertEquals(1, uses.size)
        assertEquals(31, uses.single().value)
        assertEquals(1, uses.single().count)
        assertFalse(result.truncated)
    }

    @Test
    fun targetPositive38UsesTwoNegativeTiles() {
        val result = GlobalSolver.solve(fullGameOptions(), targets(38))
        assertEquals(PlanStatus.FULL, result.status)
        val uses = result.steps.single().uses.associate { it.value to it.count }
        assertEquals(mapOf(-22 to 1, -16 to 1), uses)
    }

    @Test
    fun mixedPositiveAndNegativeTilesAreAllowed() {
        val result = GlobalSolver.solve(options(-42 to 999, 23 to 999), targets(19))
        assertEquals(PlanStatus.FULL, result.status)
        val uses = result.steps.single().uses.associate { it.value to it.count }
        assertEquals(mapOf(-42 to 1, 23 to 1), uses)
    }

    @Test
    fun prefersOneTileOverTwoTiles() {
        val result = GlobalSolver.solve(options(10 to 999, 5 to 999), targets(-10))
        assertEquals(PlanStatus.FULL, result.status)
        val uses = result.steps.single().uses
        assertEquals(1, uses.size)
        assertEquals(10, uses.single().value)
        assertEquals(1, uses.single().count)
    }

    @Test
    fun maximumCoverageIsReturnedWhenAllTargetsCannotBeCleared() {
        val opts = options(10 to 1, 6 to 1, 4 to 1)
        val ts = targets(-10, -16)
        val result = GlobalSolver.solve(opts, ts)
        assertEquals(PlanStatus.PARTIAL, result.status)
        assertEquals(1, result.steps.size)
        assertEquals(1, result.uncovered.size)
        verifyPlan(opts, ts, result)
    }

    @Test
    fun jointPlanSatisfiesAllCapacitiesAcrossTargets() {
        val opts = options(8 to 1, 5 to 1, 3 to 2)
        val ts = targets(-8, -11)
        val result = GlobalSolver.solve(opts, ts)
        assertEquals(PlanStatus.FULL, result.status)
        assertEquals(2, result.steps.size)
        assertTrue(result.uncovered.isEmpty())
        verifyPlan(opts, ts, result)
    }

    @Test
    fun twoCurrentGameTargetsArePlannedTogether() {
        val opts = fullGameOptions()
        val ts = targets(-31, 38)
        val result = GlobalSolver.solve(opts, ts)
        assertEquals(PlanStatus.FULL, result.status)
        assertEquals(2, result.steps.size)
        verifyPlan(opts, ts, result)
    }

    @Test
    fun duplicateValuesShareTheirCombinedCapacity() {
        val opts = options(11 to 2, 31 to 1)
        val ts = targets(-31, -22)
        val result = GlobalSolver.solve(opts, ts)
        assertEquals(PlanStatus.FULL, result.status)
        assertEquals(2, result.steps.size)
        verifyPlan(opts, ts, result)
    }

    @Test
    fun noAvailableTilesReturnsUncoveredTargets() {
        val result = GlobalSolver.solve(emptyList(), targets(-31))
        assertEquals(PlanStatus.NONE, result.status)
        assertEquals(1, result.uncovered.size)
    }

    @Test
    fun completedBoardWithNoTargetsIsAllDone() {
        val result = GlobalSolver.solve(fullGameOptions(), emptyList())
        assertEquals(PlanStatus.ALL_DONE, result.status)
        assertTrue(result.steps.isEmpty())
    }
}
