package com.openminis.app.pocketagent

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import pocketagent.auth.AuditKind
import pocketagent.auth.AuditRecord
import pocketagent.auth.ChainVerification

/**
 * [P1-4 capability audit] Single-file HTML exporter for the on-device audit
 * ledger. Ports the core of `pocket-agent/tools/audit/export_html.py`:
 * summary + one row per record + chain verdict, inline CSS, no external
 * resources, every dynamic value HTML-escaped.
 *
 * The output is deliberately static so it can be handed to any other app
 * through the share sheet and opened offline as evidence.
 */
object PocketAuditHtml {

    private val TIME_FORMAT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())

    fun render(
        records: List<AuditRecord>,
        summary: PocketAuditSummary,
        chain: ChainVerification,
        generatedAt: Long,
    ): String {
        val sorted = records.sortedByDescending { it.seq }
        val traceTotal = summary.ok + summary.failed + summary.unknown
        val chainOk = chain.ok
        val chainClass = if (chainOk) "ok" else "bad"
        val chainBody = if (chainOk) {
            // verify() walks the whole ledger; today's record count is not
            // the number of records the chain checked, so omit a count here.
            "链校验通过（哈希链完整）"
        } else {
            val seq = chain.brokenSeq
            val detail = chain.detail.trim()
            when {
                seq != null && detail.isNotEmpty() -> "第 $seq 条断裂（$detail）"
                seq != null -> "第 $seq 条断裂"
                detail.isNotEmpty() -> "审计链断裂（$detail）"
                else -> "审计链断裂"
            }
        }
        val chainText = if (chainOk) chainBody else "链校验失败：$chainBody"
        // The alert owns exactly one "链校验失败：" prefix; [chainBody] carries
        // the detail only, so the page never renders the prefix twice.
        val chainAlert = if (chainOk) {
            ""
        } else {
            """<div class="alert" role="alert"><strong>链校验失败：</strong>${escape(chainBody)}</div>"""
        }
        val contractLine = if (summary.byContract.isEmpty()) {
            ""
        } else {
            val entries = summary.byContract.entries.joinToString(" · ") { (contract, count) ->
                "${escape(contract)} $count"
            }
            """<div class="contracts">按契约：$entries</div>"""
        }
        val rows = if (sorted.isEmpty()) {
            """<tr><td colspan="9" class="empty">今天没有能力活动</td></tr>"""
        } else {
            sorted.joinToString("\n") { record -> row(record) }
        }

        return """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>能力审计</title>
<style>
:root { color-scheme: light dark; --bg:#f7f7f8; --card:#fff; --fg:#1c1f23; --muted:#6b7280;
        --line:#e5e7eb; --ok:#0f7b3f; --okbg:#e8f5ee; --bad:#b42318; --badbg:#fdecea;
        --warn:#8a6100; --warnbg:#fff6e0; }
@media (prefers-color-scheme: dark) {
  :root { --bg:#111417; --card:#181c20; --fg:#e8eaed; --muted:#9aa3ad; --line:#2a3036;
          --ok:#5fd08a; --okbg:#12291c; --bad:#ff8b82; --badbg:#311717;
          --warn:#f0c060; --warnbg:#2b2412; }
}
* { box-sizing: border-box; }
body { margin:0; padding:24px; background:var(--bg); color:var(--fg);
       font:14px/1.55 -apple-system,BlinkMacSystemFont,"Segoe UI","Microsoft YaHei",sans-serif; }
h1 { font-size:20px; margin:0 0 4px; }
.meta { color:var(--muted); font-size:12px; margin-bottom:16px; word-break:break-all; }
.alert { background:var(--badbg); border:1px solid var(--bad); color:var(--bad);
         padding:12px 14px; border-radius:8px; margin-bottom:16px; }
.summary { display:flex; flex-wrap:wrap; gap:10px; margin-bottom:12px; }
.stat { background:var(--card); border:1px solid var(--line); border-radius:8px;
        padding:10px 14px; min-width:96px; }
.stat .num { display:block; font-size:20px; font-weight:600; }
.stat span:last-child { color:var(--muted); font-size:12px; }
.contracts { color:var(--muted); font-size:12px; margin-bottom:12px; }
.chain { display:inline-block; border-radius:8px; padding:8px 12px; font-size:13px;
         margin-bottom:16px; }
.chain.ok { background:var(--okbg); color:var(--ok); border:1px solid var(--ok); }
.chain.bad { background:var(--badbg); color:var(--bad); border:1px solid var(--bad); }
table { width:100%; border-collapse:collapse; background:var(--card);
        border:1px solid var(--line); border-radius:8px; overflow:hidden; }
th, td { padding:8px 10px; text-align:left; border-bottom:1px solid var(--line);
         vertical-align:top; }
th { background:color-mix(in srgb, var(--card) 70%, var(--bg)); color:var(--muted);
     font-size:12px; font-weight:600; position:sticky; top:0; }
tr:last-child td { border-bottom:none; }
td.mono { font-family:ui-monospace,SFMono-Regular,Consolas,monospace; font-size:12px; }
td.time { white-space:nowrap; }
td.res.ok { color:var(--ok); font-weight:600; }
td.res.failed { color:var(--bad); font-weight:600; }
td.res.unknown { color:var(--warn); font-weight:600; }
td.empty { text-align:center; color:var(--muted); padding:28px; }
.foot { color:var(--muted); font-size:12px; margin-top:14px; }
</style>
</head>
<body>
$chainAlert
<h1>能力审计</h1>
<div class="meta">生成时间：${escape(TIME_FORMAT.format(Instant.ofEpochMilli(generatedAt)))}</div>
<div class="summary">
<div class="stat"><span class="num">${summary.total}</span><span>记录总数</span></div>
<div class="stat"><span class="num">$traceTotal</span><span>查询总次数</span></div>
<div class="stat"><span class="num">${summary.ok}</span><span>成功</span></div>
<div class="stat"><span class="num">${summary.failed}</span><span>失败</span></div>
<div class="stat"><span class="num">${summary.unknown}</span><span>未知</span></div>
<div class="stat"><span class="num">${summary.decisions}</span><span>决策记录</span></div>
</div>
$contractLine
<div class="chain $chainClass">${escape(chainText)}</div>
<table>
<thead><tr>
<th>时间</th><th>契约</th><th>动作</th><th>类型</th><th>授权级别</th>
<th>结果</th><th>scope</th><th>approval_ref</th><th>记录哈希</th>
</tr></thead>
<tbody>
$rows
</tbody>
</table>
<div class="foot">哈希链算法与 AuditLedger.verify() 同源；页面为静态文件，不含任何外部资源。</div>
</body>
</html>
"""
    }

    private fun row(record: AuditRecord): String {
        val kindLabel = if (record.auditKind == AuditKind.DECISION) "决策" else "轨迹"
        val formattedTime = if (record.ts > 0L) {
            TIME_FORMAT.format(Instant.ofEpochMilli(record.ts))
        } else {
            "—"
        }
        val hashPrefix = record.recordHash.take(8).ifEmpty { "—" }
        val resultClass = when (record.result) {
            "ok", "failed", "unknown" -> record.result
            else -> "other"
        }
        return """<tr class="rec" data-seq="${record.seq}">
<td class="time" title="epoch_ms=${record.ts}">${escape(formattedTime)}</td>
<td>${escape(record.contractId)}</td>
<td>${escape(record.actionType.name)}</td>
<td>${escape(kindLabel)}</td>
<td>${escape(record.authLevel.name)}</td>
<td class="res $resultClass">${escape(resultLabel(record.result))}</td>
<td>${escape(record.scope)}${record.taskId?.let { " / " + escape(it) }.orEmpty()}</td>
<td class="mono">${escape(record.approvalRef ?: "—")}</td>
<td class="mono" title="${escape(record.recordHash)}">${escape(hashPrefix)}</td>
</tr>"""
    }

    private fun resultLabel(result: String): String = when (result) {
        "ok" -> "成功"
        "failed" -> "失败"
        "unknown" -> "未知"
        else -> result.ifEmpty { "未知" }
    }

    /** Escapes every dynamic value; at minimum `& < > " '`. */
    internal fun escape(value: String?): String {
        if (value.isNullOrEmpty()) return ""
        val out = StringBuilder(value.length + 16)
        for (ch in value) {
            when (ch) {
                '&' -> out.append("&amp;")
                '<' -> out.append("&lt;")
                '>' -> out.append("&gt;")
                '"' -> out.append("&quot;")
                '\'' -> out.append("&#39;")
                else -> out.append(ch)
            }
        }
        return out.toString()
    }
}