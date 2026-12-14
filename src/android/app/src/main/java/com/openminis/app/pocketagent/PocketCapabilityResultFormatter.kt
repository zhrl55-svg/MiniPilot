package com.openminis.app.pocketagent

import com.openminis.app.tools.ToolExecutionResult
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** One 12306 row: a train, its times and the seat classes seen for it. */
data class TicketRow(
    val trainNo: String,
    val seats: Map<String, SeatPrice>,
    val startTime: String = "",
    val arriveTime: String = "",
    val duration: String = "",
)

/** Price and remaining seats for one class. `left` may be a number or 有/无. */
data class SeatPrice(
    val price: String,
    val left: String,
)

/**
 * [P1-1/P1-2 pocket_capability] Render merged ticket rows for the agent/user.
 *
 * Design §5.6 rules:
 *  - rows for the same `train_no` merge into one numbered line, unioning seat
 *    classes instead of repeating the train;
 *  - more than `maxResults` trains are truncated with the remaining count;
 *  - an empty list is a VALID query: `success=true` and the explicit wording
 *    「没有查到符合条件的车次」 (review ruling #3).
 *
 * The parsed rows carry `start_time` / `arrive_time` / `duration` from the
 * contract. Results are always ordered by departure time (rows without one go
 * last). A supplied `timeRange` filters on departure time; rows without a
 * usable departure time cannot satisfy a window, so they fail closed instead
 * of being shown as if they matched.
 */
object PocketCapabilityResultFormatter {

    /** Same cap as the selector, so the two truncation points can never drift apart. */
    private const val MAX_RESULTS = PocketCapabilitySelector.MAX_RESULTS
    private val SHANGHAI: ZoneId = ZoneId.of("Asia/Shanghai")
    private val QUERY_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    private val HH_MM = Regex("""^([01]\d|2[0-3]):([0-5]\d)$""")
    private val TIME_WINDOW = Regex("""^([01]\d|2[0-3]):([0-5]\d)-([01]\d|2[0-3]):([0-5]\d)$""")

    fun format(
        rows: List<TicketRow>,
        from: String,
        to: String,
        date: String,
        maxResults: Int,
        timeRange: String?,
        /** Rows the site returned before `only_available` filtering. */
        reportedRows: Int = rows.size,
    ): ToolExecutionResult {
        val window = timeRange?.trim().orEmpty()
        val merged = merge(rows)
        // Always list by departure time (the contract's row order already is,
        // but a merged multi-station query may interleave origins). Rows with
        // no usable departure time sort last and never satisfy a window.
        val ordered = merged.sortedBy { startMinutesOrNull(it.startTime) ?: Int.MAX_VALUE }
        val trains = if (window.isEmpty()) {
            ordered
        } else {
            val (fromMinutes, toMinutes) = requireTimeWindow(window)
            if (ordered.any { startMinutesOrNull(it.startTime) == null }) {
                throw IllegalArgumentException("契约行缺少 start_time，无法按发车时段筛选")
            }
            ordered.filter { train ->
                val minutes = requireMinutes(train.startTime, "start_time")
                minutes >= fromMinutes && minutes <= toMinutes
            }
        }
        val limit = maxResults.coerceIn(1, MAX_RESULTS)
        val output = buildString {
            append("12306 余票：").append(from).append(" → ").append(to)
                .append("，").append(date).append('\n')
            append("查询时间：").append(queryTime())
                .append("；12306 本次返回 ").append(reportedRows).append(" 行，合并为 ")
                .append(trains.size).append(" 趟；")
            if (trains.size > limit) {
                append("已截断：仅展开前 ").append(limit).append(" 趟，共 ")
                    .append(trains.size).append(" 趟\n")
            } else {
                append("未截断（上限 ").append(limit).append("）\n")
            }
            if (window.isNotEmpty()) {
                append("已按发车时段 ").append(window).append(" 筛选。\n")
            }

            if (trains.isEmpty()) {
                append("没有查到符合条件的车次。可以换个日期或筛选条件再查。\n")
            } else {
                append('\n')
                trains.take(limit).forEachIndexed { index, train ->
                    append(index + 1).append(". ").append(train.trainNo).append("  ")
                    if (train.startTime.isNotEmpty()) {
                        append(train.startTime)
                        if (train.arriveTime.isNotEmpty()) append("→").append(train.arriveTime)
                        if (train.duration.isNotEmpty()) append("（").append(durationText(train.duration)).append("）")
                    } else {
                        append("时刻未知")
                    }
                    append("  ")
                    if (train.seats.isEmpty()) {
                        append("余票：暂未显示可售席别")
                    } else {
                        append(
                            train.seats.entries.joinToString("；") { (name, price) ->
                                "$name ${seatText(price)}"
                            },
                        )
                    }
                    append('\n')
                }
            }

            append("\n数据快照：见上查询时间；余票实时变化。")
        }

        val spoken = if (trains.isEmpty()) {
            "没有查到符合条件的车次。"
        } else {
            "查到 ${trains.size} 趟车。"
        }
        return ToolExecutionResult(output, success = true, spokenSummary = spoken)
    }

    /**
     * Union seats per train, preserving first-seen order (rows arrive in
     * departure order and the contract's seat order is meaningful). When the
     * same class appears twice, the first non-blank entry wins; a later row
     * only fills a blank price/left.
     */
    private fun merge(rows: List<TicketRow>): List<TicketRow> {
        val byTrain = LinkedHashMap<String, TicketRow>()
        for (row in rows) {
            val trainNo = row.trainNo.trim()
            if (trainNo.isEmpty()) continue
            val existing = byTrain[trainNo]
            if (existing == null) {
                byTrain[trainNo] = TicketRow(
                    trainNo = trainNo,
                    seats = LinkedHashMap(row.seats),
                    startTime = row.startTime.trim(),
                    arriveTime = row.arriveTime.trim(),
                    duration = row.duration.trim(),
                )
                continue
            }
            val seats = LinkedHashMap(existing.seats)
            for ((rawName, price) in row.seats) {
                val name = rawName.trim()
                if (name.isEmpty()) continue
                seats.putIfAbsent(name, price)
            }
            byTrain[trainNo] = existing.copy(
                seats = seats,
                startTime = existing.startTime.ifEmpty { row.startTime.trim() },
                arriveTime = existing.arriveTime.ifEmpty { row.arriveTime.trim() },
                duration = existing.duration.ifEmpty { row.duration.trim() },
            )
        }
        return byTrain.values.toList()
    }

    private fun requireTimeWindow(window: String): Pair<Int, Int> {
        val match = TIME_WINDOW.matchEntire(window)
            ?: throw IllegalArgumentException("time_range 应为 HH:mm-HH:mm，收到：$window")
        val from = match.groupValues[1].toInt() * 60 + match.groupValues[2].toInt()
        val to = match.groupValues[3].toInt() * 60 + match.groupValues[4].toInt()
        if (from > to) throw IllegalArgumentException("time_range 起始时刻不能晚于结束时刻：$window")
        return from to to
    }

    private fun requireMinutes(value: String, field: String): Int {
        val match = HH_MM.matchEntire(value.trim())
            ?: throw IllegalArgumentException("$field 应为 HH:mm，收到：$value")
        return match.groupValues[1].toInt() * 60 + match.groupValues[2].toInt()
    }

    /** Minutes since midnight, or null when the value is absent/malformed. */
    private fun startMinutesOrNull(value: String): Int? {
        val match = HH_MM.matchEntire(value.trim()) ?: return null
        return match.groupValues[1].toInt() * 60 + match.groupValues[2].toInt()
    }

    private fun durationText(duration: String): String {
        val match = Regex("""^(\d{1,3}):([0-5]\d)$""").matchEntire(duration.trim())
            ?: return duration
        return "${match.groupValues[1].toInt()}时${match.groupValues[2]}分"
    }

    /** "186元/6张" / "69元/有" — 元 and 张 are added only when absent. */
    private fun seatText(seat: SeatPrice): String {
        val priceCore = seat.price.trim()
            .removePrefix("¥")
            .removePrefix("￥")
            .removeSuffix("元")
            .trim()
        val priceText = if (priceCore.isEmpty()) "价格未知" else "${priceCore}元"

        val left = seat.left.trim()
        val leftText = when {
            left.isEmpty() -> "余票未知"
            left.toIntOrNull() != null -> "${left}张"
            else -> left
        }
        return "$priceText/$leftText"
    }

    private fun queryTime(): String =
        LocalDateTime.now(SHANGHAI).format(QUERY_TIME_FORMAT)
}
