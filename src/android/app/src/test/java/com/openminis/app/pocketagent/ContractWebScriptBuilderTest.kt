package com.openminis.app.pocketagent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import pocketagent.core.tool.CapabilityExecutionContext

class ContractWebScriptBuilderTest {

    // Minimal fixture shaped like contracts/cn.12306.json, but with neutral
    // values so a passing test cannot come from 12306-specific hardcoding.
    private fun contract(
        steps: String = """[{ "op": "click", "target": { "selector": "#query_ticket" } }]""",
        waitFor: String =
            """{ "selector": "#queryLeftTable td.t-num", "timeout_ms": 20000 }""",
        extract: String = """
            {
              "row_selector": "#queryLeftTable tr:has(td.t-num)",
              "columns": {
                "train_no": {
                  "selector": "td.t-num",
                  "attr": "aria-label",
                  "regex": "^(.+?)次列车",
                  "_why": "internal note must not leak into the spec"
                }
              },
              "dynamic_columns": {
                "into": "seats",
                "from_cells": "td[aria-label]",
                "parse": {
                  "attr": "aria-label",
                  "regex": "^(.+?)次列车，(.+?)票价([\\d.]+)元，余票(.+)$",
                  "fields": ["_train", "seat", "price", "left"],
                  "key_field": "seat",
                  "value_fields": ["price", "left"]
                }
              }
            }
        """.trimIndent(),
    ): JsonObject = Json.parseToJsonElement(
        """
        {
          "contract_id": "test.example",
          "engines": {
            "web": {
              "type": "webview",
              "start_url_template": "https://example.test/init?from={{from_name}}&to={{to_code}}&date={{date}}",
              "steps": $steps,
              "wait_for": $waitFor,
              "extract": $extract
            }
          },
          "capabilities": [
            {
              "name": "query_tickets",
              "engines": ["web"],
              "assertions": [
                { "kind": "result_matches_param", "path": "$[0].train_no", "param": "from_name" }
              ]
            }
          ]
        }
        """.trimIndent()
    ).jsonObject

    private val context = CapabilityExecutionContext(
        site = "example.test",
        params = buildJsonObject {
            put("from_name", "张掖西")
            put("from_code", "ZEJ")
            put("to_name", "兰州西")
            put("to_code", "LAJ")
            put("date", "2026-12-05")
        },
    )

    private fun capabilityOf(contract: JsonObject): JsonObject =
        contract.getValue("capabilities").jsonArray[0].jsonObject

    @Test
    fun `build renders goto click wait and rows extract spec from contract data`() {
        val contract = contract()
        val script = ContractWebScriptBuilder.build(contract, capabilityOf(contract), context)

        // 1. start_url_template filled from context params (Chinese kept raw).
        assertTrue(
            script.contains("await p.goto(\"https://example.test/init?from=张掖西&to=LAJ&date=2026-12-05\")")
        )
        assertFalse(script.contains("{{from_name}}"))
        assertFalse(script.contains("{{to_code}}"))
        assertFalse(script.contains("{{date}}"))

        // 2. click step selector.
        assertTrue(script.contains("document.querySelector('#query_ticket')"))

        // 3. engine wait_for selector + timeout.
        assertTrue(script.contains("await p.waitFor('#queryLeftTable td.t-num', 20000)"))

        // 4. extract spec JSON carries row_selector and dynamic_columns.parse.regex.
        assertTrue(script.contains("\"row_selector\":\"#queryLeftTable tr:has(td.t-num)\""))
        assertTrue(
            script.contains(
                "\"dynamic_columns\":{\"from_cells\":\"td[aria-label]\",\"into\":\"seats\"," +
                    "\"parse\":{\"attr\":\"aria-label\",\"fields\":[\"_train\",\"seat\",\"price\",\"left\"]," +
                    "\"key_field\":\"seat\",\"regex\":\"^(.+?)次列车，(.+?)票价([\\\\d.]+)元，余票(.+)$\"," +
                    "\"value_fields\":[\"price\",\"left\"]}}"
            )
        )
        assertTrue(script.contains("p.evaluate((spec) =>"))
        assertTrue(script.contains("\"match\":{\"field\":\"train_no\",\"param\":\"from_name\"}"))
        // Column-internal notes stay out of the executable spec.
        assertFalse(script.contains("_why"))

        // Final value shape consumed by the runtime.
        assertTrue(
            script.contains(
                "return {nav, ready, href, count: items.length, sample: items.slice(0, 3), " +
                    "itemsAll: items, items: items.length, matchCount: r2.matchCount, text: pageText};"
            )
        )
    }

    @Test
    fun `build renders fill steps and string wait_for with default timeout`() {
        val contract = contract(
            steps = """
                [
                  { "op": "fill", "target": { "selector": "#fromStationText" }, "value": "{{from_name}}" },
                  { "op": "click", "target": { "selector": "#query_ticket" } }
                ]
            """.trimIndent(),
            waitFor = "\"#spinner\"",
            extract = """{ "row_selector": "tr" }""",
        )
        val script = ContractWebScriptBuilder.build(contract, capabilityOf(contract), context)

        assertTrue(script.contains("e.focus()"))
        assertTrue(script.contains("new Event('input'"))
        assertTrue(script.contains("new Event('change'"))
        assertTrue(script.contains(", '#fromStationText', \"张掖西\")"))
        assertTrue(script.contains("await p.waitFor('#spinner', 20000)"))
    }

    @Test
    fun `build rejects unknown step op`() {
        val contract = contract(
            steps = """[{ "op": "hover", "target": { "selector": "#query_ticket" } }]""",
            extract = """{ "row_selector": "tr" }""",
        )
        assertThrows(IllegalArgumentException::class.java) {
            ContractWebScriptBuilder.build(contract, capabilityOf(contract), context)
        }
    }

    @Test
    fun `build rejects rows extract without row_selector`() {
        val contract = contract(
            extract = """{ "columns": { "train_no": { "selector": "td.t-num" } } }""",
        )
        assertThrows(IllegalArgumentException::class.java) {
            ContractWebScriptBuilder.build(contract, capabilityOf(contract), context)
        }
    }
}