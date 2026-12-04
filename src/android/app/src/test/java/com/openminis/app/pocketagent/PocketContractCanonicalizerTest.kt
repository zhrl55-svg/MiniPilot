package com.openminis.app.pocketagent

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PocketContractCanonicalizerTest {

    @Test
    fun `canonicalJson sorts keys, removes whitespace and keeps non-ascii raw`() {
        val json = """
            {
              "b": "中文",
              "a": 1,
              "nested": {
                "z": [3, 2, 1],
                "y": true,
                "x": null
              }
            }
        """.trimIndent()

        val canonical = PocketContractCanonicalizer.canonicalJson(Json.parseToJsonElement(json))

        assertEquals(
            "{\"a\":1,\"b\":\"中文\",\"nested\":{\"x\":null,\"y\":true,\"z\":[3,2,1]}}",
            canonical
        )
        assertFalse(canonical.contains("\\u"))
        assertFalse(canonical.contains(": "))
        assertFalse(canonical.contains(", "))
    }

    @Test
    fun `sha256 hashes utf8 bytes to lowercase hex`() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            PocketContractCanonicalizer.sha256("abc")
        )
    }

    @Test
    fun `cn_12306 canonical hash matches execution surface guard`() {
        val dir = System.getProperty("pocket.contracts.dir")
        assertNotNull("pocket.contracts.dir must be set by the Gradle test task", dir)

        val contractFile = File(dir, "cn.12306.json")
        assertTrue("missing contract at $contractFile", contractFile.isFile)

        val element = Json.parseToJsonElement(contractFile.readText())
        val hash = PocketContractCanonicalizer.sha256(PocketContractCanonicalizer.canonicalJson(element))

        assertEquals(
            "7b54d4144bb6122364063c60306ba38622b921f4b8d9df3a7e012fbc97be4e3d",
            hash
        )
    }
}