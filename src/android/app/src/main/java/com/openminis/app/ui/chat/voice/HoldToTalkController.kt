package com.openminis.app.ui.chat.voice

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.openminis.app.logging.AppLogger
import com.openminis.app.speech.RecognitionState
import com.openminis.app.speech.SpeechRecognitionManager
import com.openminis.app.speech.wake.WakeAudioCapture
import com.openminis.app.speech.wake.WakeEnergyVad
import com.openminis.app.speech.wake.WakeVoiceprintGate
import com.openminis.app.speech.wake.WakeWordService
import com.openminis.app.speech.wake.WakeWordSettings
import com.openminis.app.speech.wake.WavEncoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Press-and-hold dictation for the chat composer.
 *
 * The gesture: press the input field and hold → the composer starts
 * listening (the border lights up) → let go → the recognised text is sent.
 *
 * The microphone is opened by this class and by nobody else: the wake
 * service is told to release it synchronously before the recorder starts and
 * resumes standby when the hold ends, because a device can only hold one
 * AudioRecord.
 *
 * Hold-to-talk is a **user-initiated** path: the owner deliberately held the
 * button and is speaking, so there is no false wake to defend against. The
 * voiceprint gate is therefore advisory here — it is scored and logged for
 * diagnostics but it must NEVER drop a sentence (the old hard reject silently
 * lost short sentences, whose scores 0.19–0.40 straddle the 0.30 threshold
 * with no discrimination). The anti-false-wake protection lives in the
 * background wake chain (WakeWordService) and is untouched.
 *
 * The user-configured voice-sleep window (3–30 s, default 8 s, shared with
 * background wake listening) without any speech still puts the controller
 * back to sleep — a hold that nobody used must not leave the microphone open
 * forever.
 */
class HoldToTalkController(private val context: Context) {

    enum class State {
        /** Not listening. */
        IDLE,

        /** The microphone is open and a sentence is being recorded. */
        LISTENING,

        /** A sentence is being transcribed. */
        TRANSCRIBING,

        /** The voice-sleep window passed without any sentence — back to sleep. */
        SLEEPING,
    }

    var state by mutableStateOf(State.IDLE)
        private set

    /** The text of the last accepted sentence. */
    var transcript by mutableStateOf("")
        private set

    /**
     * [T-android-voice-live-preview] 实时预览文本。
     *
     * 按住说话期间，每 [PREVIEW_INTERVAL_MS] 对最近几秒的音频做一次端侧
     * 识别，把最新结果交给界面显示。**只做展示**：不参与提交、不做声纹
     * 校验、不改变 [onSegment] 的切句与正式转写结果。松手后保留到最后一次
     * 提交完成，避免文字突然消失。
     */
    var previewText by mutableStateOf("")
        private set

    /** Called with the final text once the finger has been released. */
    var onSend: ((String) -> Unit)? = null

    /** Called when the listening window expired without any sentence. */
    var onSleep: (() -> Unit)? = null

    /**
     * Called when a hold heard speech but produced no deliverable text
     * (recognition failed / was too short). The host must surface this
     * visibly — a silent drop is exactly the bug this controller must not
     * have. Only fired when speech was actually heard, never on a no-speech
     * sleep.
     */
    var onNotice: ((String) -> Unit)? = null

    /**
     * Asks the host for the microphone permission.
     *
     * The host owns the permission flow (it has the Activity and the
     * settings gate); the controller only needs the answer.
     */
    var requestPermission: (suspend () -> Boolean)? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var capture: WakeAudioCapture? = null
    private var vad: WakeEnergyVad? = null
    private var watchdog: Job? = null

    /** [T-android-voice-live-preview] Drives [previewText]. */
    private var previewJob: Job? = null
    private val gate by lazy { WakeVoiceprintGate(context) }

    /** Serialises segment handling; the VAD can cut a second sentence while
     *  the previous one is still being transcribed. */
    private val segmentLock = Mutex()

    /** Identifies one hold, so work from an abandoned hold cannot deliver. */
    private var session = 0

    /** Segments handed to [onSegment] that have not finished yet. */
    private var pendingSegments = 0

    /** When the current hold opened the microphone. */
    private var startedAt = 0L

    /** When the last sentence passed the voiceprint. */
    private var lastAcceptedAt = 0L

    /** True once the VAD cut at least one sentence this hold (speech was heard). */
    private var heardSpeech = false

    /** True once the finger was lifted. */
    private var released = false

    /** True while a transcription is in flight. */
    private var transcribing = false

    /** True while the wake service is holding the microphone back for us. */
    private var wakePaused = false

    /**
     * [T-music-pause-on-voice] True while this hold parked the music player.
     *
     * The raw capture below bypasses [SpeechRecognitionManager], which is
     * where the music normally gets suspended, so the pair has to be driven
     * here. Kept symmetric with the wake hand-off: pause after the wake
     * service yields the microphone (its own conversation may resume music
     * while aborting), resume as soon as the capture closes.
     */
    private var playbackSuspended = false

    /** Set when the finger was lifted before the microphone was open. */
    private var stopRequested = false

    /** Open the microphone and start the listening window. */
    suspend fun start() {
        if (state == State.LISTENING || state == State.TRANSCRIBING) return
        stopRequested = false
        watchdog?.cancel()
        watchdog = null
        val currentSession = ++session
        // The app's own voice panel may still own the microphone.
        if (SpeechRecognitionManager.state.value != RecognitionState.IDLE) {
            SpeechRecognitionManager.cancelRecording()
        }
        val granted = requestPermission?.invoke() ?: true
        if (!granted) {
            AppLogger.info(TAG, "没有麦克风权限，放弃")
            state = State.IDLE
            return
        }
        if (currentSession != session) return
        // The finger can be lifted while the permission dialog is on screen.
        if (stopRequested) {
            AppLogger.info(TAG, "手指已经松开，不再开始录音")
            state = State.IDLE
            return
        }
        state = State.LISTENING
        transcript = ""
        previewText = ""
        released = false
        transcribing = false
        pendingSegments = 0
        heardSpeech = false
        startedAt = SystemClock.elapsedRealtime()
        lastAcceptedAt = startedAt

        val detector = WakeEnergyVad(
            onSpeechStart = { AppLogger.info(TAG, "开口") },
            onSegment = { pcm ->
                AppLogger.info(TAG, "切句 ${pcm.size * 1000 / WakeAudioCapture.SAMPLE_RATE}ms")
                heardSpeech = true
                pendingSegments++
                scope.launch {
                    try {
                        onSegment(pcm, currentSession)
                    } finally {
                        if (currentSession == session) {
                            pendingSegments = (pendingSegments - 1).coerceAtLeast(0)
                            settle()
                        }
                    }
                }
            },
            // [T-voice-request-silence] A long dictation must not be cut by
            // the clock. People pause inside sentences; the old 600 ms
            // silence window split every natural pause into a segment (each
            // re-checked against the voiceprint, so a rejected segment
            // silently lost a chunk), and the 15 s cap chopped continuous
            // speech in half. End a segment after 1 s of quiet — the owner
            // asked for the same 1 s rule as the wake request — and keep the
            // 60 s cap as a safety valve, not as endpointing.
            minSilenceMs = { HOLD_SILENCE_MS },
            maxSegmentMs = { HOLD_MAX_SEGMENT_MS },
        )
        vad = detector
        val recorder = WakeAudioCapture(
            onFrame = { frame, len -> detector.feed(frame, len) },
            onError = { message -> AppLogger.info(TAG, "录音中断：$message") },
        )
        capture = recorder
        // The wake service holds the only other AudioRecord. Pause it before
        // this one starts — SpeechRecognitionManager stays IDLE while the raw
        // capture is open, so the service cannot infer the hand-off itself.
        WakeWordService.pauseForInAppCapture()
        wakePaused = true
        // After the wake hand-off (aborting its conversation can resume
        // music): park the song for our own microphone window.
        suspendPlaybackForCapture()
        if (!withContext(Dispatchers.IO) { recorder.start() }) {
            // The background wake service hands the microphone back within a
            // frame or two — retry once instead of losing the hold.
            AppLogger.info(TAG, "麦克风启动失败，稍后重试")
            capture = null
            delay(400)
            val retried = withContext(Dispatchers.IO) { recorder.start() }
            if (currentSession != session || stopRequested || !retried) {
                AppLogger.info(TAG, "麦克风启动失败")
                resumeWake()
                resumePlaybackAfterCapture()
                state = State.IDLE
                return
            }
        }
        // The finger may have been lifted while the recorder was starting.
        // stop() already settled the hold; do not leave an orphaned capture
        // (and the wake service paused) behind it.
        if (currentSession != session || stopRequested || state != State.LISTENING) {
            AppLogger.info(TAG, "手指已经松开，停止录音")
            capture = null
            recorder.stop()
            resumeWake()
            resumePlaybackAfterCapture()
            state = State.IDLE
            return
        }
        capture = recorder
        AppLogger.info(TAG, "开始按住说话")
        startPreviewLoop(currentSession)
        watchdog = scope.launch {
            while (isActive) {
                delay(WATCHDOG_TICK_MS)
                if (currentSession != session) return@launch
                if (state != State.LISTENING || transcribing) continue
                // A sentence that is still being spoken has not been cut yet;
                // cutting the microphone now would delete it mid-word.
                if (vad?.isInSpeech == true) {
                    lastAcceptedAt = SystemClock.elapsedRealtime()
                    continue
                }
                val reference = maxOf(startedAt, lastAcceptedAt)
                val listenWindowMs = WakeWordSettings.voiceSleepWindowMs.value
                if (SystemClock.elapsedRealtime() - reference >= listenWindowMs) {
                    AppLogger.info(TAG, "${listenWindowMs / 1000}s 内没有通过声纹的语音，进入休眠")
                    sleep()
                    return@launch
                }
            }
        }
    }

    /**
     * [T-android-voice-live-preview] 实时预览循环。
     *
     * 纯展示：每 [PREVIEW_INTERVAL_MS] 取最近 [PREVIEW_WINDOW_MS] 的音频
     * 做一次端侧识别，结果写进 [previewText]。VAD 判定「正在说话」时才
     * 识别，静音时保持上一帧；正在做正式转写（[transcribing]）时跳过，
     * 免得抢同一个解码器。识别失败或模型未就绪时保持不变。
     */
    private fun startPreviewLoop(currentSession: Int) {
        previewJob?.cancel()
        previewJob = scope.launch {
            while (isActive && currentSession == session) {
                delay(PREVIEW_INTERVAL_MS)
                if (currentSession != session) break
                if (state != State.LISTENING || transcribing) continue
                if (vad?.isInSpeech != true) continue
                val recent = capture?.recentAudio(PREVIEW_WINDOW_MS) ?: continue
                if (recent.size < PREVIEW_MIN_SAMPLES) continue
                val text = withContext(Dispatchers.Default) {
                    SpeechRecognitionManager.previewTranscribe(recent)
                }
                if (currentSession == session && state == State.LISTENING &&
                    !text.isNullOrBlank()
                ) {
                    previewText = text
                }
            }
        }
    }

    /** The finger was lifted: flush the tail, transcribe and hand the text over. */
    fun stop() {
        stopRequested = true
        if (state != State.LISTENING && state != State.TRANSCRIBING) return
        released = true
        watchdog?.cancel()
        watchdog = null
        // The microphone is closing: no more frames for the preview loop.
        previewJob?.cancel()
        previewJob = null
        // The last words are still in the VAD — push them out before the
        // microphone goes away, otherwise the tail of the sentence is lost.
        vad?.flush()
        stopCapture()
        settle()
    }

    /** Give up without sending anything. */
    fun cancel() {
        session++
        watchdog?.cancel()
        watchdog = null
        previewJob?.cancel()
        previewJob = null
        previewText = ""
        stopCapture()
        resumeWake()
        vad?.reset()
        vad = null
        released = true
        transcribing = false
        pendingSegments = 0
        heardSpeech = false
        transcript = ""
        state = State.IDLE
    }

    fun release() {
        session++
        watchdog?.cancel()
        watchdog = null
        previewJob?.cancel()
        previewJob = null
        previewText = ""
        stopCapture()
        resumeWake()
        vad?.reset()
        vad = null
        scope.cancel()
    }

    private fun stopCapture() {
        capture?.stop()
        capture = null
        // The microphone is closed, so the song can come back. Done here
        // rather than in each caller: stop/cancel/release/sleep all funnel
        // through this method, and a missed resume would leave music muted.
        resumePlaybackAfterCapture()
    }

    private fun suspendPlaybackForCapture() {
        if (playbackSuspended) return
        playbackSuspended = true
        runCatching { com.openminis.app.speech.VoiceOutputState.suspendAllForCapture() }
    }

    private fun resumePlaybackAfterCapture() {
        if (!playbackSuspended) return
        playbackSuspended = false
        runCatching { com.openminis.app.speech.VoiceOutputState.resumeAllAfterCapture() }
    }

    /** Hand the microphone back to the wake service (idempotent). */
    private fun resumeWake() {
        if (!wakePaused) return
        wakePaused = false
        WakeWordService.resumeAfterInAppCapture()
    }

    /**
     * One finished sentence.
     *
     * Hold-to-talk is user-initiated, so the voiceprint is advisory only: it
     * is scored and logged for diagnostics but never drops the sentence.
     * Every finished sentence is transcribed; if a hold that heard speech
     * still yields no text, [settle] surfaces a visible notice instead of
     * dropping it silently.
     */
    private suspend fun onSegment(pcm: ShortArray, currentSession: Int) {
        segmentLock.withLock {
            if (currentSession != session) return
            if (state == State.IDLE || state == State.SLEEPING) return
            // Advisory: score + log only, the verdict never gates delivery.
            withContext(Dispatchers.Default) { passesVoiceprint(pcm) }
            lastAcceptedAt = SystemClock.elapsedRealtime()
            transcribing = true
            state = State.TRANSCRIBING
            val text = transcribe(pcm)
            transcribing = false
            if (!text.isNullOrBlank()) {
                val piece = text.trim()
                transcript = if (transcript.isBlank()) piece else transcript + piece
                AppLogger.info(TAG, "识别结果：${transcript}")
            }
            if (!released && state == State.TRANSCRIBING) {
                state = State.LISTENING
            }
        }
        settle()
    }

    /**
     * Deliver once the finger is up and every segment has been processed.
     *
     * A release without any accepted sentence must still leave LISTENING;
     * otherwise the border keeps glowing and the next hold is ignored.
     */
    private fun settle() {
        if (!released || transcribing || pendingSegments > 0) return
        if (state == State.IDLE || state == State.SLEEPING) return
        val text = transcript
        transcript = ""
        // The hold is over (sent or dropped): the preview line goes with it.
        previewText = ""
        if (text.isBlank()) {
            // Never drop silently. If speech was actually heard but nothing
            // recognisable came back, tell the user so they can retry.
            if (heardSpeech) {
                AppLogger.info(TAG, "听到语音但没有可发送的文字，提示重说")
                onNotice?.invoke("没听清，请再按住说一次")
            } else {
                AppLogger.info(TAG, "没有可发送的语音（本次未检测到语音）")
            }
            resumeWake()
            state = State.IDLE
            return
        }
        resumeWake()
        state = State.IDLE
        onSend?.invoke(text)
    }

    /** Back to sleep: no sentence passed the gate in time. */
    private fun sleep() {
        watchdog?.cancel()
        watchdog = null
        previewJob?.cancel()
        previewJob = null
        previewText = ""
        stopCapture()
        vad?.reset()
        vad = null
        transcribing = false
        transcript = ""
        released = true
        state = State.SLEEPING
        AppLogger.info(TAG, "进入休眠")
        resumeWake()
        onSleep?.invoke()
    }

    /**
     * The voiceprint gate — advisory for hold-to-talk only.
     *
     * Returns true unconditionally: a user-initiated hold must never lose a
     * sentence to a voiceprint mismatch. Short utterances carry too little
     * voice to score reliably (real-device scores 0.19–0.40 straddle the
     * 0.30 threshold), so a hard reject here silently ate short sentences.
     * The score is still computed and logged so quality stays observable,
     * but the verdict no longer gates delivery.
     *
     * The background wake chain keeps its own hard gate
     * (WakeWordService.passesVoiceprint) — that is where anti-false-wake
     * protection lives and it is untouched.
     *
     * If there is no template yet, the first long-enough sentence still
     * enrols the owner (that only helps the wake chain and cannot drop here).
     */
    private fun passesVoiceprint(pcm: ShortArray): Boolean {
        if (!com.openminis.app.speech.wake.WakeWordSettings.voiceprintEnabled.value) return true
        if (!gate.hasTemplate()) {
            // First sentence: it becomes the owner template.
            gate.enrollIfAbsent(pcm, ENROLL_MIN_SECONDS)
            return true
        }
        val score = gate.verify(pcm)
        if (score != null) {
            val threshold = com.openminis.app.speech.wake.WakeWordSettings.voiceprintThreshold.value
            AppLogger.info(
                TAG,
                "声纹分数 ${"%.3f".format(score)} 阈值 ${"%.2f".format(threshold)} → 放行（按住说话不拦截）",
            )
        }
        return true
    }

    /** Recognise the recorded sentence offline — no microphone needed. */
    private suspend fun transcribe(pcm: ShortArray): String? {
        val wav = WavEncoder.encode(pcm)
        var attempt = 0
        while (attempt < 3) {
            val result = suspendCancellableCoroutine<String?> { cont ->
                val started = SpeechRecognitionManager.transcribeAudio(
                    wav,
                    { text, isFinal ->
                        if (isFinal && cont.isActive) cont.resume(text) {}
                    },
                    { error, message ->
                        AppLogger.info(TAG, "离线识别失败：${error.name} ${message ?: ""}")
                        if (cont.isActive) cont.resume(null) {}
                    },
                )
                if (!started && cont.isActive) {
                    AppLogger.info(
                        TAG,
                        "离线识别未启动：识别引擎状态=${SpeechRecognitionManager.state.value}",
                    )
                    cont.resume(null) {}
                }
            }
            if (!result.isNullOrBlank()) return result
            if (SpeechRecognitionManager.state.value == RecognitionState.IDLE) return null
            delay(400)
            attempt++
        }
        return null
    }

    private companion object {
        const val TAG = "HoldToTalk"

        /** 句中自然停顿：超过这个静音就认为这一句说完了（与唤醒对话一致，1 秒）。 */
        const val HOLD_SILENCE_MS = 1_000

        /** 安全阀：一直不停顿的长语音最多 60 秒切一段。 */
        const val HOLD_MAX_SEGMENT_MS = 60_000

        /** How often the idle window is checked. */
        const val WATCHDOG_TICK_MS = 500L

        /** Minimum speech before the first sentence may enrol the owner. */
        const val ENROLL_MIN_SECONDS = 1.0f

        /**
         * [T-android-voice-live-preview] 预览识别间隔。
         *
         * 300 ms 触发一次，实际刷新的节奏由解码耗时决定（2 s 音频约
         * 250~450 ms），循环顺序执行，天然不会堆积。窗口缩到 2 s，
         * 单次解码更短，出字间隔更接近流式。
         */
        const val PREVIEW_INTERVAL_MS = 200L

        /** 预览只识别最近这段音频，完整历史由 VAD 切句后的正式识别负责。 */
        const val PREVIEW_WINDOW_MS = 1_500

        /** 少于 300 ms 的片段识别不出内容。 */
        const val PREVIEW_MIN_SAMPLES = WakeAudioCapture.SAMPLE_RATE * 3 / 10
    }
}
