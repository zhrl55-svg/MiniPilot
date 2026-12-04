package com.openminis.app.pocketagent

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TrainStationDirectoryTest {

    // Shaped like the records inside 12306's station_name.js: field 1 = name,
    // field 2 = telecode, field 7 = city. Codes and names are fixtures.
    private val stationTable = """
        var station_names ='@bjb|北京|BJP|beijing|bj|0|北京|北京@vnp|北京南|VNP|beijingnan|bjn|0|北京|北京@bjb2|北京北|VAP|beijingbei|bjb|0|北京|北京@bcy|北京朝阳|IFP|beijingchaoyang|bjcy|0|北京|北京@bjd|北京东|BOP|beijingdong|bjd|0|北京|北京@bjf|北京丰台|FTP|beijingfengtai|bjft|0|北京|北京@bjx|北京西|BXP|beijingxi|bjx|0|北京|北京@bjdx|北京大兴|DXP|beijingdaxing|bjdx|0|北京|北京@shh|上海|SHH|shanghai|sh|0|上海|上海@sha|上海虹桥|AOH|shanghaihongqiao|shhq|0|上海|上海';
    """.trimIndent()

    private fun contract(
        url: String = "https://example.test/otn/resources/js/framework/station_name.js",
        ttlHours: Int = 24,
    ): JsonObject = Json.parseToJsonElement(
        """
        {
          "dictionaries": {
            "station": {
              "url": "$url",
              "format": "at_delimited",
              "record_sep": "@",
              "field_sep": "|",
              "cache_ttl_h": $ttlHours
            }
          }
        }
        """.trimIndent()
    ).jsonObject

    @Before
    fun setUp() {
        TrainStationDirectory.clearCacheForTests()
    }

    @Test
    fun `parseStationNames reads name telecode and city from fields 1 2 7`() {
        val stations = TrainStationDirectory.parseStationNames(stationTable)

        assertEquals(10, stations.size)
        assertEquals(Station("北京南", "VNP", "北京"), stations[1])
        assertEquals(Station("上海", "SHH", "上海"), stations[8])
        assertTrue(stations.any { it.name == "上海虹桥" && it.code == "AOH" && it.city == "上海" })
    }

    @Test
    fun `resolve exact station name returns only that station`() {
        val stations = TrainStationDirectory.parseStationNames(stationTable)

        assertEquals(listOf(Station("北京南", "VNP", "北京")), TrainStationDirectory.resolve(stations, "北京南"))
        // A trailing 站 is stripped and still resolves to the exact station.
        assertEquals(listOf(Station("北京南", "VNP", "北京")), TrainStationDirectory.resolve(stations, "北京南站"))
        assertEquals(listOf(Station("上海虹桥", "AOH", "上海")), TrainStationDirectory.resolve(stations, "上海虹桥"))
    }

    @Test
    fun `resolve city ranks stations and caps at three`() {
        val stations = TrainStationDirectory.parseStationNames(stationTable)

        val resolved = TrainStationDirectory.resolve(stations, "北京")

        assertEquals(3, resolved.size)
        assertEquals(listOf("北京南", "北京北", "北京朝阳"), resolved.map { it.name })
    }

    @Test
    fun `resolve unknown station returns empty list`() {
        val stations = TrainStationDirectory.parseStationNames(stationTable)

        assertTrue(TrainStationDirectory.resolve(stations, "不存在的站").isEmpty())
        assertTrue(TrainStationDirectory.resolve(stations, "  ").isEmpty())
    }

    @Test
    fun `resolveFromContract loads the contract url and reuses the cache within ttl`() = runTest {
        var now = 1_000_000L
        var calls = 0
        var requestedUrl: String? = null
        val fetch: suspend (String) -> String = { url ->
            calls++
            requestedUrl = url
            stationTable
        }

        val first = TrainStationDirectory.resolveFromContract(contract(), { now }, fetch)
        now += 23 * 60 * 60 * 1000L
        val second = TrainStationDirectory.resolveFromContract(contract(), { now }, fetch)

        assertEquals(10, first.size)
        assertEquals(first, second)
        assertEquals(1, calls)
        assertEquals(
            "https://example.test/otn/resources/js/framework/station_name.js",
            requestedUrl,
        )
    }

    @Test
    fun `resolveFromContract refetches after ttl expires`() = runTest {
        var now = 1_000_000L
        var calls = 0
        val fetch: suspend (String) -> String = {
            calls++
            stationTable
        }

        TrainStationDirectory.resolveFromContract(contract(), { now }, fetch)
        now += 25 * 60 * 60 * 1000L
        TrainStationDirectory.resolveFromContract(contract(), { now }, fetch)

        assertEquals(2, calls)
    }

    @Test
    fun `resolveFromContract falls back to stale cache when fetch fails`() = runTest {
        var now = 1_000_000L
        var calls = 0
        val first = TrainStationDirectory.resolveFromContract(contract(), { now }) {
            calls++
            stationTable
        }

        now += 25 * 60 * 60 * 1000L
        val stale = TrainStationDirectory.resolveFromContract(contract(), { now }) {
            calls++
            throw IOException("offline")
        }

        assertEquals(first, stale)
        assertEquals(2, calls)
    }

    @Test
    fun `resolveFromContract throws a clear error without a cache`() = runTest {
        val failure = runCatching {
            TrainStationDirectory.resolveFromContract(contract(), { 0L }) {
                throw IOException("offline")
            }
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertTrue(failure?.message.orEmpty().contains("站表"))
        assertTrue(failure?.cause is IOException)
    }

    @Test
    fun `resolveFromContract lets cancellation propagate instead of reporting a station failure`() = runTest {
        val failure = runCatching {
            TrainStationDirectory.resolveFromContract(contract(), { 0L }) {
                throw CancellationException("cancelled while fetching the station table")
            }
        }.exceptionOrNull()

        assertTrue(failure is CancellationException)
    }
}
