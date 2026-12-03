package com.openminis.app.ui.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import com.openminis.app.tools.AgentToolSwitch

/**
 * [T-tools-granular-switches] Settings › Agent Runtime › Tools — port of iOS
 * `ToolsSettingsView`.
 *
 * One switch per optional capability. The switches gate the tool SCHEMA, so a
 * disabled tool is not merely refused at call time — the model never sees it
 * and cannot plan around it. The remaining tools (shell, files, memory) are
 * core to the agent and deliberately have no switch.
 *
 * The title stays "Tools" in English to sit alongside Skills and Memory in the
 * Agent Runtime section; locales whose bare "tools" reads as hardware render
 * it as "available tools" instead.
 */
@Composable
fun AgentToolsSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var browserEnabled by remember {
        mutableStateOf(AgentToolSwitch.BROWSER.isEnabled(context))
    }
    var userAskEnabled by remember {
        mutableStateOf(com.openminis.app.agent.userask.UserAskSettings.isEnabled(context))
    }
    var userAskTimeout by remember {
        mutableStateOf(com.openminis.app.agent.userask.UserAskSettings.timeoutMinutes(context))
    }
    var userAskNotify by remember {
        mutableStateOf(com.openminis.app.agent.userask.UserAskSettings.notifyInBackground(context))
    }
    var guardMode by remember {
        mutableStateOf(com.openminis.app.agent.guard.ApprovalPolicy.mode(context))
    }
    var guardRules by remember {
        mutableStateOf(com.openminis.app.agent.guard.ApprovalPolicy.rules(context))
    }
    var showWaitPicker by remember { mutableStateOf(false) }

    SettingsScaffold(title = stringResource(R.string.settings_agent_tools), onBack = onBack) {
        SettingsSection(footer = stringResource(R.string.agent_tools_browser_footer)) {
            SettingsSwitchRow(
                title = stringResource(R.string.agent_tools_browser),
                checked = browserEnabled,
                onCheckedChange = {
                    browserEnabled = it
                    AgentToolSwitch.BROWSER.setEnabled(context, it)
                },
                showDivider = false,
            )
        }
        // [T-port-user-ask] user_ask: on/off plus how long a question waits
        // (iOS ToolsSettingsView.userAskSections), and whether a question asked
        // while the app is away is posted as a notification.
        SettingsSection(footer = stringResource(R.string.user_ask_setting_footer)) {
            SettingsSwitchRow(
                title = stringResource(R.string.user_ask_setting_title),
                checked = userAskEnabled,
                onCheckedChange = {
                    userAskEnabled = it
                    com.openminis.app.agent.userask.UserAskSettings.setEnabled(context, it)
                },
                showDivider = userAskEnabled,
            )
            if (userAskEnabled) {
                SettingsValueRow(
                    title = stringResource(R.string.user_ask_setting_wait),
                    value = userAskWaitLabel(userAskTimeout),
                    onClick = { showWaitPicker = true },
                    showDivider = true,
                )
                SettingsSwitchRow(
                    title = stringResource(R.string.user_ask_setting_notify),
                    checked = userAskNotify,
                    onCheckedChange = {
                        userAskNotify = it
                        com.openminis.app.agent.userask.UserAskSettings.setNotifyInBackground(context, it)
                    },
                    showDivider = false,
                )
            }
        }
        if (showWaitPicker) {
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { showWaitPicker = false },
                title = { androidx.compose.material3.Text(stringResource(R.string.user_ask_setting_wait)) },
                text = {
                    androidx.compose.foundation.layout.Column {
                        for (m in com.openminis.app.agent.userask.UserAskSettingsSpec.TIMEOUT_CHOICES) {
                            SettingsChoiceRow(
                                title = userAskWaitLabel(m),
                                selected = m == userAskTimeout,
                                onSelect = {
                                    userAskTimeout = m
                                    com.openminis.app.agent.userask.UserAskSettings.setTimeoutMinutes(context, m)
                                    showWaitPicker = false
                                },
                                showDivider = false,
                            )
                        }
                    }
                },
                confirmButton = {},
                dismissButton = {
                    androidx.compose.material3.TextButton(onClick = { showWaitPicker = false }) {
                        androidx.compose.material3.Text(stringResource(R.string.user_ask_cancel))
                    }
                },
            )
        }
        // [T-guard-auto-approve] What needs a confirmation card: ask / smart /
        // auto, plus the "always allow" families the person has approved.
        SettingsSection(
            header = stringResource(R.string.guard_mode_title),
            footer = stringResource(R.string.guard_mode_footer),
        ) {
            val modes = com.openminis.app.agent.guard.ApprovalPolicy.Mode.entries
            modes.forEachIndexed { i, mode ->
                SettingsChoiceRow(
                    title = guardModeTitle(mode),
                    subtitle = guardModeSubtitle(mode),
                    selected = mode == guardMode,
                    showDivider = i != modes.lastIndex,
                    onSelect = {
                        guardMode = mode
                        com.openminis.app.agent.guard.ApprovalPolicy.setMode(context, mode)
                    },
                )
            }
        }
        SettingsSection(
            header = stringResource(R.string.guard_rules_title),
            footer = stringResource(R.string.guard_rules_footer),
        ) {
            if (guardRules.isEmpty()) {
                androidx.compose.material3.Text(
                    text = stringResource(R.string.guard_rules_empty),
                    style = androidx.compose.material3.MaterialTheme.typography.bodyMedium,
                    color = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            } else {
                guardRules.forEachIndexed { i, rule ->
                    SettingsRow(
                        title = rule.display,
                        subtitle = stringResource(R.string.guard_rules_hits, rule.hits),
                        showDivider = i != guardRules.lastIndex,
                        trailing = {
                            androidx.compose.material3.TextButton(
                                onClick = {
                                    com.openminis.app.agent.guard.ApprovalPolicy.removeRule(context, rule.key)
                                    guardRules = com.openminis.app.agent.guard.ApprovalPolicy.rules(context)
                                },
                            ) {
                                androidx.compose.material3.Text(stringResource(R.string.guard_rules_delete))
                            }
                        },
                    )
                }
                SettingsRow(
                    title = stringResource(R.string.guard_rules_clear),
                    showDivider = false,
                    onClick = {
                        com.openminis.app.agent.guard.ApprovalPolicy.clearRules(context)
                        guardRules = emptyList()
                    },
                )
            }
        }
        // [T-android-subagent-settings-parity] The agents switch is NOT here.
        //
        // It lives on Settings > Agents > Sub Agents, which is also where the
        // roster is configured — one place to look, and no second copy of the
        // switch to drift out of sync with it. Mirrors iOS, whose
        // ToolsSettingsView likewise only migrates the legacy key and shows no
        // agents row.
    }
}

/** "5 min", or "Indefinitely" for 0. */
@Composable
private fun userAskWaitLabel(minutes: Int): String =
    if (minutes == 0) stringResource(R.string.user_ask_setting_indefinitely)
    else stringResource(R.string.user_ask_setting_minutes, minutes)

@Composable
private fun guardModeTitle(mode: com.openminis.app.agent.guard.ApprovalPolicy.Mode): String = when (mode) {
    com.openminis.app.agent.guard.ApprovalPolicy.Mode.ASK -> stringResource(R.string.guard_mode_ask)
    com.openminis.app.agent.guard.ApprovalPolicy.Mode.SMART -> stringResource(R.string.guard_mode_smart)
    com.openminis.app.agent.guard.ApprovalPolicy.Mode.AUTO -> stringResource(R.string.guard_mode_auto)
}

@Composable
private fun guardModeSubtitle(mode: com.openminis.app.agent.guard.ApprovalPolicy.Mode): String = when (mode) {
    com.openminis.app.agent.guard.ApprovalPolicy.Mode.ASK -> stringResource(R.string.guard_mode_ask_desc)
    com.openminis.app.agent.guard.ApprovalPolicy.Mode.SMART -> stringResource(R.string.guard_mode_smart_desc)
    com.openminis.app.agent.guard.ApprovalPolicy.Mode.AUTO -> stringResource(R.string.guard_mode_auto_desc)
}
