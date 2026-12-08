package com.openminis.app.pocketagent

import com.openminis.app.ui.chat.LocalActionConfirmation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import pocketagent.auth.PaymentLimits
import pocketagent.auth.PaymentMode
import pocketagent.auth.PaymentPreference

/** 任务发起时的支付方式卡片与任务级持久化（A 阶段）。 */
@RunWith(RobolectricTestRunner::class)
class PaymentPreferenceTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `card defaults to stopping at the payment page`() {
        val card: LocalActionConfirmation = PaymentPreferencePrompt.card("task-1")
        assertEquals("confirm_at_page", card.defaultChoiceId)
        assertEquals(listOf("confirm_at_page", "direct_pay"), card.choices.map { it.id })
        assertEquals("只到付款页（默认）", card.choices.first().title)
        assertTrue(card.summary.contains("只到付款页"))
        assertEquals("payment-preference:task-1", card.id)
        assertEquals("请选择这次任务的支付方式：", card.choicesHint)
        assertEquals(listOf(2_000L, 5_000L, 10_000L), card.amountOptionsCents)
        assertEquals(2_000L, card.defaultAmountCents)
        assertTrue(card.allowCustomAmount)
        assertFalse(card.choices.first().title.contains("直接支付"))
    }

    @Test
    fun `timeout cancel and unknown choices fall back to the page`() {
        listOf(null, "", "something_else", PaymentPreference.CHOICE_PAGE).forEach { choice ->
            val preference = PaymentPreferencePrompt.resolve(choice, "task-1")
            assertEquals("choice=$choice", PaymentMode.CONFIRM_AT_PAGE, preference.mode)
            assertEquals("task:task-1", preference.scope)
            assertEquals(PaymentLimits.DEFAULT_MAX_SINGLE_CENTS, preference.maxAmountCents)
        }
        val direct = PaymentPreferencePrompt.resolve(PaymentPreference.CHOICE_DIRECT, "task-1")
        assertEquals(PaymentMode.DIRECT_PAY, direct.mode)
        assertEquals("task:task-1", direct.scope)
    }

    @Test
    fun `the card carries the selected amount through the encoded choice`() {
        val encoded = com.openminis.app.ui.chat.ChoiceAmountCodec.encode(
            PaymentPreference.CHOICE_DIRECT,
            10_000L,
        )
        val preference = PaymentPreferencePrompt.resolve(encoded, "task-9")
        assertEquals(PaymentMode.DIRECT_PAY, preference.mode)
        assertEquals(10_000L, preference.maxAmountCents)
        assertEquals("task:task-9", preference.scope)

        val custom = com.openminis.app.ui.chat.ChoiceAmountCodec.encode(
            PaymentPreference.CHOICE_PAGE,
            3_500L,
        )
        val customPreference = PaymentPreferencePrompt.resolve(custom, "task-9")
        assertEquals(PaymentMode.CONFIRM_AT_PAGE, customPreference.mode)
        assertEquals(3_500L, customPreference.maxAmountCents)
    }

    @Test
    fun `store persists a task scoped choice and defaults missing rows to the page`() {
        val missing = PaymentPreferenceStore.get(context, "task-missing")
        assertEquals(PaymentMode.CONFIRM_AT_PAGE, missing.mode)
        assertEquals(PaymentLimits.DEFAULT_MAX_SINGLE_CENTS, missing.maxAmountCents)
        assertEquals("task:task-missing", missing.scope)

        PaymentPreferencePrompt.confirm(context, "task-1", PaymentPreference.CHOICE_DIRECT)
        val stored = PaymentPreferenceStore.get(context, "task-1")
        assertEquals(PaymentMode.DIRECT_PAY, stored.mode)
        assertEquals(PaymentLimits.DEFAULT_MAX_SINGLE_CENTS, stored.maxAmountCents)
        assertEquals("task:task-1", stored.scope)

        val encoded = com.openminis.app.ui.chat.ChoiceAmountCodec.encode(
            PaymentPreference.CHOICE_DIRECT,
            5_000L,
        )
        PaymentPreferencePrompt.confirm(context, "task-1", encoded)
        assertEquals(5_000L, PaymentPreferenceStore.get(context, "task-1").maxAmountCents)

        PaymentPreferencePrompt.confirm(context, "task-1", null)
        assertEquals(PaymentMode.CONFIRM_AT_PAGE, PaymentPreferenceStore.get(context, "task-1").mode)
    }
}
