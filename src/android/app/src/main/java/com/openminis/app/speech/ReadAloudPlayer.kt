package com.openminis.app.speech

import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.widget.Toast
import com.openminis.app.MinisApp
import com.openminis.app.R
import com.openminis.app.logging.AppLogger
import com.openminis.app.provider.voice.VoiceOutputRequest
import com.openminis.app.provider.voice.VoiceProviderFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * [T-android-provider-tts-readaloud] Read-aloud playback that routes through
 * the resolved Voice OUTPUT selection, falling back to the on-device engine.
 *
 * ## Why this exists
 * Read-aloud previously constructed a bare [TextToSpeechManager], so it always
 * used the on-device Android engine. The whole provider TTS stack —
 * `VoiceProvider.synthesize()` plus ~723 lines of vendor adapters (MiniMax,
 * Doubao, ElevenLabs, Azure, Gemini, Xunfei, …) — was reachable only from the
 * settings Quick Test sheet, so no provider voice was usable in chat.
 *
 * ## Routing
 * Each utterance asks [com.openminis.app.data.repository.ProviderRepository
 * .resolveVoiceOutputChoice] (added in the P0-1 commit) where to go:
 *  - System choice, no credentials, unsupported vendor, or ANY synthesis
 *    failure → [TextToSpeechManager] (the on-device engine).
 *  - Provider choice → `synthesize()` then play the returned bytes.
 *
 * Fallback is per-utterance and silent by design: a mid-reply network blip
 * degrades to the device voice rather than dropping the sentence.
 *
 * ## Ordering
 * Utterances go through a [Channel] consumed by a single worker coroutine, so
 * sentence N+1 is synthesized/played only after N finishes. Without this,
 * concurrent `synthesize()` calls would return out of order and the reply would
 * be read scrambled. This is the Android stand-in for iOS's
 * `VoiceOutputPlayer` queue (we deliberately do NOT prefetch-ahead yet — that
 * is P1 territory).
 *
 * Text is sanitized via [VoiceTextSanitizer] before either path, so Markdown,
 * URLs and emoji are never pronounced.
 *
 * Not thread-safe beyond the channel; call from the main thread.
 */
/**
 * [T-tts-single-entry] 朗读策略 —— 所有调用点的差异收在这一个对象里。
 *
 * 以前每个场景一个方法（speak / speakQueued / speakLocal / speakBlocking /
 * appendText），门控各写一遍，改一处漏一处。现在朗读只有
 * [ReadAloudPlayer.speak] 与 [ReadAloudPlayer.stream] 两个入口，
 * 差异全部由本类表达。
 *
 * @property honorReadReplies true = 普通回复朗读，受「自动朗读回复」开关与
 *   mute 控制；false = 语音回答 / 本地公告，用户问过就必须出声，只受 mute。
 * @property interrupt true = 先停掉正在念的内容（用户主动朗读）；
 *   false = 排在后面继续念（流式增量、插播公告）。
 * @property maxChars 单次朗读的字符上限（唤醒对话 600 字）。
 */
data class SpeakPolicy(
    val honorReadReplies: Boolean = true,
    val interrupt: Boolean = true,
    val maxChars: Int = Int.MAX_VALUE,
)

/** [T-tts-single-entry] 门控判定（纯函数，便于单测）。 */
fun speakAllowed(policy: SpeakPolicy, canPlay: Boolean, muted: Boolean): Boolean {
    // Mute is the explicit "speaker off" control and always wins.
    if (muted) return false
    // Voice answers / announcements only need an unmuted speaker; ordinary
    // reply narration also needs the read-replies switch (canPlay).
    return if (policy.honorReadReplies) canPlay else true
}

/** [T-tts-single-entry] 流式朗读会话：先 feed 增量，最后 end。 */
interface SpeechStream {
    fun feed(delta: String)
    fun end()
}

class ReadAloudPlayer(
    context: Context,
    /**
     * [T-android-voice-synthesis-settings] The background wake service speaks
     * through this class but must NOT join the capsule registry: it can live
     * for hours, and a permanent top-of-stack entry would steal ownership from
     * the chat reply channel (whose capsule mirror writes are gated on
     * [ownsCapsule]). Unregistered, it still routes provider-first and
     * publishes the global speaking flag the wake UI already uses.
     */
    private val registerWithCapsule: Boolean = true,
    /**
     * [T-readaloud-per-session] 开关闸门。聊天页的回复朗读器传入
     * `{ VoiceOutputState.canPlayFor(activeSessionId) }`，按「全局 + 本会话
     * 覆盖」判定；唤醒服务保持 null（只看全局）。
     *
     * 用 lambda 而不是固定的 sessionId：新会话在发第一条消息前是草稿 id，
     * 之后会换成真实 id，固定字符串会失效。
     */
    private val canPlayGate: (() -> Boolean)? = null,
) {

    private val appContext = context.applicationContext
    private val system = TextToSpeechManager().also { it.init(appContext) }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val queue = Channel<String>(Channel.UNLIMITED)
    private var worker: Job? = null

    /** Currently playing provider audio, if any — held so [stop] can cancel it. */
    private var player: MediaPlayer? = null

    /** [T-readaloud-volume-boost] Volume above 100 % on [player]'s session. */
    private var playerBoost: ReadAloudBoost? = null

    /**
     * [T-readaloud-volume-boost] The system engine plays on an audio session
     * of our own (KEY_PARAM_SESSION_ID), so the boost above 100 % can sit on
     * it. 0 when no session could be allocated: then no boost, as before.
     */
    private val systemSessionId: Int = runCatching {
        appContext.getSystemService(AudioManager::class.java).generateAudioSessionId()
    }.getOrDefault(0).coerceAtLeast(0)
    private val systemBoost = ReadAloudBoost(systemSessionId)

    /**
     * Completes the in-flight [playBytes] suspension when [stop] tears the
     * MediaPlayer down. Releasing the player means its completion/error
     * callbacks will never fire, so without this the worker coroutine would
     * wait forever and the queue would wedge.
     */
    private var playbackFinisher: (() -> Unit)? = null

    /**
     * [T-android-tts-broken-listener] Latched once the system engine misses a
     * completion callback. Some OEM engines speak fine but never deliver
     * UtteranceProgressListener events; without this every sentence waited out
     * its whole (>=10 s) budget and was then cut off mid-word.
     */
    @Volatile
    private var progressListenerBroken = false

    /** Utterances enqueued but not yet finished; drives [isSpeaking]. */
    private val pending = AtomicInteger(0)

    /**
     * [T-android-tts-player-registry] True when THIS player owns the capsule.
     *
     * Two players can be alive at once (the reply channel, and the selection
     * Read-Aloud player). Both used to write the shared
     * isSpeaking/isSynthesizing/activeModelLabel mirrors unconditionally, so a
     * background player's state flickered the capsule of the foreground one.
     * Only the registry's top may drive the UI.
     */
    private fun ownsCapsule(): Boolean = VoiceOutputState.isActivePlayer(this)

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    /**
     * [T-readaloud-focus] Shared MAY_DUCK focus holder for both engines, held
     * across a whole run of sentences (see [ReadAloudAudioFocus]).
     */
    private val focus = ReadAloudAudioFocus.shared(appContext)

    /** Another app took focus (call, music started): stop, as a user stop would. */
    private val onFocusLost: () -> Unit = {
        AppLogger.info(TAG, "audio focus lost — stopping read-aloud")
        stop()
    }

    /**
     * Rolling buffer for streaming input. Mirrors [TextToSpeechManager]'s own
     * buffer, but lives here so the sentence split happens BEFORE the routing
     * decision (each sentence is independently a provider or system utterance).
     */

    /**
     * [T-android-tts-stream-warmup] Provider voice pre-resolved during the
     * thinking phase, so the first sentence does not pay for repository
     * lookup, credential request, adapter construction and voice pick.
     * Cached per turn only - a credential can rotate between turns.
     */
    private data class WarmProvider(
        val instance: com.openminis.app.data.model.ProviderInstance,
        val modelEntry: com.openminis.app.data.model.ModelEntry,
        val voice: com.openminis.app.provider.voice.VoiceProvider,
        val pickedVoice: String?,
    )
    @Volatile
    private var warmProvider: WarmProvider? = null

    /** [T-android-tts-stream-warmup] Optional telemetry hook, set by the chat VM. */
    @Volatile
    var onFirstSpeakable: ((Long) -> Unit)? = null

    /**
     * [T-wake-reply-state] True when at least one enqueued utterance actually
     * reached synthesis/playback. Compared with `pending > 0`, which only says
     * something was admitted, this distinguishes "spoke" from "silently
     * dropped by a gate or a broken engine" for speakBlocking's return value.
     */
    @Volatile
    private var spokeSinceLastSpeak = false

    /**
     * [T-android-tts-stream-warmup] Prepare everything the first utterance
     * needs BEFORE the first sentence arrives. Safe to call on a background
     * thread; the actual state writes are minimal and the engine await is
     * suspendable. Returns true when the engine is ready.
     */
    suspend fun warmup() {
        val started = android.os.SystemClock.elapsedRealtime()
        val engineReady = system.awaitReady()
        val resolved = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val app = appContext as? MinisApp ?: return@withContext null
                if (!app.subsystemsReady()) return@withContext null
                val entry = app.providerRepository.resolveVoiceOutputEntry() ?: return@withContext null
                val (instance, modelEntry) = entry
                val key = app.providerRepository.requestCredential(instance) ?: return@withContext null
                val voice = VoiceProviderFactory.make(instance, key) ?: return@withContext null
                if (!voice.supportsVoiceOutput) return@withContext null
                val picked = app.providerRepository.voiceOutputCloudVoice(instance.id)
                WarmProvider(instance, modelEntry, voice, picked)
            }.getOrNull()
        }
        warmProvider = resolved
        AppLogger.info(
            TAG,
            "warmup done engineReady=$engineReady provider=" + (resolved != null) +
                " elapsed=" + (android.os.SystemClock.elapsedRealtime() - started) + "ms",
        )
    }

    /**
     * [T-android-tts-stop-on-capture] Utterances parked by [suspendForCapture]
     * while the microphone is open, replayed by [resumeAfterCapture].
     *
     * Guarded by the same main-thread confinement the rest of this class
     * relies on (see the queue-state note on [stop]) — both entry points are
     * driven from the recognizer's state flow, which is collected on main.
     */
    private val heldForCapture = mutableListOf<String>()

    /** True between [suspendForCapture] and [resumeAfterCapture]/[stop]. */
    @Volatile
    private var capturePaused = false

    private val linkPhrases by lazy {
        VoiceTextSanitizer.LinkPhrases(
            linkToHost = appContext.getString(R.string.voice_link_to_host),
            bareLink = appContext.getString(R.string.voice_bare_link),
        )
    }

    init {
        // [T-android-tts-capsule] Register as the active player so the global
        // capsule's mute/close/stop actions reach this instance, and mirror the
        // live speaking flag into the global state the capsule renders from.
        VoiceOutputState.init(appContext)
        if (registerWithCapsule) VoiceOutputState.registerPlayer(this)
        worker = scope.launch {
            for (text in queue) {
                // [T-tts-barge-in] Publish what is about to be audible so the
                // wake service's idle barge-in can reject its own echo when
                // matching a spoken stop command. The wake player is
                // unregistered from the capsule, so updating currentSpeechText
                // unconditionally is what lets keyword barge-in see the words
                // being spoken and reject its own echo.
                VoiceOutputState.currentSpeechText.value = text
                try {
                    runCatching {
                        if (speakOne(text)) spokeSinceLastSpeak = true
                    }.onFailure { AppLogger.error(TAG, "utterance failed: $it") }
                } finally {
                    // [T-readaloud-focus] Every utterance ends here — done,
                    // failed, or cancelled — so focus can never outlive it by
                    // more than the window. The next sentence starting inside
                    // it keeps focus held without a re-request. `pending` still
                    // counts this utterance, so > 1 means another is queued and
                    // only waiting on synthesis: hold longer for it.
                    val moreQueued = pending.get() > 1
                    focus.releaseSoon(
                        this@ReadAloudPlayer,
                        if (moreQueued) ReadAloudAudioFocus.SYNTH_WAIT_MS else ReadAloudAudioFocus.GRACE_MS,
                    )
                }
                // Queue drained → speech is over. Counter rather than
                // Channel.isEmpty, which is experimental API.
                if (pending.decrementAndGet() <= 0) {
                    clearSpeakingState()
                }
            }
        }
        // [T-readaloud-volume] Follow the read-aloud volume slider live on the
        // provider path: MediaPlayer.setVolume applies to audio already
        // playing, so the sentence being read changes as the thumb moves. The
        // system engine cannot do this (KEY_PARAM_VOLUME is per utterance);
        // speakViaSystem picks the value up from the next sentence.
        // [T-readaloud-volume-boost] The part above 100 % is an effect on the
        // audio session, so it follows the thumb live on both paths.
        scope.launch {
            VoiceOutputState.volume.collect { v ->
                val gain = ReadAloudBoost.linearGain(v)
                player?.runCatching { setVolume(gain, gain) }
                playerBoost?.apply(v)
                systemBoost.apply(v)
            }
        }
    }

    /**
     * Feed a chunk of streaming assistant output. Complete sentences are
     * enqueued as they appear so the first one starts speaking the moment its
     * terminator arrives, instead of waiting for the whole reply.
     */
    // [T-tts-single-entry] appendText/flush removed: streaming callers use
    // [stream] directly. Five entry points for one capability was the bug.

    /**
     * Speak [text] after stopping anything in flight, one sentence per queued
     * utterance.
     *
     * [T-android-readaloud-split] It used to be ONE utterance. "Read from
     * Start" passes a whole reply, and the system engine refuses input longer
     * than `TextToSpeech.getMaxSpeechInputLength()` (~4000 chars): speak()
     * returns ERROR and nothing plays, so a long reply was silent even with
     * read-replies on. iOS `readReplyFromStart` splits into sentences first
     * and queues each; this does the same through the streaming path's own
     * splitter and [flush], so a menu read and live reply TTS cut text the
     * same way (and provider TTS gets request-sized pieces too).
     */
    /**
     * [T-tts-single-entry] 朗读一段文本 —— 唯一入口。
     *
     * 阻塞与否由调用方决定：需要「念完才算结束」的调用（唤醒对话）在
     * [speak] 之后 [awaitDone]。旧方法（speak / speakQueued / speakLocal /
     * speakBlocking）都只是本方法的薄委托。
     */
    fun speak(text: String, policy: SpeakPolicy = SpeakPolicy()) {
        if (policy.interrupt) stop()
        // [T-wake-reply-interrupt] The stop() above is this call's OWN
        // pre-interrupt, not a user/barge-in stop. Without clearing the flag,
        // every speakBlocking() saw blockingStop=true the instant awaitDone()
        // started: it returned before a single word played, the wake caller
        // logged "回复未能播报" while the audio went on for seconds, and its
        // barge-in detector was torn down mid-playback (stop phrase dead).
        blockingStop = false
        spokeSinceLastSpeak = false
        speakWhole(text, policy)
    }

    /** [T-tts-single-entry] 流式朗读 —— 增量 [SpeechStream.feed] 到最后 [SpeechStream.end]。 */
    fun stream(policy: SpeakPolicy = SpeakPolicy()): SpeechStream {
        if (policy.interrupt) stop()
        val buffer = StringBuilder()
        var closed = false
        return object : SpeechStream {
            override fun feed(delta: String) {
                if (closed || delta.isEmpty()) return
                buffer.append(delta)
                for (sentence in SpeechSentenceSplitter.extractCompleteSentences(buffer, streaming = true)) {
                    enqueueGated(sentence, policy)
                }
            }

            override fun end() {
                if (closed) return
                closed = true
                if (buffer.isNotEmpty()) {
                    for (s in SpeechSentenceSplitter.extractCompleteSentences(buffer, streaming = false)) {
                        enqueueGated(s, policy)
                    }
                    val tail = buffer.toString().trim()
                    buffer.setLength(0)
                    if (tail.isNotEmpty()) enqueueGated(tail, policy)
                }
                onStreamEnd?.invoke()
            }
        }
    }

    /** 流式结束回调（调试/遥测用）。 */
    internal var onStreamEnd: (() -> Unit)? = null

    /**
     * [T-tts-single-entry] 等队列念完（[speak] / [stream] 之后调用）。
     *
     * 只有 [stop] 会提前结束等待。[T-wake-reply-interrupt] 麦克风抢占不再算
     * 「播报结束」：[suspendForCapture] 会把 pending 归零，等待自然退出；
     * 把 capturePaused 写进条件只会让「音频正在队列里」被误判成「没出声」。
     */
    suspend fun awaitDone() {
        while (pending.get() > 0 && !blockingStop) {
            kotlinx.coroutines.delay(50)
        }
    }

    /**
     * Speak [text] AFTER whatever is already queued, without interrupting it.
     *
     * [speak] stops playback first, which is right for a user-initiated "read
     * this" but wrong for an announcement that has to slot into a running
     * narration — a tool announcement must follow the sentence that preceded
     * the tool call and precede whatever the model says next. Mirrors iOS
     * `speakQueued` (AIChatViewModel+SSEStream), which exists for the same
     * reason.
     *
     * Goes through [enqueue], so it inherits the mute / mic-capture / sanitize
     * gating rather than re-deriving it.
     */
    fun speakQueued(text: String) {
        if (text.isBlank()) return
        speak(text, SpeakPolicy(interrupt = false))
    }

    /**
     * [T-local-tts-capsule] Speak a short announcement that answers a local
     * voice request (assistant fast path result, completion, cancellation).
     *
     * Deliberately NOT gated by the read-replies switch: a question asked by
     * voice must get an audible answer even when automatic reply read-aloud
     * is off. The switch governs narration of model replies, not the
     * assistant's own voice responses. Mute, mic-capture suppression and the
     * text sanitizer still apply, and the player still registers with
     * [VoiceOutputState] while it speaks — so the composer's speaker button
     * and the floating capsule show the same animation as a cloud reply, and
     * the same stop controls (capsule, speaker button, wake stop phrase)
     * reach the utterance.
     */
    fun speakLocal(text: String) {
        if (text.isBlank()) return
        speak(text, SpeakPolicy(honorReadReplies = false, interrupt = true))
    }

    /**
     * [T-android-voice-synthesis-settings] Speak [text] to completion through
     * the SAME routing as reply read-aloud (picked cloud voice / system voice,
     * with the device engine as fallback) and return only when audio stopped.
     *
     * The background wake conversation used to own a private
     * [TextToSpeechManager], so the Settings › Speech Synthesis choice never
     * applied to spoken wake replies — switching to cloud kept playing the
     * device voice. That caller needs a BLOCKING call (it keeps the microphone
     * closed and watches for a spoken stop phrase), which the async queue
     * cannot provide, so sentences are spoken directly here. The mute /
     * read-replies gates are deliberately not applied: a spoken question must
     * get an audible answer, same rule as [speakLocal].
     *
     * @return true when at least one sentence produced audio.
     */
    suspend fun speakBlocking(text: String): Boolean {
        // [T-tts-single-entry] Thin delegate: speak, then wait for the queue.
        speak(
            text,
            SpeakPolicy(honorReadReplies = false, interrupt = true, maxChars = WAKE_SPEECH_LIMIT),
        )
        awaitDone()
        return spokeSinceLastSpeak
    }


    /**
     * Set by [stop] so a multi-sentence [speakBlocking] loop stops too. The
     * queue path never reads it.
     */
    @Volatile
    private var blockingStop = false

    /**
     * [T-tts-single-entry] The ONE admission point for speech.
     *
     * Both entry points ([speak] / [stream]) funnel every sentence through
     * here, so the read-replies / mute / mic-capture / sanitize gates exist in
     * exactly one place.
     */
    private fun enqueueGated(raw: String, policy: SpeakPolicy) {
        // [T-readaloud-per-session] 有闸门时按会话判定，否则回退到全局开关。
        val canPlay = canPlayGate?.invoke() ?: VoiceOutputState.canPlay
        if (!speakAllowed(policy, canPlay, VoiceOutputState.isMuted.value)) {
            AppLogger.info(
                TAG,
                "speech dropped — gate (readReplies=${policy.honorReadReplies} " +
                    "canPlay=$canPlay muted=${VoiceOutputState.isMuted.value})",
            )
            return
        }
        val recState = SpeechRecognitionManager.state.value
        if (recState == RecognitionState.RECORDING || recState == RecognitionState.STARTING) {
            AppLogger.info(TAG, "speech dropped — mic capturing (state=$recState)")
            return
        }
        val clean = VoiceTextSanitizer.sanitize(raw, linkPhrases)
        if (clean.isBlank()) return
        pending.incrementAndGet()
        _isSpeaking.value = true
        // [T-wake-reply-state] The wake conversation's player is deliberately
        // unregistered from the capsule, but the wake service gates its
        // LISTENING/REPLYING transition and keyword barge-in on this global
        // flag. Mirror it regardless of capsule ownership; the registry still
        // keeps the capsule's stop/mute controls scoped to the active player.
        VoiceOutputState.isSpeaking.value = true
        // [T-android-tts-stream-warmup] First speakable sentence of the turn.
        onFirstSpeakable?.let { hook ->
            hook(android.os.SystemClock.elapsedRealtime())
            onFirstSpeakable = null
        }
        queue.trySend(clean)
    }

    /** Split [text] the way every path does and admit each piece. */
    private fun speakWhole(text: String, policy: SpeakPolicy) {
        val capped = if (text.length > policy.maxChars) text.take(policy.maxChars) else text
        val clean = VoiceTextSanitizer.sanitize(capped, linkPhrases)
        if (clean.isBlank()) return
        val buffer = StringBuilder(clean)
        val pieces = SpeechSentenceSplitter
            .extractCompleteSentences(buffer, streaming = false)
            .toMutableList()
        val tail = buffer.toString().trim()
        buffer.setLength(0)
        if (tail.isNotEmpty()) pieces.add(tail)
        if (pieces.isEmpty()) pieces.add(clean)
        pieces.forEach { enqueueGated(it, policy) }
    }

    /**
     * [T-android-tts-stop-on-capture] Silence playback for a dictation turn,
     * KEEPING what has not been spoken yet so [resumeAfterCapture] can pick it
     * back up.
     *
     * Distinct from [stop], which drops the queue: this is a pause, not a
     * cancel. The utterance that is mid-playback is abandoned (there is no
     * seek-within-utterance on either engine, and re-speaking a whole paragraph
     * to recover two words is worse than losing them), but everything still
     * queued behind it is preserved and re-queued on resume.
     */
    fun suspendForCapture() {
        if (capturePaused) return
        capturePaused = true
        // Drain into the holding list rather than onto the floor.
        val held = mutableListOf<String>()
        while (true) {
            val r = queue.tryReceive()
            if (r.isSuccess) held.add(r.getOrThrow()) else break
        }
        // [T-tts-single-entry] An un-terminated tail now lives in the
        // SpeechStream's own buffer; nothing to move here.
        heldForCapture.addAll(held)

        playbackFinisher?.invoke()
        releasePlayer()
        system.stop()
        focus.releaseNow(this)
        pending.set(0)
        clearSpeakingState()
        AppLogger.info(TAG, "suspended for mic capture — held ${heldForCapture.size} utterance(s)")
    }

    /** Re-queue whatever [suspendForCapture] held back. */
    fun resumeAfterCapture() {
        if (!capturePaused) return
        capturePaused = false
        if (heldForCapture.isEmpty()) return
        val toSpeak = heldForCapture.toList()
        heldForCapture.clear()
        // Back through enqueue so the mute / still-capturing / sanitize gates
        // all re-apply — the user may have muted or started talking again
        // while we were paused.
        toSpeak.forEach { enqueueGated(it, SpeakPolicy(interrupt = false)) }
        AppLogger.info(TAG, "resumed after mic capture — re-queued ${toSpeak.size} utterance(s)")
    }

    /** Stop playback and drop everything pending. */
    fun stop() {
        blockingStop = true
        // A real stop supersedes a capture pause: nothing held is still wanted.
        capturePaused = false
        heldForCapture.clear()
        while (queue.tryReceive().isSuccess) { /* drain */ }
        // Unblock the worker BEFORE releasing, so the in-flight utterance's
        // suspension completes instead of waiting on callbacks that a released
        // MediaPlayer will never deliver.
        playbackFinisher?.invoke()
        releasePlayer()
        system.stop()
        // [T-readaloud-focus] Stop / mute / disable / dispose: no grace.
        focus.releaseNow(this)
        pending.set(0)
        clearSpeakingState()
    }

    /**
     * [T-local-tts-capsule] Drop the local speaking flag and, when this player
     * owns the capsule, the shared mirror the composer's speaker button and
     * the floating capsule render from.
     *
     * WHY ownership is sampled BEFORE flipping [isSpeaking]: a collector
     * resuming from that flip on `Dispatchers.Main.immediate` can run inline —
     * the local-announcement job does exactly that, and its `finally`
     * unregisters this player. By the time the old code re-checked
     * [ownsCapsule] the player was off the stack, so the mirror write was
     * skipped and `VoiceOutputState.isSpeaking` stayed true: the speaker kept
     * pulsing after the audio had ended. Sampling first makes the clear
     * independent of what the collector does on resume.
     */
    private fun clearSpeakingState() {
        // Clear THIS player first: anyPlayerSpeaking() reads the same flag, so
        // querying before clearing would always see ourselves and never clear
        // the global mirror. After that, only a DIFFERENT live player may keep
        // the capsule's speaking state up.
        _isSpeaking.value = false
        if (VoiceOutputState.anyPlayerSpeaking()) return
        VoiceOutputState.isSpeaking.value = false
        VoiceOutputState.isSynthesizing.value = false
        VoiceOutputState.currentSpeechText.value = ""
    }

    /** Release both engines. Call from the owner's DisposableEffect. */
    fun shutdown() {
        stop()
        worker?.cancel()
        queue.close()
        scope.cancel()
        system.shutdown()
        systemBoost.release()
        // Deregister by identity: removing a mid-stack player leaves the rest
        // intact, and dropping the top hands the capsule back to the player
        // beneath (typically the reply channel) instead of orphaning it.
        if (registerWithCapsule) VoiceOutputState.unregisterPlayer(this)
    }

    // -- internals --

    /** @return true when the text produced audible speech. */
    private suspend fun speakOne(text: String): Boolean {
        var providerConfigured = false
        val warm = warmProvider
        if (warm != null) {
            providerConfigured = true
            if (ownsCapsule()) {
                VoiceOutputState.activeModelLabel.value =
                    warm.modelEntry.model.displayName.ifBlank { warm.modelEntry.model.id }
            }
            val ok = runCatching {
                speakViaProvider(warm.instance, warm.modelEntry, text, warm.voice, warm.pickedVoice)
            }.getOrElse {
                AppLogger.error(
                    TAG,
                    "provider TTS failed (model=${warm.modelEntry.model.id} " +
                        "vendor=${warm.instance.providerType}), falling back to system engine: $it",
                )
                false
            }
            if (ok) return true
        } else {
            val entry = runCatching {
                (appContext as? MinisApp)?.providerRepository?.resolveVoiceOutputEntry()
            }.getOrNull()
            if (entry != null) {
                providerConfigured = true
                val (instance, modelEntry) = entry
                if (ownsCapsule()) {
                    VoiceOutputState.activeModelLabel.value =
                        modelEntry.model.displayName.ifBlank { modelEntry.model.id }
                }
                val ok = runCatching { speakViaProvider(instance, modelEntry, text) }
                    .getOrElse {
                        AppLogger.error(
                            TAG,
                            "provider TTS failed (model=${modelEntry.model.id} " +
                                "vendor=${instance.providerType}), falling back to system engine: $it",
                        )
                        false
                    }
                if (ok) return true
            }
        }
        if (ownsCapsule()) VoiceOutputState.activeModelLabel.value = null // system engine
        if (!speakViaSystem(text)) {
            // [T-android-tts-silent-blackhole] Terminal state: the provider path
            // did not produce audio AND the device speech engine is unusable.
            // iOS can't reach this (AVSpeechSynthesizer always exists), which is
            // why read-aloud "just works" there while Android could go silent
            // with no feedback at all — the reported OPPO symptom. Tell the user
            // once instead of swallowing it.
            notifySpeechUnavailable(providerConfigured = providerConfigured)
            return false
        }
        return true
    }

    /** One-shot user-visible signal that read-aloud cannot produce sound. */
    private var unavailableNotified = false

    private fun notifySpeechUnavailable(providerConfigured: Boolean) {
        AppLogger.error(
            TAG,
            "read-aloud produced NO audio: providerConfigured=$providerConfigured " +
                "systemEngine=${if (system.initFailed) "init-failed" else "unavailable"}",
        )
        if (unavailableNotified) return
        unavailableNotified = true
        // The worker runs on Dispatchers.Main.immediate, so Toast is safe here.
        Toast.makeText(
            appContext,
            appContext.getString(R.string.read_aloud_unavailable),
            Toast.LENGTH_LONG,
        ).show()
    }

    /** @return true when provider audio was synthesized AND played. */
    private suspend fun speakViaProvider(
        instance: com.openminis.app.data.model.ProviderInstance,
        modelEntry: com.openminis.app.data.model.ModelEntry,
        text: String,
        preResolvedVoice: com.openminis.app.provider.voice.VoiceProvider? = null,
        preResolvedPickedVoice: String? = null,
    ): Boolean {
        // [T-android-safemode-lateinit-crash-147] `?.` guards a null
        // Application but NOT an unassigned lateinit — the getter throws.
        // Read-aloud can be driven from a notification action with no
        // Activity, so gate on subsystemsReady() before touching a repository.
        // Each bail-out logs its reason: these gates used to return false
        // silently, which made "no sound" undiagnosable from a user device
        // (the daily log files showed nothing at all).
        val repo = (appContext as? MinisApp)
            ?.takeIf { it.subsystemsReady() }
            ?.providerRepository
            ?: return false.also { AppLogger.error(TAG, "provider TTS skipped: repository unavailable") }
        // requestCredential, not loadApiKey: the UI Quick Test path uses it, and
        // it covers keyless compat endpoints / OAuth instances whose token is
        // stored elsewhere. loadApiKey made read-aloud silently skip providers
        // that Quick Test could synthesize fine.
        val voice = preResolvedVoice ?: run {
            val apiKey = repo.requestCredential(instance)
                ?: return false.also { AppLogger.error(TAG, "provider TTS skipped: no credential for ${instance.id}") }
            val made = VoiceProviderFactory.make(instance, apiKey)
                ?: return false.also { AppLogger.error(TAG, "provider TTS skipped: no voice adapter for ${instance.providerType}/${instance.customBaseURL}") }
            if (!made.supportsVoiceOutput) {
                AppLogger.error(TAG, "provider TTS skipped: ${made.javaClass.simpleName} does not support output")
                return false
            }
            made
        }

        // [T-android-tts-capsule] Drives the capsule's rotating-arc loading
        // indicator while the network request is in flight (iOS
        // voicePlayer.isSynthesizing).
        if (ownsCapsule()) VoiceOutputState.isSynthesizing.value = true
        // [T-android-voice-synthesis-settings] For most vendors the entry id
        // doubles as the voice id (ElevenLabs voice_id, Doubao speaker — the
        // convention QuickTestSheet relies on, iOS 0a52bdbf). MiniMax is the
        // exception: model and voice are separate namespaces, so the Settings
        // screen stores the picked voice per instance and it wins here.
        val pickedCloudVoice = preResolvedPickedVoice ?: repo.voiceOutputCloudVoice(instance.id)
        val data = try {
            withContext(Dispatchers.IO) {
                voice.synthesize(
                    VoiceOutputRequest(
                        input = text,
                        model = modelEntry.model.id,
                        voice = pickedCloudVoice ?: modelEntry.model.id,
                        resolvedModel = modelEntry.model,
                    ),
                )
            }
        } finally {
            VoiceOutputState.isSynthesizing.value = false
        }
        if (data.isEmpty()) {
            AppLogger.error(TAG, "provider TTS returned empty audio (model=${modelEntry.model.id})")
            return false
        }
        // [T-wake-reply-interrupt] Report what actually reached the speaker:
        // a MediaPlayer setup failure plays nothing even though synthesis
        // succeeded.
        return playBytes(data)
    }

    /**
     * Write [data] to a cache file and play it to completion. Same approach as
     * QuickTestSheet — MediaPlayer needs a file/descriptor, not a byte array.
     */
    private suspend fun playBytes(data: ByteArray): Boolean {
        val file = withContext(Dispatchers.IO) {
            File(appContext.cacheDir, "readaloud_tts.audio").apply { writeBytes(data) }
        }
        return suspendCancellableCoroutine { cont ->
            val mp = MediaPlayer()
            player = mp
            var resumed = false
            var started = false
            fun finish() {
                if (resumed) return
                resumed = true
                playbackFinisher = null
                releasePlayer()
                if (cont.isActive) cont.resume(started)
            }
            // Let stop()/shutdown() complete this suspension after releasing
            // the player, since the callbacks below can no longer fire.
            playbackFinisher = ::finish
            runCatching {
                // [T-android-tts-silent-blackhole] Explicit attributes + audio
                // focus. iOS routes playback through AudioSessionCoordinator;
                // Android had neither, and some OEM ROMs (ColorOS among them)
                // will silently mute focus-less media playback. Focus denial is
                // logged but non-fatal — muting is the exception, not the rule.
                // [T-readaloud-focus] Focus is now the shared run-long holder,
                // acquired just before start() below.
                mp.setAudioAttributes(ReadAloudAudioFocus.ATTRIBUTES)
                mp.setDataSource(file.absolutePath)
                mp.setOnCompletionListener { finish() }
                mp.setOnErrorListener { _, what, extra ->
                    AppLogger.error(TAG, "MediaPlayer error what=$what extra=$extra")
                    finish()
                    true
                }
                mp.prepare()
                // [T-readaloud-volume] Same read-aloud volume as the system
                // path; the collector in init keeps it in step while playing.
                // [T-readaloud-volume-boost] Up to 100 % on the player, the
                // rest as a LoudnessEnhancer on its session.
                val volume = VoiceOutputState.volume.value
                val gain = ReadAloudBoost.linearGain(volume)
                mp.setVolume(gain, gain)
                playerBoost = ReadAloudBoost(mp.audioSessionId).also { it.apply(volume) }
                logVolume("provider", volume)
                // [T-android-tts-rom-compat] start() FIRST, speed second, each
                // in its own guard. The previous order relied on
                // setPlaybackParams-on-prepared implicitly starting playback —
                // documented AOSP behaviour, but some OEM MediaPlayer builds
                // throw IllegalStateException there, and the failure landed in
                // the OUTER runCatching which skipped the utterance entirely.
                // Now a ROM that rejects the speed change still plays at 1×;
                // only the speed is lost, never the audio.
                focus.acquire(this@ReadAloudPlayer, onFocusLost)
                mp.start()
                started = true
                // [T-wake-reply-interrupt] Audible from here on: a stop that
                // lands mid-sentence must not turn this into "didn't speak".
                spokeSinceLastSpeak = true
                val speed = VoiceOutputState.speed.value
                if (speed != 1.0f) {
                    runCatching {
                        mp.playbackParams = mp.playbackParams.setSpeed(speed)
                    }.onFailure {
                        AppLogger.error(TAG, "playback speed $speed rejected by this ROM's MediaPlayer, playing at 1×: $it")
                    }
                }
            }.onFailure {
                AppLogger.error(TAG, "MediaPlayer setup failed: $it")
                finish()
            }
            cont.invokeOnCancellation { releasePlayer() }
        }
    }

    /**
     * Speak via the on-device engine and wait for it to finish, so the queue
     * stays ordered. [TextToSpeechManager.isSpeaking] flips false on the last
     * utterance's onDone.
     *
     * @return false when the engine is unusable (init failed / never bound) —
     *   the caller surfaces that instead of pretending the sentence was spoken.
     */
    private suspend fun speakViaSystem(text: String): Boolean {
        // [T-android-tts-silent-blackhole] Engine binding is async; speaking
        // before it settles used to drop the text on the floor. Wait (bounded)
        // for a verdict first.
        if (!system.awaitReady()) return false
        // [T-android-tts-capsule] Apply the capsule's speed each utterance —
        // the property setter forwards to tts.setSpeechRate, so mid-reply
        // speed changes take effect from the next sentence.
        system.speechRate = VoiceOutputState.speed.value
        // [T-android-system-voice-tuning] Pitch is the only prosody knob the
        // framework exposes (no style/SSML); applied per utterance so a change
        // in Settings takes effect from the next sentence.
        system.speechPitch = VoiceOutputState.pitch.value
        // [T-android-system-voice-catalog] Apply the picked system voice (null
        // = engine default / auto language), and surface its label on the
        // capsule chip — matching iOS, whose chip shows "Tingting (Chinese)"
        // rather than a generic "System TTS" once a voice is chosen.
        system.preferredVoiceName = VoiceOutputState.systemVoiceName.value
        // [T-readaloud-volume] Per-utterance gain via KEY_PARAM_VOLUME
        // (buildSpeechParams), capped at 1.0 by the engine.
        // [T-readaloud-volume-boost] Above 100 % the utterance plays on our own
        // session, which carries the LoudnessEnhancer for the rest.
        val volume = VoiceOutputState.volume.value
        system.speechVolume = ReadAloudBoost.linearGain(volume)
        system.audioSessionId = systemSessionId
        systemBoost.apply(volume)
        logVolume("system", volume)
        if (ownsCapsule()) {
            VoiceOutputState.activeModelLabel.value = VoiceOutputState.systemVoiceLabel.value
        }
        // [T-readaloud-focus] The system engine now ducks other apps too.
        focus.acquire(this, onFocusLost)
        system.speak(text)
        // [T-android-tts-rom-compat] speak() may have been REJECTED by the
        // engine (missing language data on AOSP/OEM engines) — the manager
        // clears isSpeaking in that case, so the loop below exits immediately
        // and we report failure instead of pretending the text was spoken.
        if (!system.isSpeaking.value) return false
        // [T-wake-reply-interrupt] The engine ACCEPTED the utterance — audio is
        // starting now, so a later stop mid-sentence still counts as "spoke".
        spokeSinceLastSpeak = true
        // Poll rather than plumb a callback through: utterances are short and
        // this keeps TextToSpeechManager's public surface unchanged.
        //
        // [T-android-tts-rom-compat] BOUNDED. Some OEM engines accept the
        // utterance but never deliver UtteranceProgressListener callbacks
        // (fragmented listener support), which left this loop spinning forever
        // and wedged the whole read-aloud queue. Budget scales with length —
        // generous enough for 0.5× zh speech — and on expiry we log and move
        // on rather than freeze the worker for the rest of the process.
        // [T-android-tts-broken-listener] Once this engine has proved its
        // progress listener never fires, stop paying the budget on EVERY
        // sentence. Estimate the duration instead and let the utterance run to
        // completion — crucially without stop(), which is what used to cut
        // words in half.
        if (progressListenerBroken) {
            kotlinx.coroutines.delay(estimatedSpeechMs(text))
            return true
        }
        val budgetMs = (text.length * 600L + 10_000L).coerceAtMost(180_000L)
        val deadline = System.currentTimeMillis() + budgetMs
        var timedOut = false
        while (system.isSpeaking.value) {
            if (System.currentTimeMillis() > deadline) {
                AppLogger.error(
                    TAG,
                    "system TTS completion never reported (len=${text.length}, " +
                        "waited ${budgetMs}ms) — engine's progress listener is broken; moving on",
                )
                timedOut = true
                break
            }
            kotlinx.coroutines.delay(POLL_MS)
        }
        if (timedOut) {
            // Do NOT system.stop() here. The engine is very likely still
            // speaking correctly — only its CALLBACKS are broken — so stopping
            // truncates the sentence mid-word. The next utterance uses
            // QUEUE_FLUSH anyway, so ordering is preserved without it.
            //
            // Report failure so the "read-aloud unavailable" path runs ONCE,
            // and latch the flag so subsequent sentences take the estimated
            // -duration path above instead of burning >=10 s of dead air each.
            progressListenerBroken = true
            return false
        }
        return true
    }

    /**
     * Rough utterance duration for the broken-listener path. Deliberately on
     * the short side of real speech: overlapping slightly is far less bad than
     * the multi-second dead air the full budget produced.
     */
    private fun estimatedSpeechMs(text: String): Long =
        (text.length * 90L + 400L).coerceIn(600L, 30_000L)

    /** Last (path, volume) logged — one line per change, not per sentence. */
    private var lastVolumeLog: Pair<String, Float>? = null

    private fun logVolume(path: String, volume: Float) {
        if (lastVolumeLog == path to volume) return
        lastVolumeLog = path to volume
        AppLogger.info(TAG, "read-aloud volume=$volume path=$path")
    }

    private fun releasePlayer() {
        playerBoost?.release()
        playerBoost = null
        player?.runCatching {
            if (isPlaying) stop()
            release()
        }
        player = null
    }

    /**
     * [T-android-tts-intranumber-guard] Delegates to the shared
     * [SpeechSentenceSplitter] so this path and [TextToSpeechManager] apply the
     * same terminator set AND the same intra-number guards ("3.14" is never cut
     * into "3." + "14").
     */
    private fun extractCompleteSentences(buffer: StringBuilder): List<String> =
        SpeechSentenceSplitter.extractCompleteSentences(buffer)

    companion object {
        private const val TAG = "ReadAloud"
        private const val POLL_MS = 80L

        /** [T-tts-single-entry] 唤醒对话单次朗读字数上限（沿用旧 600 字裁剪）。 */
        const val WAKE_SPEECH_LIMIT = 600
    }
}
