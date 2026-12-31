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
        zone: TimeZone = TimeZone.getDefault(), native: Boolean = true,
    ): List<Guess> {
        val calls = records.filter {
            SimRecentsAnalytics.isSim(it) && it.at in 1L..now && CallerId.asDialable(it.number).isNotEmpty()
        }
        if (calls.size < MIN_CALLS) return emptyList()
        if (limit <= 0) return emptyList()
        val calendar = Calendar.getInstance(zone)
        calendar.timeInMillis = now
        val hourNow = hour(calendar)
        val weekendNow = weekend(calendar)
        val groups = calls.groupBy { key(it.number) }.values.toList()
        val scores = if (native && NativeApp.AVAILABLE)
            nativeScores(groups, now, hourNow, weekendNow, calendar) else null
        return groups.mapIndexed { index, own ->
            val newest = own.maxBy { it.at }
            val score = scores?.get(index) ?: kotlinScore(own, newest, now, hourNow, weekendNow, calendar)
            Guess(newest.number, own.sortedByDescending { it.at }
                .firstNotNullOfOrNull { CallerId.asName(it.name).ifEmpty { null } }.orEmpty(), score)
        }.filter { it.score >= MIN_SCORE }.sortedByDescending { it.score }.take(limit)
    }

    private fun nativeScores(groups: List<List<CallHistory.Record>>, now: Long, hourNow: Double,
                             weekendNow: Boolean, calendar: Calendar): DoubleArray? {
        val size = groups.sumOf { it.size }
        if (size !in 1..100) return null
        val features = DoubleArray(size * 5)
        val ends = IntArray(groups.size)
        val newest = IntArray(groups.size)
        var row = 0
        for ((group, own) in groups.withIndex()) {
            var latestAt = Long.MIN_VALUE
            for (call in own) {
                if (call.at > latestAt) { latestAt = call.at; newest[group] = row }
                val at = row * 5
                features[at] = (now - call.at) / HOUR_MS
                calendar.timeInMillis = call.at
                features[at + 1] = abs(hour(calendar) - hourNow).let { min(it, 24.0 - it) }
                features[at + 2] = if (weekend(calendar) == weekendNow) 1.0 else 0.4
                features[at + 3] = when (call.type) {
                    CallHistory.Type.OUTGOING -> 0.0
                    CallHistory.Type.INCOMING -> 1.0
                    CallHistory.Type.MISSED -> 2.0
                    CallHistory.Type.DECLINED -> 3.0
                }
                features[at + 4] = if (call.durationSec > 0) 1.0 else 0.0
                row++
            }
            ends[group] = row
        }
        val out = DoubleArray(groups.size)
        val ok = try { NativeApp.predictScores(features, ends, newest, out) } catch (_: LinkageError) { false }
        if (!ok || out.any { !it.isFinite() }) return null
        // libm rounding must not change selection at a threshold or tie: retain Kotlin exact ordering.
        if (out.any { abs(it-MIN_SCORE) <= 1e-10 }) return null
        val sorted = out.copyOf().apply { sort() }
        for (i in 1 until sorted.size) if (abs(sorted[i] - sorted[i-1]) <= 1e-10) return null
        return out
    }

    private fun kotlinScore(own: List<CallHistory.Record>, newest: CallHistory.Record, now: Long,
                            hourNow: Double, weekendNow: Boolean, calendar: Calendar): Double {
        var score = own.sumOf { call ->
            val habit = habit(call, hourNow, weekendNow, calendar)
            typeWeight(call.type) * 0.5.pow((now - call.at) / HOUR_MS / 24.0 / HALF_LIFE_DAYS) * habit
        }
        val hoursAgo = (now - newest.at) / HOUR_MS
        when (newest.type) {
            CallHistory.Type.MISSED -> if (hoursAgo < 24) score += 5.0 * 0.5.pow(hoursAgo / 6.0)
            CallHistory.Type.INCOMING, CallHistory.Type.OUTGOING ->
                if (newest.durationSec > 0 && hoursAgo < 0.5) score *= 0.3
            CallHistory.Type.DECLINED -> Unit
        }
        return score
    }

    private fun habit(call: CallHistory.Record, hourNow: Double, weekendNow: Boolean, calendar: Calendar): Double {
        calendar.timeInMillis = call.at
        val apart = abs(hour(calendar) - hourNow).let { min(it, 24.0 - it) }
        val sameTime = exp(-(apart * apart) / (2 * HOUR_SPREAD * HOUR_SPREAD))
        val sameKindOfDay = if (weekend(calendar) == weekendNow) 1.0 else 0.4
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

    private fun hour(calendar: Calendar): Double = calendar.run {
        get(Calendar.HOUR_OF_DAY) + get(Calendar.MINUTE) / 60.0
    }

    private fun weekend(calendar: Calendar): Boolean = calendar.run {
        get(Calendar.DAY_OF_WEEK).let { it == Calendar.SATURDAY || it == Calendar.SUNDAY }
    }
}
