package com.openminis.app.accessibility

/**
 * Pure decision logic for the input read-back check. No Android types, so it
 * runs under plain JVM unit tests (see A11yInputVerifyTest).
 */
object A11yInputVerify {
    const val PREVIEW_CHARS = 80

    /**
     * True only when the field demonstrably holds [expected]. An unknown value
     * (null: node gone or unreadable) is never a match, and a field that is
     * showing its hint is empty.
     */
    fun textMatches(expected: String, actual: String?, showingHint: Boolean): Boolean {
        if (showingHint) return expected.isEmpty()
        if (actual == null) return false
        return actual == expected
    }

    /** A clear is verified only when the field demonstrably reads as empty. */
    fun clearMatches(actual: String?, showingHint: Boolean): Boolean =
        textMatches("", actual, showingHint)

    /** Bounded preview of a field value for error replies. */
    fun preview(actual: String?, showingHint: Boolean): String {
        val value = if (showingHint) "" else actual.orEmpty()
        return if (value.length <= PREVIEW_CHARS) value else value.take(PREVIEW_CHARS) + "…"
    }

    /**
     * Repeats [read] every [intervalMs] until [match] accepts the value or
     * [timeoutMs] elapses, and returns the last value read. The field updates
     * its reported text a moment after ACTION_SET_TEXT returns, so a single
     * immediate read-back sees the stale value.
     */
    fun <T> pollUntil(timeoutMs: Long, intervalMs: Long, read: () -> T, match: (T) -> Boolean): T {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        var value = read()
        while (!match(value) && System.nanoTime() < deadline) {
            Thread.sleep(intervalMs)
            value = read()
        }
        return value
    }
}
