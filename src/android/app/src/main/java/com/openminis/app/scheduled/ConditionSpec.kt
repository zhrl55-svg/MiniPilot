package com.openminis.app.scheduled

import org.json.JSONArray
import org.json.JSONObject

/**
 * [T-conditional-trigger] The declarative shape of a [ScheduledTriggerKind.CONDITIONAL]
 * task's trigger. Port of `docs/PLAN-conditional-trigger.md` sec.3.
 *
 * Five leaf types (sec.3.1) plus two v4 combinator nodes, [AllOf] / [AnyOf], whose
 * children are leaves or (one level of, per the PLAN's UI recommendation  -- 
 * sec.6) nested combinators. This is deliberately NOT a free-text expression
 * DSL  --  see PLAN sec.3.2 for why that distinction matters: every node here is a
 * known, enumerable Kotlin type, so [encode] / [decode] is plain recursive
 * JSON, with no parser, no injection surface and no maintenance cost beyond
 * adding a case.
 *
 * PLAN sec.3.3 draws a semantic line this file's doc comments repeat at each
 * relevant call site because it is the easiest place to introduce a subtle
 * bug: [BatteryBelow] / [WifiSsidChanged] / [GeoFence] are CONTINUOUS-STATE
 * leaves (true for as long as the underlying condition holds, not just at
 * the instant it started), while [NotificationKeyword] / [NotificationSemantic]
 * are EVENT leaves (true only at the instant the notification arrives  -- 
 * there is no persisted "still true" for them). [ScheduledConditionEvaluator]
 * is what actually respects this distinction at evaluation time; this file
 * only defines the shapes and their stable identity.
 */
sealed class ConditionSpec {

    /** [GeoFence] transition direction. Mirrors AMap's `GeoFenceClient.GEOFENCE_IN` / `_OUT`. */
    enum class GeoTransition { ENTER, EXIT }

    /** Continuous-state: true while the battery level is strictly below [percent] (0-100). */
    data class BatteryBelow(val percent: Int) : ConditionSpec()

    /**
     * Continuous-state: true while connected to Wi-Fi whose SSID equals
     * [toSsid] exactly. [toSsid] == null means "connected to any Wi-Fi
     * network at all" (no specific SSID named)  --  the broader version of the
     * same leaf, not a different leaf type, matching PLAN sec.3.1's single
     * nullable field.
     */
    data class WifiSsidChanged(val toSsid: String?) : ConditionSpec()

    /**
     * Continuous-state: true while the device's last known location is
     * inside (([transition]==ENTER)) or outside (([transition]==EXIT)) the
     * circle centered at ([lat],[lon]) with radius [radiusMeters]. Backed by
     * AMap's `GeoFenceClient`, not Google Play Services  --  PLAN sec.7 red line.
     */
    data class GeoFence(
        val lat: Double,
        val lon: Double,
        val radiusMeters: Int,
        val transition: GeoTransition,
    ) : ConditionSpec()

    /**
     * Event: true only at the instant a notification arrives whose app
     * matches [appPackage] (null = any app) and whose title or text contains
     * [keyword] (case-insensitive substring match  --  PLAN sec.7 red line: no
     * free-text expression language here, plain `contains`).
     */
    data class NotificationKeyword(val appPackage: String?, val keyword: String) : ConditionSpec()

    /**
     * Event: true only at the instant a notification arrives whose app
     * matches [appPackage] (null = any app) AND a single-turn model call
     * (see [ScheduledConditionJudge]) answers yes to whether the notification
     * satisfies [criterion] (a short natural-language description the user
     * wrote, e.g. "a bank debit over 500 yuan"). The model call itself is the
     * expensive/rate-limited part  --  see [ScheduledConditionJudge] and PLAN sec.5.
     */
    data class NotificationSemantic(val appPackage: String?, val criterion: String) : ConditionSpec()

    /** v4: true only when every child is true. See the class doc for the continuous/event mixing rule. */
    data class AllOf(val children: List<ConditionSpec>) : ConditionSpec()

    /** v4: true when any child is true (no continuous/event ambiguity  --  PLAN sec.3.3). */
    data class AnyOf(val children: List<ConditionSpec>) : ConditionSpec()

    /**
     * Whether this node is a leaf whose truth value persists until the
     * underlying signal changes again (battery / Wi-Fi / geofence), as
     * opposed to an instantaneous event (notification) or a combinator.
     * [ScheduledConditionEvaluator] uses this to decide whether a leaf's
     * value comes from the live state snapshot or from `firedEventLeafId`.
     */
    val isContinuousLeaf: Boolean
        get() = this is BatteryBelow || this is WifiSsidChanged || this is GeoFence

    /** The event leaves: [NotificationKeyword] / [NotificationSemantic]. */
    val isEventLeaf: Boolean
        get() = this is NotificationKeyword || this is NotificationSemantic

    val isLeaf: Boolean get() = isContinuousLeaf || isEventLeaf

    /**
     * Stable identity for this leaf: its own encoded JSON. Two leaves with
     * identical fields (even across different tasks) share the same id  -- 
     * which is exactly what [ScheduledConditionEvaluator]'s continuous-state
     * snapshot wants, since the underlying signal (battery level, current
     * SSID, last known location) is genuinely the same physical thing no
     * matter how many tasks are listening to it. Not meaningful for a
     * combinator node (there is no single scalar truth value cached for it).
     */
    fun leafId(): String {
        require(isLeaf) { "leafId() is only defined for a leaf node, got $this" }
        return encode()
    }

    /** Recursively flattens every leaf (of any type) under this node, this node included if it is one. */
    fun collectLeaves(): List<ConditionSpec> = when (this) {
        is AllOf -> children.flatMap { it.collectLeaves() }
        is AnyOf -> children.flatMap { it.collectLeaves() }
        else -> listOf(this)
    }

    /** Leaves of exactly the given leaf class, e.g. `collectLeaves<BatteryBelow>()`. */
    inline fun <reified T : ConditionSpec> collectLeavesOfType(): List<T> =
        collectLeaves().filterIsInstance<T>()

    /** Recursive JSON encode. Combinator nodes nest their children's own [encode] output. */
    fun encode(): String = toJsonObject().toString()

    private fun toJsonObject(): JSONObject = JSONObject().apply {
        when (this@ConditionSpec) {
            is BatteryBelow -> {
                put("type", "BatteryBelow")
                put("percent", percent)
            }
            is WifiSsidChanged -> {
                put("type", "WifiSsidChanged")
                if (toSsid != null) put("toSsid", toSsid)
            }
            is GeoFence -> {
                put("type", "GeoFence")
                put("lat", lat)
                put("lon", lon)
                put("radiusMeters", radiusMeters)
                put("transition", transition.name)
            }
            is NotificationKeyword -> {
                put("type", "NotificationKeyword")
                if (appPackage != null) put("appPackage", appPackage)
                put("keyword", keyword)
            }
            is NotificationSemantic -> {
                put("type", "NotificationSemantic")
                if (appPackage != null) put("appPackage", appPackage)
                put("criterion", criterion)
            }
            is AllOf -> {
                put("type", "AllOf")
                put("children", JSONArray().apply { children.forEach { put(it.toJsonObject()) } })
            }
            is AnyOf -> {
                put("type", "AnyOf")
                put("children", JSONArray().apply { children.forEach { put(it.toJsonObject()) } })
            }
        }
    }

    companion object {
        /**
         * Recursive JSON decode. Returns null on any malformed input (unknown
         * `type`, missing required field, bad JSON) rather than throwing  -- 
         * callers ([ScheduledConditionTriggers], the editor) treat a null
         * decode the same as "this task has no usable condition", which is
         * safer than crashing a listener loop on one bad row.
         */
        fun decode(raw: String?): ConditionSpec? {
            if (raw.isNullOrBlank()) return null
            return runCatching { fromJsonObject(JSONObject(raw)) }.getOrNull()
        }

        private fun fromJsonObject(o: JSONObject): ConditionSpec? = when (o.optString("type")) {
            "BatteryBelow" -> {
                if (!o.has("percent")) null else BatteryBelow(o.optInt("percent"))
            }
            // optString's fallback (null) already covers both "key absent"
            // and "key present but JSON null"  --  both decode to "any Wi-Fi",
            // matching how encode() omits the key entirely when toSsid==null.
            "WifiSsidChanged" -> WifiSsidChanged(o.optString("toSsid", null))
            "GeoFence" -> {
                if (!o.has("lat") || !o.has("lon") || !o.has("radiusMeters")) {
                    null
                } else {
                    val transition = runCatching {
                        GeoTransition.valueOf(o.optString("transition", "ENTER"))
                    }.getOrDefault(GeoTransition.ENTER)
                    GeoFence(o.optDouble("lat"), o.optDouble("lon"), o.optInt("radiusMeters"), transition)
                }
            }
            "NotificationKeyword" -> {
                val keyword = o.optString("keyword", "")
                if (keyword.isEmpty()) null else NotificationKeyword(o.optString("appPackage", null), keyword)
            }
            "NotificationSemantic" -> {
                val criterion = o.optString("criterion", "")
                if (criterion.isEmpty()) null else NotificationSemantic(o.optString("appPackage", null), criterion)
            }
            "AllOf" -> decodeChildren(o)?.let { AllOf(it) }
            "AnyOf" -> decodeChildren(o)?.let { AnyOf(it) }
            else -> null
        }

        private fun decodeChildren(o: JSONObject): List<ConditionSpec>? {
            val arr = o.optJSONArray("children") ?: return null
            val out = buildList {
                for (i in 0 until arr.length()) {
                    val childObj = arr.optJSONObject(i) ?: return null
                    add(fromJsonObject(childObj) ?: return null)
                }
            }
            // An empty AllOf/AnyOf has no well-defined truth value  --  treat it
            // as malformed rather than silently always-true/always-false.
            return out.ifEmpty { null }
        }
    }
}
