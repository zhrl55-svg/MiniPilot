package com.openminis.app.a11yflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class A11yFlowDebugRpcTest {

    @Test
    fun `address is written trimmed and read back from the fixed path`() {
        val root = Files.createTempDirectory("a11y-flow-debug").toFile()

        val write = A11yFlowDebugRpc.writeAddress(root, "  测试小区  ")

        assertTrue(write.isSuccess)
        assertEquals("测试小区", A11yFlowDebugRpc.readAddress(root).getOrThrow())
        assertEquals(
            "测试小区",
            root.resolve(A11yFlowDebugRpc.RELATIVE_PATH).readText().trim(),
        )
    }

    @Test
    fun `blank address is rejected instead of overwriting`() {
        val root = Files.createTempDirectory("a11y-flow-debug").toFile()

        val blank = A11yFlowDebugRpc.writeAddress(root, "   ")

        assertTrue(blank.isFailure)
        assertTrue(A11yFlowDebugRpc.readAddress(root).isFailure)
    }

    @Test
    fun `missing address reads as failure`() {
        val root = Files.createTempDirectory("a11y-flow-debug").toFile()

        assertTrue(A11yFlowDebugRpc.readAddress(root).isFailure)
    }
}
