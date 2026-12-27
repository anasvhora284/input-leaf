package com.inputleaf.android.shizuku.uhid

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class HidMouseStateTest {

    @Test
    fun `attaching is not yet attached but is attached-or-attaching`() {
        val state = HidMouseState(maxX = 1079, maxY = 2413)
        state.beginAttach()
        assertThat(state.attached).isFalse()
        assertThat(state.isAttachedOrAttaching()).isTrue()
        assertThat(state.phase).isEqualTo(HidMouseState.AttachPhase.ATTACHING)
    }

    @Test
    fun `pending enter is retained and consumed after attach completes`() {
        val state = HidMouseState(maxX = 1079, maxY = 2413)
        state.updatePointerTarget(520, 0)
        state.beginAttach()
        assertThat(state.phase).isEqualTo(HidMouseState.AttachPhase.ATTACHING)
        assertThat(state.peekPendingSnap()).isEqualTo(Pair(520, 0))

        state.completeAttach(newDevice = true)
        assertThat(state.attached).isTrue()
        assertThat(state.consumePendingSnap()).isEqualTo(Pair(520, 0))
    }

    @Test
    fun `DMMV during attach updates latest pending target`() {
        val state = HidMouseState(maxX = 1079, maxY = 2413)
        state.updatePointerTarget(520, 0)
        state.beginAttach()
        assertThat(state.queueTargetWhileAttaching(600, 100)).isTrue()
        assertThat(state.peekPendingSnap()).isEqualTo(Pair(600, 100))
    }

    @Test
    fun `idempotent attach does not reseed cooked estimate`() {
        val state = HidMouseState(maxX = 1079, maxY = 2413)
        state.completeAttach(newDevice = true)
        state.clearCenterSeed()
        val before = state.cookedPosition()
        state.updatePointerTarget(700, 1206)
        state.applySuccessfulPlan(MouseEdgeAnchor.plan(state.plannerInput(0L), 0), 0L)
        val afterMove = state.cookedPosition()
        state.completeAttach(newDevice = false)
        assertThat(state.cookedPosition()).isEqualTo(afterMove)
        assertThat(state.cookedPosition()).isNotEqualTo(before)
    }

    @Test
    fun `resize while attached scales cooked and protocol coords`() {
        val state = HidMouseState(maxX = 1079, maxY = 2413)
        state.completeAttach(newDevice = true)
        state.updatePointerTarget(540, 1200)
        state.resizeDisplay(newMaxX = 1919, newMaxY = 1079)
        assertThat(state.protocolX).isEqualTo(960)
        assertThat(state.cookedX).isWithin(0.5).of(539.0 * 1919 / 1079)
        assertThat(state.edgeFlags).isEqualTo(MouseEdgeAnchor.Flags())
    }

    @Test
    fun `successful move advances cooked estimate by Android's fractional move`() {
        val state = HidMouseState(maxX = 1079, maxY = 2413)
        state.completeAttach(newDevice = true)
        state.clearCenterSeed()
        state.updatePointerTarget(539, 1006)
        val plan = MouseEdgeAnchor.plan(state.plannerInput(0L), 0)
        state.applySuccessfulPlan(plan, 0L)
        // 98 counts at the base gain of 2.0416 px.
        assertThat(state.cookedY).isWithin(0.001).of(1206 - 98 * 2.0416)
    }

    @Test
    fun `applySuccessfulPlan updates cooked and flags on success only`() {
        val state = HidMouseState(maxX = 1079, maxY = 2413)
        state.completeAttach(newDevice = true)
        state.clearCenterSeed()
        state.updatePointerTarget(0, 200)
        val plan = MouseEdgeAnchor.plan(state.plannerInput(nowNs = 5L), 0)
        assertThat(plan.isEdgePulse).isTrue()
        assertThat(state.edgeFlags.minX).isFalse()
        state.applySuccessfulPlan(plan, sentAtNs = 5L)
        assertThat(state.cookedX).isEqualTo(0.0)
        assertThat(state.edgeFlags.minX).isTrue()
    }

    @Test
    fun `stable leave discards pending so a later attach cannot reuse it`() {
        val state = HidMouseState(maxX = 1079, maxY = 2413)
        state.onEnter(0, 0)
        state.completeAttach(newDevice = true)
        state.snap()
        assertThat(state.cookedX).isEqualTo(0.0)
        assertThat(state.edgeFlags.minX).isTrue()

        state.markLeave()
        state.detach()
        assertThat(state.phase).isEqualTo(HidMouseState.AttachPhase.DETACHED)
        assertThat(state.peekPendingSnap()).isNull()
        assertThat(state.edgeFlags).isEqualTo(MouseEdgeAnchor.Flags())
        assertThat(state.needsCenterSeed()).isFalse()
    }

    @Test
    fun `stable leave then enter at a different edge snaps from fresh center`() {
        val state = HidMouseState(maxX = 1079, maxY = 2413)
        state.onEnter(0, 0)
        state.completeAttach(newDevice = true)
        state.snap()
        assertThat(state.cookedPosition()).isEqualTo(Pair(0.0, 0.0))

        state.markLeave()
        state.detach()
        assertThat(state.peekPendingSnap()).isNull()

        state.onEnter(1079, 2413)
        state.beginAttach()
        state.completeAttach(newDevice = true)
        assertThat(state.cookedPosition()).isEqualTo(Pair(state.centerX().toDouble(), state.centerY().toDouble()))
        assertThat(state.peekPendingSnap()).isEqualTo(Pair(1079, 2413))
        assertThat(state.edgeFlags).isEqualTo(MouseEdgeAnchor.Flags())
        assertThat(state.needsCenterSeed()).isTrue()

        val plans = state.snap()
        assertThat(plans.any { it.isEdgePulse && it.hidX == HidMouse.MAX_DELTA }).isTrue()
        assertThat(plans.any { it.isEdgePulse && it.hidY == HidMouse.MAX_DELTA }).isTrue()
        assertThat(state.cookedPosition()).isEqualTo(Pair(1079.0, 2413.0))
        assertThat(state.peekPendingSnap()).isNull()
    }

    @Test
    fun `enter after leave but before detach keeps the new target`() {
        val state = HidMouseState(maxX = 1079, maxY = 2413)
        state.onEnter(0, 50)
        state.completeAttach(newDevice = true)
        state.snap()

        state.markLeave()
        state.onEnter(1079, 2000)
        state.detach()
        assertThat(state.peekPendingSnap()).isEqualTo(Pair(1079, 2000))
        assertThat(state.protocolX).isEqualTo(1079)
        assertThat(state.protocolY).isEqualTo(2000)

        state.beginAttach()
        state.completeAttach(newDevice = true)
        assertThat(state.cookedPosition()).isEqualTo(Pair(state.centerX().toDouble(), state.centerY().toDouble()))
        assertThat(state.peekPendingSnap()).isEqualTo(Pair(1079, 2000))
        state.snap()
        assertThat(state.cookedX).isEqualTo(1079.0)
        assertThat(state.cookedY).isAtLeast(1500.0)
    }

    @Test
    fun `rapid re-enter while attached plans from current cooked not center`() {
        val state = HidMouseState(maxX = 1079, maxY = 2413)
        state.onEnter(0, 0)
        state.completeAttach(newDevice = true)
        state.snap()
        val leftTop = state.cookedPosition()
        assertThat(leftTop).isEqualTo(Pair(0.0, 0.0))

        state.markLeave()
        state.onEnter(1079, 1800)
        assertThat(state.attached).isTrue()
        assertThat(state.cookedPosition()).isEqualTo(leftTop)
        assertThat(state.needsCenterSeed()).isFalse()
        assertThat(state.edgeFlags).isEqualTo(MouseEdgeAnchor.Flags())

        val plans = MouseEdgeAnchor.planSnap(state.plannerInput(nowNs = 20L), 0)
        assertThat(plans.any { it.hidX == HidMouse.MAX_DELTA }).isTrue()
        plans.filter { !it.isNoOp }.forEach { state.applySuccessfulPlan(it, 20L) }
        assertThat(state.cookedX).isEqualTo(1079.0)
        assertThat(state.cookedY).isAtLeast(1000.0)
        assertThat(state.cookedY).isNotEqualTo(0.0)
    }

    @Test
    fun `DMMV during attach replaces a stale enter target`() {
        val state = HidMouseState(maxX = 1079, maxY = 2413)
        state.onEnter(0, 0)
        state.completeAttach(newDevice = true)
        state.snap()
        state.markLeave()
        state.detach()

        state.onEnter(100, 0)
        state.beginAttach()
        assertThat(state.queueTargetWhileAttaching(900, 2200)).isTrue()
        assertThat(state.peekPendingSnap()).isEqualTo(Pair(900, 2200))
        state.completeAttach(newDevice = true)
        assertThat(state.peekPendingSnap()).isEqualTo(Pair(900, 2200))
        assertThat(state.protocolX).isEqualTo(900)
        assertThat(state.protocolY).isEqualTo(2200)
    }

    @Test
    fun `left top anchors rearm for a new right bottom session`() {
        val state = HidMouseState(maxX = 1079, maxY = 2413)
        state.onEnter(0, 0)
        state.completeAttach(newDevice = true)
        state.snap()
        assertThat(state.edgeFlags.minX).isTrue()
        assertThat(state.edgeFlags.minY).isTrue()
        assertThat(state.edgeFlags.maxX).isFalse()
        assertThat(state.edgeFlags.maxY).isFalse()

        state.markLeave()
        state.detach()
        state.onEnter(1079, 2413)
        state.beginAttach()
        state.completeAttach(newDevice = true)
        assertThat(state.edgeFlags).isEqualTo(MouseEdgeAnchor.Flags())
        val plans = MouseEdgeAnchor.planSnap(state.plannerInput(nowNs = 1L), 0)
        assertThat(plans.any { it.hidX == HidMouse.MAX_DELTA }).isTrue()
        assertThat(plans.any { it.hidY == HidMouse.MAX_DELTA }).isTrue()
        assertThat(plans.none { it.hidX == HidMouse.MIN_DELTA }).isTrue()
        assertThat(plans.none { it.hidY == HidMouse.MIN_DELTA }).isTrue()
    }

    @Test
    fun `rotation between sessions uses new bounds for the next enter`() {
        val state = HidMouseState(maxX = 1079, maxY = 2413)
        state.onEnter(0, 0)
        state.completeAttach(newDevice = true)
        state.snap()
        state.markLeave()
        state.detach()

        state.resizeDisplay(newMaxX = 2413, newMaxY = 1079)
        assertThat(state.cookedPosition()).isEqualTo(Pair(1206.0, 539.0))
        assertThat(state.edgeFlags).isEqualTo(MouseEdgeAnchor.Flags())
        assertThat(state.peekPendingSnap()).isNull()

        state.onEnter(2413, 1079)
        state.beginAttach()
        state.completeAttach(newDevice = true)
        assertThat(state.cookedPosition()).isEqualTo(Pair(1206.0, 539.0))
        assertThat(state.peekPendingSnap()).isEqualTo(Pair(2413, 1079))
        state.snap()
        assertThat(state.cookedPosition()).isEqualTo(Pair(2413.0, 1079.0))
    }

    private fun HidMouseState.snap(nowNs: Long = 1L): List<MouseEdgeAnchor.Plan> {
        val plans = MouseEdgeAnchor.planSnap(plannerInput(nowNs), 0)
        for (plan in plans) {
            if (!plan.isNoOp) applySuccessfulPlan(plan, nowNs)
        }
        val target = peekPendingSnap() ?: return plans
        val (errX, errY) = errorToTarget(target.first, target.second)
        val stillEdge = MouseEdgeAnchor.needsEdgePulse(
            edgeFlags,
            target.first,
            target.second,
            maxXExclusive(),
            maxYExclusive(),
        )
        val halfCount = MousePointerCompensation.firstSegmentGain(0) / 2
        if (kotlin.math.abs(errX) < halfCount && kotlin.math.abs(errY) < halfCount && !stillEdge) {
            consumePendingSnap()
        }
        return plans
    }

    @Test fun `a mouse the injector warped starts at the enter, so a racing move plans from there (88)`() {
        val state = HidMouseState(1239, 2771)
        state.onEnter(310, 0)
        state.beginAttach()

        state.completeAttach(newDevice = true, warpedToEnter = true)

        assertThat(state.cookedX).isEqualTo(310.0)
        assertThat(state.cookedY).isEqualTo(0.0)
        assertThat(state.needsCenterSeed()).isFalse()
        assertThat(state.edgeFlags.minY).isTrue()
        assertThat(state.edgeFlags.minX).isFalse()
        // A move to just below the entry is a small step, not the 309 px warp again.
        state.updatePointerTarget(310, 5)
        val plan = MouseEdgeAnchor.plan(state.plannerInput(10_000_000L), -1)
        assertThat(kotlin.math.abs(plan.hidX)).isLessThan(5)
    }

    @Test fun `a move is booked at its real write time, not the planned one (88)`() {
        val state = HidMouseState(maxX = 1079, maxY = 2413)
        state.completeAttach(newDevice = true)
        state.clearCenterSeed()
        state.updatePointerTarget(700, 1206)
        state.applySuccessfulPlan(MouseEdgeAnchor.plan(state.plannerInput(0L), 0), 0L, 0)
        state.updatePointerTarget(900, 1206)
        val plan = MouseEdgeAnchor.plan(state.plannerInput(2_000_000L), 0)
        val before = state.cookedX
        // Planned 2 ms after the last report, at a fast-move gain; written 45 ms later,
        // after Android's 40 ms reset, so it moved at the base gain.
        state.applySuccessfulPlan(plan, 45_000_000L, 0)
        assertThat(state.cookedX - before).isWithin(0.001).of(plan.hidX * 2.0416)
        assertThat(plan.cookedXAfter - before).isGreaterThan(plan.hidX * 2.0416 + 1)
    }

    @Test
    fun `a move during a reopen stays the target, and the model starts at the reopened position`() {
        val state = HidMouseState(1079, 2279)
        state.onEnter(2, 1140)
        state.updatePointerTarget(538, 1367)

        assertThat(state.reenterAtTarget()).isEqualTo(Pair(538, 1367))
        state.beginAttach()
        state.queueTargetWhileAttaching(600, 1400)
        state.completeAttach(newDevice = true, warpedToEnter = true)

        assertThat(state.cookedPosition()).isEqualTo(Pair(538.0, 1367.0))
        assertThat(state.peekPendingSnap()).isEqualTo(Pair(600, 1400))
    }
}
