package com.openminis.app.sandbox.offload

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source-level contract for the grounding surface of `android-a11y-cli`.
 *
 * The behaviours need a live AccessibilityService, so the promises that must
 * not regress are pinned where they can be checked without one (same style
 * as [A11yActionLoopSourceTest]).
 */
class A11yGroundingSourceTest {

    private fun source(path: String): String {
        val f = File(path)
        assertTrue("missing ${f.absolutePath}", f.exists())
        return f.readText()
    }

    private val handler: String by lazy {
        source("src/main/java/com/openminis/app/sandbox/offload/AccessibilityOffloadHandler.kt")
    }

    private val handlerCode: String by lazy {
        handler.lineSequence()
            .filterNot {
                val t = it.trimStart()
                t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
            }
            .joinToString("\n")
    }

    private fun body(funName: String): String =
        handlerCode.substringAfter("private fun $funName(")
            .substringBefore("\n    private fun ")

    @Test
    fun `every dumped node carries a fingerprint`() {
        val node = body("nodeToJson")
        assertTrue("the node json must expose the fingerprint", node.contains(".put(\"fingerprint\""))
        assertTrue(
            "the fingerprint must be derived from the element's identity",
            node.contains("A11yGrounding.fingerprint(snap)"),
        )
    }

    @Test
    fun `the fingerprint excludes the position so it survives a scroll`() {
        val grounding = source("src/main/java/com/openminis/app/accessibility/A11yGrounding.kt")
        val fingerprintBody = grounding.substringAfter("fun fingerprint(")
            .substringBefore("\n    /**")
        assertFalse(
            "the fingerprint must not include the coordinates",
            fingerprintBody.contains("centerX") || fingerprintBody.contains("centerY"),
        )
    }

    @Test
    fun `a stale target is refused instead of clicked`() {
        val tap = body("tapNode")
        assertTrue(
            "the node tap must re-read the element before acting",
            tap.contains("expect-fingerprint"),
        )
        assertTrue("a stale target must be reported as such", tap.contains("STALE_TARGET"))
    }

    @Test
    fun `the fingerprint tap re-resolves against the live screen`() {
        val tap = body("tapFingerprint")
        assertTrue(
            "the element must be looked up in the live tree, not in a stale cache",
            tap.contains("collectByFingerprint"),
        )
        assertTrue("an unresolvable fingerprint must be reported", tap.contains("STALE_TARGET"))
    }

    @Test
    fun `an ordinal selects by reading order`() {
        assertTrue(
            "the ordinal must go through the reading-order selector",
            handlerCode.contains("A11yGrounding.selectOrdinal"),
        )
    }

    @Test
    fun `the outcome of a tap can be asserted at the content level`() {
        val finalize = body("finalizeTap")
        assertTrue("the expectation must be checked", finalize.contains("expect-text"))
        assertTrue("the disappearance must be checked", finalize.contains("expect-gone"))
        assertTrue("a failed expectation must be reported", finalize.contains("EXPECT_FAILED"))
        assertTrue("the actual screen text must be reported", finalize.contains("actual"))
    }

    @Test
    fun `the tree diff is reported by label`() {
        val finalize = body("finalizeTap")
        assertTrue("the diff must be computed", finalize.contains("A11yGrounding.diff"))
        assertTrue("the diff must name what appeared", finalize.contains("added"))
        assertTrue("the diff must name what disappeared", finalize.contains("removed"))
    }

    @Test
    fun `the existing commands keep their meaning`() {
        // `tap text` without --ordinal must still take the first match in tree
        // order: the sandbox scripts rely on it.
        val tap = body("tapText")
        assertTrue("tap text must keep the index flag", tap.contains("getInt(\"index\")"))
        assertTrue("tap text must still click the node", tap.contains("performTapOnNode("))
    }

    @Test
    fun `the model-facing manual teaches the new surface`() {
        val manual = source("src/main/java/com/openminis/app/sandbox/offload/SelfManual.kt")
        assertTrue(manual.contains("tap fingerprint"))
        assertTrue(manual.contains("--expect-text"))
        assertTrue(manual.contains("--ordinal"))
    }

    @Test
    fun `an aggregate container is refused instead of clicked`() {
        // Tapping a list whose label is aggregated from its children lands on
        // whatever sits at the container's centre — a silent wrong tap.
        val tap = body("tapFingerprint")
        assertTrue(
            "the fingerprint tap must check the target before clicking",
            tap.contains("containerGuard("),
        )
        val guard = body("containerGuard")
        assertTrue(
            "the guard must use the shared aggregate-container rule",
            guard.contains("A11yGrounding.isAggregateContainer"),
        )
        assertTrue("a container target must be reported as such", guard.contains("CONTAINER_TARGET"))
    }

    @Test
    fun `a node tap refuses an aggregate container too`() {
        val tap = body("tapNode")
        assertTrue(
            "the node tap must check the target before clicking",
            tap.contains("containerGuard("),
        )
    }
}
