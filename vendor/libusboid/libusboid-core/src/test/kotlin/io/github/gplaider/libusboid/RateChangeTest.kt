package io.github.gplaider.libusboid

import org.junit.Assert.*
import org.junit.Test

class RateChangeTest {
    private val m=1048576
    private val group=8*m
    private fun LongTransferWindow.Trial.feed(ns: (Int,Int)->Long): List<Int> {
        var at=0
        val pieces=mutableListOf<Int>()
        while (at<group) {
            val bytes=minOf(group-at,requestBytes)
            check(bytes>0 && bytes%512==0)
            pieces.add(bytes)
            transferred(bytes,ns(at,bytes))
            at+=bytes
        }
        assertEquals(group,pieces.sum())
        return pieces
    }
    private fun slow(cap:Int,out:Boolean):LongTransferWindow {
        val w=LongTransferWindow(cap,out)
        repeat(2) {
            val t=w.begin(group)
            t.feed { _,bytes -> 100000L+40000000L*bytes/cap }
            t.verified()
        }
        assertEquals(cap,w.selectedBytes)
        return w
    }

    @Test fun recoveryCanExposeAPerRequestPenaltyOnBothLegs() {
        for (cap in listOf(m,m/4)) for (out in listOf(false,true)) {
            val w=slow(cap,out)
            val probe=w.begin(group)
            val sizes=probe.feed { _,n-> if(n==cap) 9000000L else 420000L }
            assertEquals(listOf(cap,cap),sizes.take(2))
            assertTrue(sizes.drop(2).all { it==cap/4 })
            assertEquals(cap,w.selectedBytes)
            assertEquals(cap,w.begin(group).requestBytes)
            probe.verified()
            assertEquals(cap/4,w.selectedBytes)
            assertThrows(IllegalStateException::class.java) { probe.verified() }
        }
    }

    @Test fun aProportionalSpeedupCannotKeepSmallerRequests() {
        for (cap in listOf(m,m/4)) for (out in listOf(false,true)) {
            val w=slow(cap,out)
            val t=w.begin(group)
            t.feed { _,n -> 300000L+9600000L*n/cap }
            t.verified()
            assertEquals(cap,w.selectedBytes)
        }
    }

    @Test fun noEarlySwitchOnASingleResponseOrAFailedVerification() {
        for (cap in listOf(m,m/4)) {
            val w=slow(cap,false)
            val t=w.begin(group)
            val sizes=t.feed { at,_ -> if(at==0) 9000000L else 400000L }
            assertTrue(sizes.all { it==cap })
            t.verified()
            assertEquals(cap,w.selectedBytes)
            val unverified=w.begin(group)
            unverified.feed { _,n -> if(n==cap) 22000000L else 300000L }
            assertEquals(cap,w.begin(group).requestBytes)
            assertEquals(cap,w.selectedBytes)
        }
    }

    @Test fun aLargeOpeningPenaltyStillHasABoundedRecheck() {
        for (cap in listOf(m,m/4)) {
            val w=LongTransferWindow(cap,false)
            val t=w.begin(group)
            t.feed { _,n -> if(n==cap) 16000000L else 180000L }
            t.verified()
            assertEquals(cap/4,w.selectedBytes)
            var resumed=0
            repeat(15) { i ->
                val next=w.begin(group)
                if (next.requestBytes==cap && resumed==0) resumed=i+1
                next.feed { _,n -> if(n==cap) 350000L else 180000L }
                next.verified()
            }
            // The probe budget is eight times 88 quarter-size transfers,
            // i.e. 44 MiB at the 256 KiB cap and clamped to 96 MiB at 1 MiB.
            // The first command counts the remaining 7.25 or 5 MiB.
            assertEquals("resume index for cap=$cap", if (cap==m) 13 else 6, resumed)
            assertEquals(cap,w.selectedBytes)
        }
    }
}
