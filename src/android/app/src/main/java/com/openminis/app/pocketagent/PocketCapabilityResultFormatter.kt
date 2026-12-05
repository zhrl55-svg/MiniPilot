package com.openminis.app.pocketagent

import com.openminis.app.tools.ToolExecutionResult
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** One 12306 row: a train plus the seat classes seen for it. */
data class TicketRow(
    val trainNo: String,
    val seats: Map<String, SeatPrice>,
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
 * Review ruling #4: `timeRange` is accepted but never filters — the contract
 * exposes no departure-time column — so when it is supplied the output says so
 * instead of silently ignoring it.
 */
object PocketCapabilityResultFormatter {

    private const val MAX_RESULTS = 20
    private val SHANGHAI: ZoneId = ZoneId.of("Asia/Shanghai")
    private val QUERY_TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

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
        val trains = merge(rows)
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
            val window = timeRange?.trim().orEmpty()
            if (window.isNotEmpty()) {
                append("注意：当前契约不提供发车时间列，未按 ")
                    .append(window).append(" 筛选。\n")
            }

            if (trains.isEmpty()) {
                append("没有查到符合条件的车次。可以换个日期或筛选条件再查。\n")
            } else {
                append('\n')
                trains.take(limit).forEachIndexed { index, train ->
                    append(index + 1).append(". ").append(train.trainNo).append("  ")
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
        val byTrain = LinkedHashMap<String, LinkedHashMap<String, SeatPrice>>()
        for (row in rows) {
            val trainNo = row.trainNo.trim()
            if (trainNo.isEmpty()) continue
            val seats = byTrain.getOrPut(trainNo) { LinkedHashMap() }
            for ((rawName, price) in row.seats) {
                val name = rawName.trim()
                if (name.isEmpty()) continue
                seats.putIfAbsent(name, price)
            }
        }
        return byTrain.map { (trainNo, seats) -> TicketRow(trainNo, seats) }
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
