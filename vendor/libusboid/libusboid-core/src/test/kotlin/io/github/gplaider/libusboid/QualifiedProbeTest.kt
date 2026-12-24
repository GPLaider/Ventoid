package io.github.gplaider.libusboid

import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test

class QualifiedProbeTest {
    @Test fun cheapPrefixMustWinOverAFullQuarterWindowWhenRatesScale() {
        for (sustained in listOf(false, true)) {
            val p = sample(1048576, 90000, 9000000)
            repeat(4) { p.transferred(16384, 90000) }
            p.transferred(262144, 2400000)
            assertEquals(16384, p.requestBytes)
            repeat(7) { p.transferred(16384, 90000) }
            p.transferred(16384, if (sustained) 90000 else 2100000)
            if (sustained) {
                repeat(8) { p.transferred(16384, 90000) }
                assertEquals(16384, p.requestBytes)
                p.transferred(16384, 6000000)
                assertEquals(16384, p.requestBytes)
            } else assertEquals(1048576, p.requestBytes)
            assertFalse(p.stalled)
        }
    }

    @Test fun proportionalDelayDoesNotPromoteAnIsolatedFastSmallTransfer() {
        for (intermediate in listOf(2200000L, 2400000L, 3100000L)) {
            val p = sample(1048576, 250000, 8800000)
            repeat(4) { p.transferred(16384, 250000) }
            assertEquals(262144, p.requestBytes)
            p.transferred(262144, intermediate)
            assertEquals(1048576, p.requestBytes)
            assertFalse(p.confirmedAlternative)
        }
        val fast = sample(1048576, 250000, 8800000)
        repeat(4) { fast.transferred(16384, 250000) }
        fast.transferred(262144, 900000)
        assertEquals(262144, fast.requestBytes)
    }

    private fun window() = AdaptiveWriteWindow(512, 1048576, batched = true, qualified = true)

    @Test fun groupedStartupScalesWithCommandLengthAndKeepsRequestCap() {
        for (limit in listOf(262144, 1048576)) {
            val p = AdaptiveWriteWindow(512, limit, true, true, true)
            val probe = p.initialProbe(2097152, 512)!!
            assertEquals(2097152, probe.commandBytes)
            probe.transferred(16384, 1_562_500)
            assertEquals(limit, probe.requestBytes)
            probe.transferred(limit, (limit / 16384) * 1_562_500L)
            repeat(4) { probe.transferred(16384, 1_562_500) }
            probe.transferred(limit / 4, (limit / 65536) * 1_562_500L)
            if (limit == 1048576) probe.transferred(65536, 6_250_000L)
            p.acknowledged(probe, 200_000_000)
            repeat(6) {
                assertEquals(limit, p.requestBytes)
                assertEquals(2097152, p.commandBytes)
                p.completed(2097152, 200_000_000)
            }
            p.completed(2097152, 900_000_000)
            assertTrue(p.requestBytes < limit)
        }
    }

    @Test fun groupedFirstCommandNeverExceedsRemainingBytes() {
        val p = AdaptiveWriteWindow(512, 262144, true, true, true)
        assertEquals(786432, p.initialProbe(786432, 512)!!.commandBytes)
        assertNull(p.initialProbe(261632, 512))
        assertEquals(1048576, window().initialProbe(2097152, 512)!!.commandBytes)
    }

    @Test fun selectsCeilingOnlyOnAcknowledgment() {
        val p = window()
        val probe = p.initialProbe(2097152, 512)!!
        assertEquals(16384, probe.requestBytes)
        probe.transferred(16384, 50000)
        assertEquals(65536, probe.requestBytes)
        probe.transferred(65536, 80000)
        assertEquals(1048576, probe.requestBytes)
        probe.transferred(966656, 500000)
        assertEquals(16384, p.requestBytes)
        p.acknowledged(probe, 900000)
        assertEquals(1048576, p.requestBytes)
        assertNull(p.initialProbe(2097152, 512))
    }

    @Test fun doesNotProbeShortOrUnalignedCommands() {
        val p = window()
        assertNull(p.initialProbe(1048575, 512))
        assertNull(p.initialProbe(1048576, 768))
        assertNull(p.initialProbe(1048576, 0))
        assertNull(AdaptiveWriteWindow(512, 65536, true).initialProbe(1048576, 512))
        p.completed(16384, 50000)
        assertNull(p.initialProbe(1048576, 512))
    }

    @Test fun rejectsSlowSamplesAndRespectsCooldown() {
        for (selected in listOf(16384, 65536)) {
            val p = window()
            val probe = p.initialProbe(1048576, 512)!!
            probe.transferred(16384, 50000)
            probe.transferred(65536, if (selected == 16384) 4000000 else 60000)
            probe.transferred(966656, 4000000)
            assertEquals(selected, probe.requestBytes)
            p.acknowledged(probe, 6000000)
            repeat(20) {
                assertEquals(selected, p.requestBytes)
                p.completed(p.commandBytes, 300000)
            }
        }
    }

    private class Target(val fake: FakeUsbStoragePipe = FakeUsbStoragePipe(lastBlockAddress = 8191)) :
        UsbBulkPipe by fake, BulkWriteLimit, BulkReadLimit {
        override val maxWriteRequestBytes = 1048576
        override val maxReadRequestBytes = 1048576
    }

    @Test fun shortOutOrLostStatusAbortsWholeProbeWithoutReplay() {
        for (failure in 0..2) {
            val pipe = Target()
            val disk = pipe.fake
            ScsiBlockDevice(pipe, ScsiBlockDeviceConfig(cswRetryDelayMs = 0)).use { dev ->
                dev.init()
                dev.enableQualifiedStreaming(1048576)
                if (failure == 2) {
                    repeat(2) { disk.bulkInOverrides.addLast { _,_,_ -> -1 } }
                } else {
                    repeat(failure + 1) { disk.bulkOutOverrides.addLast { _,_,_ -> null } }
                    disk.bulkOutOverrides.addLast { _,_,n -> n / 2 }
                }
                val error = assertThrows(WriteUncertainException::class.java) {
                    dev.writeVerifiedFrom(ByteArrayInputStream(ByteArray(2097152)), 7, 4096) { fail() }
                }
                assertEquals(7L, error.lba)
                assertEquals(2048, error.blocks)
                assertEquals(1, disk.commands.count { it.opcode == Scsi.WRITE_10 })
                assertEquals(if (failure == 2) 2048 else 0, disk.blocks.size)
                assertEquals(16384, dev.streamOutBytes)
                assertEquals(0, disk.flushCount)
                assertTrue(dev.isFaulted)
            }
        }
    }

    private fun sample(cap: Int, small: Long, large: Long): QualifiedProbe {
        val window = AdaptiveWriteWindow(512, cap, true, true, true)
        val p = window.initialProbe(2097152, 512)!!
        p.transferred(16384, small)
        assertEquals(cap, p.requestBytes)
        p.transferred(cap, large)
        return p
    }

    @Test fun onlyOneMoreSampleAfterSuccessfulSyncAndReadback() {
        for (cap in listOf(262144,1048576)) for (staysSlow in listOf(true, false)) {
            val window = AdaptiveWriteWindow(512, cap, true, true, true)
            val p = window.initialProbe(2097152, 512)!!
            p.transferred(16384, 100000)
            p.transferred(cap, 9000000)
            repeat(4) { p.transferred(16384, if (it == 1) 10000000 else 100000) }
            p.transferred(cap / 4, 9000000)
            if (cap == 1048576) p.transferred(65536, 9000000)
            assertFalse(p.stalled)
            window.acknowledged(p, 19000000)
            assertEquals(16384, window.requestBytes)
            assertNull(window.initialProbe(2097152, 512))
            window.batchVerified()
            assertNull(window.initialProbe(1048576, 512))
            val q = window.initialProbe(2097152, 512)!!
            q.transferred(16384, 100000)
            q.transferred(cap, if (staysSlow) 9000000 else 400000)
            if (staysSlow) repeat(4) { q.transferred(16384, 100000) }
            q.transferred(cap / 4, 9000000)
            if (cap == 1048576 && staysSlow) q.transferred(65536, 9000000)
            window.acknowledged(q, 19000000)
            window.batchVerified()
            assertEquals(if (staysSlow) 16384 else cap, window.requestBytes)
            assertNull(window.initialProbe(2097152, 512))
        }
    }

    @Test fun fixedPerCallCostAndUnusuallyFastFirstSample() {
        val steady = sample(1048576, 300000, 5700000)
        assertEquals(262144, steady.requestBytes)
        steady.transferred(262144, 5100000)
        assertEquals(65536, steady.requestBytes)
        steady.transferred(65536, 5000000)
        assertEquals(1048576, steady.requestBytes)
        val jitter = sample(1048576, 50000, 5700000)
        repeat(4) {
            assertEquals(16384, jitter.requestBytes)
            jitter.transferred(16384, 300000)
        }
        jitter.transferred(262144, 5100000)
        assertEquals(65536, jitter.requestBytes)
        jitter.transferred(65536, 5000000)
        assertEquals(1048576, jitter.requestBytes)
        assertFalse(jitter.stalled)
        val slow = sample(262144, 200000, 4100000)
        repeat(4) { slow.transferred(16384, 200000) }
        slow.transferred(65536, 4100000)
        assertEquals(16384, slow.requestBytes)
        assertFalse(slow.stalled)
    }

    @Test fun shortBatchesKeepIntermediateStepAndHardStallsStopAtSmall() {
        val w = AdaptiveWriteWindow(512, 1048576, true, true, true)
        val p = w.initialProbe(1048576, 512)!!
        p.transferred(16384, 50000)
        assertEquals(65536, p.requestBytes)
        p.transferred(65536, 4000000)
        w.acknowledged(p, 90000000)
        w.batchVerified()
        assertEquals(16384, w.requestBytes)
        assertNull(w.initialProbe(2097152, 512))
        for (cap in listOf(262144, 1048576)) for (ns in listOf(-1L, 0L, 100000000L, 500000000L)) {
            val slow = sample(cap, 100000, ns)
            repeat(8) { slow.transferred(16384, 100000) }
            assertEquals(16384, slow.requestBytes)
            assertTrue(slow.stalled)
        }
    }

    @Test fun startupPauseRequiresTwoFastFreshPortionsBeforeIncreasingSize() {
        for (cap in listOf(262144, 1048576)) {
            val probe = QualifiedProbe(cap, 2097152)
            probe.transferred(16384, 25000000)
            assertEquals(16384, probe.requestBytes)
            probe.transferred(16384, 100000)
            assertEquals(16384, probe.requestBytes)
            probe.transferred(16384, 125000)
            assertEquals(cap, probe.requestBytes)
            probe.transferred(cap, 300000)
            assertFalse(probe.stalled)
            assertEquals(cap, probe.requestBytes)

            for (extra in listOf(listOf(0L), listOf(5000000L), listOf(200000L, 5000000L))) {
                val slow = QualifiedProbe(cap,2097152)
                slow.transferred(16384, 25000000)
                for (ns in extra) slow.transferred(16384, ns)
                assertTrue(slow.stalled)
                assertEquals(16384, slow.requestBytes)
            }
            for (n in listOf(0L, 100000000L, Long.MAX_VALUE)) {
                val hard = QualifiedProbe(cap,2097152)
                hard.transferred(16384,n)
                repeat(3) { hard.transferred(16384,100000) }
                assertTrue(hard.stalled)
                assertEquals(16384,hard.requestBytes)
            }
        }
    }

    @Test fun aSecondThresholdAt64KiBNeedsThreeFreshSamples() {
        for (fast in listOf(true, false)) {
            // 240 us per small request used to rule out 64 KiB without a trial.
            val probe = sample(1048576, 240000, 6000000)
            assertEquals(262144, probe.requestBytes)
            probe.transferred(262144, 5500000)
            assertEquals(65536, probe.requestBytes)
            probe.transferred(65536, 240000)
            probe.transferred(65536, 7000000)
            assertFalse(probe.confirmedAlternative)
            probe.transferred(65536, if (fast) 255000 else 7000000)
            assertEquals(fast,probe.confirmedAlternative)
            assertEquals(if (fast) 65536 else 1048576,probe.requestBytes)
        }
        val slow = sample(1048576, 240000, 6000000)
        slow.transferred(262144, 5500000)
        slow.transferred(65536, 6000000)
        assertFalse(slow.confirmedAlternative)
        assertEquals(1048576,slow.requestBytes)
    }
}
