package com.openminis.app.offload

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import com.openminis.app.logging.AppLogger
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Health data bridge on top of Android Health Connect.
 *
 * [PLAN-health-connect v2 Step 1] `isAvailable()` used to hard-code
 * `Build.VERSION.SDK_INT >= 34`. That is wrong on two counts: Health Connect
 * shipped as a separate Play Store app for Android 9-13 before being folded
 * into the platform at API 34, so a phone on, say, API 31 with the standalone
 * app installed was reported as "unavailable" even though it works fine; and
 * conversely a device can be on API 34+ with no Health Connect provider at
 * all (some OEM skus strip it, or it's been uninstalled/disabled).
 * `HealthConnectClient.getSdkStatus(context)` is the one API-level-independent
 * source of truth Google ships for this check -- it is what the Health
 * Connect integration guide tells every app to call instead of guessing from
 * SDK_INT. See docs/PLAN-health-connect.md §3.
 *
 * Read/write access to actual records is added in later steps of that plan
 * (HealthMetric registry §4, per-type read in §3/§4, write in §6) --
 * this file only carries the availability check plus the shared
 * HealthConnectClient accessor those steps build on.
 */
object HealthManager {

    private const val TAG = "HealthManager"

    /**
     * Three-way read of [HealthConnectClient.getSdkStatus], kept as our own
     * enum (rather than passing the SDK's raw Int around) so call sites read
     * as intent and so [availabilityForSdkStatus] -- the actual branching --
     * is unit-testable without a real Context or HealthConnectClient.
     */
    enum class Availability {
        /** Health Connect is installed, up to date, and usable. */
        AVAILABLE,

        /** A Health Connect provider exists but needs a Play Store update first. */
        UPDATE_REQUIRED,

        /** No usable Health Connect provider on this device. */
        UNAVAILABLE,
    }

    /**
     * Pure mapping from the SDK's status constant to [Availability]. Split out
     * from [availability] so the three-way branch has a JVM unit test
     * (HealthManagerTest) that needs neither a Context nor the real Health
     * Connect client -- only the public SDK_* Int constants, which are plain
     * companion constants on [HealthConnectClient].
     *
     * Any value other than the two known non-AVAILABLE constants degrades to
     * [Availability.UNAVAILABLE] rather than crashing or claiming AVAILABLE --
     * a future SDK adding a fourth status must fail closed here, not open.
     */
    internal fun availabilityForSdkStatus(sdkStatus: Int): Availability = when (sdkStatus) {
        HealthConnectClient.SDK_AVAILABLE -> Availability.AVAILABLE
        HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> Availability.UPDATE_REQUIRED
        else -> Availability.UNAVAILABLE
    }

    fun availability(context: Context): Availability =
        runCatching { availabilityForSdkStatus(HealthConnectClient.getSdkStatus(context.applicationContext)) }
            .getOrDefault(Availability.UNAVAILABLE)

    fun isAvailable(context: Context): Boolean = availability(context) == Availability.AVAILABLE

    /**
     * Lazily creates the shared client. Null whenever Health Connect isn't
     * usable (including the "update required" case -- callers that care about
     * the distinction should check [availability] directly and surface
     * [status] to the user instead of silently getting null here).
     *
     * [HealthConnectClient.getOrCreate] itself throws on some devices if
     * called while unavailable, so the isAvailable() guard stays in front of
     * it rather than relying on a try/catch alone.
     */
    fun client(context: Context): HealthConnectClient? {
        if (!isAvailable(context)) return null
        return runCatching { HealthConnectClient.getOrCreate(context.applicationContext) }.getOrNull()
    }

    /** Human-readable (zh-CN) status line, e.g. for a Settings row or a tool error message. */
    fun status(context: Context): String = when (availability(context)) {
        Availability.AVAILABLE -> "Health Connect 可用。"
        Availability.UPDATE_REQUIRED -> "需要先在 Play 商店更新 Health Connect 应用，然后重试。"
        Availability.UNAVAILABLE -> "此设备上没有可用的 Health Connect 提供方。"
    }

    // ── Step 3: steps / sleep (read-only, feeds ContextAssembler) ──────────────────────

    /**
     * Steps summed over YESTERDAY, 00:00 to 24:00 local time (same window as
     * the v1 stub this plan replaces -- see §4). Uses [StepsRecord.COUNT_TOTAL]
     * via [HealthConnectClient.aggregate] rather than summing raw
     * [StepsRecord]s with [HealthConnectClient.readRecords]: Health Connect's
     * own guidance is that a cumulative type like steps must be aggregated,
     * not read + summed, to avoid double-counting overlapping records from
     * multiple sources (phone pedometer + watch, say).
     *
     * Null on any failure (no permission, Health Connect unavailable, no
     * data) -- callers treat null as "omit the line", same contract as
     * [com.openminis.app.assistant.context.WeatherContextCache].
     */
    suspend fun readStepsYesterday(context: Context, zone: ZoneId = ZoneId.systemDefault()): Int? {
        val client = client(context) ?: return null
        val today = LocalDate.now(zone)
        val start = today.minusDays(1).atStartOfDay(zone).toInstant()
        val end = today.atStartOfDay(zone).toInstant()
        return try {
            val response = client.aggregate(
                AggregateRequest(
                    metrics = setOf(StepsRecord.COUNT_TOTAL),
                    timeRangeFilter = TimeRangeFilter.between(start, end),
                ),
            )
            response[StepsRecord.COUNT_TOTAL]?.toInt()
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "readStepsYesterday failed: ${t.message}")
            null
        }
    }

    /**
     * Total sleep duration for "last night", defined as the overlap of every
     * [SleepSessionRecord] with the window [yesterday noon, today noon) local
     * time. Noon-to-noon (rather than midnight-to-midnight, which would cut
     * an overnight session in half at 00:00) is the common convention for
     * "which day does a sleep session belong to"; Health Connect's own Sleep
     * dashboard uses the same idea. Several overlapping/segmented sessions
     * (naps included) are summed, clipped to the window so a late-starting or
     * early-ending record doesn't pull in neighboring-night minutes.
     *
     * Null when Health Connect can't be reached or no session overlaps the
     * window at all; a session that overlaps for zero duration after
     * clipping is simply not counted (not treated as "no data").
     */
    suspend fun readSleepLastNight(context: Context, zone: ZoneId = ZoneId.systemDefault()): Duration? {
        val client = client(context) ?: return null
        val today = LocalDate.now(zone)
        val windowStart = today.minusDays(1).atTime(12, 0).atZone(zone).toInstant()
        val windowEnd = today.atTime(12, 0).atZone(zone).toInstant()
        return try {
            val records = client.readRecords(
                ReadRecordsRequest(
                    recordType = SleepSessionRecord::class,
                    timeRangeFilter = TimeRangeFilter.between(windowStart, windowEnd),
                ),
            ).records
            if (records.isEmpty()) return null
            var total = Duration.ZERO
            for (record in records) {
                val clippedStart = maxInstant(record.startTime, windowStart)
                val clippedEnd = minInstant(record.endTime, windowEnd)
                if (clippedEnd.isAfter(clippedStart)) total += Duration.between(clippedStart, clippedEnd)
            }
            if (total.isZero) null else total
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "readSleepLastNight failed: ${t.message}")
            null
        }
    }

    // ── Step 4: heart rate / blood oxygen / weight (read-only, feeds health_query) ──────────────────────
    //
    // These are on-demand (HealthQueryTool), not part of the standing
    // context block -- see the plan's section 7 on why that split exists.
    // Each returns the latest instantaneous value plus when it was recorded,
    // because "your heart rate is 72" is meaningless to the model (and the
    // user) without knowing whether that was just now or three days ago.

    data class HeartRateReading(val beatsPerMinute: Long, val time: Instant)
    data class BloodOxygenReading(val percent: Double, val time: Instant)
    data class WeightReading(val kilograms: Double, val time: Instant)

    /**
     * Latest [HeartRateRecord] sample within [lookback] of now. A single
     * record can carry many timestamped samples (it represents a
     * measurement *series*, not one point -- see HealthMetric's class doc on
     * why the registry can't hide this per-type shape), so this scans every
     * sample of every record in the window rather than just the newest
     * record's first entry.
     *
     * No aggregation (resting/average heart rate) -- the plan's section 4
     * explicitly defers that to when a real use case asks for it.
     */
    suspend fun readLatestHeartRate(
        context: Context,
        lookback: Duration = Duration.ofDays(2),
    ): HeartRateReading? {
        val client = client(context) ?: return null
        return try {
            val now = Instant.now()
            val records = client.readRecords(
                ReadRecordsRequest(
                    recordType = HeartRateRecord::class,
                    timeRangeFilter = TimeRangeFilter.between(now.minus(lookback), now),
                ),
            ).records
            var best: HeartRateReading? = null
            for (record in records) {
                for (sample in record.samples) {
                    if (best == null || sample.time.isAfter(best.time)) {
                        best = HeartRateReading(sample.beatsPerMinute, sample.time)
                    }
                }
            }
            best
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "readLatestHeartRate failed: ${t.message}")
            null
        }
    }

    /** Latest [OxygenSaturationRecord] within [lookback] of now (one instantaneous reading per record). */
    suspend fun readLatestBloodOxygen(
        context: Context,
        lookback: Duration = Duration.ofDays(14),
    ): BloodOxygenReading? {
        val client = client(context) ?: return null
        return try {
            val now = Instant.now()
            val records = client.readRecords(
                ReadRecordsRequest(
                    recordType = OxygenSaturationRecord::class,
                    timeRangeFilter = TimeRangeFilter.between(now.minus(lookback), now),
                ),
            ).records
            records.maxByOrNull { it.time }?.let { BloodOxygenReading(it.percentage.value, it.time) }
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "readLatestBloodOxygen failed: ${t.message}")
            null
        }
    }

    /** Latest [WeightRecord] within [lookback] of now. Longer default window than the others: people weigh in far less often than they check heart rate. */
    suspend fun readLatestWeight(
        context: Context,
        lookback: Duration = Duration.ofDays(180),
    ): WeightReading? {
        val client = client(context) ?: return null
        return try {
            val now = Instant.now()
            val records = client.readRecords(
                ReadRecordsRequest(
                    recordType = WeightRecord::class,
                    timeRangeFilter = TimeRangeFilter.between(now.minus(lookback), now),
                ),
            ).records
            records.maxByOrNull { it.time }?.let { WeightReading(it.weight.inKilograms, it.time) }
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "readLatestWeight failed: ${t.message}")
            null
        }
    }

    // TODO(PLAN-health-connect v2 Step 7, deliberately not implemented this
    // round): a standing real-time monitor (e.g. "page me the moment SpO2
    // drops") would need a persistent background subscription -- Health
    // Connect's own Changes API / periodic WorkManager polling plus
    // READ_HEALTH_DATA_IN_BACKGROUND -- and a much bigger battery/foreground-
    // service budget than a request-time read. There is no real use case for
    // it yet (see the plan's section 8), so nothing here starts one; the
    // functions above only ever read when a request/tool call asks.

    private fun maxInstant(a: Instant, b: Instant): Instant = if (a.isAfter(b)) a else b
    private fun minInstant(a: Instant, b: Instant): Instant = if (a.isBefore(b)) a else b
}
