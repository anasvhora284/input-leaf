package com.inputleaf.android.inject

import com.google.common.truth.Truth.assertThat
import kotlin.math.abs
import kotlin.math.sign
import org.junit.Test

class SlowMovesTest {
    private var now = 0L
    private val moves = SlowMoves { now }
    private var serverX = 500
    private var last = 500 to 300

    /** Moves the server's pointer to [x] in 8 ms steps of [step] pixels; returns every x shown. */
    private fun go(x: Int, step: Int, serverWidth: Int = 1000): List<Int> = buildList {
        while (serverX != x) {
            serverX += (x - serverX).sign * minOf(step, abs(x - serverX))
            now += 8_000_000
            last = moves.move(serverX, 300, serverWidth, 600, 1000, 600)
            add(last.first)
        }
    }

    private fun start(x: Int) {
        serverX = x
        moves.reset(x, 300)
    }

    @Test
    fun `a slow move covers less distance than a fast one`() {
        start(500)
        go(550, step = 1)
        assertThat(last.first).isEqualTo(520)
        start(300)
        go(700, step = 20)
        assertThat(last.first).isWithin(20).of(700)
    }

    @Test
    fun `a slow move and back returns to the same spot`() {
        start(500)
        go(550, step = 1)
        go(500, step = 1)
        assertThat(last.first).isEqualTo(500)
    }

    @Test
    fun `a fast move takes the offset back`() {
        start(400)
        go(450, step = 1)
        assertThat(last.first).isEqualTo(420)
        go(700, step = 20)
        assertThat(last.first).isEqualTo(700)
    }

    @Test
    fun `the pointer reaches each edge exactly when the server does, without reversing`() {
        for (step in listOf(1, 3, 20)) {
            start(500)
            val right = go(999, step)
            assertThat(right.last()).isEqualTo(999)
            assertThat(right).isInOrder()
            assertThat(right.dropLast(2).last()).isLessThan(999)
            val left = go(0, step)
            assertThat(left.last()).isEqualTo(0)
            assertThat(left.reversed()).isInOrder()
        }
    }

    @Test
    fun `a still mouse keeps the pointer still`() {
        start(500)
        go(550, step = 1)
        val before = last
        now += 2_000_000_000
        assertThat(moves.move(serverX, 300, 1000, 600, 1000, 600)).isEqualTo(before)
    }

    @Test
    fun `packets that arrive together still count as slow`() {
        start(500)
        repeat(10) {
            now += 40_000_000
            repeat(5) { serverX++; last = moves.move(serverX, 300, 1000, 600, 1000, 600) }
        }
        assertThat(last.first).isLessThan(535)
    }

    @Test
    fun `works together with the mouse speed setting`() {
        start(250)
        go(499, step = 1, serverWidth = 500)
        assertThat(last.first).isEqualTo(999)
    }

    @Test
    fun `an unknown screen size changes nothing`() {
        assertThat(moves.move(300, 200, 0, 0, 0, 0)).isEqualTo(300 to 200)
    }
}
