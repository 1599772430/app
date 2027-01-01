package com.zeroclear.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BoardParserTest {
    @Test
    fun negativeFieldsBecomeNegativeValuesAndPositiveFieldsStayPositive() {
        val board = BoardParser.buildBoard(
            negativeOptions = "42 34 28 48",
            positiveOptions = "37 13 23 31",
            negativeTargets = "44 81 16 12",
            positiveTargets = "19 6 67"
        )
        assertEquals(listOf(-42, -34, -28, -48, 37, 13, 23, 31), board.options.map { it.value })
        assertEquals(listOf(-44, -81, -16, -12, 19, 6, 67), board.targets.map { it.value })
        assertTrue(board.options.all { it.remaining == GlobalSolver.UNLIMITED })
        assertTrue(board.warning == null)
    }

    @Test
    fun supportsSpacesCommasChineseCommasNewlinesAndBatchPaste() {
        val board = BoardParser.buildBoard(
            "-42,\n34 28，48",
            "37, 13,23\n31",
            "44，81 16\n12",
            "+19, 6 67"
        )
        assertEquals(listOf(-42, -34, -28, -48, 37, 13, 23, 31), board.options.map { it.value })
        assertEquals(listOf(-44, -81, -16, -12, 19, 6, 67), board.targets.map { it.value })
    }

    @Test
    fun countsAreOptionalAndStillSupportedByTheSolverInput() {
        val board = BoardParser.buildBoard("42", "37 13", "", "", "3 4 5")
        assertEquals(listOf(3, 4, 5), board.options.map { it.remaining })
    }

    @Test
    fun zeroAvailableTileIsIgnoredButZeroTargetIsKept() {
        val board = BoardParser.buildBoard("0 42", "0", "0", "")
        assertEquals(listOf(-42), board.options.map { it.value })
        assertEquals(listOf(0), board.targets.map { it.value })
    }

    @Test
    fun mismatchWarningDoesNotDropData() {
        val board = BoardParser.buildBoard("42 34", "37", "", "", "2")
        assertEquals(3, board.options.size)
        assertEquals(listOf(2, GlobalSolver.UNLIMITED, GlobalSolver.UNLIMITED), board.options.map { it.remaining })
        assertNotNull(board.warning)
    }

    @Test
    fun formattingRoundTripsMagnitudeFields() {
        val board = BoardParser.buildBoard("42 28", "37 13", "44", "19")
        assertEquals("42 28", BoardParser.negativeOptionsText(board.options))
        assertEquals("37 13", BoardParser.positiveOptionsText(board.options))
        assertEquals("44", BoardParser.negativeTargetsText(board.targets))
        assertEquals("19", BoardParser.positiveTargetsText(board.targets))
    }
}
