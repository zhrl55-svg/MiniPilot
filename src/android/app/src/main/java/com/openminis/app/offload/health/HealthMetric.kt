package com.openminis.app.offload.health

import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import kotlin.reflect.KClass

/**
 * [PLAN-health-connect v2 §4] Health Connect data-type registry.
 *
 * The plan is explicit that this must be a table, not five hand-rolled
 * `readXxx()`/`writeXxx()` pairs: adding a sixth metric later should cost one
 * enum entry plus one manifest permission line, not a re-design. What this
 * registry unifies is permission identity and UI metadata -- NOT the actual
 * read call. Health Connect's query shape differs per record type (an
 * aggregate for a cumulative type like steps, a plain time-range read for an
 * instantaneous type like weight, a session read for sleep), so each metric
 * still has its own read function in [com.openminis.app.offload.HealthManager]
 * (or in a tool, for the on-demand metrics). A single "universal read()" here
 * would just be a lie that hides that difference.
 *
 * Permission strings are the literal `android.permission.health.*` values
 * Health Connect defines (not built through
 * `androidx.health.connect.client.permission.HealthPermission.getReadPermission()`),
 * matching the plan's own snippet in §4. Two reasons: (1) these are exactly
 * the strings [AndroidManifest.xml] must declare with `<uses-permission>`, so
 * keeping them as literals here means the registry and the manifest can be
 * diffed against each other directly; (2) the helper's exact signature has
 * moved across Health Connect alpha releases, while the permission strings
 * themselves have been stable since Android 14's platform integration.
 */
enum class HealthMetric(
    /** The Health Connect record class this metric reads/writes. */
    val recordType: KClass<out Record>,
    /** `android.permission.health.READ_*` -- always present. */
    val readPermission: String,
    /** `android.permission.health.WRITE_*`, or null when this metric is read-only this round (§6.3). */
    val writePermission: String?,
    /** zh-CN label for a Settings row / the permission-rationale page (§2 of the rationale Activity). */
    val displayName: String,
) {
    STEPS(
        StepsRecord::class,
        "android.permission.health.READ_STEPS",
        "android.permission.health.WRITE_STEPS",
        "步数",
    ),
    SLEEP(
        SleepSessionRecord::class,
        "android.permission.health.READ_SLEEP",
        "android.permission.health.WRITE_SLEEP",
        "睡眠",
    ),
    HEART_RATE(
        HeartRateRecord::class,
        "android.permission.health.READ_HEART_RATE",
        "android.permission.health.WRITE_HEART_RATE",
        "心率",
    ),
    BLOOD_OXYGEN(
        OxygenSaturationRecord::class,
        "android.permission.health.READ_OXYGEN_SATURATION",
        "android.permission.health.WRITE_OXYGEN_SATURATION",
        "血氧",
    ),
    WEIGHT(
        WeightRecord::class,
        "android.permission.health.READ_WEIGHT",
        "android.permission.health.WRITE_WEIGHT",
        "体重",
    ),
    // 新增类型只需要在这里加一行，并在 AndroidManifest.xml 里加对应的
    // <uses-permission>，不用改动调用方。读写逻辑仍然要单独写（见类注释）。

    ;

    /** v2 only writes a subset (weight first, §6.3) -- this flags which metrics the write tool may even attempt. */
    val supportsWrite: Boolean get() = writePermission != null

    companion object {
        /** Every `READ_*` permission the registry needs -- must match the manifest's health `<uses-permission>` block. */
        val allReadPermissions: List<String> get() = entries.map { it.readPermission }

        /** Every `WRITE_*` permission the registry needs (only the metrics with write support). */
        val allWritePermissions: List<String> get() = entries.mapNotNull { it.writePermission }

        /** All permission strings (read + write), the set [androidx.health.connect.client.PermissionController] requests. */
        val allPermissions: List<String> get() = allReadPermissions + allWritePermissions

        fun forRecordType(type: KClass<out Record>): HealthMetric? = entries.firstOrNull { it.recordType == type }
    }
}
