package com.openminis.app.pocketagent

import android.content.Context
import com.openminis.app.ui.chat.LocalActionApprovalCenter
import com.openminis.app.ui.chat.LocalActionChoice
import com.openminis.app.ui.chat.LocalActionConfirmation
import pocketagent.auth.PaymentPreference

/**
 * “任务发起时询问一次支付方式”的卡片。
 *
 * 复用既有的本地审批出口 [LocalActionApprovalCenter] / 多选确认对话框，
 * 不新造第二套审批机制。卡片固定两个选项：
 *  1. 只到付款页（默认选中，执行到付款页停下由用户确认后支付）；
 *  2. 允许直接支付（必须用户主动选中；且四条件成立才会真的自动支付）。
 *
 * 选择结果写入 [PaymentPreferenceStore]，scope=`task:<id>`；执行过程中
 * 只读取该策略，不再逐次打断。
 */
object PaymentPreferencePrompt {

    const val CARD_CAPABILITY = "payment_preference"

    fun card(taskId: String): LocalActionConfirmation = LocalActionConfirmation(
        id = "payment-preference:${taskId.ifBlank { "task" }}",
        title = "支付方式",
        summary = "这次任务怎么支付？默认只到付款页，由你确认后支付。",
        detail = "单笔上限默认 ¥20，可选 ¥50 / ¥100 / 自定义。选「允许直接支付」还需支付渠道开启免密、限额不低于本单，且金额可读，缺一项就停在付款页。",
        capability = CARD_CAPABILITY,
        action = "choose",
        destructive = false,
        choices = listOf(
            LocalActionChoice(
                id = PaymentPreference.CHOICE_PAGE,
                title = "只到付款页（默认）",
                subtitle = "执行到付款页停下，由你亲自确认后支付",
            ),
            LocalActionChoice(
                id = PaymentPreference.CHOICE_DIRECT,
                title = "允许直接支付",
                subtitle = "仅当渠道免密可用、金额不超过所选上限且可读时自动支付",
            ),
        ),
        defaultChoiceId = PaymentPreference.CHOICE_PAGE,
        choicesHint = "请选择这次任务的支付方式：",
        amountOptionsCents = pocketagent.auth.PaymentLimits.PRESET_CENTS,
        defaultAmountCents = pocketagent.auth.PaymentLimits.DEFAULT_MAX_SINGLE_CENTS,
        allowCustomAmount = true,
        timeoutSeconds = 30,
    )

    /**
     * 确认回传的 choiceId 可能带 `#cents=<分>`（见 [ChoiceAmountCodec]）。
     * 未知/超时/取消一律回落到默认“只到付款页 + ¥20”。
     */
    fun resolve(choiceId: String?, taskId: String): PaymentPreference {
        val (modeChoice, cents) = com.openminis.app.ui.chat.ChoiceAmountCodec.decode(choiceId)
        return PaymentPreference.fromChoice(modeChoice, taskId, cents)
    }

    fun confirm(context: Context, taskId: String, choiceId: String?): PaymentPreference =
        PaymentPreferenceStore.save(context, resolve(choiceId, taskId))

    /**
     * 弹出卡片并注册到进程级审批出口；按钮与超时都走同一条确认路径。
     * 返回展示用卡片，便于调用方记录任务发起时的选择。
     */
    fun ask(context: Context, sessionId: String, taskId: String): LocalActionConfirmation {
        val appContext = context.applicationContext
        val card = card(taskId)
        LocalActionApprovalCenter.register(
            LocalActionApprovalCenter.Pending(
                sessionId = sessionId,
                action = card,
                confirm = { choiceId ->
                    confirm(appContext, taskId, choiceId)
                    LocalActionApprovalCenter.clear(card.id)
                },
                cancel = {
                    // 取消也写入默认策略，保证执行时一定能读到 scope=task:<id>。
                    confirm(appContext, taskId, null)
                    LocalActionApprovalCenter.clear(card.id)
                },
            ),
        )
        return card
    }
}
