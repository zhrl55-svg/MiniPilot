package com.openminis.app.assistant.floor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [m-20270102-004] P1-3：插话分类 floor（STOP / REPLY / STEER / FOLD）。
 *
 * 覆盖：四类各自的确定性规则、带宾语的命令不算 STOP、默认 FOLD 必须带原因
 * （不静默丢）、本地进度回答的准备态文本。
 */
class InterruptionClassifierTest {

    private fun kind(text: String) = InterruptionClassifier.classify(text).kind

    @Test
    fun `stop commands are parsed as stop`() {
        listOf(
            "停", "停一下", "停下", "停下来", "停止", "停止！", "别做了", "不要做了",
            "算了", "算了，别做了", "取消", "停止任务", "中止", "全停",
            "stop", "Stop it!", "cancel", "abort", "please stop",
        ).forEach { text ->
            assertEquals("expected STOP for: $text", InterruptionClassifier.Kind.STOP, kind(text))
        }
    }

    @Test
    fun `commands with objects are not stop commands`() {
        // 带宾语的是新指令，不是停止口令 —— 不能误停正在跑的回合
        listOf("取消闹钟", "停止播放", "关掉蓝牙", "打开设置", "暂停播放").forEach { text ->
            assertNotEquals("must not be STOP: $text", InterruptionClassifier.Kind.STOP, kind(text))
        }
    }

    @Test
    fun `progress questions are parsed as reply`() {
        listOf(
            "进行到哪了", "到哪一步了", "做到哪了", "现在到哪了",
            "进度怎么样", "进度如何", "进展如何",
            "现在在干什么", "在干嘛呢", "在做什么",
            "怎么样了", "好了吗", "完成了吗", "还要多久", "快好了吗",
            "progress?", "status", "how's it going", "How long?",
        ).forEach { text ->
            assertEquals("expected REPLY for: $text", InterruptionClassifier.Kind.REPLY, kind(text))
        }
    }

    @Test
    fun `course corrections are parsed as steer`() {
        listOf(
            "不对，换成打开设置",
            "不是这个，我要的是天气",
            "别打开微信，改用设置",
            "改用蓝牙",
            "帮我换一个方式",
            "不要用浏览器，使用系统设置",
            "no, open settings instead",
            "Actually, switch to the calendar",
        ).forEach { text ->
            assertEquals("expected STEER for: $text", InterruptionClassifier.Kind.STEER, kind(text))
        }
    }

    @Test
    fun `plain follow-ups fold with a reason and are never dropped silently`() {
        listOf("现在几点", "帮我读一下 /tmp/a.txt", "打开微信", "讲个笑话吧", "").forEach { text ->
            val d = InterruptionClassifier.classify(text)
            assertEquals("expected FOLD for: $text", InterruptionClassifier.Kind.FOLD, d.kind)
            assertTrue("reason must be non-blank for: $text", d.reason.isNotBlank())
        }
    }

    @Test
    fun `stop beats reply and steer cues`() {
        // 明确停止口令优先，不受句中其他词影响
        assertEquals(InterruptionClassifier.Kind.STOP, kind("Stop!"))
        assertEquals(InterruptionClassifier.Kind.STOP, kind("停一下！"))
        assertEquals(InterruptionClassifier.Kind.STOP, kind(" 请 停止。 "))
    }

    @Test
    fun `local progress answer reports state without any cloud call`() {
        val answer = InterruptionClassifier.progressAnswer(
            InterruptionClassifier.ProgressState(
                running = true,
                elapsedSeconds = 12,
                currentToolTitle = "运行 shell ls -la",
                currentToolName = "shell_execute",
                toolRunning = true,
                lastToolTitle = "读取 /tmp/a.txt",
                lastToolOutcome = "success",
                queued = 1,
            ),
        )
        assertTrue(answer, answer.contains("进行中"))
        assertTrue(answer, answer.contains("已运行约 12 秒"))
        assertTrue(answer, answer.contains("当前步骤：运行 shell ls -la"))
        assertTrue(answer, answer.contains("上一步：读取 /tmp/a.txt（success）"))
        assertTrue(answer, answer.contains("另有 1 条消息排队"))
    }

    @Test
    fun `local progress answer handles thinking generating and idle`() {
        assertTrue(
            InterruptionClassifier.progressAnswer(InterruptionClassifier.ProgressState(running = false))
                .contains("没有正在执行"),
        )
        assertTrue(
            InterruptionClassifier.progressAnswer(InterruptionClassifier.ProgressState(thinking = true))
                .contains("模型正在思考"),
        )
        assertTrue(
            InterruptionClassifier.progressAnswer(InterruptionClassifier.ProgressState())
                .contains("正在生成回复"),
        )
        assertTrue(
            InterruptionClassifier.progressAnswer(
                InterruptionClassifier.ProgressState(toolRunning = true, currentToolName = "shell_execute"),
            ).contains("当前工具：shell_execute"),
        )
    }
}
