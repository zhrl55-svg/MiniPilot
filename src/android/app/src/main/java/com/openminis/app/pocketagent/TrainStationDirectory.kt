package com.openminis.app.pocketagent

import com.openminis.app.logging.AppLogger
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** One railway station: display name, telegram code and the city it serves. */
data class Station(val name: String, val code: String, val city: String)

/**
 * Contract-declared station directory.
 *
 * The station table URL and cache TTL are read from `dictionaries.station` in
 * the contract; this object knows nothing about a specific site. The table has
 * the `station_names` shape: `@`-separated records whose `|` fields hold
 * 1 = name, 2 = telecode, 7 = city.
 *
 * Resolution ports the retired direct-HTTP tool's station-catalog behaviour: an
 * input ending in 站 is an exact station name; otherwise a city expands to at
 * most three stations ranked 南/虹桥 > 北/朝阳 > 东/丰台 > 西/大兴 > other, and
 * a non-city input falls back to an exact station name.
 */
object TrainStationDirectory {

    private const val TAG = "TrainStationDirectory"
    private const val MAX_STATIONS_PER_SIDE = 3
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/124.0 Mobile Safari/537.36 Minis/1.0"
    private const val STATION_MIN_FIELDS = 8

    private val STATION_NAME_REGEX = Regex("""var\s+station_names\s*=\s*'([^']+)'""")
    private val WHITESPACE_REGEX = Regex("\\s+")

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(16, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val lock = Mutex()

    @Volatile
    private var cache: CacheEntry? = null

    private data class CacheEntry(
        val url: String,
        val stations: List<Station>,
        val fetchedAtMillis: Long,
    )

    private data class StationConfig(val url: String, val ttlMillis: Long)

    /** Parses all valid records out of the `station_names` JS payload. */
    fun parseStationNames(body: String): List<Station> {
        val payload = STATION_NAME_REGEX.find(body)?.groupValues?.getOrNull(1) ?: return emptyList()
        return payload.split('@').mapNotNull { record ->
            if (record.isBlank()) return@mapNotNull null
            val fields = record.split('|')
            if (fields.size < STATION_MIN_FIELDS) return@mapNotNull null
            val name = fields[1].replace(WHITESPACE_REGEX, "")
            val code = fields[2]
            val city = fields[7].replace(WHITESPACE_REGEX, "")
            if (name.isBlank() || code.isBlank()) null else Station(name, code, city)
        }
    }

    /** Expands a station or city name to the stations that should be queried. */
    fun resolve(stations: List<Station>, raw: String): List<Station> {
        val value = normalize(raw)
        if (value.isBlank()) return emptyList()
        val byName = stations.groupBy { normalize(it.name) }
        if (raw.trim().endsWith("站")) {
            return byName[value]?.take(1).orEmpty()
        }
        val cityStations = stations.filter { normalize(it.city) == value }
        if (cityStations.isNotEmpty()) {
            return cityStations
                .sortedWith(compareByDescending<Station> { stationRank(it.name) }.thenBy { it.name })
                .take(MAX_STATIONS_PER_SIDE)
        }
        return byName[value]?.take(1).orEmpty()
    }

    /** Fetches the directory described by the contract, with its declared TTL. */
    suspend fun resolveFromContract(contract: JsonObject): List<Station> =
        resolveFromContract(contract, System::currentTimeMillis) { url -> fetchText(url) }

    /**
     * Test seam: allows a fixed clock and fetcher without touching the network.
     * Production calls [resolveFromContract] directly.
     */
    internal suspend fun resolveFromContract(
        contract: JsonObject,
        nowMillis: () -> Long,
        fetch: suspend (String) -> String,
    ): List<Station> {
        val config = stationConfig(contract)
        return lock.withLock {
            val now = nowMillis()
            val previous = cache?.takeIf { it.url == config.url }
            if (previous != null && now - previous.fetchedAtMillis < config.ttlMillis) {
                return@withLock previous.stations
            }

            // Cancellation is not a fetch failure: let it propagate so a
            // cancelled query never turns into E_STATION_DIRECTORY (T3/T5
            // carry-forward, applied when T6 introduced bounded waits).
            val loaded = try {
                Result.success(parseStationNames(fetch(config.url)))
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                Result.failure(error)
            }
            val stations = loaded.getOrNull()?.takeIf { it.isNotEmpty() }
            if (stations != null) {
                cache = CacheEntry(config.url, stations, now)
                AppLogger.info(TAG, "station table loaded: ${stations.size} stations")
                return@withLock stations
            }

            if (previous != null) {
                AppLogger.warning(
                    TAG,
                    "station table refresh failed, reusing stale cache " +
                        "(${previous.stations.size} stations): ${loaded.exceptionOrNull()?.message}",
                )
                return@withLock previous.stations
            }
            throw IllegalStateException(
                "获取站表失败：${config.url} 无可用缓存",
                loaded.exceptionOrNull(),
            )
        }
    }

    /** Clears the process cache so tests do not leak state into each other. */
    internal fun clearCacheForTests() {
        cache = null
    }

    private fun stationConfig(contract: JsonObject): StationConfig {
        val dictionaries = contract["dictionaries"] as? JsonObject
            ?: throw IllegalArgumentException("contract has no dictionaries")
        val station = dictionaries["station"] as? JsonObject
            ?: throw IllegalArgumentException("contract has no dictionaries.station")
        val url = (station["url"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("dictionaries.station.url is required")
        val ttlHours = (station["cache_ttl_h"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
            ?: throw IllegalArgumentException("dictionaries.station.cache_ttl_h is required")
        if (ttlHours <= 0) {
            throw IllegalArgumentException("dictionaries.station.cache_ttl_h must be positive")
        }
        return StationConfig(url = url, ttlMillis = TimeUnit.HOURS.toMillis(ttlHours))
    }

    private suspend fun fetchText(url: String): String = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} for $url")
            }
            response.body?.string() ?: throw IOException("empty station table response from $url")
        }
    }

    private fun stationRank(name: String): Int = when {
        name.endsWith("南") || name.endsWith("虹桥") -> 6
        name.endsWith("北") || name.endsWith("朝阳") -> 5
        name.endsWith("东") || name.endsWith("丰台") -> 4
        name.endsWith("西") || name.endsWith("大兴") -> 3
        else -> 1
    }

    private fun normalize(raw: String): String =
        raw.replace(WHITESPACE_REGEX, "").removeSuffix("站")
}
