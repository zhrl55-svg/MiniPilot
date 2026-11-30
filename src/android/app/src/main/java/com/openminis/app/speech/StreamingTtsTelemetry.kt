package com.openminis.app.speech

/**
 * [T-android-tts-stream-warmup] 流式朗读的时间戳自证。
 *
 * 上一单无法证明「边生成边念」，因为整条链路没有任何时刻记录。本类把
 * 四个关键时刻记在同一条时间轴上（全部用 SystemClock.elapsedRealtime()，
 * 与 logcat 时间戳同口径）：
 *  - turnStart：本轮开始（thinking 阶段已可预热引擎）
 *  - engineReady：TTS 引擎就绪
 *  - firstSpeakable：首个完整句切出并入队的时刻
 *  - streamEnd：整段回复生成完成的时刻
 *
 * 纯逻辑、不依赖 Android framework，便于单测验证「首句早于整段」的判定。
 */
internal class StreamingTtsTelemetry {

    @Volatile
    var turnStartMs: Long = 0L
        private set

    @Volatile
    var engineReadyMs: Long = 0L
        private set

    @Volatile
    var firstSpeakableMs: Long = 0L
        private set

    @Volatile
    var streamEndMs: Long = 0L
        private set

    /** 当前轮唯一 id，用于日志关联。 */
    @Volatile
    var turnId: String = ""
        private set

    fun beginTurn(nowMs: Long, turnId: String) {
        this.turnStartMs = nowMs
        this.turnId = turnId
        this.engineReadyMs = 0L
        this.firstSpeakableMs = 0L
        this.streamEndMs = 0L
    }

    fun engineReady(nowMs: Long) {
        if (engineReadyMs == 0L) engineReadyMs = nowMs
    }

    fun firstSpeakable(nowMs: Long) {
        if (firstSpeakableMs == 0L) firstSpeakableMs = nowMs
    }

    /**
     * Record the end of the stream. [T-wake-reply-interrupt] Recording is
     * once per turn: returns true only for the call that actually set the
     * timestamp. A turn whose telemetry never began (wake voice turns skip
     * warm-up) must not reprint a previous turn's STREAM-END line — the
     * value would be stale, not wrong-but-current.
     */
    fun streamEnd(nowMs: Long): Boolean {
        if (streamEndMs != 0L) return false
        streamEndMs = nowMs
        return true
    }

    /** 引擎从 turn 开始到就绪的耗时，未就绪返回 -1。 */
    fun warmupDurationMs(): Long =
        if (engineReadyMs > 0L && turnStartMs > 0L) engineReadyMs - turnStartMs else -1L

    /** 首句比整段完成早多少毫秒；>=0 表示达成「边生成边念」。 */
    fun leadMs(): Long =
        if (firstSpeakableMs > 0L && streamEndMs > 0L) streamEndMs - firstSpeakableMs else -1L

    /** 引擎是否在首句发声前就绪。 */
    fun warmedBeforeFirstSentence(): Boolean =
        engineReadyMs > 0L && firstSpeakableMs > 0L && engineReadyMs <= firstSpeakableMs

    fun summary(): String = buildString {
        append("turn=$turnId ")
        append("turnStart=$turnStartMs ")
        append("engineReady=$engineReadyMs ")
        append("firstSpeakable=$firstSpeakableMs ")
        append("streamEnd=$streamEndMs ")
        append("warmupMs=${warmupDurationMs()} ")
        append("leadMs=${leadMs()}")
    }
}
