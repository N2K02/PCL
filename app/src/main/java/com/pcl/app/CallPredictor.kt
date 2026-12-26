package com.pcl.app

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow

/**
 * Learns from the calls this phone has seen who is likely to be called next: people called often
 * and lately, at this time of day and kind of day, and missed callers nobody has called back.
 * It is a small weighted model worked out on the phone; nothing is stored or sent anywhere.
 */
internal object CallPredictor {
    data class Guess(val number: String, val name: String, val score: Double)

    private const val HOUR_MS = 3_600_000.0
    private const val HALF_LIFE_DAYS = 14.0
    private const val HOUR_SPREAD = 1.5
    /** Too little history gives random guesses, so stay quiet. */
    private const val MIN_CALLS = 4
    private const val MIN_SCORE = 0.35

    fun likelyNext(
        records: List<CallHistory.Record>, now: Long, limit: Int = 3,
        zone: TimeZone = TimeZone.getDefault(),
    ): List<Guess> {
        val calls = records.filter {
            SimRecentsAnalytics.isSim(it) && it.at in 1L..now && CallerId.asDialable(it.number).isNotEmpty()
        }
        if (calls.size < MIN_CALLS) return emptyList()
        val hourNow = hour(now, zone)
        val weekendNow = weekend(now, zone)
        return calls.groupBy { key(it.number) }.map { (_, own) ->
            val newest = own.maxBy { it.at }
            var score = own.sumOf { call ->
                val habit = habit(call, hourNow, weekendNow, zone)
                typeWeight(call.type) * 0.5.pow((now - call.at) / HOUR_MS / 24.0 / HALF_LIFE_DAYS) * habit
            }
            val hoursAgo = (now - newest.at) / HOUR_MS
            when (newest.type) {
                // Not called back yet: matters most in the first hours.
                CallHistory.Type.MISSED -> if (hoursAgo < 24) score += 1.5 * 0.5.pow(hoursAgo / 6.0)
                // Just talked: a second call straight away is rare.
                CallHistory.Type.INCOMING, CallHistory.Type.OUTGOING ->
                    if (newest.durationSec > 0 && hoursAgo < 0.5) score *= 0.3
                CallHistory.Type.DECLINED -> Unit
            }
            Guess(newest.number, own.sortedByDescending { it.at }
                .firstNotNullOfOrNull { CallerId.asName(it.name).ifEmpty { null } }.orEmpty(), score)
        }.filter { it.score >= MIN_SCORE }.sortedByDescending { it.score }.take(limit)
    }

    private fun habit(call: CallHistory.Record, hourNow: Double, weekendNow: Boolean, zone: TimeZone): Double {
        val apart = abs(hour(call.at, zone) - hourNow).let { min(it, 24.0 - it) }
        val sameTime = exp(-(apart * apart) / (2 * HOUR_SPREAD * HOUR_SPREAD))
        val sameKindOfDay = if (weekend(call.at, zone) == weekendNow) 1.0 else 0.4
        return 0.25 + 0.75 * sameTime * sameKindOfDay
    }

    private fun typeWeight(type: CallHistory.Type): Double = when (type) {
        CallHistory.Type.OUTGOING -> 1.0
        CallHistory.Type.INCOMING -> 0.5
        CallHistory.Type.MISSED -> 0.2
        CallHistory.Type.DECLINED -> 0.0
    }

    /** The last 8 digits, so "+230 5123 4567" and "5123 4567" are one person. */
    private fun key(number: String): String = number.filter(Char::isDigit).takeLast(8)

    private fun hour(at: Long, zone: TimeZone): Double = Calendar.getInstance(zone).run {
        timeInMillis = at
        get(Calendar.HOUR_OF_DAY) + get(Calendar.MINUTE) / 60.0
    }

    private fun weekend(at: Long, zone: TimeZone): Boolean = Calendar.getInstance(zone).run {
        timeInMillis = at
        get(Calendar.DAY_OF_WEEK).let { it == Calendar.SATURDAY || it == Calendar.SUNDAY }
    }
}
