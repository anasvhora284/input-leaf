package com.inputleaf.android.shizuku

import android.os.Build
import com.google.common.truth.Truth.assertThat
import com.inputleaf.android.shizuku.uhid.CursorScale
import com.inputleaf.android.shizuku.uhid.HidMouse
import com.inputleaf.android.shizuku.uhid.MousePointerCompensation
import com.inputleaf.android.shizuku.uhid.UhidChannel
import com.inputleaf.android.shizuku.uhid.UhidProtocol
import com.inputleaf.android.shizuku.uhid.UhidReadinessConfig
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class InputInjectorServiceEnterTest {

    private class TestClock {
        var nowNanos = 0L
            private set

        fun nanoTime(): Long = nowNanos

        fun sleep(ms: Long) {
            nowNanos += TimeUnit.MILLISECONDS.toNanos(ms)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (queued() && System.nanoTime() < deadline) Thread.sleep(1)
            Thread.sleep(1)
        }

        private var queued: () -> Boolean = { false }

        fun watch(input: PipedInputStream) {
            queued = { input.available() > 0 }
        }

        fun elapsedMs(): Long = TimeUnit.NANOSECONDS.toMillis(nowNanos)
    }

    @Test
    fun `enter then attach warps on the injector that owns the fd after OPEN`() {
        val clock = TestClock()
        val kernel = PipedOutputStream()
        val input = PipedInputStream(kernel, 8192)
        clock.watch(input)
        val output = ByteArrayOutputStream()
        kernel.write(typeWord(UhidProtocol.UHID_OPEN))
        kernel.flush()

        val channel = UhidChannel.forTesting(
            output,
            input,
            UhidReadinessConfig(
                openTimeoutMs = 400,
                presenceTimeoutMs = 10,
                presence = { _, _ -> true },
                sleeper = clock::sleep,
                nanoTime = clock::nanoTime,
            ),
        )
        val service = InputInjectorService { channel }

        service.onHidMouseEnter(0, 100, 1079, 2413, 0)
        assertThat(service.injectHidMouse(1, 0, 0, 0)).isFalse()
        assertThat(service.moveHidMouse(1, 0, 0)).isEqualTo(0L)

        assertThat(service.openVirtualMouse()).isTrue()
        assertThat(clock.elapsedMs()).isLessThan(400)

        val packet = output.toByteArray()
        assertThat(typeAt(packet, 0)).isEqualTo(UhidProtocol.UHID_CREATE2)
        val input2Offsets = input2Offsets(packet)
        assertThat(input2Offsets).isNotEmpty()
        assertThat(input2Offsets.first()).isGreaterThan(0)
        assertThat(input2Offsets.any { mouseDx(packet, it) == HidMouse.MIN_DELTA }).isTrue()

        service.closeVirtualMouse()
        kernel.close()
    }

    @Test
    fun `the enter warp waits until Android lists the new mouse (88)`() {
        val output = ByteArrayOutputStream()
        val channel = UhidChannel.forTesting(output)
        var checks = 0
        var warpBytesWhenListed = -1
        val service = InputInjectorService(openChannel = { channel }, androidHasDevice = { name ->
            assertThat(name).isEqualTo("Input Leaf Mouse HID")
            checks++
            (checks >= 3).also { listed -> if (listed && warpBytesWhenListed < 0) warpBytesWhenListed = input2Offsets(output.toByteArray()).size }
        })

        service.onHidMouseEnter(0, 100, 1079, 2413, 0)
        assertThat(service.openVirtualMouse()).isTrue()

        assertThat(warpBytesWhenListed).isEqualTo(0)
        assertThat(input2Offsets(output.toByteArray())).isNotEmpty()
        assertThat(service.consumeEnterWarpApplied()).isTrue()
    }

    @Test
    fun `a reopened mouse waits until Android has dropped the one before it`() {
        val channel = UhidChannel.forTesting(ByteArrayOutputStream())
        var open = false
        var checksUntilGone = 0
        val service = InputInjectorService(
            openChannel = {
                assertThat(checksUntilGone).isEqualTo(0)
                open = true
                channel
            },
            // Both mice have the same name, and Android lists the closed one a little longer.
            androidHasDevice = { open || (checksUntilGone > 0 && checksUntilGone-- > 0) },
        )
        assertThat(service.openVirtualMouse()).isTrue()
        service.closeVirtualMouse()
        open = false
        checksUntilGone = 3

        assertThat(service.openVirtualMouse()).isTrue()
        assertThat(open).isTrue()
    }

    @Test
    fun `each new mouse reads the cursor scale, which differs per display (112)`() {
        val channel = UhidChannel.forTesting(ByteArrayOutputStream())
        var listed = false
        // A 320 dpi monitor, then a 420 dpi phone, then a failed read.
        val scales = ArrayDeque(listOf(CursorScale(1.0), CursorScale(1.3125, 0.75), null))
        val service = InputInjectorService(
            openChannel = { channel },
            androidHasDevice = { listed.also { listed = true } },
            readCursorScale = { name ->
                assertThat(name).isEqualTo("Input Leaf Mouse HID")
                assertThat(listed).isTrue()
                scales.removeFirst()
            },
        )
        fun reopen(): Double {
            service.closeVirtualMouse()
            listed = false
            assertThat(service.openVirtualMouse()).isTrue()
            assertThat(MousePointerCompensation.cursorScale).isEqualTo(service.cursorScale)
            return service.cursorScale
        }
        try {
            assertThat(service.cursorScale).isEqualTo(0.0)
            assertThat(service.resolutionScale).isEqualTo(0.0)
            assertThat(reopen()).isEqualTo(1.0)
            assertThat(service.resolutionScale).isEqualTo(1.0)
            assertThat(reopen()).isEqualTo(1.3125)
            assertThat(reopen()).isEqualTo(1.3125)
            assertThat(service.resolutionScale).isEqualTo(0.75)
            assertThat(MousePointerCompensation.resolutionScale).isEqualTo(0.75)
        } finally {
            MousePointerCompensation.cursorScale = 1.0
            MousePointerCompensation.resolutionScale = 1.0
        }
    }

    @Test
    fun `the scale waits until Android's input side has the new resolution`() {
        val channel = UhidChannel.forTesting(ByteArrayOutputStream())
        val old = CursorScale(1.0, 1.0, longSide = 2400)
        val scales = ArrayDeque(listOf(old, CursorScale(1.0, 0.75, longSide = -1), CursorScale(1.0, 0.75, longSide = 1800), old, old))
        val service = InputInjectorService(openChannel = { channel }, readCursorScale = { scales.removeFirst() })
        fun open(maxY: Int): Double {
            service.closeVirtualMouse()
            service.onHidMouseEnter(0, 100, 809, maxY, 0)
            assertThat(service.openVirtualMouse()).isTrue()
            return service.resolutionScale
        }
        try {
            assertThat(open(1799)).isEqualTo(0.75)
            // The size isn't new any more: one read, even if the two disagree.
            assertThat(open(1799)).isEqualTo(1.0)
            assertThat(scales).hasSize(1)
        } finally {
            MousePointerCompensation.cursorScale = 1.0
            MousePointerCompensation.resolutionScale = 1.0
        }
    }

    @Test
    fun `a mouse that failed to open isn't taken as open the next time`() {
        var opened = 0
        val service = InputInjectorService(
            openChannel = { opened++; UhidChannel.forTesting(ByteArrayOutputStream()) },
            readCursorScale = { if (opened == 1) throw InterruptedException() else null },
        )

        assertThat(service.openVirtualMouse()).isFalse()
        assertThat(service.openVirtualMouse()).isTrue()
        assertThat(opened).isEqualTo(2)
    }

    @Test
    fun `the enter warp still goes out when Android never lists the mouse`() {
        val output = ByteArrayOutputStream()
        val channel = UhidChannel.forTesting(output)
        val service = InputInjectorService(openChannel = { channel }, androidHasDevice = { false })

        service.onHidMouseEnter(0, 100, 1079, 2413, 0)
        assertThat(service.openVirtualMouse()).isTrue()

        assertThat(input2Offsets(output.toByteArray())).isNotEmpty()
    }

    @Test
    fun `leave before attach drops enter so CREATE2 does not warp`() {
        val output = ByteArrayOutputStream()
        val channel = UhidChannel.forTesting(output)
        val service = InputInjectorService { channel }

        service.onHidMouseEnter(0, 0, 1079, 2413, 0)
        service.onHidMouseLeave()
        assertThat(service.openVirtualMouse()).isTrue()

        val packet = output.toByteArray()
        assertThat(typeAt(packet, 0)).isEqualTo(UhidProtocol.UHID_CREATE2)
        assertThat(input2Offsets(packet)).isEmpty()

        service.closeVirtualMouse()
    }

    @Test
    fun `compensation writes to the same channel that received CREATE2`() {
        val mouseOut = ByteArrayOutputStream()
        val otherOut = ByteArrayOutputStream()
        val mouseChannel = UhidChannel.forTesting(mouseOut)
        UhidChannel.forTesting(otherOut).use { other ->
            other.createDevice("other", byteArrayOf(1), uniq = "other")
        }
        val service = InputInjectorService { mouseChannel }

        service.onHidMouseEnter(1079, 2413, 1079, 2413, 0)
        assertThat(service.openVirtualMouse()).isTrue()

        assertThat(input2Offsets(otherOut.toByteArray())).isEmpty()
        val mousePacket = mouseOut.toByteArray()
        assertThat(typeAt(mousePacket, 0)).isEqualTo(UhidProtocol.UHID_CREATE2)
        val input2 = input2Offsets(mousePacket)
        assertThat(input2).isNotEmpty()
        assertThat(input2.any { mouseDx(mousePacket, it) == HidMouse.MAX_DELTA }).isTrue()

        service.closeVirtualMouse()
    }

    @Test
    fun `warm daemon reports no warp on an idempotent reopen so the client snaps itself`() {
        val output = ByteArrayOutputStream()
        val channel = UhidChannel.forTesting(output)
        val service = InputInjectorService { channel }

        service.onHidMouseEnter(1079, 2413, 1079, 2413, 0)
        assertThat(service.openVirtualMouse()).isTrue()
        // The create branch warped, so the client must not also snap.
        assertThat(service.consumeEnterWarpApplied()).isTrue()
        // Reading clears it; a second read is not a second warp.
        assertThat(service.consumeEnterWarpApplied()).isFalse()

        // A root daemon that survived an app rebind still has the mouse open. This
        // open emits no INPUT2, so the client has to send its own snap.
        val beforeReopen = output.toByteArray().size
        service.onHidMouseEnter(0, 0, 1079, 2413, 0)
        assertThat(service.openVirtualMouse()).isTrue()
        assertThat(output.toByteArray().size).isEqualTo(beforeReopen)
        assertThat(service.consumeEnterWarpApplied()).isFalse()

        service.closeVirtualMouse()
    }

    @Test
    fun `an open that warped nothing reports false`() {
        val output = ByteArrayOutputStream()
        val service = InputInjectorService { UhidChannel.forTesting(output) }

        assertThat(service.openVirtualMouse()).isTrue()
        assertThat(input2Offsets(output.toByteArray())).isEmpty()
        assertThat(service.consumeEnterWarpApplied()).isFalse()

        service.closeVirtualMouse()
    }

    private fun typeWord(type: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(type).array()

    private fun typeAt(packet: ByteArray, offset: Int): Int =
        ByteBuffer.wrap(packet, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int

    private fun input2Offsets(packet: ByteArray): List<Int> {
        val offsets = mutableListOf<Int>()
        var offset = 0
        while (offset + 4 <= packet.size) {
            when (typeAt(packet, offset)) {
                UhidProtocol.UHID_CREATE2 -> offset += UhidProtocol.CREATE2_PACKET_SIZE
                UhidProtocol.UHID_INPUT2 -> {
                    offsets += offset
                    offset += UhidProtocol.INPUT2_PACKET_SIZE
                }
                UhidProtocol.UHID_DESTROY -> offset += UhidProtocol.EVENT_PACKET_SIZE
                else -> offset += 4
            }
        }
        return offsets
    }

    private fun mouseDx(packet: ByteArray, input2At: Int): Int {
        val lo = packet[input2At + 6 + 1].toInt() and 0xFF
        val hi = packet[input2At + 6 + 2].toInt()
        return (hi shl 8) or lo
    }
}
