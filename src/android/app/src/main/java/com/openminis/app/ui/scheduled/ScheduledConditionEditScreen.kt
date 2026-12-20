package com.openminis.app.ui.scheduled

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.openminis.app.scheduled.ConditionSpec
import com.openminis.app.scheduled.NotificationSemanticConsent
import com.openminis.app.scheduled.ScheduledRepeatMode
import com.openminis.app.scheduled.ScheduledTargetMode
import com.openminis.app.scheduled.ScheduledTask
import com.openminis.app.scheduled.ScheduledTriggerKind
import kotlinx.coroutines.launch

/**
 * [T-conditional-trigger] PLAN-conditional-trigger.md sec.6 / sec.9 item 8 --
 * the CONDITIONAL trigger's own editor. Deliberately a SEPARATE screen from
 * [ScheduledTaskEditScreen] rather than a new branch inside it:
 * [ScheduledTaskEditScreen]'s `buildTask()` / `currentTask()` plumbing is
 * already large and tightly coupled to the calendar/relative-trigger shape
 * (time picker, repeat days, active window, the `fixedTriggerTask` read-only
 * carry-over for AFTER/INTERVAL/ON_COMPLETION). Splicing a sixth trigger
 * kind with a structurally different body (a condition TREE, not a time)
 * into that function was judged a bigger risk of regressing the existing
 * calendar flow than it was worth for a first cut.
 *
 * Scope deliberately kept minimal (PLAN sec.6's own suggestion -- "one level
 * of nesting is enough"):
 *  - Each row is ONE of the five leaf types (PLAN sec.3.1); rows combine with
 *    a single AND/OR choice shared by the whole list -- no per-pair nesting,
 *    no deeper tree. A single row saves as a bare leaf (matches how a v3
 *    single-condition task looks); two or more rows save as
 *    [ConditionSpec.AllOf] / [ConditionSpec.AnyOf].
 *  - Target mode is fixed to NEW_SESSION (the calendar editor's follow-up /
 *    rerun / child-of-current picker is not duplicated here).
 *  - [ConditionSpec.GeoFence] takes raw lat/lon numbers, not a map picker --
 *    PLAN sec.6 only asks for the condition TYPES to be addable; a proper
 *    "drop a pin" UI is a separate, larger piece of work.
 *  - Strings are plain English literals, not `strings.xml` resources (this
 *    file's own TODO, not a PLAN requirement) -- wiring full localization
 *    for a dozen new strings was out of scope for landing the feature; the
 *    rest of the editor's localized strings are unaffected.
 *
 * Reachable from [ScheduledTasksScreen]'s FAB menu ("New scheduled task" /
 * "New conditional task"); tapping a CONDITIONAL row in that list re-opens
 * this screen with its [taskId] to edit it (saving updates the existing row
 * instead of creating a duplicate).
 *
 * [T-conditional-trigger] PLAN sec.5 red line: saving a task that contains a
 * [ConditionSpec.NotificationSemantic] leaf shows a one-time confirmation
 * dialog explaining that each matching notification spends a model call
 * (rate-limited). The flag is persisted by [NotificationSemanticConsent] and
 * [com.openminis.app.scheduled.ScheduledConditionJudge] fails closed until
 * it is set.
 */
private enum class LeafKind { BATTERY, WIFI, GEOFENCE, NOTIFICATION_KEYWORD, NOTIFICATION_SEMANTIC }

/** One condition row's mutable editor state, converted to a [ConditionSpec] by [toSpecOrNull]. */
private class LeafRowState(kind: LeafKind) {
    var kind by mutableStateOf(kind)

    // BatteryBelow
    var batteryPercent by mutableStateOf("20")

    // WifiSsidChanged
    var wifiSsid by mutableStateOf("")
    var wifiAnySsid by mutableStateOf(false)

    // GeoFence
    var geoLat by mutableStateOf("")
    var geoLon by mutableStateOf("")
    var geoRadius by mutableStateOf("200")
    var geoEnter by mutableStateOf(true)

    // NotificationKeyword / NotificationSemantic share these two
    var notifAppPackage by mutableStateOf("")
    var notifKeyword by mutableStateOf("")
    var notifCriterion by mutableStateOf("")

    fun toSpecOrNull(): ConditionSpec? = when (kind) {
        LeafKind.BATTERY -> batteryPercent.toIntOrNull()?.coerceIn(1, 99)?.let { ConditionSpec.BatteryBelow(it) }
        LeafKind.WIFI -> ConditionSpec.WifiSsidChanged(if (wifiAnySsid) null else wifiSsid.trim().ifBlank { null })
        LeafKind.GEOFENCE -> {
            val lat = geoLat.toDoubleOrNull()
            val lon = geoLon.toDoubleOrNull()
            val radius = geoRadius.toIntOrNull()
            if (lat == null || lon == null || radius == null || radius <= 0) {
                null
            } else {
                ConditionSpec.GeoFence(
                    lat, lon, radius,
                    if (geoEnter) ConditionSpec.GeoTransition.ENTER else ConditionSpec.GeoTransition.EXIT,
                )
            }
        }
        LeafKind.NOTIFICATION_KEYWORD ->
            notifKeyword.trim().ifBlank { null }?.let { ConditionSpec.NotificationKeyword(notifAppPackage.trim().ifBlank { null }, it) }
        LeafKind.NOTIFICATION_SEMANTIC ->
            notifCriterion.trim().ifBlank { null }?.let { ConditionSpec.NotificationSemantic(notifAppPackage.trim().ifBlank { null }, it) }
    }

    val isValid: Boolean get() = toSpecOrNull() != null

    companion object {
        /** Rebuild editor state from a stored leaf; null for combinator nodes (flattened by the caller). */
        fun fromSpec(spec: ConditionSpec): LeafRowState? = when (spec) {
            is ConditionSpec.BatteryBelow -> LeafRowState(LeafKind.BATTERY).apply {
                batteryPercent = spec.percent.toString()
            }
            is ConditionSpec.WifiSsidChanged -> LeafRowState(LeafKind.WIFI).apply {
                wifiAnySsid = spec.toSsid == null
                wifiSsid = spec.toSsid.orEmpty()
            }
            is ConditionSpec.GeoFence -> LeafRowState(LeafKind.GEOFENCE).apply {
                geoLat = spec.lat.toString()
                geoLon = spec.lon.toString()
                geoRadius = spec.radiusMeters.toString()
                geoEnter = spec.transition == ConditionSpec.GeoTransition.ENTER
            }
            is ConditionSpec.NotificationKeyword -> LeafRowState(LeafKind.NOTIFICATION_KEYWORD).apply {
                notifAppPackage = spec.appPackage.orEmpty()
                notifKeyword = spec.keyword
            }
            is ConditionSpec.NotificationSemantic -> LeafRowState(LeafKind.NOTIFICATION_SEMANTIC).apply {
                notifAppPackage = spec.appPackage.orEmpty()
                notifCriterion = spec.criterion
            }
            is ConditionSpec.AllOf, is ConditionSpec.AnyOf -> null
        }
    }
}

/** Flatten the stored tree into editable rows (the UI only models one AND/OR level) and the AND/OR flag. */
private fun flattenForEditor(spec: ConditionSpec): Pair<List<ConditionSpec>, Boolean> = when (spec) {
    is ConditionSpec.AllOf -> spec.children.flatMap { it.collectLeaves() } to true
    is ConditionSpec.AnyOf -> spec.children.flatMap { it.collectLeaves() } to false
    else -> listOf(spec) to true
}

private fun ConditionSpec.containsSemanticLeaf(): Boolean =
    collectLeaves().any { it is ConditionSpec.NotificationSemantic }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScheduledConditionEditScreen(
    taskId: String? = null,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val vm: ScheduledTasksViewModel = androidx.lifecycle.viewmodel.compose.viewModel(
        factory = ScheduledTasksViewModel.factory(context),
    )
    val scope = rememberCoroutineScope()

    var existing by remember(taskId) { mutableStateOf<ScheduledTask?>(null) }
    var label by remember(taskId) { mutableStateOf("") }
    var prompt by remember(taskId) { mutableStateOf("") }
    var matchAll by remember(taskId) { mutableStateOf(true) } // true = AllOf (AND), false = AnyOf (OR)
    val rows = remember(taskId) { mutableStateListOf(LeafRowState(LeafKind.BATTERY)) }
    var pendingSemanticConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(taskId) {
        if (taskId == null) return@LaunchedEffect
        val task = vm.get(taskId) ?: return@LaunchedEffect
        existing = task
        label = task.label
        prompt = task.prompt
        val decoded = ConditionSpec.decode(task.conditionSpec)
        if (decoded != null) {
            val (leaves, all) = flattenForEditor(decoded)
            matchAll = all
            val restored = leaves.mapNotNull { LeafRowState.fromSpec(it) }
            if (restored.isNotEmpty()) {
                rows.clear()
                rows.addAll(restored)
            }
        }
    }

    fun buildSpec(): ConditionSpec? {
        val specs = rows.mapNotNull { it.toSpecOrNull() }
        if (specs.isEmpty()) return null
        return if (specs.size == 1) specs.first() else if (matchAll) ConditionSpec.AllOf(specs) else ConditionSpec.AnyOf(specs)
    }

    val spec = buildSpec()
    val canSave = label.isNotBlank() && prompt.isNotBlank() && spec != null && rows.all { it.isValid }

    fun saveNow() {
        val s = buildSpec() ?: return
        val base = existing
        val task = if (base != null) {
            base.copy(
                label = label,
                prompt = prompt,
                triggerKind = ScheduledTriggerKind.CONDITIONAL,
                conditionSpec = s.encode(),
            )
        } else {
            ScheduledTask(
                label = label,
                // [T-conditional-trigger] Unused by CONDITIONAL
                // (nextTriggerMs() returns null regardless) but
                // ScheduledTask's constructor requires a value --
                // 9:00 is the same placeholder the calendar editor
                // defaults to for a brand-new task.
                timeOfDayHour = 9, timeOfDayMinute = 0,
                repeatMode = ScheduledRepeatMode.ONCE,
                prompt = prompt,
                targetMode = ScheduledTargetMode.NewSession,
                triggerKind = ScheduledTriggerKind.CONDITIONAL,
                conditionSpec = s.encode(),
            )
        }
        scope.launch {
            vm.upsert(task, isNew = base == null)
            onBack()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (taskId == null) "New conditional task" else "Edit conditional task") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(modifier = Modifier.fillMaxWidth().padding(padding).padding(16.dp)) {
            item {
                OutlinedTextField(
                    value = label, onValueChange = { label = it },
                    label = { Text("Label") }, modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = prompt, onValueChange = { prompt = it },
                    label = { Text("Prompt to run when the condition is met") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(20.dp))
                Text("Conditions", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
            }

            items(rows.size) { index ->
                LeafRow(rows[index], onRemove = { rows.removeAt(index) }, removable = rows.size > 1)
            }

            item {
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = { rows.add(LeafRowState(LeafKind.BATTERY)) }) {
                    Text("+ Add condition")
                }
            }

            if (rows.size > 1) {
                item {
                    Spacer(Modifier.height(8.dp))
                    Text("Match", style = MaterialTheme.typography.labelLarge)
                    Spacer(Modifier.height(4.dp))
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = matchAll, onClick = { matchAll = true },
                            shape = SegmentedButtonDefaults.itemShape(0, 2),
                        ) { Text("All (AND)") }
                        SegmentedButton(
                            selected = !matchAll, onClick = { matchAll = false },
                            shape = SegmentedButtonDefaults.itemShape(1, 2),
                        ) { Text("Any (OR)") }
                    }
                }
            }

            item {
                Spacer(Modifier.height(16.dp))
                HorizontalDivider()
                Spacer(Modifier.height(16.dp))
                Text(
                    spec?.let { describeCondition(it) } ?: "Fill in at least one valid condition",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(24.dp))
                Button(
                    onClick = {
                        val s = spec ?: return@Button
                        if (s.containsSemanticLeaf() && !NotificationSemanticConsent.isConfirmed(context)) {
                            pendingSemanticConfirm = true
                        } else {
                            saveNow()
                        }
                    },
                    enabled = canSave,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Save") }
            }
        }
    }

    // [T-conditional-trigger] PLAN sec.5 first-use confirmation. Rendered as
    // an in-window modal overlay (same Activity window) rather than
    // AlertDialog so it is also reachable by debug.tap / viewTree harnesses.
    if (pendingSemanticConfirm) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.45f))
                .clickable { pendingSemanticConfirm = false },
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 6.dp,
                shadowElevation = 6.dp,
                modifier = Modifier.padding(24.dp),
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Text("启用通知语义判别？", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "该条件会在收到通知时调用你已绑定的模型来判断通知内容是否满足描述，" +
                            "每次判别都会消耗一次模型调用（每个条件每小时有次数上限）。" +
                            "确认后，这个功能才会开始调用模型；你可以随时在系统通知权限或本应用里停用相关任务。",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(16.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = { pendingSemanticConfirm = false }) { Text("取消") }
                        TextButton(onClick = {
                            NotificationSemanticConsent.setConfirmed(context, true)
                            pendingSemanticConfirm = false
                            saveNow()
                        }) { Text("同意并保存") }
                    }
                }
            }
        }
    }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LeafRow(row: LeafRowState, onRemove: () -> Unit, removable: Boolean) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            var menuOpen by remember { mutableStateOf(false) }
            Row(
                modifier = Modifier.weight(1f).clickable { menuOpen = true },
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                Text(leafKindLabel(row.kind), style = MaterialTheme.typography.bodyLarge)
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                for (k in LeafKind.values()) {
                    DropdownMenuItem(text = { Text(leafKindLabel(k)) }, onClick = { row.kind = k; menuOpen = false })
                }
            }
            if (removable) {
                IconButton(onClick = onRemove) {
                    Icon(Icons.Filled.Delete, contentDescription = "Remove condition")
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        when (row.kind) {
            LeafKind.BATTERY -> OutlinedTextField(
                value = row.batteryPercent, onValueChange = { row.batteryPercent = it },
                label = { Text("Battery below (%)") }, modifier = Modifier.fillMaxWidth(),
            )
            LeafKind.WIFI -> Column {
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Text("Any Wi-Fi network", modifier = Modifier.weight(1f))
                    Switch(checked = row.wifiAnySsid, onCheckedChange = { row.wifiAnySsid = it })
                }
                if (!row.wifiAnySsid) {
                    OutlinedTextField(
                        value = row.wifiSsid, onValueChange = { row.wifiSsid = it },
                        label = { Text("Wi-Fi network name (SSID)") }, modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            LeafKind.GEOFENCE -> Column {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = row.geoLat, onValueChange = { row.geoLat = it },
                        label = { Text("Latitude") }, modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = row.geoLon, onValueChange = { row.geoLon = it },
                        label = { Text("Longitude") }, modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = row.geoRadius, onValueChange = { row.geoRadius = it },
                    label = { Text("Radius (meters)") }, modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = row.geoEnter, onClick = { row.geoEnter = true },
                        shape = SegmentedButtonDefaults.itemShape(0, 2),
                    ) { Text("Entering") }
                    SegmentedButton(
                        selected = !row.geoEnter, onClick = { row.geoEnter = false },
                        shape = SegmentedButtonDefaults.itemShape(1, 2),
                    ) { Text("Leaving") }
                }
            }
            LeafKind.NOTIFICATION_KEYWORD -> Column {
                OutlinedTextField(
                    value = row.notifAppPackage, onValueChange = { row.notifAppPackage = it },
                    label = { Text("App package (optional)") }, modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = row.notifKeyword, onValueChange = { row.notifKeyword = it },
                    label = { Text("Keyword in the notification") }, modifier = Modifier.fillMaxWidth(),
                )
            }
            LeafKind.NOTIFICATION_SEMANTIC -> Column {
                OutlinedTextField(
                    value = row.notifAppPackage, onValueChange = { row.notifAppPackage = it },
                    label = { Text("App package (optional)") }, modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = row.notifCriterion, onValueChange = { row.notifCriterion = it },
                    label = { Text("Describe what the notification should say") }, modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    // [T-conditional-trigger] PLAN sec.5 red line: first save
                    // shows a confirmation dialog before this leaf can spend
                    // model calls; the backend judge also fails closed until
                    // NotificationSemanticConsent is granted.
                    "Uses a model call per matching notification (rate-limited); first save asks for confirmation.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private fun leafKindLabel(kind: LeafKind): String = when (kind) {
    LeafKind.BATTERY -> "Battery below"
    LeafKind.WIFI -> "Wi-Fi network"
    LeafKind.GEOFENCE -> "Location (geofence)"
    LeafKind.NOTIFICATION_KEYWORD -> "Notification contains keyword"
    LeafKind.NOTIFICATION_SEMANTIC -> "Notification matches description"
}

/** Human-readable preview, in the spirit of PLAN sec.6's example phrases ("battery below 20% and connected to <home> Wi-Fi"). */
internal fun describeCondition(spec: ConditionSpec): String = when (spec) {
    is ConditionSpec.BatteryBelow -> "Battery below ${spec.percent}%"
    is ConditionSpec.WifiSsidChanged -> if (spec.toSsid == null) "Connected to any Wi-Fi" else "Connected to \"${spec.toSsid}\" Wi-Fi"
    is ConditionSpec.GeoFence -> {
        val dir = if (spec.transition == ConditionSpec.GeoTransition.ENTER) "Entering" else "Leaving"
        "$dir a ${spec.radiusMeters}m area at (${spec.lat}, ${spec.lon})"
    }
    is ConditionSpec.NotificationKeyword -> {
        val app = spec.appPackage?.let { " from $it" } ?: ""
        "A notification$app containing \"${spec.keyword}\""
    }
    is ConditionSpec.NotificationSemantic -> {
        val app = spec.appPackage?.let { " from $it" } ?: ""
        "A notification$app matching: ${spec.criterion}"
    }
    is ConditionSpec.AllOf -> spec.children.joinToString(" and ") { describeCondition(it) }
    is ConditionSpec.AnyOf -> spec.children.joinToString(" or ") { describeCondition(it) }
}
