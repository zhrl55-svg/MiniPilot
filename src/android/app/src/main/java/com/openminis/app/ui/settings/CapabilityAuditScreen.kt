package com.openminis.app.ui.settings

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.openminis.app.R
import com.openminis.app.logging.AppLogger
import com.openminis.app.pocketagent.PocketAuditHtml
import com.openminis.app.pocketagent.PocketAuditRepository
import com.openminis.app.pocketagent.PocketAuditSummary
import com.openminis.app.ui.components.MinisTextButton
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pocketagent.auth.AuditKind
import pocketagent.auth.AuditRecord
import pocketagent.auth.ChainVerification

/**
 * [P1-4 capability audit] Logs → Capability Audit tab: today's governed
 * query count, failures, hash-chain status, the day's records (latest 200),
 * and a single-file HTML export through the share sheet.
 *
 * Read-only over the ledger: nothing here mutates audit records.
 */
private val RECORD_TIME_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())

private val EXPORT_FILE_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

@Composable
fun CapabilityAuditScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var records by remember { mutableStateOf<List<AuditRecord>>(emptyList()) }
    var summary by remember { mutableStateOf(PocketAuditSummary(0, 0, 0, 0, 0, emptyMap())) }
    var chain by remember { mutableStateOf<ChainVerification?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var exportError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        loading = true
        loadError = null
        try {
            val loaded = withContext(Dispatchers.IO) {
                PocketAuditRepository.loadToday(context)
            }
            records = loaded.records
            summary = loaded.summary
            chain = loaded.chain
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            AppLogger.warning(TAG, "capability audit load failed: ${error.javaClass.simpleName}: ${error.message}")
            loadError = error.message ?: error.javaClass.simpleName
        } finally {
            loading = false
        }
    }

    val traceTotal = summary.ok + summary.failed + summary.unknown
    val unsuccessful = summary.failed + summary.unknown
    val recentRecords = remember(records) { records.sortedByDescending { it.seq }.take(200) }

    Column(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(R.string.capability_audit_today, traceTotal),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(R.string.capability_audit_success, summary.ok) +
                        " · " +
                        stringResource(R.string.capability_audit_failures, unsuccessful),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                chain?.let { verification ->
                    Text(
                        text = if (verification.ok) {
                            stringResource(R.string.capability_audit_chain_ok)
                        } else {
                            verification.brokenSeq?.let { brokenSeq ->
                                stringResource(R.string.capability_audit_chain_broken, brokenSeq)
                            } ?: stringResource(R.string.capability_audit_chain_broken_unknown)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (verification.ok) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                    )
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                MinisTextButton(
                    onClick = {
                        exportError = null
                        val currentChain = chain
                        if (currentChain == null) {
                            exportError = context.getString(
                                R.string.capability_audit_export_failed,
                                context.getString(R.string.capability_audit_not_loaded),
                            )
                        } else {
                            exporting = true
                            scope.launch {
                                try {
                                    val file = withContext(Dispatchers.IO) {
                                        writeAuditHtml(context, records, summary, currentChain)
                                    }
                                    shareAuditHtml(context, file)
                                } catch (cancellation: CancellationException) {
                                    throw cancellation
                                } catch (error: Exception) {
                                    AppLogger.warning(
                                        TAG,
                                        "capability audit export failed: ${error.javaClass.simpleName}: ${error.message}",
                                    )
                                    exportError = context.getString(
                                        R.string.capability_audit_export_failed,
                                        error.message ?: error.javaClass.simpleName,
                                    )
                                } finally {
                                    exporting = false
                                }
                            }
                        }
                    },
                    enabled = !loading && !exporting && chain != null,
                ) {
                    Text(stringResource(R.string.capability_audit_export))
                }
                if (exporting) {
                    Spacer(Modifier.width(8.dp))
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                }
            }

            exportError?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        when {
            loading -> CenteredBox {
                CircularProgressIndicator()
            }

            loadError != null -> CenteredBox {
                Text(
                    text = loadError.orEmpty(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(24.dp),
                )
            }

            recentRecords.isEmpty() -> CenteredBox {
                Text(
                    text = stringResource(R.string.capability_audit_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(24.dp),
                )
            }

            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(recentRecords, key = { it.seq }) { record ->
                    CapabilityRecordRow(record)
                }
            }
        }
    }
}

@Composable
private fun CenteredBox(content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 24.dp),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

@Composable
private fun CapabilityRecordRow(record: AuditRecord) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = recordTime(record.ts),
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = resultLabel(record.result),
                style = MaterialTheme.typography.bodySmall,
                color = when (record.result) {
                    "ok" -> MaterialTheme.colorScheme.primary
                    "failed" -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        Text(
            text = record.contractId,
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(
                    if (record.auditKind == AuditKind.DECISION) {
                        R.string.capability_audit_kind_decision
                    } else {
                        R.string.capability_audit_kind_trace
                    },
                ) + " · " + record.authLevel.name,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = if (record.taskId.isNullOrBlank()) record.scope else "${record.scope} / ${record.taskId}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun resultLabel(result: String): String = when (result) {
    "ok" -> stringResource(R.string.capability_audit_result_ok)
    "failed" -> stringResource(R.string.capability_audit_result_failed)
    else -> stringResource(R.string.capability_audit_result_unknown)
}

private fun recordTime(ts: Long): String =
    if (ts > 0L) RECORD_TIME_FORMAT.format(Instant.ofEpochMilli(ts)) else "—"

/** Writes the single-file HTML under cacheDir/shared (already FileProvider-exposed). */
private fun writeAuditHtml(
    context: Context,
    records: List<AuditRecord>,
    summary: PocketAuditSummary,
    chain: ChainVerification,
): File {
    val dir = File(context.cacheDir, "shared")
    if (!dir.exists() && !dir.mkdirs()) {
        throw IllegalStateException("cannot create ${dir.path}")
    }
    val stamp = EXPORT_FILE_FORMAT.format(LocalDateTime.now())
    val file = File(dir, "pocket-audit-$stamp.html")
    file.writeText(
        PocketAuditHtml.render(
            records = records,
            summary = summary,
            chain = chain,
            generatedAt = System.currentTimeMillis(),
        ),
        Charsets.UTF_8,
    )
    return file
}

private fun shareAuditHtml(context: Context, file: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/html"
        putExtra(Intent.EXTRA_STREAM, uri)
        // Same chooser-grant workaround as LogManagementScreen.shareLogFile.
        clipData = ClipData.newRawUri(file.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = Intent.createChooser(
        intent,
        context.getString(R.string.capability_audit_export_chooser),
    )
    chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(chooser)
}

private const val TAG = "CapabilityAudit"