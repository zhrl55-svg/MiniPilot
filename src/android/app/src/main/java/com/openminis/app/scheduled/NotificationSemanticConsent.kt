package com.openminis.app.scheduled

import android.content.Context

/**
 * [T-conditional-trigger] PLAN-conditional-trigger.md sec.5 / sec.7 red line:
 * the FIRST time a user creates a [ConditionSpec.NotificationSemantic] leaf
 * they must explicitly confirm that each matching notification will spend a
 * model call on their own provider quota. This object is the single persisted
 * flag for that confirmation (default false = never confirmed).
 *
 * [ScheduledConditionJudge.judge] checks [isConfirmed] before every call and
 * fails closed (returns false without calling the model) until the user has
 * accepted the dialog in [com.openminis.app.ui.scheduled.ScheduledConditionEditScreen].
 */
object NotificationSemanticConsent {

    private const val PREFS = "scheduled_condition_consent"
    private const val KEY_CONFIRMED = "notification_semantic_confirmed"

    fun isConfirmed(context: Context): Boolean = runCatching {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_CONFIRMED, false)
    }.getOrDefault(false)

    fun setConfirmed(context: Context, confirmed: Boolean = true) {
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_CONFIRMED, confirmed)
                .apply()
        }
    }
}
