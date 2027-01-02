package com.openminis.app.ui.chat.voice

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import com.openminis.app.R
import com.openminis.app.assistant.execution.LocalActionSpeech
import com.openminis.app.assistant.execution.VoiceConfirmationDecision
import com.openminis.app.i18n.LocaleWrap
import com.openminis.app.logging.AppLogger
import com.openminis.app.speech.RecognitionState
import com.openminis.app.speech.ReadAloudPlayer
import com.openminis.app.speech.SpeechRecognitionManager
import com.openminis.app.speech.TextToSpeechManager
import com.openminis.app.speech.VoiceOutputState
import com.openminis.app.speech.wake.WakeWordService
import com.openminis.app.ui.chat.LocalActionConfirmation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 语音确认当前处于哪一步。卡片据此显示「正在聆听 / 正在播报」，
 * 否则麦克风悄悄打开，用户根本不知道可以说话。
 */
enum class VoiceConfirmPhase { IDLE, LISTENING, SPEAKING }

/**
 * 本地写操作的语音确认。
 *
 * 确认卡负责「看得见」，这里负责「说得通」：
 *  1. 卡片一出现立刻用 TTS 播报要确认的动作（语音场景不用先看屏幕）；
 *  2. 播报结束后自动开麦，用户直接说「确认/取消」，不需要唤醒词；
 *     输入框的流光和卡片上的脉冲提示表示正在聆听；
 *  3. 肯定 → [onDecision] true（ViewModel 执行并收起卡片）；
 *     否定 → false（取消）；没听清 → 再问一次，仍不明白就把卡片留给手指。
 *
 * 多候选（同名日程）用序号回答：「第一个」「第二个」「选 2」，也可以直接
 * 说候选标题；说「取消」放弃。没听懂再问一次，仍不明白就把卡片留给手指。
 *
 * 任何一步失败（TTS 未就绪、识别器不可用、没有麦克风权限）都静默退回确认卡，
 * 这条语音链路是可选的辅助，不是执行的前置条件。
 */
class LocalActionVoiceConfirmer(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null

    private val _phase = MutableStateFlow(VoiceConfirmPhase.IDLE)
    /** 供确认卡显示状态；IDLE 表示语音确认没有在跑（或已失败退回卡片）。 */
    val phase: StateFlow<VoiceConfirmPhase> = _phase.asStateFlow()

    /** 只在识别器确实由本类打开时，停止时才去取消，避免误停用户的语音面板。 */
    private var capturing = false

    private val tts by lazy {
        TextToSpeechManager().also { it.init(appContext) }
    }

    /**
     * [T-confirm-listening-cue] “The microphone is open NOW” cue.
     *
     * The prompt already ends with “请说确认或取消”, so users answer
     * immediately — during the prompt tail / echo guard, while the mic is
     * still closed. The first answer is then lost and people repeat, which
     * the recogniser merges into “确认确认”. A short tone right before the
     * mic opens gives an unambiguous turn-taking signal (and survives the
     * screen being off / the card not being looked at).
     *
     * Talked prompts cannot do this job: the recogniser would transcribe
     * the cue itself. A non-speech tone is ignored by the ASR.
     */
    private var tone: ToneGenerator? = null

    private fun cueListening() {
        runCatching {
            val generator = tone ?: ToneGenerator(AudioManager.STREAM_MUSIC, CUE_VOLUME)
                .also { tone = it }
            generator.startTone(ToneGenerator.TONE_PROP_BEEP, CUE_MS)
        }
    }

    /**
     * 开始一次语音确认。回调在主线程触发；[onDecision] 为 true 表示用户确认，
     * [onChoice] 带回多候选时选中的候选 id（单候选不会调用）。
     */
    fun start(
        action: LocalActionConfirmation,
        onDecision: (Boolean) -> Unit,
        onChoice: (String) -> Unit = {},
    ) {
        stop()
        // 先按“正在播报”点亮：run() 会立刻开始 TTS，避免先闪一下“正在聆听”。
        _phase.value = VoiceConfirmPhase.SPEAKING
        com.openminis.app.llm.mnn.AssistantFastPath.trace(
            appContext,
            "voice: start ${action.capability}/${action.action} choices=${action.choices.size}",
        )
        job = scope.launch {
            try {
                com.openminis.app.llm.mnn.AssistantFastPath.trace(appContext, "voice: run")
                run(action, onDecision, onChoice)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                com.openminis.app.llm.mnn.AssistantFastPath.trace(
                    appContext,
                    "voice: failed ${t.javaClass.simpleName}: ${t.message}",
                )
                AppLogger.warning(
                    TAG,
                    "voice confirmation failed: ${t.javaClass.simpleName}: ${t.message}",
                )
            } finally {
                capturing = false
                _phase.value = VoiceConfirmPhase.IDLE
                runCatching { tts.stop() }
            }
        }
    }

    /** 用户改用手势、或确认卡已关闭：立刻停止播报与识别。 */
    fun stop() {
        job?.cancel()
        job = null
        _phase.value = VoiceConfirmPhase.IDLE
        if (capturing) {
            capturing = false
            runCatching { SpeechRecognitionManager.cancelRecording() }
        }
        runCatching { tts.stop() }
        stopAnnouncement()
    }

    /** ViewModel 销毁时调用。 */
    fun release() {
        stop()
        scope.cancel()
        runCatching { tts.shutdown() }
        runCatching { tone?.release() }
        tone = null
        announcementPlayer?.let {
            VoiceOutputState.unregisterPlayer(it)
            runCatching { it.shutdown() }
        }
        announcementPlayer = null
    }

    /**
     * 执行完成后简短播报结果（语音场景闭环）。
     * 不阻塞调用方；TTS 不可用时静默跳过。
     */
    fun announceCompletion(
        capability: String,
        action: String,
        fallbackLabel: String,
        args: org.json.JSONObject,
        success: Boolean,
        output: String,
        // [T-alarm-truthful-result] 第三种结局：交给系统了，但要用户自己
        // 去系统时钟里点确认。
        needsUserConfirmation: Boolean = false,
    ) {
        val chinese = LocaleWrap.wrap(appContext).resources.configuration.locales[0]
            .language.startsWith("zh")
        announce(
            LocalActionSpeech.completion(
                capability = capability,
                action = action,
                chinese = chinese,
                fallbackLabel = fallbackLabel,
                args = args,
                success = success,
                output = output,
                needsUserConfirmation = needsUserConfirmation,
            ),
        )
    }

    fun announceCancelled() {
        val chinese = LocaleWrap.wrap(appContext).resources.configuration.locales[0]
            .language.startsWith("zh")
        announce(if (chinese) "已取消" else "Cancelled")
    }

    /**
     * Speak a short read-only result summary (news headlines, index quotes).
     * No microphone is opened: this is a one-way readout after the turn
     * already ran.
     */
    fun announceSummary(text: String, onFinished: () -> Unit = {}) {
        if (text.isBlank()) {
            runCatching { onFinished() }
            return
        }
        announce(text, onFinished)
    }

    /**
     * [T-local-tts-capsule] Announcement channel for result readouts.
     *
     * WHY a [ReadAloudPlayer] instead of the confirmation [tts]: the composer
     * speaker button and the floating capsule both render [VoiceOutputState],
     * so routing an announcement through the same player as a cloud reply
     * gives it the same speaking animation, the same manual stop (capsule or
     * speaker button), and the same wake stop-phrase barge-in. The player is
     * placed on the registry stack only while it has something to say —
     * registering it for the session would make it the capsule's permanent
     * owner and steal the controls from the reply channel.
     */
    private var announcementPlayer: ReadAloudPlayer? = null

    private val player: ReadAloudPlayer
        get() = announcementPlayer ?: ReadAloudPlayer(appContext).also {
            // Construction registers the player; leave it off the stack until
            // an announcement actually starts.
            VoiceOutputState.unregisterPlayer(it)
            announcementPlayer = it
        }

    /**
     * Guards the per-announcement register/unregister pair: a cancelled job's
     * finally runs after the job that replaced it may already own the player.
     */
    private var announceGeneration = 0

    private var announceJob: Job? = null

    private fun announce(text: String, onFinished: () -> Unit = {}) {
        if (text.isBlank()) {
            runCatching { onFinished() }
            return
        }
        val generation = ++announceGeneration
        announceJob?.cancel()
        announceJob = scope.launch {
            try {
                try {
                    // 稍等一拍：唤醒确认的短应答可能还在播，避免两个 TTS 实例抢话。
                    delay(ANNOUNCE_DELAY_MS)
                    AppLogger.info(TAG, "announce: $text")
                    com.openminis.app.llm.mnn.AssistantFastPath.trace(appContext, "voice: announce $text")
                    val reader = player
                    VoiceOutputState.registerPlayer(reader)
                    try {
                        reader.speakLocal(text)
                        if (reader.isSpeaking.value) {
                            // Wait for the queue to drain. The cap scales with
                            // the text: a fixed 60 s used to cut the morning
                            // brief off at ~59 s (20 sentences x ~8.4 s on the
                            // provider path needs ~170 s). Stopping on timeout
                            // still resets the capsule state, so a wedged
                            // engine cannot leave the speaker UI stuck.
                            val finished = withTimeoutOrNull(announceTimeoutMs(text)) {
                                reader.isSpeaking.first { !it }
                            } != null
                            if (!finished) reader.stop()
                        }
                    } finally {
                        // Only the latest announcement may hand the capsule back;
                        // a stale finally must not unregister the player while
                        // its replacement is still speaking.
                        if (generation == announceGeneration) {
                            VoiceOutputState.unregisterPlayer(reader)
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    AppLogger.warning(TAG, "announce failed: ${t.javaClass.simpleName}: ${t.message}")
                }
            } finally {
                // 播完、超时停止、或手动/新指令打断都回调（非挂起安全）。
                // 重复/过期 token 由 GoodNightRoutine 幂等去重。
                runCatching { onFinished() }
            }
        }
    }

    /** 中止正在播放的结果播报（新一轮确认/释放时调用）。 */
    private fun stopAnnouncement() {
        announceJob?.cancel()
        announceJob = null
        announceGeneration++
        announcementPlayer?.let {
            runCatching { it.stop() }
            VoiceOutputState.unregisterPlayer(it)
        }
    }

    private suspend fun run(
        action: LocalActionConfirmation,
        onDecision: (Boolean) -> Unit,
        onChoice: (String) -> Unit,
    ) {
        val resources = LocaleWrap.wrap(appContext).resources
        val chinese = resources.configuration.locales[0].language.startsWith("zh")
        if (action.choices.isNotEmpty()) {
            runChoices(action, chinese, resources, onDecision, onChoice)
            return
        }

        val subject = LocalActionSpeech.subject(
            capability = action.capability,
            action = action.action,
            chinese = chinese,
            fallbackLabel = action.title,
        )
        // 只念动作名，不念参数：卡片上已经写清楚了，短提示能更快进入第二段
        // 聆听，也减少 TTS 尾音被识别成回答的机会。
        val prompt = resources.getString(R.string.assistant_voice_confirm_prompt, subject)

        // 卡片一出现就播报：这条链路大部分是语音场景，用户可能没看屏幕。
        // 播报完再开麦（尾音会污染识别），卡片上的动态提示负责说明正在听。
        AppLogger.info(TAG, "voice confirmation: speaking prompt immediately")
        _phase.value = VoiceConfirmPhase.SPEAKING
        val spoke = speak(prompt)
        if (!spoke) {
            // TTS 不可用：至少把麦克风打开，用户仍可以说「确认/取消」，
            // 输入框的动态光效会提示正在聆听。
            AppLogger.info(TAG, "voice confirmation: prompt not spoken; listening anyway")
            _phase.value = VoiceConfirmPhase.LISTENING
            if (!handle(listenOnce(LISTEN_WINDOW_MS), onDecision, action.destructive)) {
                AppLogger.info(TAG, "voice confirmation: no usable answer, leaving the card open")
            }
            return
        }
        // 让扬声器的尾音散掉再开麦，否则识别器会把刚播报的「确认」当成回答。
        // 700ms 足够覆盖尾音衰减；更长只会把用户的第一句回答挡在麦克风外。
        delay(ECHO_GUARD_MS)
        _phase.value = VoiceConfirmPhase.LISTENING
        if (handle(listenOnce(LISTEN_WINDOW_MS), onDecision, action.destructive)) return

        // 第一遍没听清：再问一次。仍然不明白就把卡片留给手指。
        AppLogger.info(TAG, "voice confirmation: retry prompt")
        _phase.value = VoiceConfirmPhase.SPEAKING
        if (speak(resources.getString(R.string.assistant_voice_confirm_retry))) {
            delay(ECHO_GUARD_MS)
            _phase.value = VoiceConfirmPhase.LISTENING
            if (!handle(listenOnce(LISTEN_WINDOW_MS), onDecision, action.destructive)) {
                AppLogger.info(TAG, "voice confirmation: no usable answer, leaving the card open")
            }
        }
    }

    /**
     * 多候选：念序号 + 名字，听「第几个 / 取消 / 标题」。
     *
     * 和确认流程一样先播报再开麦，没听懂再问一次；两次都空就把卡片留给手。
     */
    private suspend fun runChoices(
        action: LocalActionConfirmation,
        chinese: Boolean,
        resources: android.content.res.Resources,
        onDecision: (Boolean) -> Unit,
        onChoice: (String) -> Unit,
    ) {
        val titles = action.choices.map { it.title }
        val prompt = LocalActionSpeech.choicePrompt(titles, chinese)
        _phase.value = VoiceConfirmPhase.SPEAKING
        val spoke = speak(prompt)
        if (!spoke) {
            _phase.value = VoiceConfirmPhase.LISTENING
            if (!handleChoice(listenOnce(LISTEN_WINDOW_MS), action, onDecision, onChoice)) {
                AppLogger.info(TAG, "voice choice: no usable answer, leaving the card open")
            }
            return
        }
        delay(ECHO_GUARD_MS)
        _phase.value = VoiceConfirmPhase.LISTENING
        if (handleChoice(listenOnce(LISTEN_WINDOW_MS), action, onDecision, onChoice)) return

        AppLogger.info(TAG, "voice choice: retry prompt")
        _phase.value = VoiceConfirmPhase.SPEAKING
        if (speak(resources.getString(R.string.assistant_voice_confirm_retry))) {
            delay(ECHO_GUARD_MS)
            _phase.value = VoiceConfirmPhase.LISTENING
            if (!handleChoice(listenOnce(LISTEN_WINDOW_MS), action, onDecision, onChoice)) {
                AppLogger.info(TAG, "voice choice: no usable answer, leaving the card open")
            }
        }
    }

    /** @return true 表示已经选好候选或取消。 */
    private fun handleChoice(
        heard: String?,
        action: LocalActionConfirmation,
        onDecision: (Boolean) -> Unit,
        onChoice: (String) -> Unit,
    ): Boolean {
        com.openminis.app.llm.mnn.AssistantFastPath.trace(
            appContext,
            "voice: heard ${heard?.take(40) ?: "null"} strict=${action.destructive}",
        )
        if (heard.isNullOrBlank()) return false
        val strict = action.destructive
        val decision = if (strict) {
            LocalActionSpeech.decisionStrict(heard)
        } else {
            LocalActionSpeech.decision(heard)
        }
        if (decision == VoiceConfirmationDecision.CANCEL) {
            AppLogger.info(TAG, "voice choice: cancel 「${heard.take(40)}」")
            onDecision(false)
            return true
        }
        val index = LocalActionSpeech.choice(heard, action.choices.map { it.title })
        if (index != null) {
            val choice = action.choices[index]
            AppLogger.info(TAG, "voice choice: #${index + 1} ${choice.title}")
            onChoice(choice.id)
            return true
        }
        // 「确认」没带序号：只有唯一候选时无歧义。
        if (action.choices.size == 1 && decision == VoiceConfirmationDecision.CONFIRM) {
            onChoice(action.choices.first().id)
            return true
        }
        AppLogger.info(TAG, "voice choice: unclear 「${heard.take(40)}」")
        return false
    }

    /** @return true 表示已经做出确认/取消决定。 */
    private fun handle(
        heard: String?,
        onDecision: (Boolean) -> Unit,
        strict: Boolean = false,
    ): Boolean {
        com.openminis.app.llm.mnn.AssistantFastPath.trace(
            appContext,
            "voice: heard ${heard?.take(40) ?: "null"} strict=$strict",
        )
        if (heard.isNullOrBlank()) return false
        val decision = if (strict) {
            LocalActionSpeech.decisionStrict(heard)
        } else {
            LocalActionSpeech.decision(heard)
        }
        return when (decision) {
            VoiceConfirmationDecision.CONFIRM -> {
                AppLogger.info(TAG, "voice confirmation: confirm 「${heard.take(40)}」")
                onDecision(true)
                true
            }
            VoiceConfirmationDecision.CANCEL -> {
                AppLogger.info(TAG, "voice confirmation: cancel 「${heard.take(40)}」")
                onDecision(false)
                true
            }
            VoiceConfirmationDecision.UNCLEAR -> {
                AppLogger.info(TAG, "voice confirmation: unclear 「${heard.take(40)}」")
                false
            }
        }
    }

    private suspend fun speak(text: String): Boolean {
        if (text.isBlank()) return false
        val ready = tts.awaitReady()
        com.openminis.app.llm.mnn.AssistantFastPath.trace(appContext, "voice: tts-ready=$ready")
        AppLogger.info(TAG, "voice confirmation: tts ready=$ready")
        if (!ready) return false
        tts.speak(text)
        if (!tts.isSpeaking.value) {
            com.openminis.app.llm.mnn.AssistantFastPath.trace(
                appContext,
                "voice: tts-did-not-start len=${text.length}",
            )
            AppLogger.info(TAG, "voice confirmation: tts did not start (len=${text.length})")
            return false
        }
        val finished = withTimeoutOrNull(TTS_TIMEOUT_MS) {
            while (tts.isSpeaking.value && isActive) delay(80)
            true
        } == true
        if (!finished) tts.stop()
        return finished
    }

    /**
     * 听一句回答。系统识别器会自己断句；端侧 SenseVoice 只在 stop() 时
     * 才转写，所以等满窗口后主动收一次。
     */
    private suspend fun listenOnce(windowMs: Long): String? {
        com.openminis.app.llm.mnn.AssistantFastPath.trace(
            appContext,
            "voice: listen state=${SpeechRecognitionManager.state.value} " +
                "available=${SpeechRecognitionManager.isAvailable.value} window=$windowMs",
        )
        if (!SpeechRecognitionManager.isAvailable.value) return null
        if (SpeechRecognitionManager.state.value != RecognitionState.IDLE) return null

        val result = CompletableDeferred<Pair<Boolean, String?>>()
        capturing = true
        // 唤醒服务一直握着 AudioRecord；先确定性地让它松手，否则卡片一出现
        // 就开麦会和它抢麦克风（和 HoldToTalkController 的做法一致）。
        // stopEngine 会 join 采集线程，放到 IO 上，避免卡主线程。
        withContext(Dispatchers.IO) { WakeWordService.pauseForInAppCapture() }
        // Cue only after the wake engine has released the microphone: that
        // hand-off can take ~1s, and a cue played before it would still leave
        // the user's answer outside the recording.
        cueListening()
        try {
            SpeechRecognitionManager.startRecording(
                onPartialOrFinal = { text, isFinal ->
                    if (isFinal) result.complete(true to text)
                },
                onError = { error, message ->
                    AppLogger.info(TAG, "voice confirmation ASR error: $error ${message.orEmpty()}")
                    result.complete(false to null)
                },
            )
            if (result.isCompleted) return result.await().second
            if (SpeechRecognitionManager.state.value == RecognitionState.IDLE) {
                // startRecording 拒绝了本次请求（没有引擎 / 正在被占用）。
                return null
            }

            withTimeoutOrNull(windowMs) { result.await() }?.let {
                return it.second
            }

            // 本地引擎需要显式 stop 才会出最终文本。stop() 会 join 采集线程，
            // 放到 IO 上做，避免在流式回复时卡主线程（实测 146ms）。
            withContext(Dispatchers.IO) { SpeechRecognitionManager.stopRecording() }
            val finalized = withTimeoutOrNull(TRANSCRIBE_WINDOW_MS) { result.await() }
            if (finalized == null) {
                runCatching { SpeechRecognitionManager.cancelRecording() }
                return null
            }
            return finalized.second
        } finally {
            capturing = false
            WakeWordService.resumeAfterInAppCapture()
        }
    }

    companion object {
        private const val TAG = "VoiceConfirm"

        /** 播报上限：确认提示最多二十来秒，失控时也要把麦克风还回去。 */
        private const val TTS_TIMEOUT_MS = 20_000L

        /**
         * 结果播报的最短等待上限：短回复沿用原来的 60s。
         *
         * 旧实现固定 60s，晨报约 20 句、provider TTS 实测 ~8.4s/句（合成+播放），
         * 念完要 170s 以上，于是每天在 60s 处被 `reader.stop()` 掐断
         * （日志 `abandon (released)`），只念出前三分之一。现在上限随字数增长。
         */
        private const val ANNOUNCE_MIN_TIMEOUT_MS = 60_000L
        private const val ANNOUNCE_TIMEOUT_BASE_MS = 10_000L

        /** 每字预算，与 ReadAloudPlayer.speakViaSystem 的单句预算（600ms/字）同量级。 */
        private const val ANNOUNCE_TIMEOUT_PER_CHAR_MS = 600L

        /** 失控引擎的回收上限：15 分钟。 */
        private const val ANNOUNCE_TIMEOUT_MAX_MS = 15 * 60_000L

        /**
         * 播报等待上限：10s + 600ms/字，夹在 [60s, 15min]。
         * 930 字的晨报约 9.5 分钟上限（实际约 3 分钟），短播报仍是 60s。
         */
        internal fun announceTimeoutMs(text: String): Long =
            (ANNOUNCE_TIMEOUT_BASE_MS + text.length * ANNOUNCE_TIMEOUT_PER_CHAR_MS)
                .coerceIn(ANNOUNCE_MIN_TIMEOUT_MS, ANNOUNCE_TIMEOUT_MAX_MS)

        /** 播报提示后的聆听窗口：一句话足够；超时后主动 stop 转写。 */
        // 3.5s, not 5s: the on-device engine only emits its final after
        // stopRecording, so this window is dead listening time the user
        // spends waiting — and repeating the answer. The cue tells them when
        // the mic opens; a miss falls through to the retry prompt anyway.
        private const val LISTEN_WINDOW_MS = 3_500L

        /** stop 之后等待端侧模型出字的时间。 */
        private const val TRANSCRIBE_WINDOW_MS = 8_000L

        /** 播报结束到开麦之间的静默，避开扬声器尾音。 */
        // 1.5s was longer than the physical speaker tail needed; it also
        // swallowed a quick “确认” spoken right after the prompt.
        private const val ECHO_GUARD_MS = 700L

        /** 开麦提示音：短、非语音，识别器不会把它当成回答。 */
        private const val CUE_MS = 120
        private const val CUE_VOLUME = 55

        /** 执行完成播报前的缓冲：让唤醒确认的短应答先说完。 */
        private const val ANNOUNCE_DELAY_MS = 1_200L
    }
}
