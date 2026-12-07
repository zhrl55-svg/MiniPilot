package com.openminis.app.a11yflow

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.openminis.app.offload.OffloadPermissionManager
import com.openminis.app.sandbox.NativeOffloadRequest
import java.io.File

/**
 * 仅 debug 构建存在的真机证据入口。不创建窗口，不接收地址参数；
 * 在 app 进程内调用真实 offload handler，结果写入 app 外部私有目录。
 */
class A11yFlowDebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val mode = intent.getStringExtra("mode").orEmpty()
        val app = context.applicationContext
        Thread {
            try {
                if (mode == "grant") {
                    OffloadPermissionManager.setLevel(
                        A11yFlowOffloadHandler.TOOL_PERMISSION,
                        OffloadPermissionManager.PermissionLevel.BYPASS,
                    )
                } else {
                    val dir = File(app.getExternalFilesDir(null), "a11y-flow").apply { mkdirs() }
                    when (mode) {
                    "inspect" -> {
                        val snapshot = MinisA11yDriver(app).snapshot()
                        val matches = snapshot.nodes.filter { it.text == "美团外卖" }
                        val json = org.json.JSONObject()
                            .put("package", snapshot.packageName)
                            .put("window", snapshot.window)
                            .put("total_nodes", snapshot.nodes.size)
                            .put(
                                "matches",
                                org.json.JSONArray(matches.map {
                                    org.json.JSONObject()
                                        .put("id", it.id)
                                        .put("bounds", it.bounds)
                                        .put("clickable", it.clickable)
                                        .put("resourceId", it.resourceId)
                                        .put("description", it.description)
                                }),
                            )
                        File(dir, "inspect-${System.currentTimeMillis()}.json")
                            .writeText(json.toString(), Charsets.UTF_8)
                    }
                    "input" -> {
                        // Spike：验证 WebView 节点是否支持 ACTION_SET_TEXT。
                        val target = intent.getStringExtra("target").orEmpty()
                        val value = intent.getStringExtra("value").orEmpty()
                        val service = com.openminis.app.accessibility.MinisAccessibilityService.getInstance()
                        val root = service?.rootInActiveWindow
                        var edit: android.view.accessibility.AccessibilityNodeInfo? = null
                        var editLabel = ""
                        if (root != null) {
                            val queue = ArrayDeque<android.view.accessibility.AccessibilityNodeInfo>()
                            queue.add(root)
                            while (queue.isNotEmpty() && edit == null) {
                                val node = queue.removeFirst()
                                val cls = node.className?.toString().orEmpty()
                                if (target.isNotBlank()) {
                                    if (node.text?.toString() == target) {
                                        edit = node
                                        editLabel = cls
                                    }
                                } else if (node.isEditable || cls == "android.widget.EditText") {
                                    edit = node
                                    val rect = android.graphics.Rect()
                                    node.getBoundsInScreen(rect)
                                    editLabel = "$cls@$rect"
                                }
                                for (i in 0 until node.childCount) node.getChild(i)?.let(queue::addLast)
                            }
                        }
                        val ok = if (edit != null) {
                            try {
                                edit!!.performAction(
                                    android.view.accessibility.AccessibilityNodeInfo.ACTION_SET_TEXT,
                                    android.os.Bundle().apply {
                                        putCharSequence(
                                            android.view.accessibility.AccessibilityNodeInfo
                                                .ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                                            value,
                                        )
                                    },
                                )
                            } catch (_: Throwable) {
                                false
                            }
                        } else {
                            false
                        }
                        val json = org.json.JSONObject()
                            .put("edit_found", edit != null)
                            .put("edit_label", editLabel)
                            .put("set_text_ok", ok)
                        File(dir, "input-${System.currentTimeMillis()}.json")
                            .writeText(json.toString(), Charsets.UTF_8)
                    }
                    else -> {
                        val capability = intent.getStringExtra("capability")
                            ?: A11yFlowOffloadHandler.CAPABILITY
                        val argv = mutableListOf(
                            "android-a11y-flow-cli",
                            "run",
                            "--contract", A11yFlowOffloadHandler.CONTRACT_ID,
                            "--capability", capability,
                            "--json",
                        )
                        listOf("keyword", "product_title", "max_amount").forEach { key ->
                            intent.getStringExtra(key)?.let {
                                argv += "--param"
                                argv += "$key=$it"
                            }
                        }
                        val result = A11yFlowOffloadHandler(app).handle(request(argv))
                        File(dir, "debug-${System.currentTimeMillis()}.json")
                            .writeText(result.output, Charsets.UTF_8)
                    }
                }
                }
            } finally {
                pending.finish()
            }
        }.start()
    }

    private fun request(argv: List<String>) = NativeOffloadRequest(
        pid = android.os.Process.myPid(),
        argv = argv,
        env = emptyMap(),
        cwd = "/",
        sessionId = "b2-debug-receiver",
    )
}
