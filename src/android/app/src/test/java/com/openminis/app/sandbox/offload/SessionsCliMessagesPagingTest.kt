package com.openminis.app.sandbox.offload

import androidx.room.Room
import com.openminis.app.data.db.AppDatabase
import com.openminis.app.data.db.MessageEntity
import com.openminis.app.data.repository.ChatRepository
import com.openminis.app.sandbox.NativeOffloadRequest
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * `minis-sessions-cli messages` pagination metadata and `--tail`
 * (self-improve cards 2026-12-23-93ef1fe4-1, 2026-12-24-9bf717ae-1,
 * 2026-12-27-91fad55e-1): blank-only rows make `count` shorter than `limit`,
 * so `has_more` / `next_offset` are the paging contract, and `--tail` reads
 * the end of a session directly.
 */
@RunWith(RobolectricTestRunner::class)
class SessionsCliMessagesPagingTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: ChatRepository
    private lateinit var cli: SessionsOffloadHandler
    private lateinit var sessionId: String

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(org.robolectric.RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        repo = ChatRepository(db.chatDao())
        cli = SessionsOffloadHandler(repo, isRunning = { false }, hasLiveJob = { false })
        sessionId = runBlocking { repo.createSession(modelId = "m", title = "Paging").id }
        runBlocking {
            // 120 rows; row 98 (0-based) has no text and is skipped by the CLI.
            for (i in 0 until 120) {
                val text = if (i == 98) "" else "msg-$i"
                val parts = JSONArray().put(JSONObject().put("type", "text").put("value", text)).toString()
                db.chatDao().insertMessage(
                    MessageEntity(
                        id = "m$i", sessionId = sessionId, role = "user", partsJson = parts,
                        createdAt = 1_000_000L + i, sortOrder = i,
                    ),
                )
            }
        }
    }

    @After
    fun tearDown() = db.close()

    private fun run(vararg argv: String): Pair<Int, String> {
        val r = cli.handle(NativeOffloadRequest(pid = 1, argv = listOf("minis-sessions-cli") + argv, env = emptyMap(), cwd = "/"))
        return r.exitCode to r.output
    }

    private fun data(out: String): JSONObject {
        val v = JSONObject(out)
        return v.getJSONObject("data")
    }

    private fun texts(d: JSONObject): List<String> {
        val a = d.getJSONArray("messages")
        return List(a.length()) { a.getJSONObject(it).getString("text") }
    }

    @Test
    fun `a full page that skipped a blank row says has_more and next_offset`() {
        val (code, out) = run("messages", "--id", sessionId, "--limit", "100")
        assertEquals(0, code)
        val d = data(out)
        assertEquals(120, d.getInt("total"))
        assertEquals(100, d.getInt("scanned"))
        assertEquals(1, d.getInt("skipped"))
        assertEquals(99, d.getInt("count"))
        assertTrue(d.getBoolean("has_more"))
        assertEquals(100, d.getInt("next_offset"))
        assertEquals("msg-0", texts(d).first())
    }

    @Test
    fun `paging by next_offset reaches the end unlike count less than limit`() {
        var offset = 0
        val got = ArrayList<String>()
        var rounds = 0
        while (true) {
            val d = data(run("messages", "--id", sessionId, "--offset", "$offset", "--limit", "100").second)
            got += texts(d)
            rounds++
            if (!d.getBoolean("has_more")) {
                assertFalse(d.has("next_offset"))
                break
            }
            offset = d.getInt("next_offset")
        }
        assertEquals(2, rounds)
        assertEquals(119, got.size)
        assertEquals("msg-119", got.last())
        assertFalse(got.contains(""))
    }

    @Test
    fun `tail returns the newest messages oldest-first`() {
        val (code, out) = run("messages", "--id", sessionId, "--tail", "5")
        assertEquals(0, code)
        val d = data(out)
        assertEquals(115, d.getInt("offset"))
        assertEquals(listOf("msg-115", "msg-116", "msg-117", "msg-118", "msg-119"), texts(d))
        assertEquals(5, d.getInt("tail"))
        assertFalse(d.getBoolean("has_more"))
    }

    @Test
    fun `tail cannot be combined with offset and must be positive`() {
        val (c1, o1) = run("messages", "--id", sessionId, "--tail", "5", "--offset", "10")
        assertEquals(2, c1)
        assertFalse(JSONObject(o1).getBoolean("ok"))
        val (c2, o2) = run("messages", "--id", sessionId, "--tail", "0")
        assertEquals(2, c2)
        assertFalse(JSONObject(o2).getBoolean("ok"))
    }

    @Test
    fun `limit over the maximum is clamped and flagged`() {
        val d = data(run("messages", "--id", sessionId, "--limit", "150").second)
        assertEquals(100, d.getInt("limit"))
        assertTrue(d.getBoolean("limit_clamped"))
        assertEquals(99, d.getInt("count"))
    }
}
