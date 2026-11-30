package com.openminis.app.speech.wake

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-voice-ball-sleep-breath] 悬浮球：直径缩小，休眠时绿色圆圈本身也要呼吸。
 *
 * 用户反馈两点：圆圈直径偏大；休眠时只有麦克风图标在动，圆圈轮廓静止。
 * 呼吸曲线是纯数学（[sleepBreath]），可直接单测；环的模式与尺寸是
 * PulseRingView 私有的，按仓库惯例用源码守卫钉住。
 */
class VoiceBallBreathingTest {

    @Test
    fun `breath starts and ends at zero and peaks mid-cycle`() {
        assertEquals(0f, sleepBreath(0f), 1e-6f)
        assertEquals(1f, sleepBreath(0.5f), 1e-6f)
        assertEquals(0f, sleepBreath(1f), 1e-6f)
    }

    @Test
    fun `breath is slow and monotonic per half cycle`() {
        var prev = -1f
        for (i in 0..10) {
            val v = sleepBreath(i / 20f)
            assertTrue("0→1 半周期应单调递增", v >= prev)
            prev = v
        }
    }

    private val src = ProductionSources.read("speech/wake/VoiceStatusOverlay.kt")

    @Test
    fun `sleeping hoop breathes instead of sitting still`() {
        val sleepBranch = src.substringAfter("VoiceBallState.SLEEP -> {").substringBefore("VoiceBallState.LISTEN ->")
        assertTrue("休眠必须走会呼吸的环模式", sleepBranch.contains("RingMode.SLEEP"))
        assertTrue("呼吸幅度与图标共用一条曲线", sleepBranch.contains("sleepBreath(f)"))
        val ringSleep = src.substringAfter("RingMode.SLEEP -> {").substringBefore("RingMode.PULSE ->")
        assertTrue("环的透明度随呼吸变化", ringSleep.contains("paint.alpha"))
        assertTrue("环的半径随呼吸变化", ringSleep.contains("canvas.drawCircle"))
        assertTrue("不得出现 LISTEN 那样的外扩回波", !ringSleep.contains("base + "))
    }

    @Test
    fun `sleep has no rainbow and listening keeps its own look`() {
        val ringSleep = src.substringAfter("RingMode.SLEEP -> {").substringBefore("RingMode.PULSE ->")
        assertTrue(!ringSleep.contains("SweepGradient"))
        val listen = src.substringAfter("VoiceBallState.LISTEN -> {").substringBefore("VoiceBallState.THINK ->")
        assertTrue(listen.contains("RingMode.PULSE"))
    }

    @Test
    fun `ball geometry shrank and stays proportional`() {
        assertTrue("直径应小于改动前的 40dp", Regex("""const val BALL_SIZE_DP = (\d+)""")
            .find(src)!!.groupValues[1].toInt() < 40)
        val icon = Regex("""const val ICON_SIZE_DP = (\d+)""").find(src)!!.groupValues[1].toInt()
        val ball = Regex("""const val BALL_SIZE_DP = (\d+)""").find(src)!!.groupValues[1].toInt()
        assertTrue("图标不得大于球径的 80%", icon <= ball * 0.8)
    }
}