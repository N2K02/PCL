package com.pcl.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class CallPredictorTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private val hour = 3_600_000L
    private val day = 24 * hour
    /** Friday 2026-01-02 00:00 UTC. */
    private val friday = 1_767_312_000_000L
    private val alice = "+230 5123 4567"
    private val bob = "+230 5999 1111"
    private val shop = "8900"

    private fun call(number: String, at: Long, type: CallHistory.Type = CallHistory.Type.OUTGOING,
                     seconds: Long = 60, name: String = "") =
        CallHistory.Record(number, name, type, at, seconds)

    private fun guess(records: List<CallHistory.Record>, now: Long) =
        CallPredictor.likelyNext(records, now, zone = utc).map { it.number }

    @Test fun learnsWhoIsCalledAtThisTimeOfDay() {
        // Alice every morning at 8, Bob every evening at 19.
        val history = (1..4).flatMap { listOf(call(alice, friday - it * day + 8 * hour), call(bob, friday - it * day + 19 * hour)) }
        assertEquals(alice, guess(history, friday + 8 * hour).first())
        assertEquals(bob, guess(history, friday + 19 * hour).first())
    }

    @Test fun missedCallerNobodyCalledBackComesFirst() {
        val now = friday + 12 * hour
        val history = (1..4).map { call(alice, now - it * day) } + call(bob, now - hour, CallHistory.Type.MISSED, 0)
        assertEquals(bob, guess(history, now).first())
        val calledBack = history + call(bob, now - hour / 2)
        assertEquals(alice, guess(calledBack, now).first())
    }

    @Test fun differentFormatsAreOnePersonAndServiceNumbersCount() {
        val now = friday + 12 * hour
        val history = listOf(call(alice, now - day), call("5123 4567", now - 2 * day, name = "Alice"),
            call(shop, now - day), call(shop, now - 2 * day))
        val result = CallPredictor.likelyNext(history, now, zone = utc)
        assertEquals(2, result.size)
        assertEquals("Alice", result.first { it.number == alice }.name)
        assertTrue(result.any { it.number == shop })
    }

    @Test fun staysQuietWithoutEnoughOrRecentHistory() {
        assertTrue(guess(emptyList(), friday).isEmpty())
        assertTrue(guess((1..3).map { call(alice, friday - it * day) }, friday).isEmpty())
        assertTrue(guess((1..6).map { call(alice, friday - (200 + it) * day) }, friday).isEmpty())
    }

    @Test fun privateDeclinedAndFutureCallsAreNeverSuggested() {
        val now = friday + 12 * hour
        val history = (1..5).flatMap { listOf(
            call("", now - it * hour), call(bob, now - it * hour, CallHistory.Type.DECLINED, 0),
            call(alice, now + it * day)) }
        assertTrue(guess(history, now).isEmpty())
    }

    @Test fun aFinishedCallDropsBackForAWhile() {
        val now = friday + 12 * hour
        val history = (1..4).flatMap { listOf(call(alice, now - it * day), call(bob, now - it * day)) }
        assertEquals(bob, guess(history + call(alice, now - hour / 6), now).first())
    }

    @Test fun nativeAndKotlinPredictionAgreeOnSyntheticHistories() {
        val rng = kotlin.random.Random(17)
        val now = friday + 12 * hour
        val numbers = listOf(alice,bob,shop,"+230 5000 0000","+230 5111 2222")
        val types = CallHistory.Type.entries
        repeat(100) {
            val records = List(rng.nextInt(4,101)) {
                call(numbers.random(rng), now-rng.nextLong(1,90*day), types.random(rng), rng.nextLong(0,200), "Fake")
            }
            val expected = CallPredictor.likelyNext(records,now,zone=utc,native=false)
            val actual = CallPredictor.likelyNext(records,now,zone=utc,native=true)
            assertEquals(expected.map { it.number to it.name }, actual.map { it.number to it.name })
            for ((a,b) in expected.zip(actual)) assertEquals(a.score,b.score,1e-10)
        }
        if (java.lang.Boolean.getBoolean("n2k02.native.required")) assertTrue(NativeApp.AVAILABLE)
        if (NativeApp.AVAILABLE) {
            val out=DoubleArray(2)
            assertTrue(NativeApp.predictScores(doubleArrayOf(0.0,0.0,1.0,0.0,1.0,0.0,0.0,1.0,2.0,0.0),intArrayOf(1,2),intArrayOf(0,1),out))
            assertEquals(.3,out[0],1e-12);assertEquals(5.2,out[1],1e-12)
            org.junit.Assert.assertFalse(NativeApp.predictScores(doubleArrayOf(Double.NaN,0.0,1.0,0.0,1.0),intArrayOf(1),intArrayOf(0),DoubleArray(1)))
        }
    }
}
