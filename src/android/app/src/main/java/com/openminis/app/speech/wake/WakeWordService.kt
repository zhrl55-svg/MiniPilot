package com.openminis.app.speech.wake

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.openminis.app.MinisApp
import com.openminis.app.R
import com.openminis.app.data.ChatModeStore
import com.openminis.app.data.model.ChatMode
import com.openminis.app.logging.AppLogger
import com.openminis.app.service.SessionActivityTracker
import com.openminis.app.speech.RecognitionState
import com.openminis.app.speech.SpeechRecognitionManager
import com.openminis.app.speech.VoiceOutputState
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Background wake-word listener.
 *
 * Shape:
 *  - a microphone foreground service (Android 10+ requires the type, Android
 *    14+ the `FOREGROUND_SERVICE_MICROPHONE` permission)
 *  - one AudioRecord owned by [WakeWordEngine]
 *  - a 400 ms gate loop that yields the microphone whenever an in-app voice
 *    capture is active, the in-app recognizer is running, TTS is playing, or
 *    the user has just been woken
 *  - on a hit: keep the microphone and run the turn headlessly; tapping the
 *    overlay/notification opens the persistent voice-conversation session
 *
 * The gate is the important part. Holding a second AudioRecord while the
 * in-app recognizer opens the mic produces silence on one side or the other,
 * and holding it while TTS is speaking lets the assistant wake itself.
 *
 * The wake word stays available in the foreground — the app is a voice
 * assistant first, and the user should be able to say the wake word without
 * leaving the chat. The microphone is only handed over while an in-app
 * capture (composer dictation or speech recognition) actually needs it.
 */
class WakeWordService : Service() {

    companion object {
        private const val TAG = "VoiceWake"
        const val CHANNEL_ID = "minis_voice_wake"
        const val ALERT_CHANNEL_ID = "minis_voice_wake_alert"
        const val NOTIFICATION_ID = 9004
        const val ALERT_NOTIFICATION_ID = 9005
        private const val ACTION_STOP = "com.openminis.app.voice.wake.STOP"
        private const val GATE_INTERVAL_MS = 400L

        /** Guard against a second hit right after the conversation ended. */
        private const val WAKE_SUPPRESS_MS = 2_000L

        /**
         * How long keyword spotting stays off after a rejected wake.
         *
         * The engine and microphone stay open — only the spotter pauses.
         * Without the pause the tail of the same ambient phrase can match
         * again immediately, which burns a voiceprint extraction per repeat.
         */
        private const val WAKE_REJECT_COOLDOWN_MS = 700L

        /** Segments kept while the previous one is being transcribed. */
        private const val MAX_PENDING_UTTERANCES = 4

        /**
         * [T-voice-request-silence] Quiet time that ends a spoken request.
         *
         * 1.0 s: the user asked for exactly this ("说话人静音超过1秒就开始
         * 识别并回复"), and it is also the value that makes the request feel
         * answered instead of hanging. It used to be 1.2 s, which was long
         * enough that the sentence sat in the buffer for another fifth of a
         * second after the user had clearly stopped talking.
         *
         * This is now the ONLY rule that ends a request — the conversation
         * deadline above is a silence window and is renewed while the user
         * keeps talking.
         */
        private const val REQUEST_SILENCE_MS = 1_000

        /**
         * [T-android-voice-live-preview] 预览识别间隔与窗口。
         *
         * 与按住说话保持一致：每 300 ms 触发一次，实际刷新节奏受解码耗时
         * 限制（2 s 音频约 250~450 ms）；循环顺序执行，不会堆积。正式结果
         * 仍由 VAD 切句后的 onUtterance 决定。
         */
        private const val PREVIEW_INTERVAL_MS = 200L
        private const val PREVIEW_WINDOW_MS = 1_500
        private const val PREVIEW_MIN_SAMPLES = 16_000 * 3 / 10

        /**
         * [T-voice-wake-owner-pause] The request ends when the owner's
         * voiceprint has not passed for this long — the owner's definition of
         * "中途静音超过 1 秒". An energy-silence test cannot fire in a car.
         *
         * 2 s, not 1 s: the probe only runs about every 800 ms (400 ms gate
         * tick + 500 ms throttle), and in road noise the owner's own score
         * dips below the threshold mid-sentence. With 1 s two unlucky probes
         * cut the request in half, and the second half — a new segment that
         * must pass the whole-segment voiceprint in the same noise — was lost.
         */
        private const val OWNER_PAUSE_MS = 2_000L

        /**
         * Consecutive failing probes required before [OWNER_PAUSE_MS] may end
         * the request. Time alone is not enough: a probe skipped because the
         * extractor was busy must not count as "the owner stopped talking".
         */
        private const val OWNER_PAUSE_MIN_MISSES = 3

        /**
         * Audio the owner-pause probe judges once the owner is confirmed:
         * only the newest 1.5 s, never the whole segment. A short segment
         * judged whole still contains the owner's voice and keeps passing
         * after they stopped, which held a 1.5 s request in road noise for
         * ~10 s. 1.5 s is well above the extractor's 0.6 s minimum.
         */
        private const val OWNER_PAUSE_TAIL_MS = 1_500

        /** One in-window voiceprint probe per this interval. */
        private const val OWNER_PROBE_INTERVAL_MS = 500L

        /** Safety valve only: a request that never pauses is cut here. */
        private const val REQUEST_MAX_SEGMENT_MS = 60_000

        /**
         * The offline recogniser may keep emitting partials forever and
         * never settle; without this timeout the coroutine waiting for the
         * final result would park for good and the retry loop would never
         * run again.
         */
        private const val TRANSCRIBE_TIMEOUT_MS = 30_000L

        /**
         * Extra time after the listening window expires for an utterance
         * that was already cut and is being transcribed. Without it the
         * sleep branch wins the race and the finished transcript is thrown
         * away as "state changed during recognition".
         */
        private const val WINDOW_TRANSCRIBE_GRACE_MS = 3_000L

        /**
         * Minimum speech before a first utterance may enrol the owner
         * template — a cough is not a voiceprint.
         *
         * 1.0 s, not 1.5 s: a short request like "几点了" is 0.8–1.2 s and
         * would otherwise never enrol anything, leaving the gate inert.
         */
        private const val ENROLL_MIN_SECONDS = 1.0f

        /**
         * How much of the recording around the wake word is used to enrol
         * or verify the owner.
         *
         * The keyword spotter fires at the *end* of the keyword, so the last
         * two and a half seconds contain the whole keyword plus a little of
         * what came before it — all of it the owner's own voice, and none of
         * it the assistant's echo.
         */
        private const val WAKE_ENROLL_WINDOW_MS = 2_500
        // [T-voice-pause-stability] A pause command is a short word. Scoring a
        // 2.5 s window dilutes it with room noise / silence and makes the
        // cosine score swing (0.626 vs 0.348 on the same voice in one day).
        // The wake word uses the same 2.5 s window because it immediately
        // follows with the user's request; the pause word must not change it.
        private const val PAUSE_VOICEPRINT_WINDOW_MS = 1_000

        /** Below this the wake-word sample is too short to describe a voice. */
        private const val WAKE_ENROLL_MIN_SECONDS = 0.8

        /**
         * Quiet period after the assistant stops talking.
         *
         * The microphone stays open during the reply, so the tail of the
         * assistant's own voice is still in the buffer when the VAD comes
         * back. Without this gap the VAD would cut the echo as a new
         * utterance and the assistant would answer itself.
         */
        private const val ECHO_GUARD_MS = 300L

        /**
         * [T-voice-single-speak] 等端侧 announce 真正起播的最长时间。
         *
         * announce 走的是延迟起播（1.2 秒），从「本轮被标记为已播报」到
         * 「扬声器真的响了」之间还有这段空窗。等不到就当它没播出来。
         */
        private const val ANNOUNCE_START_WAIT_MS = 3_000L

        /**
         * [T-voice-single-speak] 等端侧 announce 播完的最长时间。
         *
         * 一篇新闻摘要能念近一分钟，和 [LocalActionVoiceConfirmer] 里的
         * 播报超时保持一致。
         */
        private const val ANNOUNCE_FINISH_WAIT_MS = 60_000L

        /**
         * How long the conversation survives after the window closed on an
         * unfinished utterance when the VOICEPRINT GATE IS OFF.
         *
         * Only the pre-e2c0667 flush/sleep path uses this now. With the gate
         * on, a failed verdict sleeps immediately — a 20 s grace there is what
         * flushed the room's music into the chat for 28–48 s (owner, 2026-11-22).
         */
        private const val FLUSH_GRACE_MS = 20_000L

        /** Pause that cuts a barge-in utterance while the assistant talks. */
        private const val BARGE_IN_SILENCE_MS = 300

        /**
         * Longest barge-in segment.
         *
         * TTS is continuous, so waiting for a natural sentence pause can
         * delay "别说了" by many seconds. Cutting every 1.5 s keeps the
         * reaction time short without sending frame-sized clips to the ASR.
         */
        private const val BARGE_IN_MAX_SEGMENT_MS = 1_500

        /** Fallback when the string resource cannot be resolved. */
        private const val DEFAULT_ACKNOWLEDGEMENT = "我在"

        /**
         * How long the room keeps ringing after the engine stopped.
         *
         * The microphone hears the tail of the assistant's own voice for a
         * few hundred milliseconds after the TTS engine reports "done".
         */
        private const val ECHO_TAIL_MS = 700L

        /**
         * Grace period before the microphone is opened for the first time.
         *
         * The service is started from `Application.onCreate` (and again on
         * every launch), which runs BEFORE the first Activity is started —
         * so for a moment the app looks "in the background" and the gate
         * would open the microphone only to release it again a few hundred
         * milliseconds later, racing the in-app recognizer for the device.
         */
        private const val STARTUP_GRACE_MS = 5_000L

        /**
         * Backoff before the KWS model is loaded again after a failure.
         *
         * The gate loop runs every 400 ms; without this the service would
         * reload the 4.6 MB zipformer on every tick while the microphone is
         * unavailable (a call in progress, a revoked permission, a HAL
         * error) and burn CPU instead of waiting.
         */
        private const val ENGINE_RETRY_DELAY_MS = 30_000L

        /** True while this process holds a live [WakeWordService]. */
        @Volatile
        var isAlive: Boolean = false
            private set

        /**
         * True while the composer owns the microphone for press-and-hold
         * dictation.
         *
         * The composer records through its own [WakeAudioCapture], and
         * [SpeechRecognitionManager] says nothing about that until the
         * transcription starts — so without this flag the wake engine and
         * the composer would open two AudioRecords at once. Set before the
         * composer opens its recorder and cleared on every terminal path.
         */
        @Volatile
        private var inAppCapturePaused = false

        /**
         * [T-wake-readaloud-double] True while a wake conversation owns the
         * reply audio. The wake path speaks the reply through its own blocking
         * player; without this gate the chat VM's streaming read-aloud speaks
         * the SAME reply at the same time — the "two voices reading" bug the
         * user heard (14:54 VoiceWake REPLAYING + ReadAloud path=provider).
         */
        @Volatile
        private var wakeConversationRunning = false

        /**
         * [T-voice-work-pause] A pause phrase cancelled a running assistant
         * turn. The in-flight `WakeConversation.ask()` is about to return with
         * no answer; the service must not fall back to its normal reply speech
         * and must announce the pause instead.
         */
        @Volatile
        private var workPausedThisTurn = false

        /** Whether the wake conversation is currently handling a spoken turn. */
        fun isWakeConversationRunning(): Boolean = wakeConversationRunning

        /**
         * [T-chat-mode-voice-notice] A mode switch the model performed on its
         * own. The voice turn speaks it before its reply, so the user hears
         * that the assistant left casual chat instead of only seeing the chip
         * change.
         */
        @Volatile
        private var pendingModeSwitchNotice: String? = null

        fun queueModeSwitchNotice(text: String) {
            pendingModeSwitchNotice = text
        }

        /** 麦克风所有权交接守卫：暂停必须能取消正在异步启动的引擎。 */
        private val captureGuard = CapturePauseGuard()

        /** The live instance, so the app can hand the microphone back fast. */
        @Volatile
        private var instance: WakeWordService? = null

        /**
         * The app itself is stopping the service (to rebuild a degraded
         * microphone FGS). [onDestroy] must not report that as a system
         * refusal, or every foreground transition would restart the service.
         */
        @Volatile
        private var intentionalStop = false

        /** AudioRecord session id of the live engine, 0 when it is down. */
        val currentAudioSessionId: Int
            get() = instance?.engine?.audioSessionId ?: 0

        /**
         * Give the microphone up for an in-app recording.
         *
         * Called *before* the composer opens its own AudioRecord: the engine
         * is stopped synchronously, so the hand-off is deterministic instead
         * of a race between two capture streams. The gate loop keeps the
         * engine down until [resumeAfterInAppCapture].
         */
        fun pauseForInAppCapture() {
            captureGuard.pause()
            inAppCapturePaused = true
            instance?.suspendForInAppCapture()
        }

        /** The in-app recording ended: the wake engine may open the mic again. */
        fun resumeAfterInAppCapture() {
            captureGuard.resume()
            inAppCapturePaused = false
        }

        /**
         * Stop the reply the wake conversation is speaking.
         *
         * The wake conversation owns its own TTS engine, so the composer's
         * read-aloud player cannot silence it. The UI calls this from the
         * speaker button next to Send.
         */
        fun stopSpeaking() {
            instance?.stopSpeakingNow()
        }

        /**
         * Start the service. Returns false when the system refused the
         * start (Android 12+ throws when a foreground service is started
         * from the background without an exemption) so the caller can
         * retry when the app comes back to the foreground.
         */
        fun start(context: Context): Boolean {
            // A previous requestStop() may never have reached a live
            // instance (the service was already down), leaving this flag
            // set. A fresh start is a fresh life: a later system kill must
            // be reported as a refusal again.
            intentionalStop = false
            val intent = Intent(context, WakeWordService::class.java)
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (t: Throwable) {
                AppLogger.info(TAG, "无法启动语音唤醒服务：${t.javaClass.simpleName}: ${t.message}")
                VoiceWakeState.update(context, VoiceWakePhase.ERROR, "系统拒绝了后台录音服务的启动")
                false
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, WakeWordService::class.java)) }
        }

        /**
         * Stop because the caller is about to start a fresh instance.
         *
         * A plain [stop] is indistinguishable from a system kill in
         * [onDestroy]; this flag keeps the recovery path from treating the
         * intentional teardown as a failure and restarting in a loop.
         */
        fun requestStop(context: Context) {
            intentionalStop = true
            stop(context)
        }
    }

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, e ->
                AppLogger.error(TAG, "语音唤醒协程未捕获异常：${e.message ?: e.javaClass.simpleName}")
            },
    )

    @Volatile
    private var engine: WakeWordEngine? = null
    private var overlay: VoiceStatusOverlay? = null
    private var gateJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var foregroundStarted = false
    private var destroying = false
    private var engineStarting = false
    @Volatile
    private var desiredListening = false
    @Volatile
    private var engineError: String? = null
    @Volatile
    private var nextEngineRetryAt = 0L
    private var wakingUntil = 0L
    private var lastNotificationText = ""
    private val serviceStartedAt = SystemClock.elapsedRealtime()

    // ------------------------------------------------------- conversation

    /** Where the background conversation currently is. */
    private enum class ConversationState {
        /** Only the wake word is being watched for. */
        IDLE,

        /**
         * The wake word matched, but its voiceprint is still being checked.
         *
         * Not a wake yet: no acknowledgement, no VAD, no listening window.
         * The microphone stays open only to keep the engine from being torn
         * down between the keyword and the verdict.
         */
        VERIFYING,

        /** The microphone is open and the user's request is being recorded. */
        LISTENING,

        /** The request is being transcribed / answered / spoken. */
        REPLYING,
    }

    @Volatile
    private var conversationState = ConversationState.IDLE

    /** When the current listening window runs out. */
    @Volatile
    private var conversationDeadline = 0L

    /** When the current LISTENING phase began (elapsedRealtime), for the hard cap. */
    @Volatile
    private var conversationListeningSince = 0L

    /** Bounded voiceprint graces used by the current listening phase. */
    @Volatile
    private var voiceprintGraceUsed = 0

    /**
     * The owner's voiceprint has already passed once inside this listening
     * phase.
     *
     * The energy VAD cannot end a sentence in a noisy car: road noise keeps
     * the level above the end threshold, so the request stays in one segment
     * for 10–30 s and the window only ever closes on the deadline. That
     * deadline used to judge the last 2 s of the segment — by then the room,
     * not the speaker — and throw the whole request away (device log
     * 2026-11-26 13:01: 续期 0.81 at 13:01:41, 到点 0.18 at 13:01:46,
     * 丢弃 10340ms; five times in a row, while the very same sentences went
     * through with the voiceprint switch off).
     *
     * A renewal that already passed is proof that the owner is the one
     * talking in this phase. When the deadline arrives with that proof and
     * the segment's tail is the room instead of the voice, the buffered
     * request is handed to the recogniser instead of being dropped.
     */
    @Volatile
    private var ownerVerifiedInWindow = false

    /**
     * [T-voice-wake-owner-pause] When the owner's voiceprint last passed in
     * this listening phase (elapsedRealtime), 0 before the first pass.
     */
    @Volatile
    private var ownerVerifiedAt = 0L

    /** Throttles the in-window voiceprint probe to one every 500 ms. */
    @Volatile
    private var lastOwnerProbeAt = 0L

    /** Consecutive failing in-window probes since the owner last passed. */
    @Volatile
    private var ownerMissCount = 0

    /**
     * Marks the NEXT segment the VAD cuts as exempt from the per-utterance
     * voiceprint.
     *
     * Set right before a deliberate [WakeEnergyVad.flush] and read by the
     * VAD's `onSegment` callback, which `flush()` invokes synchronously — so
     * the flag is bound to exactly that segment's audio and travels with it
     * through the pending queue. It used to be read later by whichever
     * [handleUtterance] ran next; when an earlier segment was still being
     * transcribed, that earlier segment consumed the exemption and the
     * request it was meant for was checked (and dropped) instead.
     */
    @Volatile
    private var voiceprintExemptSegment = false

    /**
     * Serialises [WakeVoiceprintGate.verify].
     *
     * sherpa's `SpeakerEmbeddingExtractor` is not safe for concurrent calls:
     * the window-renewal check runs on the IO dispatcher while a request
     * utterance may be verifying on its own coroutine. Two overlapping
     * extractions corrupt the native stream (crash or garbage score), so
     * every `verify` goes through this lock.
     */
    private val voiceprintLock = Any()

    /**
     * How long the assistant keeps listening for the request — user-tunable
     * (3–30 s, default 8 s), read live so a settings change applies to the
     * next window without restarting the service.
     *
     * A SILENCE window, not a speech cap: it starts at the wake hit / after
     * the reply and is renewed only when the buffered speech tail passes the
     * OWNER's voiceprint, so a long uninterrupted request is never cut off
     * mid-sentence ("长语音只进去前半段"). Once this long has passed with no
     * owner speech, the assistant goes back to standby immediately — noise
     * (music, a fan, a stranger) does not renew and is not delivered
     * ([WakeListenWindowPolicy]).
     */
    private val conversationWindowMs: Long
        get() {
            // [T-voice-translate-window] Translation turns are slower (endpoint
            // + cloud TTS) and a face-to-face partner needs time to answer, so
            // this mode listens longer after each spoken sentence. Every other
            // mode keeps the user's normal sleep window.
            val sid = translateSessionId
            val translating = sid != null && ChatModeStore.modeFor(sid) == ChatMode.TRANSLATE
            return WakeWordSettings.listenWindowMs(
                translating,
                WakeWordSettings.voiceSleepWindowMs.value,
                WakeWordSettings.translateListenWindowMs.value,
            )
        }

    /** Session last seen in translation mode; drives [conversationWindowMs]. */
    @Volatile
    private var translateSessionId: String? = null

    /** Cuts the user's request out of the live microphone stream. */
    private var vad: WakeEnergyVad? = null

    /** True while the wake acknowledgement is being spoken. */
    @Volatile
    private var ackPlaying = false

    /** True while one utterance is being transcribed / answered. */
    @Volatile
    private var utteranceBusy = false

    /** [T-android-voice-live-preview] 聆听期间的实时识别预览协程。 */
    private var previewJob: Job? = null

    /**
     * Segments cut while [utteranceBusy].
     *
     * The acknowledgement segment and the request can arrive back-to-back.
     * Dropping the second one made the assistant answer "我在" and then go
     * silent even though the user had already asked the question.
     */
    private val pendingUtterances = ArrayDeque<Pair<ShortArray, Boolean>>()

    /** When the assistant's own voice is over (elapsedRealtime). */
    @Volatile
    private var echoDeadline = 0L

    /** When the acknowledgement stopped being spoken (elapsedRealtime). */
    @Volatile
    private var ackEndedAt = 0L

    /** When the acknowledgement started (elapsedRealtime), 0 = none. */
    @Volatile
    private var ackStartedAt = 0L

    /** The word the assistant used as the acknowledgement. */
    @Volatile
    private var ackText: String = ""

    /** The reply the assistant just spoke — its echo must not be answered. */
    @Volatile
    private var replyText: String = ""

    /** True when the user asked to cut the current spoken reply. */
    @Volatile
    private var speechStopRequested = false

    /** Cuts stop commands out of the audio while the reply is speaking. */
    private var bargeInVad: WakeEnergyVad? = null

    /** One barge-in transcription at a time. */
    @Volatile
    private var bargeInBusy = false

    /**
     * [T-music-pause-on-voice] True while the conversation parked the music
     * player. The player itself remembers whether it was actually playing,
     * so a resume without a matching pause is a no-op; this flag only makes
     * the service's own suspend/resume pairs symmetric.
     */
    @Volatile
    private var playbackSuspendedForConversation = false

    private val voiceprint by lazy { WakeVoiceprintGate(this) }

    /**
     * Speaks the replies.
     *
     * The read-aloud capsule is UI-only, so the service keeps its own TTS
     * engine — the whole point of the background conversation is that no
     * Activity is opened.
     */
    private var tts: com.openminis.app.speech.TextToSpeechManager? = null

    /**
     * [T-android-voice-synthesis-settings] Speaks the REPLY through the same
     * routing as chat read-aloud: the selected cloud TTS model when one is
     * chosen, otherwise the device engine with the picked system voice.
     *
     * The service used to speak replies with its own [TextToSpeechManager]
     * directly, so changing the voice in Settings › Speech Synthesis had no
     * effect on the background voice conversation — cloud stayed the device
     * voice. Created lazily on the first reply; [tts] remains for the quick
     * "I'm here" acknowledgement, which should stay local/low-latency.
     */
    private var readAloud: com.openminis.app.speech.ReadAloudPlayer? = null

    private fun ensureReadAloud(): com.openminis.app.speech.ReadAloudPlayer? =
        runCatching {
            readAloud ?: com.openminis.app.speech.ReadAloudPlayer(
                applicationContext,
                registerWithCapsule = false,
            ).also {
                readAloud = it
                com.openminis.app.speech.VoiceOutputState.registerWakePlayer(it)
            }
        }.onFailure {
            AppLogger.info(TAG, "无法创建朗读播放器：${it.message}")
        }.getOrNull()

    /** When the last conversation diagnostic line was written. */
    private var lastDiagAt = 0L

    override fun onCreate() {
        super.onCreate()
        intentionalStop = false
        // A service created while the app is in the background (START_STICKY
        // restart, boot/package broadcast) is the degraded case: Android 12+
        // grants the start but disables "while in use" microphone access, so
        // the recording is fed silence. Remember to rebuild on the next
        // foreground transition instead of listening to silence forever.
        if ((application as? MinisApp)?.isAppForeground() != true) {
            // With background listening off the service has no job behind
            // the user's back: [onStartCommand] stops it again right away.
            if (WakeWordSettings.backgroundEnabled.value) {
                WakeWordSettings.setPendingStart(this, true)
                AppLogger.info(TAG, "唤醒服务在后台启动，已标记待前台重建")
            }
        }
        isAlive = true
        instance = this
        WakeWordSettings.init(this)
        createChannels()
        overlay = VoiceStatusOverlay(this)

        if (!startForegroundSafely(buildNotification())) {
            stopSelf()
            return
        }

        scope.launch {
            VoiceWakeState.state.collect { snapshot ->
                overlay?.update(snapshot)
                updateNotification(snapshot)
            }
        }
        // The TTS engine is bound **now**, not when the first wake word
        // arrives: a cold TTS engine takes seconds to initialise, and every
        // second of that is a second in which the user is already talking
        // into a microphone that answers with silence.
        prewarmTts()
        prewarmVoiceprint()
        gateJob = scope.launch { gateLoop() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            WakeWordSettings.setEnabled(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!WakeWordSettings.enabled.value) {
            stopSelf()
            return START_NOT_STICKY
        }
        // A sticky/boot restart while the app is in the background: the
        // background switch is off, so do not keep a microphone service
        // alive — the next foreground transition starts a fresh one.
        if (!WakeWordSettings.backgroundEnabled.value &&
            (application as? MinisApp)?.isAppForeground() != true
        ) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!foregroundStarted && !startForegroundSafely(buildNotification())) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        overlay?.onConfigurationChanged()
    }

    override fun onDestroy() {
        destroying = true
        isAlive = false
        // [T-wake-reply-state] A process can outlive the service. A leftover
        // "conversation running" flag would keep the chat VM from ever
        // streaming its read-aloud again.
        wakeConversationRunning = false
        workPausedThisTurn = false
        pendingModeSwitchNotice = null
        if (instance === this) instance = null
        gateJob?.cancel()
        gateJob = null
        runCatching { tts?.stop() }
        tts = null
        runCatching { readAloud?.shutdown() }
        readAloud = null
        // engine.stop() 会 join 采集线程，主线程的 onDestroy 等不起。先把
        // 字段清掉（后续路径不再拿到旧引擎），stop 丢给独立线程完成。
        val engineToStop = engine
        engine = null
        if (engineToStop != null) {
            Thread {
                runCatching { engineToStop.stop() }
            }.start()
        }
        overlay?.hide()
        overlay = null
        releaseWakeLock()
        // A destroyed service must not leave the music parked forever.
        resumePlaybackAfterConversation()
        if (WakeWordSettings.enabled.value) {
            // The service died while the feature is still on. Android 14+
            // refuses a microphone foreground service that is started from
            // the background, so the next attempt has to wait for the app
            // to be in the foreground again. An intentional teardown (the
            // degraded-service rebuild) is not a failure.
            if (!intentionalStop) {
                WakeWordController.onServiceStartRefused(this)
            }
        } else {
            VoiceWakeState.update(this, VoiceWakePhase.OFF, "语音唤醒已停止")
        }
        WakeWordController.setDegraded(false)
        intentionalStop = false
        // The preview belongs to the listening phase; a dead service must not
        // leave a stale transcript on the composer placeholder.
        VoiceWakeState.updatePreview("")
        scope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- gate

    private suspend fun gateLoop() {
        while (scope.isActive && !destroying) {
            val now = SystemClock.elapsedRealtime()
            val app = applicationContext as? MinisApp
            val foreground = app?.isAppForeground() == true
            val enabled = WakeWordSettings.enabled.value
            val backgroundEnabled = WakeWordSettings.backgroundEnabled.value
            val overlayEnabled = WakeWordSettings.showOverlay.value
            val permission = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            val sttActive = SpeechRecognitionManager.state.value != RecognitionState.IDLE
            // [T-tts-barge-in] Read-aloud audio no longer stops the engine: it
            // keeps listening so "停一下 / 别说了" can cut the playback, and
            // onWakeHit ignores wake-word hits while the assistant itself is
            // audible. Only synthesis with nothing playing yet leaves the gate
            // untouched (starting the engine early is harmless).
            val speaking = VoiceOutputState.isSpeaking.value
            val inAppCapture = inAppCapturePaused
            val waking = now < wakingUntil
            val inGrace = now - serviceStartedAt < STARTUP_GRACE_MS

            // The conversation owns the microphone while it runs: the
            // assistant is recording the request, so the normal gate does
            // not apply.
            if (conversationState != ConversationState.IDLE) {
                handleConversationTick(now, enabled, permission)
                val showBall = enabled && backgroundEnabled && overlayEnabled && !foreground
                overlay?.setVisible(showBall)
                delay(GATE_INTERVAL_MS)
                continue
            }

            val reason = when {
                !enabled -> "语音唤醒已关闭"
                !backgroundEnabled && !foreground -> "后台语音唤醒已关闭"
                !permission -> "需要麦克风权限"
                waking -> "正在唤醒"
                inGrace -> "正在初始化，稍后开始聆听"
                inAppCapture -> "正在使用语音输入"
                // Only the recognizer's own state says whether the app holds
                // the microphone. A composer-mode flag would stay stale after
                // backgrounding and could silence the wake word.
                sttActive -> "语音识别进行中"
                else -> null
            }
            val shouldListen = reason == null
            desiredListening = shouldListen

            if (shouldListen) {
                val words = WakeWordSettings.wakeWordList() + KwsKeywords.PAUSE_PHRASES.toList()
                val failed = engineError
                if (failed != null && now < nextEngineRetryAt) {
                    // Backoff: keep the error visible, do not reload the
                    // model on every 400 ms tick.
                    if (engine != null) stopEngine()
                    publish(VoiceWakePhase.ERROR, failed)
                } else {
                    if (engine == null && !engineStarting) {
                        startEngine(words)
                    } else if (engine != null && !engine!!.isListening && !engineStarting) {
                        startEngine(words)
                    } else if (engine != null && engine!!.words != words) {
                        startEngine(words)
                    }
                }
                if (engine?.isListening == true) {
                    // [T-voice-work-pause] Pause phrases are always in the
                    // engine's keyword list; keep spotting during a long
                    // assistant turn so "停一下" can cancel it.
                    engine?.setDetecting(true)
                    // The engine is up: any earlier failure is over.
                    // Ask the platform whether this recording is being fed
                    // silence (a background-started microphone FGS keeps
                    // running but cannot hear anything).
                    WakeWordController.observeCapture(this, engine?.audioSessionId ?: 0)
                    if (engineError != null) {
                        engineError = null
                        nextEngineRetryAt = 0L
                    }
                    // [T-tts-barge-in] While read-aloud audio is playing,
                    // watch the same frames for the spoken stop phrase. The
                    // engine stays up (the old gate stopped it to avoid
                    // hearing itself); onWakeHit drops wake-word hits during
                    // playback, so only an explicit stop command acts.
                    if (speaking) {
                        if (bargeInVad == null) {
                            installBargeInVad(VoiceOutputState.currentSpeechText.value)
                        }
                    } else if (bargeInVad != null) {
                        removeBargeInVad()
                    }
                    publish(VoiceWakePhase.WAITING, "等待唤醒词「${WakeWordSettings.wakeWord.value}」")
                } else if (bargeInVad != null) {
                    // The engine is (re)starting; the old onFrame hook went
                    // with it. Reinstall on the next tick once it listens.
                    removeBargeInVad()
                }
            } else {
                if (bargeInVad != null) removeBargeInVad()
                if (engine != null || engineStarting) stopEngine(cancelStarting = true)
                val phase = when {
                    !enabled -> VoiceWakePhase.OFF
                    // The controller tears the service down on the next
                    // background transition; until then this is a pause, not
                    // an error.
                    !backgroundEnabled && !foreground -> VoiceWakePhase.PAUSED
                    !permission -> VoiceWakePhase.ERROR
                    // The wake hit opens the voice chat; keep saying
                    // "waking" for the suppression window instead of
                    // falling back to "paused".
                    waking -> VoiceWakePhase.WAKING
                    else -> VoiceWakePhase.PAUSED
                }
                publish(phase, reason.orEmpty())
            }

            val showBall = enabled && backgroundEnabled && overlayEnabled && !foreground
            overlay?.setVisible(showBall)

            delay(GATE_INTERVAL_MS)
        }
    }

    private fun startEngine(words: List<String>) {
        if (engineStarting || destroying) return
        val startToken = captureGuard.snapshot()
        if (words.isEmpty()) {
            failEngine("唤醒词为空")
            return
        }
        engineStarting = true
        // Never hold two AudioRecords. The service gate calls this only after
        // deciding the old engine must be replaced (wake-word edit) or was
        // stopped, so dropping it first is safe.
        engine?.stop()
        engine = null
        scope.launch {
            var candidate: WakeWordEngine? = null
            val started = withContext(Dispatchers.IO) {
                try {
                    val next = WakeWordEngine(
                        context = this@WakeWordService,
                        onHit = { word -> scope.launch { onWakeHit(word) } },
                        onError = { message -> onEngineError(message) },
                    )
                    candidate = next
                    if (next.start(words)) {
                        true
                    } else {
                        // Never leave a half-started engine behind: it owns
                        // the only AudioRecord.
                        next.stop()
                        false
                    }
                } catch (t: Throwable) {
                    AppLogger.info(TAG, "唤醒引擎异常：${t.javaClass.simpleName}: ${t.message}")
                    // The candidate may already own an AudioRecord.
                    candidate?.stop()
                    false
                }
            }
            engineStarting = false
            val ready = candidate
            // 模型加载期间发生了暂停 —— 麦克风已经归应用内录音，新建的
            // 引擎带着另一路 AudioRecord，必须销毁而不是发布。
            if (captureGuard.isStale(startToken)) {
                ready?.stop()
                if (started) {
                    engineError = null
                    nextEngineRetryAt = 0L
                }
                return@launch
            }
            if (started && ready != null) {
                if (desiredListening && !destroying && !inAppCapturePaused) {
                    engine = ready
                    engineError = null
                    nextEngineRetryAt = 0L
                    // Only hold the CPU awake while the microphone is
                    // actually open: in the foreground the screen already
                    // keeps the device awake, and a permanent wake lock
                    // would drain the battery for nothing.
                    acquireWakeLock()
                    AppLogger.info(TAG, "唤醒引擎已就绪")
                    publish(VoiceWakePhase.WAITING, "等待唤醒词「${WakeWordSettings.wakeWord.value}」")
                } else {
                    ready.stop()
                }
            } else if (inAppCapturePaused) {
                // The start raced the composer's recorder and lost the mic.
                // Expected, not an engine failure: the gate retries as soon
                // as the hold ends.
                engineError = null
                nextEngineRetryAt = 0L
            } else {
                failEngine(engineError ?: "唤醒引擎启动失败")
            }
        }
    }

    /**
     * The engine failed (model load, microphone, decoder). The state is
     * published immediately and the model is retried after
     * [ENGINE_RETRY_DELAY_MS].
     */
    private fun onEngineError(message: String) {
        failEngine(message)
    }

    private fun failEngine(message: String) {
        engineError = message
        nextEngineRetryAt = SystemClock.elapsedRealtime() + ENGINE_RETRY_DELAY_MS
        scope.launch {
            publish(VoiceWakePhase.ERROR, message)
        }
    }

    private fun stopEngine(cancelStarting: Boolean = false) {
        if (cancelStarting) {
            // 只取消待发布的异步启动，不制造新的暂停代际（麦克风已归我们）。
            engineStarting = false
        }
        engine?.stop()
        engine = null
        releaseWakeLock()
    }

    /**
     * Stop the engine for a composer recording.
     *
     * Runs on the caller's thread (the composer's main-thread gesture
     * coroutine) because the composer opens its AudioRecord immediately
     * after this returns; posting the stop to [scope] would race it.
     */
    private fun suspendForInAppCapture() {
        // A background conversation may be mid-turn. The user has picked up
        // the composer, so that turn yields to the app's own voice input.
        abortConversation("应用内语音输入")
        stopEngine(cancelStarting = true)
        publish(VoiceWakePhase.PAUSED, "语音输入中")
    }

    // ---------------------------------------------------------------- wake

    /**
     * [T-voice-work-pause] A KWS pause phrase matched.
     *
     * Only the current assistant-mode session is affected, and only while it
     * is actually working and nothing is being spoken. In every other state
     * the phrase is ignored: "停一下" during playback is handled by the
     * barge-in stop path, and a stray match in idle/CHAT mode must not stop
     * someone else's task.
     */
    private suspend fun onPausePhraseHit(word: String, snapshot: ShortArray) {
        // [T-voice-pause-diag] Every exit has a reason. The two silent exits
        // reported in the field ("先停"/"停住" consumed with no log) came from
        // these early guards; a control phrase that does nothing must always
        // say why, so "说了没反应" is diagnosable from the log alone.
        if (VoiceOutputState.isSpeaking.value) {
            AppLogger.info(TAG, "忽略暂停词「$word」：正在播报，由播报打断路径处理")
            VoiceWakeState.trace(this, "忽略暂停词 $word 播报中")
            return
        }
        if (conversationState == ConversationState.VERIFYING) {
            AppLogger.info(TAG, "忽略暂停词「$word」：唤醒声纹校验中")
            VoiceWakeState.trace(this, "忽略暂停词 $word 校验中")
            return
        }
        val sessionId = runCatching { WakeConversation.ensureSession(this@WakeWordService) }.getOrNull()
        if (sessionId == null) {
            AppLogger.info(TAG, "忽略暂停词「$word」：无法取得当前会话")
            VoiceWakeState.trace(this, "忽略暂停词 $word 无会话")
            return
        }
        val mode = ChatModeStore.modeFor(sessionId)
        if (mode != ChatMode.ASSISTANT) {
            AppLogger.info(TAG, "忽略暂停词「$word」：当前模式=$mode，不是助手模式 sid=$sessionId")
            VoiceWakeState.trace(this, "忽略暂停词 $word 非助手模式")
            return
        }
        if (!SessionActivityTracker.isActive(sessionId)) {
            AppLogger.info(TAG, "忽略暂停词「$word」：会话未在运行 sid=$sessionId")
            VoiceWakeState.trace(this, "忽略暂停词 $word 会话未运行")
            return
        }

        // [T-voice-pause-offmain] The wake path runs its voiceprint on IO.
        // The pause path used to call the same embedding extractor from the
        // main-thread coroutine (measured 181 ms mainStall on device). Move it
        // to IO as well and report the score from a single info line.
        val voiceprintPassed = withContext(Dispatchers.IO) { passesPauseVoiceprint(snapshot) }
        if (!voiceprintPassed) {
            AppLogger.info(TAG, "暂停词声纹未通过，忽略「$word」 sid=$sessionId")
            VoiceWakeState.trace(this, "暂停词声纹未通过 $word")
            return
        }

        // A pause may arrive while the service is in IDLE (a task the user
        // typed) or LISTENING (the window left open by the previous pause).
        // In both cases the ASR path for this same audio must be cancelled,
        // or "停一下" would also be submitted as a normal request.
        if (conversationState != ConversationState.REPLYING) {
            pendingUtterances.clear()
            removeVad()
            stopPreviewLoop()
            conversationState = ConversationState.REPLYING
        }

        val cancelled = SessionActivityTracker.cancelSession(sessionId)
        if (!cancelled) {
            AppLogger.info(TAG, "忽略暂停词「$word」：会话已结束，无可取消任务 sid=$sessionId")
            VoiceWakeState.trace(this, "忽略暂停词 $word 无可取消任务")
            // We may already have switched out of LISTENING above; restore a
            // usable window instead of leaving the service in REPLYING.
            resumeListening(renewWindow = true)
            return
        }
        // Only a voice turn has an in-flight ask() that must suppress its
        // reply. A typed task has no handleUtterance waiting for it.
        workPausedThisTurn = true
        AppLogger.info(TAG, "语音暂停「$word」 sid=$sessionId")
        VoiceWakeState.trace(this, "语音暂停 $word")
        // The canceller may be running on another thread; let the stream job
        // unwind before we speak, so its own TTS cannot overlap the notice.
        delay(150)
        stopSpeakingNow()
        publish(VoiceWakePhase.REPLYING, "已暂停")
        val tts = tts ?: com.openminis.app.speech.TextToSpeechManager().also {
            it.init(applicationContext)
            tts = it
        }
        WakeConversation.speakQuietly(tts, "已暂停")
        // [T-voice-work-pause] This was a control phrase, not a reply that
        // was cut off; the next utterance must keep the normal echo guard.
        speechStopRequested = false
        resumeListening(renewWindow = true)
    }

    private fun onWakeHit(word: String) {
        val now = SystemClock.elapsedRealtime()
        if (now < wakingUntil || destroying) return
        // [T-voice-work-pause] "停一下" is a control phrase while an assistant
        // turn is running without speech. It must be judged before the normal
        // IDLE-only wake gate: the KWS stays armed during REPLYING so a long
        // tool call can be paused by voice.
        if (KwsKeywords.isPausePhrase(word)) {
            // [T-voice-pause-voiceprint] The pause phrase is public to the KWS
            // model, so anyone (or a TV) can say it. Take the same audio
            // snapshot the wake path uses BEFORE the engine can move on, and
            // verify it in onPausePhraseHit only for the clean-audio case.
            // During read-aloud the mic contains TTS + user speech, so that
            // path keeps the existing barge-in behaviour unchanged.
            val snapshot = engine?.recentAudio(PAUSE_VOICEPRINT_WINDOW_MS) ?: ShortArray(0)
            scope.launch { onPausePhraseHit(word, snapshot) }
            return
        }
        if (conversationState != ConversationState.IDLE) return
        // [T-wake-word-barge-in] A wake-word hit during read-aloud used to be
        // dropped unconditionally (the assistant's own voice leaking into the
        // mic). Now "小派" interrupts a long reply. The echo guard below drops
        // hits that are just the spoken text being heard back.
        if (VoiceOutputState.isSpeaking.value) {
            val currentSpeech = VoiceOutputState.currentSpeechText.value.orEmpty()
            // The spotter fires at the END of the keyword. If the reply being
            // spoken contains that word, the hit is almost certainly our own
            // voice; keep ignoring it. When the user says it over the reply,
            // the sentence under the speaker is unrelated.
            if (currentSpeech.contains(word, ignoreCase = true)) {
                AppLogger.info(TAG, "忽略播报回声中的唤醒命中「$word」")
                VoiceWakeState.trace(this, "忽略播报回声中的唤醒命中 $word")
                return
            }
            AppLogger.info(TAG, "播报期间唤醒打断「$word」")
            VoiceWakeState.trace(this, "播报期间唤醒打断 $word")
            stopSpeakingNow()
            // Stop signal only — do NOT arm wakingUntil or start a turn.
            return
        }
        wakingUntil = now + WAKE_SUPPRESS_MS
        // Log what the gate believed at the moment of the hit.
        val ttsSpeaking = VoiceOutputState.isSpeaking.value
        val ttsSynthesizing = VoiceOutputState.isSynthesizing.value
        val stt = SpeechRecognitionManager.state.value
        val foreground = (applicationContext as? MinisApp)?.isAppForeground() == true
        val peak = engine?.peakLevel ?: 0f
        AppLogger.info(
            TAG,
            "唤醒词命中「$word」 peak=${"%.3f".format(peak)} tts=$ttsSpeaking/$ttsSynthesizing " +
                "stt=$stt fg=$foreground",
        )
        VoiceWakeState.trace(this, "WAKE_HIT $word")

        // The microphone STAYS OPEN: the request is the next thing the user
        // says, and the voiceprint needs the exact samples. Only the keyword
        // spotter goes quiet, so it cannot fire again inside the utterance.
        engine?.setDetecting(false)

        if (!WakeWordSettings.voiceprintEnabled.value) {
            publish(VoiceWakePhase.WAKING, "唤醒词「$word」")
            startConversation()
            return
        }

        // Take the snapshot on the caller's thread, before the model has
        // had time to run: the ring buffer keeps moving and must not pick
        // up the acknowledgement or the request.
        val snapshot = engine?.recentAudio(WAKE_ENROLL_WINDOW_MS) ?: ShortArray(0)

        // Nothing to compare against yet. Enrol in the background and let
        // the first wake through immediately: waiting for a 28 MB model to
        // load before saying "我在" would make the very first use feel
        // broken, and there is no verdict to wait for anyway.
        if (!voiceprint.hasTemplate()) {
            publish(VoiceWakePhase.WAKING, "唤醒词「$word」")
            enrollWakeVoiceprint(snapshot)
            startConversation()
            return
        }

        // A hit is not a wake until the owner's voiceprint passes. Park in
        // VERIFYING: the gate loop keeps the microphone open, but no
        // acknowledgement is spoken, no VAD is armed and no listening
        // window starts. An ambient "小派" therefore never becomes a wake.
        conversationState = ConversationState.VERIFYING
        conversationDeadline = now + conversationWindowMs
        // Do not publish WAKING here: on a false hit the overlay and
        // notification must stay on "waiting", exactly as if the phrase
        // had never matched. The score line is the diagnostic signal.

        scope.launch {
            val passed = withContext(Dispatchers.IO) {
                passesWakeVoiceprint(snapshot)
            }
            if (destroying || conversationState != ConversationState.VERIFYING) return@launch

            if (passed) {
                // Verdict passed: this is a real wake. Begin the
                // conversation exactly as before.
                conversationState = ConversationState.IDLE
                startConversation()
                return@launch
            }

            // Rejected: go straight back to standby. No acknowledgement,
            // no VAD, no conversation window — the false hit is discarded.
            conversationState = ConversationState.IDLE
            wakeRejected(snapshot)
        }
    }

    /**
     * A failed wake: discard it without saying or recording anything.
     *
     * The spotter pauses briefly so the tail of the same ambient phrase
     * cannot immediately trigger another extraction.
     */
    private suspend fun wakeRejected(snapshot: ShortArray) {
        pendingUtterances.clear()
        // The gate loop stops the engine while [wakingUntil] is in the
        // future and the conversation is idle. Clearing it keeps the
        // microphone (and the KWS model) alive; only [WakeWordEngine.detecting]
        // is paused below.
        wakingUntil = 0L
        publish(VoiceWakePhase.WAITING, "等待唤醒词「${WakeWordSettings.wakeWord.value}」")
        AppLogger.info(TAG, "唤醒声纹未通过，保持待命（${snapshot.size * 1000 / WakeAudioCapture.SAMPLE_RATE}ms）")
        delay(WAKE_REJECT_COOLDOWN_MS)
        if (!destroying && conversationState == ConversationState.IDLE) {
            engine?.setDetecting(true)
        }
    }

    // ------------------------------------------------------- conversation

    /** Enrol the first wake-word sample without delaying the first reply. */
    private fun enrollWakeVoiceprint(pcm: ShortArray) {
        val seconds = pcm.size.toDouble() / WakeAudioCapture.SAMPLE_RATE
        if (seconds < WAKE_ENROLL_MIN_SECONDS) {
            AppLogger.info(TAG, "唤醒词音频 ${"%.1f".format(seconds)}s 太短，稍后用第一句注册")
            return
        }
        scope.launch(Dispatchers.IO) {
            val ok = voiceprint.enroll(pcm)
            AppLogger.info(TAG, "用唤醒词注册声纹 ${"%.1f".format(seconds)}s → saved=$ok")
            VoiceWakeState.trace(this@WakeWordService, "声纹注册 ${if (ok) "成功" else "失败"}")
        }
    }

    /**
     * The wake-word voiceprint gate.
     *
     * The wake word is public: the KWS model fires on the sound of the
     * phrase, not on who said it. Without this check an ambient "小派" from
     * a TV or another person opens a conversation, plays "我在", and holds
     * the microphone for eight seconds.
     *
     * Soft-gate rules are the same as [passesVoiceprint]: no template, no
     * model, or an unusably short sample lets the hit through rather than
     * locking the owner out. With a template and a usable sample, the score
     * must reach the configured threshold.
     *
     * On the very first wake there is no template; that wake-word sample is
     * enrolled, exactly as before — it is still the one sample guaranteed
     * not to contain the assistant's own voice.
     */
    private fun passesWakeVoiceprint(pcm: ShortArray): Boolean {
        if (!WakeWordSettings.voiceprintEnabled.value) return true
        val gate = voiceprint
        val seconds = pcm.size.toDouble() / WakeAudioCapture.SAMPLE_RATE

        if (!gate.hasTemplate()) return true

        if (seconds < WAKE_ENROLL_MIN_SECONDS) {
            AppLogger.info(TAG, "唤醒声纹跳过：音频仅 ${"%.1f".format(seconds)}s，放行")
            return true
        }

        val score = synchronized(voiceprintLock) { gate.verify(pcm) }
        if (score == null) {
            AppLogger.info(TAG, "唤醒声纹无法校验，放行")
            return true
        }
        val threshold = WakeWordSettings.voiceprintThreshold.value
        val ok = score >= threshold
        AppLogger.info(
            TAG,
            "唤醒声纹 ${"%.3f".format(score)} 阈值 ${"%.2f".format(threshold)} → " +
                (if (ok) "通过" else "拒绝"),
        )
        VoiceWakeState.trace(
            this,
            "唤醒声纹 ${"%.3f".format(score)} 阈值 ${"%.2f".format(threshold)} " +
                (if (ok) "通过" else "拒绝"),
        )
        return ok
    }

    /**
     * [T-voice-pause-voiceprint] Voiceprint gate for a pause phrase matched
     * while a task is running and nothing is being spoken.
     *
     * Rules mirror [passesWakeVoiceprint] deliberately: disabled voiceprint,
     * no template, a too-short sample or an failed verification all let the
     * phrase through so the owner is never locked out. With a template and a
     * usable clean sample the score must reach the same configured threshold.
     */
    private fun passesPauseVoiceprint(pcm: ShortArray): Boolean {
        if (!WakeWordSettings.voiceprintEnabled.value) {
            AppLogger.info(TAG, "暂停词声纹未启用，放行")
            return true
        }
        val gate = voiceprint
        if (!gate.hasTemplate()) {
            AppLogger.info(TAG, "暂停词声纹无模板，放行")
            return true
        }
        val seconds = pcm.size.toDouble() / WakeAudioCapture.SAMPLE_RATE
        if (seconds < WAKE_ENROLL_MIN_SECONDS) {
            AppLogger.info(TAG, "暂停词声纹跳过：音频仅 ${"%.1f".format(seconds)}s，放行")
            return true
        }
        val score = synchronized(voiceprintLock) { gate.verify(pcm) }
        if (score == null) {
            AppLogger.info(TAG, "暂停词声纹无法校验，放行")
            return true
        }
        val threshold = WakeWordSettings.voiceprintThreshold.value
        val ok = score >= threshold
        AppLogger.info(
            TAG,
            "暂停词声纹 ${"%.3f".format(score)} 阈值 ${"%.2f".format(threshold)} → " +
                (if (ok) "通过" else "拒绝"),
        )
        VoiceWakeState.trace(
            this,
            "暂停词声纹 ${"%.3f".format(score)} 阈值 ${"%.2f".format(threshold)} " +
                (if (ok) "通过" else "拒绝"),
        )
        return ok
    }

    /**
     * Enter the listening phase: the microphone is already open, the VAD
     * starts cutting the user's request out of it, and the window starts
     * running. No Activity is opened — the whole point is that the user
     * stays wherever they were.
     */
    private fun startConversation() {
        wakeConversationRunning = true
        // A new voice turn invalidates any "app already streamed this reply"
        // claim left by a normal app reply; the wake service owns this turn.
        VoiceOutputState.streamingReplyActive = false
        pendingModeSwitchNotice = null
        if (conversationState != ConversationState.IDLE) return
        conversationState = ConversationState.LISTENING
        conversationDeadline = SystemClock.elapsedRealtime() + conversationWindowMs
        conversationListeningSince = SystemClock.elapsedRealtime()
        voiceprintGraceUsed = 0
        // A fresh wake starts a fresh listening phase: no earlier renewal or
        // deadline exemption carries over.
        ownerVerifiedInWindow = false
        voiceprintExemptSegment = false
        ownerVerifiedAt = 0L
        lastOwnerProbeAt = 0L
        ownerMissCount = 0
        // [T-music-pause-on-voice] 音乐会被麦克风录进去，也会盖住「我在」和
        // 用户的请求：整段语音对话期间暂停，回到待命时再恢复。
        suspendPlaybackForConversation()
        // Every cycle starts with a clean echo window — the previous cycle's
        // acknowledgement must not make this cycle's first sentence look
        // like the assistant talking to itself.
        ackStartedAt = 0L
        ackEndedAt = 0L
        echoDeadline = 0L
        ackText = ""
        replyText = ""
        // The VAD is armed **immediately**. Arming it after the
        // acknowledgement would swallow the request: the user answers the
        // wake word while "我在" is still playing, and that audio is gone.
        // The assistant's own voice is filtered out by the echo window
        // instead (see [acknowledge] / [onUtterance]).
        installVad()
        startPreviewLoop()
        // Set the acknowledgement markers BEFORE arming the VAD and before
        // launching the coroutine: on a busy scheduler acknowledge() can be
        // delayed, and any TTS frame arriving in that gap would otherwise
        // be cut into the user's request and drag its voiceprint down.
        ackStartedAt = SystemClock.elapsedRealtime()
        ackPlaying = WakeWordSettings.toneEnabled.value
        publish(VoiceWakePhase.LISTENING, "正在聆听")
        AppLogger.info(TAG, "进入聆听状态 窗口=${conversationWindowMs / 1000}s")
        scope.launch { acknowledge() }
    }

    /**
     * Bind the TTS engine while the service waits for the wake word.
     *
     * Android's TTS engine is a separate process and a cold start costs
     * one to four seconds. Paying that at wake time means the
     * acknowledgement arrives *after* the user's request has already been
     * spoken — and the request is then thrown away with the echo guard.
     * Paying it here costs nothing: the engine is idle until it is needed.
     */
    private fun prewarmTts() {
        scope.launch {
            val speaker = com.openminis.app.speech.TextToSpeechManager()
            speaker.init(applicationContext)
            tts = speaker
            // [T-android-voice-synthesis-settings] Wake replies now speak
            // through ReadAloudPlayer; build its engine here too so the first
            // reply does not pay the 1-4 s cold bind.
            ensureReadAloud()
            val ready = withContext(Dispatchers.IO) { speaker.awaitReady() }
            AppLogger.info(TAG, "TTS 预热完成 ready=$ready")
        }
    }

    /**
     * Load the 28 MB speaker model while waiting for a wake word.
     *
     * Wake-time verification sits between the keyword and "我在"; loading
     * the model on that path would add seconds to the first wake after
     * every service start. Only prewarm when a template exists — otherwise
     * the first wake is enrolling, not verifying.
     */
    private fun prewarmVoiceprint() {
        if (!WakeWordSettings.voiceprintEnabled.value) return
        if (!voiceprint.hasTemplate()) return
        scope.launch(Dispatchers.IO) {
            val ready = voiceprint.ensureReady()
            AppLogger.info(TAG, "声纹模型预热完成 ready=$ready")
        }
    }

    /**
     * Say "我在" so the user knows the assistant is listening.
     *
     * The old behaviour was a 120 ms beep from `ToneGenerator`. A word is
     * unmistakable — you can tell from the next room whether the wake
     * word was heard — and it is spoken by the same engine that will
     * answer, so it also proves the TTS works before the request starts.
     */
    private suspend fun acknowledge(): Boolean {
        if (!WakeWordSettings.toneEnabled.value) {
            ackPlaying = false
            return false
        }
        val speaker = tts ?: com.openminis.app.speech.TextToSpeechManager().also {
            it.init(applicationContext)
            tts = it
        }
        val text = runCatching { getString(R.string.voice_wake_acknowledgement) }
            .getOrDefault(DEFAULT_ACKNOWLEDGEMENT)
        ackText = text
        AppLogger.info(TAG, "开始播报「$text」")
        val spoken = runCatching { WakeConversation.speakQuietly(speaker, text) }
            .getOrElse {
                AppLogger.info(TAG, "唤醒回应失败：${it.message}")
                false
            }
        ackPlaying = false
        ackEndedAt = SystemClock.elapsedRealtime()
        // Discard any segment the VAD opened from the very first TTS frame
        // before the gate took effect. Gating continues through echoDeadline
        // so the room's tail ring cannot start a request either.
        vad?.pause()
        // The room keeps ringing for a moment after the engine stops;
        // anything the microphone picked up until now is the assistant's
        // own voice.
        echoDeadline = ackEndedAt + ECHO_TAIL_MS
        AppLogger.info(TAG, "播报结束 spoken=$spoken 用时=${ackEndedAt - ackStartedAt}ms")
        // The listening window starts when the assistant can actually hear
        // the user: the acknowledgement itself is not listening time.
        if (conversationState == ConversationState.LISTENING) {
            conversationDeadline = ackEndedAt + conversationWindowMs
        }
        return spoken
    }

    private fun installVad() {
        val detector = WakeEnergyVad(
            onSpeechStart = {
                AppLogger.info(TAG, "检测到说话")
                VoiceWakeState.trace(this, "VAD 开始说话")
            },
            onSegment = { pcm ->
                AppLogger.info(TAG, "VAD 切出一句 ${pcm.size * 1000 / WakeAudioCapture.SAMPLE_RATE}ms")
                VoiceWakeState.trace(this, "VAD 切句 ${pcm.size * 1000 / WakeAudioCapture.SAMPLE_RATE}ms")
                // Bind the exemption to THIS segment's audio (see
                // [voiceprintExemptSegment]); flush() calls us synchronously.
                val exempt = voiceprintExemptSegment
                voiceprintExemptSegment = false
                scope.launch { onUtterance(pcm, exempt) }
            },
            onEvent = { line ->
                AppLogger.info(TAG, line)
                VoiceWakeState.trace(this, line)
            },
            // [T-voice-request-silence] A request is ended by the speaker
            // going quiet, not by a wall clock. Natural mid-sentence pauses
            // of half a second are normal in dictation; the old 600 ms cut
            // sent only the first half of a long request to the model. The
            // 8 s conversation deadline behaves the same way: it only expires
            // during silence (see handleConversationTick).
            minSilenceMs = { REQUEST_SILENCE_MS },
            maxSegmentMs = { REQUEST_MAX_SEGMENT_MS },
        )
        vad = detector
        engine?.onFrame = { frame, len ->
            // The microphone stays open for the whole conversation, but the
            // frames carrying the assistant's own "我在" are not the user's
            // request: feeding them made the request segment start with TTS
            // and fail the voiceprint (device log 2026-11-26: wake 0.55,
            // request 0.10). Feeding resumes the moment the acknowledgement
            // stops — NOT at echoDeadline, whose extra 700 ms silence ate
            // the first syllables of a user who answers immediately
            // (device log 11:15:52 wake → 11:15:54 first VAD frame).
            if (!ackPlaying) detector.feed(frame, len)
        }
    }

    private fun removeVad() {
        engine?.onFrame = null
        vad?.reset()
        vad = null
    }

    /**
     * [T-android-voice-live-preview] 聆听期间的实时识别预览。
     *
     * 只读：对最近 [PREVIEW_WINDOW_MS] 的音频做一次端侧识别，把结果写进
     * [VoiceWakeState] 供界面显示。不参与提交、不做声纹校验，也不改变
     * VAD 的切句与正式转写；识别失败或模型未就绪时保持上一帧。
     */
    private fun startPreviewLoop() {
        previewJob?.cancel()
        previewJob = scope.launch {
            while (isActive && conversationState == ConversationState.LISTENING) {
                delay(PREVIEW_INTERVAL_MS)
                if (conversationState != ConversationState.LISTENING) break
                // 预览是给界面看的：App 在后台时没人能看到，不值得每 700 ms
                // 跑一次端侧识别。
                if (!isAppForegroundNow()) continue
                // 「我在」播报期间麦克风里是助手自己的声音；回声尾巴也还没
                // 散尽。正式转写进行中也别抢同一个解码器。
                if (ackPlaying || utteranceBusy ||
                    SystemClock.elapsedRealtime() < echoDeadline
                ) {
                    continue
                }
                val recent = engine?.recentAudio(PREVIEW_WINDOW_MS) ?: continue
                if (recent.size < PREVIEW_MIN_SAMPLES) continue
                val text = withContext(Dispatchers.Default) {
                    SpeechRecognitionManager.previewTranscribe(recent)
                }
                if (conversationState == ConversationState.LISTENING &&
                    !text.isNullOrBlank()
                ) {
                    VoiceWakeState.updatePreview(text)
                }
            }
        }
    }

    private fun stopPreviewLoop() {
        previewJob?.cancel()
        previewJob = null
        VoiceWakeState.updatePreview("")
    }

    private fun isAppForegroundNow(): Boolean =
        (applicationContext as? MinisApp)?.isAppForeground() == true

    /**
     * Listen for "停一下 / 别说了" while a reply is playing.
     *
     * The microphone stays open during the reply (the engine is not stopped),
     * so the only missing piece is a VAD on the same frames. Barge-in cuts
     * shorter than a normal request: the audio is dominated by the
     * assistant's own voice, and the user expects the interruption to land
     * within a second or two.
     *
     * A wake-word hit in this window is deliberately dropped ([onWakeHit]):
     * that is the assistant's own voice leaking back into the microphone,
     * not the user — only the explicit stop phrase acts.
     */
    private fun installBargeInVad(reply: String) {
        val detector = WakeEnergyVad(
            onSpeechStart = {},
            onSegment = { pcm ->
                scope.launch { onBargeInSegment(pcm, reply) }
            },
            minSilenceMs = { BARGE_IN_SILENCE_MS },
            maxSegmentMs = { BARGE_IN_MAX_SEGMENT_MS },
        )
        bargeInVad = detector
        engine?.onFrame = { frame, len -> detector.feed(frame, len) }
    }

    private fun removeBargeInVad() {
        if (bargeInVad != null) engine?.onFrame = null
        bargeInVad?.reset()
        bargeInVad = null
    }

    /**
     * [T-voice-single-speak] 等端侧 announce 播完。
     *
     * 麦克风在这段时间里**没有关**：[installBargeInVad] 一直在跑，用户
     * 随时可以打断。这里等的是「播报结束」这个时机，播报一停（正常播完
     * 或被关键词打断）就立刻返回，回到普通聆听。
     *
     * 不用拍脑袋的固定延时 —— announce 是延迟起播（1.2 秒），一篇新闻
     * 摘要能念近一分钟。
     *
     * @return 三态结果：压根没起播 / 起播并结束 / 起播但等到上限仍未结束。
     *   后两者都必须阻止回退朗读正文，否则同一段话会被两路音频同时念。
     */
    private sealed interface AnnounceEnd {
        /** TTS 没有起播（失败或被静音）：可以回退到语音通道念正文。 */
        data object NeverStarted : AnnounceEnd

        /** 播报真正结束，或被停止词/唤醒词打断。 */
        data object Finished : AnnounceEnd

        /** 起播了，但等待上限内仍未结束：音频可能仍在响。 */
        data object StillPlaying : AnnounceEnd
    }

    private suspend fun awaitAnnouncePlaybackEnd(): AnnounceEnd {
        val started = withTimeoutOrNull(ANNOUNCE_START_WAIT_MS) {
            VoiceOutputState.isSpeaking.first { it }
        } ?: return AnnounceEnd.NeverStarted
        val ended = withTimeoutOrNull(ANNOUNCE_FINISH_WAIT_MS) {
            VoiceOutputState.isSpeaking.first { !it }
        } != null
        return if (ended) AnnounceEnd.Finished else AnnounceEnd.StillPlaying
    }

    /**
     * A segment captured while the assistant was speaking.
     *
     * The assistant's own voice is in the same microphone stream, so a
     * plain transcript is not enough: the match only acts on a short
     * command, and a transcript that is merely a fragment of the reply is
     * ignored as echo.
     */
    private suspend fun onBargeInSegment(pcm: ShortArray, reply: String) {
        if (destroying || bargeInBusy) return
        // [T-tts-barge-in] Two contexts install this detector: the wake
        // conversation while its own reply plays (REPLYING), and the idle
        // service while any read-aloud channel is audible. Both must accept
        // a stop command; every other state ignores the segment.
        val replying = conversationState == ConversationState.REPLYING
        val idleReadAloud = conversationState == ConversationState.IDLE
        if (!replying && !idleReadAloud) return
        if (!VoiceOutputState.isSpeaking.value) return
        bargeInBusy = true
        try {
            // No voiceprint gate here: the segment is a mixture of the
            // assistant's own voice and the user talking over it, and a
            // stop command is a local control, not a request that needs the
            // owner's identity. Echo is rejected by the reply-substring
            // check below instead.
            val raw = transcribeOffline(pcm) ?: return
            val text = WakeEcho.strip(
                raw,
                WakeWordSettings.wakeWordList(),
                ack = ackText,
            ) ?: return
            if (text.isBlank()) return
            // In the wake conversation the reference is the whole reply; for
            // an idle read-aloud channel it is the sentence currently on the
            // speaker, published by the player that owns the capsule.
            val echoSource = if (replying) reply else VoiceOutputState.currentSpeechText.value
            val normalized = WakeStopPhrase.normalize(text)
            if (normalized.length >= 2 &&
                WakeStopPhrase.normalize(echoSource).contains(normalized)
            ) {
                AppLogger.info(TAG, "忽略播报回声「$text」")
                return
            }
            if (!WakeStopPhrase.matches(text)) {
                AppLogger.info(TAG, "播报中听到「$text」，非停止指令")
                return
            }
            AppLogger.info(TAG, "检测到语音停止指令「$text」，中止播报")
            VoiceWakeState.trace(this, "停止播报：$text")
            stopSpeakingNow()
        } finally {
            bargeInBusy = false
        }
    }

    /**
     * Silence the reply. [handleUtterance] notices [speechStopRequested] when
     * its blocking speak returns and goes straight back to listening without
     * the usual echo guard.
     */
    private fun stopSpeakingNow() {
        speechStopRequested = true
        runCatching { tts?.stop() }
        // [T-android-voice-synthesis-settings] Wake replies may now be playing
        // through ReadAloudPlayer (cloud or system voice).
        runCatching { readAloud?.stop() }
        // [T-tts-barge-in] The cloud reply channel and local assistant
        // announcements play through ReadAloudPlayer, which this service's
        // own TTS cannot reach. Stop them all so the spoken stop command
        // silences whichever channel is audible.
        runCatching { VoiceOutputState.stopAllPlayers() }
        // Stop signals are real playback ends: no player will emit a completion
        // callback after stop(), so the global mirror must be cleared here or
        // the composer would keep showing the speaker and the conversation
        // would stay pinned in REPLYING forever.
        VoiceOutputState.isSpeaking.value = false
        VoiceOutputState.currentSpeechText.value = ""
        // Only a wake conversation owns the REPLYING phase. An idle read-aloud
        // interrupted by the wake word/stop phrase has no conversation to keep
        // in that phase; publishing it here would show a speaker that never
        // answered anything.
        if (conversationState != ConversationState.IDLE) {
            VoiceWakeState.update(this, VoiceWakePhase.REPLYING, "播报已停止")
        }
        AppLogger.info(TAG, "停止播报")
    }

    /**
     * One tick of the conversation state machine.
     *
     * The window that closes the conversation only runs while we are waiting
     * for the user: while the assistant is transcribing, thinking or talking,
     * the clock does not matter.
     */
    private suspend fun handleConversationTick(
        now: Long,
        enabled: Boolean,
        permission: Boolean,
    ) {
        // [T-voice-work-pause] KWS must keep matching pause phrases during
        // LISTENING and REPLYING, not only while TTS is audible. Normal wake
        // hits are still ignored outside IDLE; only the pause branch acts.
        // VERIFYING stays off: a second hit there would race the voiceprint.
        if (conversationState != ConversationState.VERIFYING) {
            engine?.setDetecting(true)
        }
        // [T-wake-reply-state] A reply that is still audible must never be
        // treated as a listening turn. Keep the overlay in REPLYING (speaker,
        // not microphone), hold the sleep window, and keep KWS armed for an
        // interrupt. Normal VAD/ASR resumes only in enterListening() after
        // the audio actually ends.
        if (conversationState == ConversationState.REPLYING &&
            VoiceOutputState.isSpeaking.value
        ) {
            if (now - lastDiagAt >= 1_000L) {
                lastDiagAt = now
                VoiceWakeState.trace(this, "REPLYING 播报中 KWS 待命")
            }
            conversationDeadline = maxOf(conversationDeadline, now + conversationWindowMs)
            engine?.setDetecting(true)
            return
        }
        // One diagnostic line per second: without it there is no way to tell
        // "the microphone was deaf" from "the user did not speak" from
        // "the voiceprint rejected the sentence" once the log has rotated.
        if (now - lastDiagAt >= 1_000L) {
            lastDiagAt = now
            val detector = vad
            val line = buildString {
                append("状态=")
                append(conversationState.name)
                append(" 麦克风=")
                append("%.0f".format(detector?.lastRms ?: 0.0))
                append(" VAD峰值=")
                append("%.0f".format(detector?.peakRms ?: 0.0))
                append(" 阈值=")
                append("%.0f".format(detector?.threshold ?: 0.0))
                append(" 底噪=")
                append("%.0f".format(detector?.floor ?: 0.0))
                append(if (detector?.isInSpeech == true) " 正在说话" else " 静音")
                append(" 帧=")
                append(detector?.frameCount ?: 0)
                append(" 剩余=")
                append(((conversationDeadline - now) / 1000).coerceAtLeast(0))
                append("s")
                if (conversationState == ConversationState.LISTENING) {
                    // Only meaningful inside a listening phase; VERIFYING、
                    // TRANSCRIBING 期间这个起点已经过期。
                    append(" 聆听=")
                    append((now - conversationListeningSince) / 1000)
                    append("s")
                }
            }
            AppLogger.info(TAG, line)
            VoiceWakeState.trace(this, line)
        }
        // [T-voice-wake-owner-pause] The request ends when the OWNER's
        // voiceprint has not passed for a full second — not when the room is
        // acoustically quiet. The owner defined it this way: in a car the
        // background never satisfies an energy-silence test, so the energy
        // VAD could only end the request on its 60 s safety valve (device log
        // 2026-11-26 15:39 / 15:41 / 15:46: `VAD 切句 60000ms 原因=上限`),
        // while the same sentences transcribe fine with the voiceprint off.
        //
        // Runs from the start of the listening phase. It used to wait for
        // [ownerVerifiedInWindow], which only the deadline renewal sets — so a
        // short request ("导航回家", 1.5 s) never got a passing probe, the VAD
        // never cut it in road noise, and the 8 s deadline judged a tail of
        // pure road noise and dropped the whole request: the original bug.
        // A pause is still only declared after at least one passing probe
        // ([ownerVerifiedAt] > 0), so road noise before the owner speaks is
        // never delivered on its own.
        if (conversationState == ConversationState.LISTENING &&
            WakeWordSettings.voiceprintEnabled.value &&
            now - lastOwnerProbeAt >= OWNER_PROBE_INTERVAL_MS
        ) {
            val detector = vad
            // Before the owner is confirmed, judge as much of the segment as
            // the VAD offers (a short segment whole) — the best chance to
            // recognise the owner in noise. After that, judge only the
            // newest audio, so the moment the owner stops is actually seen.
            val tail = if (ownerVerifiedInWindow) {
                detector?.currentSegmentRecentPcm(OWNER_PAUSE_TAIL_MS)
            } else {
                detector?.currentSegmentTailPcm(WakeListenWindowPolicy.RENEW_TAIL_MS)
            }
            if (tail != null) {
                lastOwnerProbeAt = now
                val score = withContext(Dispatchers.IO) {
                    synchronized(voiceprintLock) { voiceprint.verify(tail) }
                }
                if (conversationState != ConversationState.LISTENING) return
                val threshold = WakeWordSettings.voiceprintThreshold.value
                if (score != null && score >= threshold) {
                    if (!ownerVerifiedInWindow) {
                        AppLogger.info(TAG, "聆听中声纹确认本人 score=%.2f".format(score))
                        VoiceWakeState.trace(this, "聆听中确认本人 ${"%.2f".format(score)}")
                    }
                    ownerVerifiedInWindow = true
                    ownerVerifiedAt = now
                    ownerMissCount = 0
                    // The owner is talking: the silence window must not
                    // expire under a sentence that is still going.
                    conversationDeadline = maxOf(conversationDeadline, now + conversationWindowMs)
                } else if (score != null &&
                    ownerVerifiedAt > 0L &&
                    ++ownerMissCount >= OWNER_PAUSE_MIN_MISSES &&
                    now - ownerVerifiedAt >= OWNER_PAUSE_MS
                ) {
                    // Long enough, and several probes in a row, without a
                    // passing verdict: the request is over. Hand the whole
                    // buffered segment over — it contains the audio that did
                    // verify earlier.
                    voiceprintExemptSegment = true
                    if (detector?.flush() == true) {
                        conversationDeadline = now + FLUSH_GRACE_MS
                        // Log the pause BEFORE resetting the anchor: resetting
                        // first makes `now - ownerVerifiedAt` print device
                        // uptime instead of how long the owner had stopped.
                        AppLogger.info(
                            TAG,
                            "声纹 %.2f 超过 %dms 未再通过，结束请求并交付缓冲".format(
                                score,
                                now - ownerVerifiedAt,
                            ),
                        )
                        VoiceWakeState.trace(
                            this,
                            "声纹停顿 ${now - ownerVerifiedAt}ms，交付请求",
                        )
                        ownerMissCount = 0
                        ownerVerifiedAt = 0L
                        return
                    }
                    voiceprintExemptSegment = false
                }
            }
        }
        when {
            !enabled -> {
                abortConversation("功能已关闭")
                stopEngine()
                publish(VoiceWakePhase.OFF, "语音唤醒已关闭")
            }
            !permission -> {
                abortConversation("麦克风权限被收回")
                publish(VoiceWakePhase.ERROR, "需要麦克风权限")
            }
            conversationState == ConversationState.LISTENING &&
                WakeListenWindowPolicy.listeningExpired(conversationListeningSince, now) -> {
                AppLogger.info(TAG, "聆听已达 ${WakeListenWindowPolicy.MAX_LISTENING_MS / 1000}s 上限，回到待命")
                VoiceWakeState.trace(this, "聆听上限到点，回到待命")
                sleepConversation()
            }
            conversationState == ConversationState.LISTENING &&
                VoiceOutputState.isSpeaking.value -> {
                // [T-wake-listen-after-speech] Something is being spoken over
                // the window (a late announce, a streamed sentence): the user
                // cannot answer yet, so the sleep window must not run out.
                conversationDeadline = maxOf(conversationDeadline, now + conversationWindowMs)
            }
            conversationState == ConversationState.LISTENING && now > conversationDeadline -> {
                // A segment may have been cut and handed to the recogniser
                // just before the clock ran out. Let that transcription
                // finish before deciding the window failed: otherwise the
                // sleep below flips the state and handleUtterance() throws
                // away a sentence that was already being understood
                // (device log 2026-11-26 10:29: 「识别期间状态已变，丢弃 4580ms」).
                // Bounded by the transcriber's own timeout/retry budget —
                // the extra deadline here only covers a stuck callback.
                if (utteranceBusy || pendingUtterances.isNotEmpty()) {
                    if (now < conversationDeadline + WINDOW_TRANSCRIBE_GRACE_MS) return
                    AppLogger.info(TAG, "识别超时未返回，窗口到点按失败处理")
                }
                // [T-voice-window-voiceprint] The window is a SILENCE window,
                // but only the OWNER's voice renews it. e2c0667 renewed on
                // `isInSpeech` alone, and energy VAD calls a fan or a TV
                // "speech" — the window then renewed itself forever (device
                // log 2026-11-22: 138 次「正在说话」, 30 s → 5 min). The
                // expiry runs the voiceprint once on the buffered tail:
                // pass renews, "could not judge" gets a bounded grace.
                //
                // [T-voice-wake-sleep-on-fail] Owner, 2026-11-22: a failed
                // verdict sleeps right away. 702e429 used to hand the buffered
                // segment over once and add FLUSH_GRACE_MS on top, so the
                // music playing in the room was flushed into the chat and the
                // microphone stayed open for 28–48 s (log 16:58:21 /
                // 16:59:39 「唤醒命令进入当前会话」). A long sentence is kept
                // alive by the Renew branch, so nothing is delivered here.
                val detector = vad
                if (!WakeWordSettings.voiceprintEnabled.value) {
                    // A user who turned the voiceprint off keeps the
                    // pre-e2c0667 flush/sleep behaviour, with the hard cap
                    // as the backstop.
                    if (detector?.flush() == true) {
                        conversationDeadline = now + FLUSH_GRACE_MS
                        AppLogger.info(TAG, "窗口到点，但 VAD 里还有半句，先处理")
                    } else {
                        sleepConversation()
                    }
                    return
                }
                val tail = detector?.currentSegmentTailPcm(WakeListenWindowPolicy.RENEW_TAIL_MS)
                val score = if (tail != null) {
                    withContext(Dispatchers.IO) {
                        synchronized(voiceprintLock) { voiceprint.verify(tail) }
                    }
                } else {
                    null
                }
                if (conversationState != ConversationState.LISTENING) return // 判定期间状态已变
                val threshold = WakeWordSettings.voiceprintThreshold.value
                when (val d = WakeListenWindowPolicy.decide(
                    hasSpeech = tail != null,
                    score = score,
                    threshold = threshold,
                    graceUsed = voiceprintGraceUsed,
                )) {
                    is WakeListenWindowPolicy.Decision.Renew -> {
                        conversationDeadline = now + conversationWindowMs
                        voiceprintGraceUsed = 0
                        // The owner is talking in this phase. Remember it: a
                        // noisy room can keep the sentence from ever being
                        // cut, and the next deadline may only see the room
                        // in its tail (see [ownerVerifiedInWindow]).
                        ownerVerifiedInWindow = true
                        ownerVerifiedAt = now
                        AppLogger.info(
                            TAG,
                            "声纹续期 score=%.2f 阈值=%.2f，再听 ${conversationWindowMs / 1000}s".format(
                                d.score,
                                threshold,
                            ),
                        )
                        VoiceWakeState.trace(this, "声纹续期 ${"%.2f".format(d.score)}")
                    }
                    is WakeListenWindowPolicy.Decision.NullGrace -> {
                        voiceprintGraceUsed = d.attempt
                        conversationDeadline = now + conversationWindowMs
                        AppLogger.info(
                            TAG,
                            "声纹无法校验（第 ${d.attempt}/${WakeListenWindowPolicy.MAX_VOICEPRINT_GRACE} 次），" +
                                "再给一个 ${conversationWindowMs / 1000}s 聆听窗口",
                        )
                        VoiceWakeState.trace(this, "声纹无法校验 ${d.attempt}")
                    }
                    WakeListenWindowPolicy.Decision.Sleep -> {
                        val bufferedMs = detector?.bufferedSegmentMs ?: 0
                        when {
                            tail == null -> {
                                AppLogger.info(TAG, "窗口到点，没有本人语音，回到待命")
                                VoiceWakeState.trace(this, "窗口到点，无本人语音，休眠")
                            }
                            score == null -> {
                                AppLogger.info(
                                    TAG,
                                    "窗口到点，声纹仍无法校验（宽限已用尽 " +
                                        "${WakeListenWindowPolicy.MAX_VOICEPRINT_GRACE} 次），" +
                                        "丢弃缓冲 ${bufferedMs}ms，回到待命",
                                )
                                VoiceWakeState.trace(this, "窗口到点，声纹无法校验，丢弃 ${bufferedMs}ms")
                            }
                            else -> {
                                // The tail failed, but this phase already
                                // verified the owner earlier. In a noisy car
                                // the VAD never ends the sentence, so the
                                // tail at the deadline is road noise while
                                // the real request sits earlier in the same
                                // buffer (device log 2026-11-26 13:01–13:16:
                                // renew 0.81 → deadline 0.18, five times).
                                // Hand the buffered request over instead of
                                // discarding it; the same sentences transcribe
                                // fine with the voiceprint switch off.
                                if (ownerVerifiedInWindow) voiceprintExemptSegment = true
                                if (ownerVerifiedInWindow && detector?.flush() == true) {
                                    conversationDeadline = now + FLUSH_GRACE_MS
                                    AppLogger.info(
                                        TAG,
                                        "窗口到点，尾部声纹 %.2f 未通过但本窗口已确认本人，交付缓冲 %dms".format(
                                            score,
                                            bufferedMs,
                                        ),
                                    )
                                    VoiceWakeState.trace(
                                        this,
                                        "窗口到点，本人已确认，交付 ${bufferedMs}ms",
                                    )
                                    return
                                }
                                voiceprintExemptSegment = false
                                AppLogger.info(
                                    TAG,
                                    "窗口到点，声纹未通过 score=%.2f/阈值=%.2f，丢弃缓冲 %dms，回到待命".format(
                                        score,
                                        threshold,
                                        bufferedMs,
                                    ),
                                )
                                VoiceWakeState.trace(
                                    this,
                                    "窗口到点，声纹 ${"%.2f".format(score)} 未通过，丢弃 ${bufferedMs}ms",
                                )
                            }
                        }
                        sleepConversation()
                    }
                }
            }
            conversationState == ConversationState.VERIFYING && now > conversationDeadline -> {
                // The voiceprint verdict never came back — its coroutine
                // was lost or stuck. Fall back to standby instead of
                // parking in VERIFYING forever with no way to wake again.
                conversationState = ConversationState.IDLE
                AppLogger.info(TAG, "声纹校验超时，回到待命")
                VoiceWakeState.trace(this, "声纹校验超时，回到待命")
                publish(VoiceWakePhase.WAITING, "等待唤醒词「${WakeWordSettings.wakeWord.value}」")
                engine?.setDetecting(true)
            }
        }
    }

    /**
     * A finished utterance.
     *
     * The voiceprint decides whether this was the owner. A stranger's
     * sentence is dropped and the assistant keeps waiting — if nothing
     * passes the gate before the window closes, it goes back to sleep.
     */
    private suspend fun onUtterance(pcm: ShortArray, voiceprintExempt: Boolean = false) {
        if (conversationState != ConversationState.LISTENING || destroying) return
        // One turn at a time: the transcription takes a second or two, and a
        // second segment cut in the meantime would race it for the recogniser.
        // Queue it instead of dropping it: the first segment is usually the
        // assistant's own "我在", and the queued one is the actual request.
        if (utteranceBusy) {
            if (pendingUtterances.size >= MAX_PENDING_UTTERANCES) {
                // [T-voice-wake-queue-log] The queue used to drop the oldest
                // segment silently, so a lost sentence left no trace at all
                // and the transcript simply skipped a request. Say it out
                // loud — a dropped utterance is a bug the user has to see.
                val dropped = pendingUtterances.removeFirst().first
                val droppedMs = dropped.size * 1000 / WakeAudioCapture.SAMPLE_RATE
                AppLogger.info(TAG, "语音队列已满，丢弃最早一句 ${droppedMs}ms")
                VoiceWakeState.trace(this, "语音队列已满，丢弃最早一句 ${droppedMs}ms")
            }
            pendingUtterances.addLast(pcm to voiceprintExempt)
            AppLogger.info(TAG, "上一句还在处理，先排队（${pendingUtterances.size}）")
            VoiceWakeState.trace(this, "语音排队 ${pendingUtterances.size}")
            return
        }
        utteranceBusy = true
        try {
            var segment: Pair<ShortArray, Boolean>? = pcm to voiceprintExempt
            while (segment != null &&
                conversationState == ConversationState.LISTENING &&
                !destroying
            ) {
                handleUtterance(segment.first, segment.second)
                segment = if (conversationState == ConversationState.LISTENING) {
                    pendingUtterances.removeFirstOrNull()
                } else {
                    null
                }
            }
        } finally {
            utteranceBusy = false
            // Anything left was captured for a state that no longer listens.
            pendingUtterances.clear()
        }
    }

    private suspend fun handleUtterance(pcm: ShortArray, voiceprintExempt: Boolean) {
        if (conversationState != ConversationState.LISTENING || destroying) {
            // [T-voice-wake-queue-log] The audio was captured but the state
            // moved on before it could be transcribed (the window closed, or
            // the assistant started replying). This used to return silently,
            // so the transcript simply skipped a request with no trace of it
            // anywhere — the device log showed a captured segment with no
            // matching recognition line at all.
            val ms = pcm.size * 1000 / WakeAudioCapture.SAMPLE_RATE
            AppLogger.info(TAG, "收到片段但当前不处于聆听状态，丢弃 ${ms}ms")
            VoiceWakeState.trace(this, "收到片段但状态已变，丢弃 ${ms}ms")
            return
        }
        val now = SystemClock.elapsedRealtime()
        // The segment was cut while the assistant was still saying "我在" —
        // the audio carries the assistant's own voice.
        //
        // It used to be thrown away here, and that is exactly why "唤醒后说
        // 话没有反应": the user starts talking while the acknowledgement is
        // still in the air, so the *request* was the segment that got
        // dropped. Now the segment is transcribed, the echo is stripped from
        // the transcript, and only a segment that contains nothing but the
        // echo is ignored.
        // `echoDeadline` is only known once the acknowledgement has ended;
        // a segment cut *while* it is still playing (the user starts talking
        // over "我在") must be in the echo window too. Otherwise the
        // assistant's own words are sent back to it as a request.
        val overlapsAck = ackStartedAt > 0L && (ackPlaying || now < echoDeadline)
        val raw = transcribeOffline(pcm)
        // [T-voice-wake-sleep-on-fail] The listening window may have closed
        // while this segment was being transcribed (voiceprint failed →
        // standby), or the user may already have woken a fresh conversation.
        // Audio from an older listening phase must not resurrect a
        // conversation or hijack the new one.
        if (conversationState != ConversationState.LISTENING || destroying) {
            val ms = pcm.size * 1000 / WakeAudioCapture.SAMPLE_RATE
            AppLogger.info(TAG, "识别期间状态已变，丢弃 ${ms}ms")
            VoiceWakeState.trace(this, "识别期间状态已变，丢弃 ${ms}ms")
            return
        }
        if (raw.isNullOrBlank()) {
            AppLogger.info(TAG, "识别结果为空，继续聆听")
            VoiceWakeState.trace(this, "识别结果为空，继续聆听")
            // The VAD is still armed and the state is still LISTENING, so
            // the next sentence is picked up right away. The window is NOT
            // renewed: an empty transcript is not a voice, so the original
            // deadline stands ("8 秒内没有通过声纹的语音就休眠").
            return
        }
        val withoutWake = WakeEcho.strip(raw, WakeWordSettings.wakeWordList())
        if (overlapsAck &&
            (WakeEcho.isOnly(raw, ackText) || WakeEcho.isOnly(withoutWake, ackText))
        ) {
            AppLogger.info(TAG, "只有助手自己的回应「$raw」，继续聆听")
            VoiceWakeState.trace(this, "只有助手自己的回应")
            return
        }
        // [T-voice-translate] The translation mode deliberately has NO
        // voiceprint: a face-to-face conversation must translate whoever
        // speaks. Decide before the gate so the ordinary path keeps its
        // existing owner check byte-for-byte; never cache the mode outside
        // this turn, so exiting translation restores the gate immediately.
        val translateSession = runCatching {
            com.openminis.app.speech.wake.WakeConversation.ensureSession(this)
        }.getOrNull()
        val translating = translateSession != null &&
            ChatModeStore.modeFor(translateSession) == ChatMode.TRANSLATE
        // [T-voice-translate-window] Keep the window selector accurate without
        // caching a mode anywhere else.
        translateSessionId = if (translating) translateSession else null
        if (translating && handleTranslateUtterance(translateSession!!, raw)) return

        // A segment released by the deadline after this phase already
        // verified the owner (the flag travels with the segment, see
        // [voiceprintExemptSegment]): its edges are room noise, so a
        // whole-segment re-check here would drop exactly the request the
        // deadline / owner-pause path just saved.
        // [T-voiceprint-offmain-utterance] SpeakerEmbeddingExtractor.compute
        // is a synchronous native call (240 ms mainStall measured on device).
        // The wake path already computes on IO; do the same here before the
        // transcript is handed to recognition. State is re-checked right
        // below in case the conversation moved on during the computation.
        val voiceprintPassed = if (voiceprintExempt) true else withContext(Dispatchers.IO) {
            passesVoiceprint(pcm)
        }
        if (!voiceprintPassed) {
            AppLogger.info(TAG, "声纹不通过，忽略这句话")
            VoiceWakeState.trace(this, "声纹不通过，忽略")
            publish(VoiceWakePhase.LISTENING, "等待本人说话")
            return
        }
        // The voiceprint check can take a moment too; do not clobber a state
        // that moved on in the meantime (standby or a new wake).
        if (conversationState != ConversationState.LISTENING || destroying) {
            val ms = pcm.size * 1000 / WakeAudioCapture.SAMPLE_RATE
            AppLogger.info(TAG, "声纹判定期间状态已变，丢弃 ${ms}ms")
            VoiceWakeState.trace(this, "声纹判定期间状态已变，丢弃 ${ms}ms")
            return
        }

        conversationState = ConversationState.REPLYING
        // [T-wake-reply-state] This voice turn owns its reply audio until it
        // returns to listening; the chat VM must not stream the same reply.
        wakeConversationRunning = true
        VoiceOutputState.streamingReplyActive = false
        // A request was accepted; queued segments were captured for the
        // listening phase and must not be answered after this turn.
        pendingUtterances.clear()
        removeVad()
        publish(VoiceWakePhase.THINKING, "识别中")

        val text = WakeEcho.strip(raw, WakeWordSettings.wakeWordList(), ack = ackText)
        // The app may have come to the foreground (or the feature was
        // switched off) while the transcription was running.
        if (conversationState != ConversationState.REPLYING) return
        if (text.isNullOrBlank()) {
            AppLogger.info(TAG, "识别结果为空，继续聆听")
            resumeListening(renewWindow = false)
            return
        }
        AppLogger.info(TAG, "识别结果：$text")
        VoiceWakeState.trace(this, "识别：$text")

        // 如果当前有一张本地写操作确认卡，这句话可能是「确认/取消」。
        // 必须先问桥：否则唤醒链路会把它当成新消息发到语音会话，卡片仍挂着。
        val bridgeResolution = com.openminis.app.assistant.execution.LocalConfirmationBridge
            .resolve(text)
        if (bridgeResolution != null) {
            // 结果播报由卡片所在会话负责（「已创建日程…」「已取消」）。
            // 这里只给一声很短的应答，避免两个 TTS 实例同时说话。
            val phrase = when (bridgeResolution) {
                com.openminis.app.assistant.execution.LocalConfirmationBridge.Resolution.CONFIRM ->
                    "好"
                com.openminis.app.assistant.execution.LocalConfirmationBridge.Resolution.CANCEL ->
                    null
            }
            AppLogger.info(TAG, "确认卡由唤醒语音处理：$bridgeResolution")
            VoiceWakeState.trace(this, "确认卡：$bridgeResolution")
            publish(VoiceWakePhase.REPLYING, if (phrase != null) "已确认" else "已取消")
            if (phrase != null) {
                val speaker = tts ?: com.openminis.app.speech.TextToSpeechManager().also {
                    it.init(applicationContext)
                    tts = it
                }
                WakeConversation.speakQuietly(speaker, phrase)
            }
            if (conversationState == ConversationState.REPLYING) {
                delay(ECHO_GUARD_MS)
                resumeListening()
            }
            return
        }

        val sessionId = runCatching { WakeConversation.ensureSession(this) }.getOrNull()
        if (sessionId == null) {
            AppLogger.info(TAG, "无法创建语音会话，放弃本轮")
            sleepConversation()
            return
        }

        // [T-android-chat-mode] 语音模式口令：命中就不进模型，直接切换这个
        // 语音会话的模式，回一句短提示后继续聆听。这是语音场景的主通道，
        // 确定性、零延迟；模型自己的 switch_mode 只做兜底。
        com.openminis.app.assistant.routing.ChatModeCommand.parse(text)?.let { target ->
            val current = com.openminis.app.data.ChatModeStore.modeFor(sessionId)
            val changed = current != target
            if (changed) {
                com.openminis.app.data.ChatModeStore.apply(this, sessionId, target)
            }
            // [T-voice-translate-window] Entering translation makes the very
            // next listening window the longer one (including the entry
            // prompt's); leaving it restores the normal window immediately.
            translateSessionId = if (target == ChatMode.TRANSLATE) sessionId else null
            AppLogger.info(TAG, "模式口令：${target.wireValue} changed=$changed")
            VoiceWakeState.trace(this, "模式切换 ${target.wireValue} changed=$changed")
            publish(VoiceWakePhase.REPLYING, "切换模式")
            val phrase = when {
                !changed -> "已经是" + when (target) {
                    com.openminis.app.data.model.ChatMode.CHAT -> "闲聊"
                    com.openminis.app.data.model.ChatMode.TRANSLATE -> "翻译"
                    else -> "助手"
                } + "模式了"
                target == com.openminis.app.data.model.ChatMode.CHAT -> "好，进入闲聊"
                target == com.openminis.app.data.model.ChatMode.TRANSLATE -> {
                    // [T-translate-text-path] 目标语言挪到进程级单例，文本路径
                    // 读同一份；进入翻译模式时回到自动方向。
                    com.openminis.app.data.TranslateTargetStore.reset()
                    // [T-voice-translate-dir] Default is bidirectional, so the
                    // prompt must say so instead of naming one target language.
                    "好，进入翻译模式。说中文译成英文，说英文译成中文"
                }
                else -> "好，切回助手"
            }
            if (target == com.openminis.app.data.model.ChatMode.TRANSLATE) {
                // [T-voice-translate] The whole mode must sound like ONE
                // cloud voice — including its entry/exit prompts.
                speakCloud(phrase)
                if (conversationState == ConversationState.REPLYING) {
                    resumeListening()
                }
                return
            }
            val speaker = tts ?: com.openminis.app.speech.TextToSpeechManager().also {
                it.init(applicationContext)
                tts = it
            }
            WakeConversation.speakQuietly(speaker, phrase)
            if (conversationState == ConversationState.REPLYING) {
                delay(ECHO_GUARD_MS)
                resumeListening()
            }
            return
        }

        publish(VoiceWakePhase.THINKING, "思考中")
        // [T-voice-single-speak] 一轮语音只播一次。快路径命中时端侧 announce
        // 会播真实结果，这时模型返回的文本（快路径写进聊天的气泡标题）就
        // 不该再念一遍。标记的粒度是「这一轮 ask()」。
        VoiceTurnSpeech.beginTurn()
        // A new turn starts un-paused. A pause that lands while ask() is
        // running sets this flag and is consumed when ask() returns.
        workPausedThisTurn = false
        // [T-voice-work-pause] A long assistant turn has no speech to interrupt,
        // so let the same KWS engine keep matching pause phrases while
        // ask() drains tools and queries.
        engine?.setDetecting(true)
        // [T-voice-single-speak] endTurn() 会把「本轮已播报」的标记清掉，
        // 所以让它把标记交回来 —— 事后再去读就永远是 false，抑制分支形同
        // 虚设。
        var announcedThisTurn = false
        val reply = try {
            WakeConversation.ask(this, sessionId, text)
        } finally {
            announcedThisTurn = VoiceTurnSpeech.endTurn()
        }
        if (conversationState != ConversationState.REPLYING) return
        if (workPausedThisTurn) {
            workPausedThisTurn = false
            // "已暂停" was already spoken by onPausePhraseHit. Never fall back
            // to the cancelled turn's reply text.
            return
        }

        // [T-chat-mode-voice-notice] The model switched from chat to assistant
        // by itself. Say so before the reply — the chip alone is silent and a
        // voice user cannot see it.
        pendingModeSwitchNotice?.let { notice ->
            pendingModeSwitchNotice = null
            AppLogger.info(TAG, "模式切换通知：$notice")
            VoiceWakeState.trace(this, "模式切换通知：$notice")
            engine?.setDetecting(true)
            val speaker = tts ?: com.openminis.app.speech.TextToSpeechManager().also {
                it.init(applicationContext)
                tts = it
            }
            WakeConversation.speakQuietly(speaker, notice)
        }

        // [T-voice-single-speak] 端侧已经播过真实结果 → 抑制模型文本的
        // 朗读，只播一次。
        //
        // 这个判断必须在「回复为空」之前：快路径命中时 ask() 经常返回空
        // （结果已经在端侧播了，模型没有正文可回）。先按空回复处理的话，
        // 这里会直接 sleepConversation() 退出对话轮次，而 announce 还要
        // 1.2 秒才起播 —— 播报期间没有 barge-in，停止词最长 60 秒失效。
        if (announcedThisTurn) {
            AppLogger.info(TAG, "端侧已播报结果，抑制模型文本朗读")
            VoiceWakeState.trace(this, "voice: speak suppressed reason=announce-already-spoke")
            replyText = reply.orEmpty()
            // 上一轮的停止标记不能带到这一轮（否则日志会误报「被中止」）。
            speechStopRequested = false
            // [T-wake-reply-state] KWS stays armed for the whole reply so the
            // user can interrupt with the wake word, not only a stop phrase.
            engine?.setDetecting(true)
            // [T-voice-single-speak] barge-in 照旧装上：播报期间麦克风一直
            // 开着，用户随时可以说「停一下 / 别说了」把这句打断 —— 这条
            // 保护不能因为抑制了模型朗读就丢掉。
            installBargeInVad(replyText)
            // 等播报**结束**再回到普通聆听：播完，或者被停止词/唤醒词打断，
            // 都会立刻返回。等的不只是延迟起播（1.2 秒），新闻摘要能念近一
            // 分钟 —— 这期间断开的是普通 VAD，不是麦克风。
            when (awaitAnnouncePlaybackEnd()) {
                AnnounceEnd.Finished -> {
                    removeBargeInVad()
                    if (speechStopRequested) {
                        AppLogger.info(TAG, "端侧播报被用户中止，直接回到聆听")
                    }
                    if (conversationState != ConversationState.REPLYING) return
                    resumeListening()
                    return
                }
                AnnounceEnd.StillPlaying -> {
                    // [T-voice-single-speak] The announce is STILL audible.
                    // Never fall through to the model reply channel here —
                    // that is the double-reading bug. Keep REPLYING and wait
                    // on the real audio end (barge-in can cut it short).
                    AppLogger.info(TAG, "端侧播报超时未完，保持回复态等待真正静音")
                    VoiceWakeState.trace(this, "voice: announce timeout, still playing")
                    val limit = SystemClock.elapsedRealtime() + ANNOUNCE_FINISH_WAIT_MS
                    while (VoiceOutputState.isSpeaking.value &&
                        SystemClock.elapsedRealtime() < limit &&
                        conversationState == ConversationState.REPLYING
                    ) {
                        delay(100)
                    }
                    removeBargeInVad()
                    if (speechStopRequested) {
                        AppLogger.info(TAG, "端侧播报被用户中止，直接回到聆听")
                    }
                    if (conversationState != ConversationState.REPLYING) return
                    resumeListening()
                    return
                }
                AnnounceEnd.NeverStarted -> {
                    removeBargeInVad()
                    // announce 根本没播出来（TTS 引擎失败、被静音丢弃）：没有重复
                    // 风险，回退到下面的语音通道念正文。
                    AppLogger.info(TAG, "端侧播报未开始，回退朗读正文")
                    VoiceWakeState.trace(this, "voice: announce never started")
                    delay(ECHO_GUARD_MS)
                }
            }
        }

        if (reply.isNullOrBlank()) {
            AppLogger.info(TAG, "本轮没有拿到可朗读的回复")
            VoiceWakeState.trace(this, "本轮没有回复")
            sleepConversation()
            return
        }

        // [T-wake-reply-state] The chat VM may already be streaming this same
        // reply aloud in the app. Speaking it again here is the "two voices"
        // bug: keep the REPLYING phase for the UI, but let the app's reader
        // own the audio and wait for it to finish.
        if (VoiceOutputState.streamingReplyActive) {
            VoiceWakeState.update(this, VoiceWakePhase.REPLYING, "回复中")
            VoiceWakeState.trace(this, "回复：${reply.take(80)}")
            AppLogger.info(TAG, "App 内流式朗读已接手，跳过重复播报")
            VoiceWakeState.trace(this, "voice: streamed by app, skip duplicate speak")
            val limit = SystemClock.elapsedRealtime() + ANNOUNCE_FINISH_WAIT_MS
            while (VoiceOutputState.streamingReplyActive &&
                SystemClock.elapsedRealtime() < limit &&
                conversationState == ConversationState.REPLYING
            ) {
                delay(100)
            }
            if (conversationState != ConversationState.REPLYING) return
            resumeListening()
            return
        }

        publish(VoiceWakePhase.REPLYING, "回复中")
        VoiceWakeState.trace(this, "回复：${reply.take(80)}")
        replyText = reply
        speechStopRequested = false
        // [T-voice-single-speak] 只念最终答案：快路径的气泡标题（「✅
        // Weather」）是给眼睛看的，念出来既没信息量又和端侧播报重复。
        // 剥完不剩什么就不念，保持安静。
        val spoken = VoiceSpeechText.speakable(reply)
        if (spoken.isBlank()) {
            AppLogger.info(TAG, "回复只有气泡标题，没有可朗读的正文")
            VoiceWakeState.trace(this, "voice: speak suppressed reason=title-only")
            if (conversationState != ConversationState.REPLYING) return
            resumeListening()
            return
        }
        // [T-wake-reply-state] Listen for the wake word as well as the stop
        // phrase while this reply is audible. If playback fails, restore the
        // KWS-only state before returning to listening.
        engine?.setDetecting(true)
        installBargeInVad(spoken)
        // [T-android-voice-synthesis-settings] Provider-first, system fallback,
        // blocking until the audio ends — the same routing chat read-aloud
        // uses, so the Settings choice governs wake replies too.
        val player = ensureReadAloud()
        val spoke = if (player != null) {
            // Same 600-character trim as the old wake narration: a background
            // conversation should not monologue for minutes.
            runCatching { player.speakBlocking(spoken.take(WakeConversation.MAX_SPEECH_CHARS)) }
                .onFailure { AppLogger.info(TAG, "朗读播放失败：${it.message}") }
                .getOrDefault(false)
        } else {
            // Last resort: the service's own engine, exactly as before.
            val speaker = tts ?: com.openminis.app.speech.TextToSpeechManager().also {
                it.init(applicationContext)
                tts = it
            }
            WakeConversation.speak(speaker, spoken)
        }
        removeBargeInVad()
        // [T-wake-reply-state] Barge-in VAD had ownership of engine.onFrame;
        // releasing it must not leave the KWS starved (its own callback is
        // installed by WakeWordEngine on the capture thread, so this only
        // removes our secondary consumer).
        if (!spoke) {
            AppLogger.info(TAG, "回复未能播报，继续聆听")
            VoiceWakeState.trace(this, "回复未能播报")
        } else {
            // [T-wake-reply-interrupt] Positive counterpart of the line above:
            // speakBlocking now really waits for the audio, so this proves
            // from the log that the reply was audible — and that barge-in
            // stayed armed until playback ended.
            AppLogger.info(TAG, "回复已播报")
        }
        if (conversationState != ConversationState.REPLYING) return

        // The window is renewed after the reply: the user may well have
        // more to say.
        if (speechStopRequested) {
            AppLogger.info(TAG, "播报被用户中止，直接回到聆听")
        } else {
            delay(ECHO_GUARD_MS)
        }
        resumeListening()
    }

    // ---------------------------------------------------------- translation mode

    // [T-translate-text-path] 目标语言的唯一真相已挪到进程级
    // com.openminis.app.data.TranslateTargetStore：聊天页文本路径与语音
    // 路径必须看到同一个值（语音说「翻成日语」后打字也译成日语）。这里不再
    // 保留私有副本，否则两份状态会各说各话。

    /**
     * Handle one utterance while the session is in translation mode.
     *
     * @return true when this utterance was consumed (target-language command,
     *   translation, or a translated failure notice). False falls through to
     *   the normal path — used for phrases that must still switch modes.
     */
    private suspend fun handleTranslateUtterance(sessionId: String, raw: String): Boolean {
        val text = WakeEcho.strip(raw, WakeWordSettings.wakeWordList(), ack = ackText)
        if (text.isNullOrBlank()) return true
        // Exiting by voice must work before anything else, even here.
        // [T-voice-translate-strict] Only "…翻译模式" exits translation.
        // "退出闲聊" / "切回助手" / bare "退出翻译" stay content here.
        if (com.openminis.app.assistant.routing.ChatModeCommand.isLeaveTranslateCommand(text)) {
            return false
        }
        // [T-voice-translate-dir] AUTO 模式下每句重新判断方向：中文→英文、
        // 英文→中文；显式「翻成日语」等仍固定目标语言。
        // [T-translate-text-path] 目标语言从进程级单例读，与聊天页文本路径
        // 共用；在本轮开头读一次，本轮内不被后面的口令切换影响。
        val targetMode = com.openminis.app.data.TranslateTargetStore.current()
        val resolvedTarget = if (targetMode == com.openminis.app.tools.TranslateLanguage.AUTO) {
            com.openminis.app.tools.TranslateLanguage.autoTargetFor(text)
        } else {
            targetMode
        }
        AppLogger.info(TAG, "翻译模式识别：$text target=$resolvedTarget mode=$targetMode")
        VoiceWakeState.trace(this, "翻译模式识别：$text")
        appendTranslateTurn(
            sessionId,
            "user",
            "识别（${com.openminis.app.tools.TranslateLanguage.sourceLabel(text)}）：$text",
        )

        conversationState = ConversationState.REPLYING
        wakeConversationRunning = true
        VoiceOutputState.streamingReplyActive = false
        pendingUtterances.clear()
        removeVad()
        publish(
            VoiceWakePhase.THINKING,
            "翻译中 → ${com.openminis.app.tools.TranslateLanguage.display(targetMode)}",
        )

        // 「翻成英语」/「translate to ja」只在翻译模式内生效：确定性解析，
        // 不进模型、不烧 token。
        com.openminis.app.tools.TranslateLanguage.parseTarget(text)?.let { lang ->
            com.openminis.app.data.TranslateTargetStore.set(lang)
            AppLogger.info(TAG, "翻译目标语言：$lang")
            VoiceWakeState.trace(this, "翻译目标语言：$lang")
            speakCloud("已切换目标语言：${com.openminis.app.tools.TranslateLanguage.display(lang)}")
            finishTranslateTurn()
            return true
        }

        val translated = withContext(Dispatchers.IO) {
            runCatching { com.openminis.app.tools.TranslateEndpoint.translate(text, resolvedTarget) }
        }
        var spoken = translated.getOrNull()
        if (spoken.isNullOrBlank()) {
            // [T-voice-translate-retry] The free endpoint rate-limits bursts
            // (429) even after its own retries; fall back to the app's own
            // cloud models so the mode stays usable instead of reading
            // "temporarily unavailable" after every sentence.
            val reason = translated.exceptionOrNull()?.message ?: "未知错误"
            AppLogger.info(TAG, "翻译端点不可用：$reason，尝试云端 LLM 兜底")
            VoiceWakeState.trace(this, "翻译端点不可用：$reason")
            val fallback = withContext(Dispatchers.IO) {
                runCatching {
                    com.openminis.app.tools.TranslateFallback.translate(
                        this@WakeWordService,
                        text,
                        resolvedTarget,
                    )
                }
            }
            spoken = fallback.getOrNull()
            if (spoken.isNullOrBlank()) {
                AppLogger.info(TAG, "翻译兜底也失败：${fallback.exceptionOrNull()?.message}")
                // Explicit, audible failure — never silent, never leave
                // REPLYING hanging. The user can keep talking or exit.
                speakCloud("翻译服务暂时不可用，请稍后再说")
            }
        }
        if (!spoken.isNullOrBlank()) {
            AppLogger.info(TAG, "译文 target=$resolvedTarget chars=${spoken.length}")
            VoiceWakeState.trace(this, "译文：$spoken")
            appendTranslateTurn(
                sessionId,
                "assistant",
                "译文（${com.openminis.app.tools.TranslateLanguage.display(resolvedTarget)}）：$spoken",
            )
            speakCloud(spoken)
        }
        finishTranslateTurn()
        return true
    }

    /**
     * [T-voice-translate] Show both sides of the translation in the current
     * chat window. The row is persisted in Room, and an ALREADY-OPEN chat is
     * told directly: the UI keeps a snapshot list loaded on open/send and does
     * not observe the messages table, so a DB-only write stays invisible until
     * the window is reopened (the "current translation not shown" report).
     * These rows are display-only: they stay out of the model's agentHistory
     * because no LLM turn runs in translation mode.
     */
    private suspend fun appendTranslateTurn(sessionId: String, role: String, text: String) {
        val repo = (applicationContext as? com.openminis.app.MinisApp)?.chatRepositoryOrNull
        if (repo == null) {
            AppLogger.info(TAG, "翻译会话写入跳过：仓库未就绪")
            return
        }
        // [T-voice-translate] A foreground draft can carry an id the sessions
        // table has not persisted yet; inserting a message for it trips the
        // FOREIGN KEY constraint (crash-2026-11-30_22-35-53). Display-only
        // rows are never worth a crash: skip when the parent row is absent.
        val exists = runCatching {
            withContext(Dispatchers.IO) { repo.getSession(sessionId) != null }
        }.getOrDefault(false)
        if (!exists) {
            AppLogger.info(TAG, "翻译会话写入跳过：会话 $sessionId 尚未落库")
            return
        }
        // [T-translate-text-path] `displayOnly` 让这两条气泡留在聊天列表里，
        // 但重新加载 / 重试 / 压缩时不会进 agentHistory（ChatHistoryRebuild
        // 跳过该标记）。文本路径写同一个标记，两条路行为一致。
        val parts = """[{"type":"text","displayOnly":true,"value":${
            com.openminis.app.tools.TranslateLanguage.partsValue(text)
        }}]"""
        val row = runCatching {
            withContext(Dispatchers.IO) { repo.appendMessage(sessionId, role, parts) }
        }.onFailure {
            AppLogger.info(TAG, "翻译会话写入失败：${it.message}")
        }.getOrNull() ?: return
        // Push it into the live chat window when one is open for this
        // session. A background-only append would wait for the next reload.
        runCatching {
            com.openminis.app.ui.chat.ChatViewModelStore.existing(sessionId)
                ?.appendExternalDisplayMessage(row.id, role, text)
        }.onFailure {
            AppLogger.info(TAG, "翻译会话实时追加失败：${it.message}")
        }
    }

    /** Speak through the same provider-first player as ordinary wake replies. */
    private suspend fun speakCloud(text: String) {
        engine?.setDetecting(true)
        installBargeInVad(text)
        val player = ensureReadAloud()
        val ok = if (player != null) {
            runCatching { player.speakBlocking(text.take(WakeConversation.MAX_SPEECH_CHARS)) }
                .onFailure { AppLogger.info(TAG, "翻译朗读失败：${it.message}") }
                .getOrDefault(false)
        } else {
            // [T-voice-translate] No local TTS fallback: that is exactly the
            // mechanical voice the user rejected. Report it instead.
            AppLogger.error(TAG, "翻译朗读失败：云端播放器不可用")
            false
        }
        removeBargeInVad()
        AppLogger.info(TAG, "翻译云端朗读 ok=$ok chars=${text.length}")
    }

    private suspend fun finishTranslateTurn() {
        if (conversationState != ConversationState.REPLYING) return
        if (speechStopRequested) {
            speechStopRequested = false
        } else {
            delay(ECHO_GUARD_MS)
        }
        resumeListening()
    }

    private fun resumeListening() {
        resumeListening(renewWindow = true)
    }

    /**
     * Back to listening.
     *
     * @param renewWindow when false the original sleep-window deadline
     *   stands — the turn produced nothing, so the conversation must still
     *   end there.
     */
    private fun resumeListening(renewWindow: Boolean) {
        if (conversationState != ConversationState.REPLYING) return
        // [T-wake-listen-after-speech] Never enter LISTENING while audio is
        // still audible. Before, a race (announce/stream hand-off) could flip
        // the state mid-playback: the composer then showed the listening
        // border and the voice-sleep window started counting under a reply
        // that was still being spoken — "听 5 秒就睡了，其实还在念".
        if (VoiceOutputState.isSpeaking.value) {
            scope.launch {
                val limit = SystemClock.elapsedRealtime() + 60_000L
                while (VoiceOutputState.isSpeaking.value &&
                    SystemClock.elapsedRealtime() < limit &&
                    conversationState == ConversationState.REPLYING
                ) {
                    delay(100)
                }
                if (conversationState != ConversationState.REPLYING) return@launch
                enterListening(renewWindow)
            }
            return
        }
        enterListening(renewWindow)
    }

    /** [T-wake-listen-after-speech] The actual state flip, once audio is silent. */
    private fun enterListening(renewWindow: Boolean) {
        if (conversationState != ConversationState.REPLYING) return
        conversationState = ConversationState.LISTENING
        // [T-wake-reply-state] The voice turn's reply is over; a normal app
        // reply sent while we wait for the next utterance must stream again.
        wakeConversationRunning = false
        // A reply ends the previous listening phase: the hard cap and the
        // voiceprint grace budget start over for the next one.
        conversationListeningSince = SystemClock.elapsedRealtime()
        voiceprintGraceUsed = 0
        // The reply closed the previous listening phase; its voiceprint
        // evidence and any unused exemption do not apply to the next one.
        ownerVerifiedInWindow = false
        voiceprintExemptSegment = false
        ownerVerifiedAt = 0L
        lastOwnerProbeAt = 0L
        ownerMissCount = 0
        if (renewWindow) {
            conversationDeadline = SystemClock.elapsedRealtime() + conversationWindowMs
        }
        installVad()
        startPreviewLoop()
        publish(VoiceWakePhase.LISTENING, "正在聆听")
        AppLogger.info(TAG, "回到聆听 窗口=${conversationWindowMs / 1000}s 续期=$renewWindow")
    }

    /**
     * The voiceprint gate.
     *
     * @return true when the utterance may be acted on. A gate that cannot
     *   run (no model, no template, audio too short) lets the utterance
     *   through — a soft gate must never lock the owner out.
     */
    private fun passesVoiceprint(pcm: ShortArray): Boolean {
        if (!WakeWordSettings.voiceprintEnabled.value) return true
        val gate = voiceprint
        if (!gate.hasTemplate()) {
            // First utterance: it becomes the owner template.
            gate.enrollIfAbsent(pcm, ENROLL_MIN_SECONDS)
            return true
        }
        val score = synchronized(voiceprintLock) { gate.verify(pcm) } ?: return true
        val threshold = WakeWordSettings.voiceprintThreshold.value
        val ok = score >= threshold
        AppLogger.info(
            TAG,
            "声纹分数 ${"%.3f".format(score)} 阈值 ${"%.2f".format(threshold)} → " +
                (if (ok) "通过" else "拒绝"),
        )
        VoiceWakeState.trace(
            this,
            "声纹 ${"%.3f".format(score)} 阈值 ${"%.2f".format(threshold)} " +
                (if (ok) "通过" else "拒绝"),
        )
        return ok
    }

    /** Recognise the recorded request offline — no microphone needed. */
    private suspend fun transcribeOffline(pcm: ShortArray): String? {
        val wav = WavEncoder.encode(pcm)
        var attempt = 0
        while (attempt < 3) {
            val result = withTimeoutOrNull(TRANSCRIBE_TIMEOUT_MS) {
                kotlinx.coroutines.suspendCancellableCoroutine<String?> { cont ->
                    val started = SpeechRecognitionManager.transcribeAudio(
                        wav,
                        { text, isFinal ->
                            if (isFinal && cont.isActive) cont.resume(text) {}
                        },
                        { error, message ->
                            AppLogger.info(TAG, "离线识别失败：${error.name} ${message ?: ""}")
                            // Empty string, not null: null is reserved for
                            // the timeout below, so a genuine failure is
                            // never mistaken for one.
                            if (cont.isActive) cont.resume("") {}
                        },
                    )
                    if (!started && cont.isActive) {
                        AppLogger.info(
                            TAG,
                            "离线识别未启动：识别引擎状态=${SpeechRecognitionManager.state.value}",
                        )
                        cont.resume("") {}
                    }
                }
            }
            if (result == null) {
                // Only partials so far and the timeout ran out: cancel the
                // stuck recognition, then let the retry loop below decide
                // whether to try again or give up.
                AppLogger.info(TAG, "离线识别超时，取消识别")
                SpeechRecognitionManager.cancelRecording()
            }
            if (!result.isNullOrBlank()) return result
            // The recogniser refuses a second transcription while the
            // previous one has not settled yet. Wait for it and try again —
            // otherwise the request is silently lost and the assistant looks
            // unresponsive.
            if (SpeechRecognitionManager.state.value == RecognitionState.IDLE) return null
            AppLogger.info(TAG, "识别引擎忙，稍后重试")
            delay(400)
            attempt++
        }
        return null
    }

    /** The listening window closed without an accepted utterance: sleep. */
    private fun sleepConversation() {
        wakeConversationRunning = false
        workPausedThisTurn = false
        pendingModeSwitchNotice = null
        if (conversationState == ConversationState.IDLE) return
        conversationState = ConversationState.IDLE
        stopPreviewLoop()
        removeVad()
        removeBargeInVad()
        resumePlaybackAfterConversation()
        engine?.setDetecting(true)
        publish(VoiceWakePhase.WAITING, "等待唤醒词「${WakeWordSettings.wakeWord.value}」")
        AppLogger.info(TAG, "回到待命（聆听窗口 ${conversationWindowMs / 1000}s 内没有本人语音）")
    }

    /** Something interrupted the conversation (in-app voice input, disabled). */
    private fun abortConversation(reason: String) {
        wakeConversationRunning = false
        workPausedThisTurn = false
        pendingModeSwitchNotice = null
        if (conversationState == ConversationState.IDLE) return
        val wasReplying = conversationState == ConversationState.REPLYING
        conversationState = ConversationState.IDLE
        stopPreviewLoop()
        removeVad()
        removeBargeInVad()
        resumePlaybackAfterConversation()
        if (wasReplying) stopSpeakingNow()
        engine?.setDetecting(true)
        AppLogger.info(TAG, "结束语音对话：$reason")
    }

    /** Park the music player for the duration of the voice conversation. */
    private fun suspendPlaybackForConversation() {
        if (playbackSuspendedForConversation) return
        playbackSuspendedForConversation = true
        runCatching { VoiceOutputState.suspendAllForCapture() }
        AppLogger.info(TAG, "语音对话开始，暂停音乐")
    }

    /** The conversation ended however it ended: give the music back. */
    private fun resumePlaybackAfterConversation() {
        if (!playbackSuspendedForConversation) return
        playbackSuspendedForConversation = false
        runCatching { VoiceOutputState.resumeAllAfterCapture() }
        AppLogger.info(TAG, "语音对话结束，恢复音乐")
    }


    // ---------------------------------------------------------------- notification

    private fun publish(phase: VoiceWakePhase, detail: String) {
        VoiceWakeState.update(this, phase, detail)
    }

    private fun startForegroundSafely(notification: Notification): Boolean {
        return try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
            foregroundStarted = true
            true
        } catch (t: Throwable) {
            AppLogger.info(TAG, "startForeground 失败：${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    private fun buildNotification(): Notification {
        val snapshot = VoiceWakeState.state.value
        val text = when (snapshot.phase) {
            VoiceWakePhase.WAITING -> getString(R.string.voice_wake_notification_waiting, WakeWordSettings.wakeWord.value)
            VoiceWakePhase.WAKING -> getString(R.string.voice_wake_notification_waking)
            VoiceWakePhase.LISTENING -> getString(R.string.voice_wake_notification_listening)
            VoiceWakePhase.THINKING -> getString(R.string.voice_wake_notification_thinking)
            VoiceWakePhase.REPLYING -> getString(R.string.voice_wake_notification_replying)
            VoiceWakePhase.PAUSED -> snapshot.detail.ifBlank { getString(R.string.voice_wake_notification_paused) }
            VoiceWakePhase.ERROR -> snapshot.detail.ifBlank { getString(R.string.voice_wake_state_error) }
            VoiceWakePhase.OFF -> getString(R.string.voice_wake_state_off)
        }
        lastNotificationText = text
        val sessionId = WakeWordSettings.voiceSessionId.value
        val openUri = if (sessionId.isNullOrBlank()) {
            "minis://action/new_chat"
        } else {
            "minis://session/$sessionId"
        }
        val open = Intent(Intent.ACTION_VIEW, Uri.parse(openUri)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopPending = PendingIntent.getService(
            this,
            1,
            Intent(this, WakeWordService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.voice_wake_notification_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openPending)
            .addAction(0, getString(R.string.voice_wake_notification_stop), stopPending)
            .build()
    }

    private fun updateNotification(snapshot: VoiceWakeSnapshot) {
        if (destroying || !foregroundStarted) return
        val text = when (snapshot.phase) {
            VoiceWakePhase.WAITING -> getString(R.string.voice_wake_notification_waiting, WakeWordSettings.wakeWord.value)
            VoiceWakePhase.WAKING -> getString(R.string.voice_wake_notification_waking)
            VoiceWakePhase.LISTENING -> getString(R.string.voice_wake_notification_listening)
            VoiceWakePhase.THINKING -> getString(R.string.voice_wake_notification_thinking)
            VoiceWakePhase.REPLYING -> getString(R.string.voice_wake_notification_replying)
            VoiceWakePhase.PAUSED -> snapshot.detail.ifBlank { getString(R.string.voice_wake_notification_paused) }
            VoiceWakePhase.ERROR -> snapshot.detail.ifBlank { getString(R.string.voice_wake_state_error) }
            VoiceWakePhase.OFF -> getString(R.string.voice_wake_state_off)
        }
        if (text == lastNotificationText) return
        lastNotificationText = text
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.voice_wake_notification_channel),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = getString(R.string.voice_wake_notification_channel_desc)
                    setShowBadge(false)
                },
            )
        }
        if (nm.getNotificationChannel(ALERT_CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    ALERT_CHANNEL_ID,
                    getString(R.string.voice_wake_alert_channel),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = getString(R.string.voice_wake_alert_channel)
                    setShowBadge(false)
                    setSound(null, null)
                },
            )
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "minis:voice-wake").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onFailure { AppLogger.info(TAG, "WakeLock 获取失败：${it.message}") }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
    }
}
