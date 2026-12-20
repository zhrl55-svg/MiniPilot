package com.openminis.app.offload.health

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * [PLAN-health-connect v2 §5] Health Connect's permission-rationale page.
 *
 * This is not an optional nicety — Health Connect refuses to grant ANY
 * `android.permission.health.*` permission to an app that does not resolve
 * one of the two intents below, regardless of how many `<uses-permission>`
 * entries the manifest declares. Both are wired to this one Activity because
 * this app's minSdk (26) is below the API 34 platform-integration cutoff the
 * plan's §3/Step 1 fix is about:
 *
 * - `androidx.health.ACTION_SHOW_PERMISSIONS_RATIONALE` -- read by the
 *   standalone Health Connect Play Store app, which is what provides Health
 *   Connect on Android 9-13 devices (and on 14+ devices that have not yet
 *   received the in-platform integration). Declared with no category.
 * - `android.intent.action.VIEW_PERMISSION_USAGE` + category
 *   `android.intent.category.HEALTH_PERMISSIONS` (the literal value of the
 *   platform's `HealthConnectManager.CATEGORY_HEALTH_PERMISSIONS`, which is
 *   an `android.health.connect.*` framework class this `connect-client`-only
 *   module does not depend on, so the string is used directly rather than
 *   importing that class) -- read by the in-platform Health Connect UI on
 *   API 34+, from the system Settings "app permission usage" page.
 *
 * Content is intentionally short and non-legalistic: what data the app reads
 * (per [HealthMetric]), that it is used to answer the user's own questions
 * and never for medical diagnosis (see docs/PLAN-health-connect.md §8), and
 * that write access only happens when the user explicitly asks for it
 * (§6.2). This is NOT a substitute for the app's real privacy policy; it is
 * the short-form rationale Health Connect's own permission screen links to.
 */
class HealthPermissionsRationaleActivity : ComponentActivity() {

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Scaffold(
                    topBar = {
                        TopAppBar(title = { Text("健康数据权限说明") })
                    },
                ) { padding ->
                    RationaleContent(modifier = Modifier.padding(padding))
                }
            }
        }
    }
}

@Composable
private fun RationaleContent(modifier: Modifier = Modifier) {
    LazyColumn(
        modifier = modifier.padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(
                "MiniPilot 会根据你在设置里打开的开关，通过 Health Connect 读取以下数据，" +
                    "用于回答你在对话里问到的问题（比如“我今天走了多少步”）：",
            )
        }
        items(HealthMetric.entries.toList()) { metric ->
            Column {
                Text("• ${metric.displayName}", style = MaterialTheme.typography.titleSmall)
                Text(
                    if (metric.supportsWrite) {
                        "读取最新数据；经你明确说出要记录时也会写入。"
                    } else {
                        "仅读取，本应用不写入此类数据。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        item {
            Text(
                "这些数据只用于在本地回答和生活化建议，不用于医疗诊断，也不会在你未请求时自动写入" +
                    "任何数据。你可以随时在系统设置 → Health Connect 里撒销授权。",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
