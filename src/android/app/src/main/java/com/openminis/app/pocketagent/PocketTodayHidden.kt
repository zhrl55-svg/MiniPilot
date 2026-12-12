package com.openminis.app.pocketagent

import android.content.Context

/**
 * 今日卡的"清理"状态。
 *
 * 账本是防篡改的证据链，**删一条就断链** —— 那样这张卡片唯一值钱的东西
 * （可自证）就没了。所以清理的语义是：从这张列表里移走，账本原样保留，
 * 需要时仍可在 设置 › 日志 › 能力审计 里看到原始记录。
 *
 * 存的是卡片自己的 key（`seq:<账本序号>`），不碰账本文件。
 */
internal object PocketTodayHidden {

    private const val PREFS = "pocket_today_view"
    private const val KEY_HIDDEN = "hidden_keys"

    fun load(context: Context): Set<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_HIDDEN, emptySet())
            ?.toSet()
            .orEmpty()

    fun hide(context: Context, key: String) {
        val current = load(context).toMutableSet()
        if (current.add(key)) save(context, current)
    }

    fun hideAll(context: Context, keys: Collection<String>) {
        val current = load(context).toMutableSet()
        if (current.addAll(keys)) save(context, current)
    }

    /** 撤销"清理"：把隐藏键放回去，记录重新出现在列表里。 */
    fun restoreAll(context: Context) {
        save(context, emptySet())
    }

    private fun save(context: Context, keys: Set<String>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(KEY_HIDDEN, keys)
            .apply()
    }
}
