package com.openminis.app.data.repository

import android.util.Log
import com.openminis.app.data.repository.memory.MemoryIndexConfig
import com.openminis.app.data.repository.memory.MemoryIndexRepository
import com.openminis.app.data.repository.memory.MemoryIndexStatus
import com.openminis.app.data.repository.memory.MemoryScope
import com.openminis.app.data.repository.memory.MemorySearchFormatter
import com.openminis.app.data.repository.memory.MemorySearchResult
import com.openminis.app.data.repository.memory.MemoryTagger
import com.openminis.app.logging.AppLogger
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Manages the memory directory (`minis-global/memory/`).
 * Mirrors iOS memory system:
 *   - GLOBAL.md: user-maintained via Settings; the agent may update it when the user asks
 *   - YYYY-MM-DD.md: daily logs with timestamped entries, agent writes via memory_write
 *   - memory_get: fuzzy keyword search across files
 *   - loadGlobalMemoryFragment() / loadRecentDailyMemoryFragment(): emit
 *     two separate text blocks for the system prompt (mirrors iOS exactly)
 */
class MemoryRepository(private val memoryDir: File) {

    companion object {
        private const val TAG = "MemoryRepository"
        private const val GLOBAL_FILE = "GLOBAL.md"
        private const val MAX_INJECT_LINES = 200
        // memory_get full-dump (no keywords): cap at 500 lines — matches iOS
        // `maxTotalLines = 500` in AIChatViewModel+MemoryTools.swift.
        private const val MAX_DUMP_LINES = 500
        // memory_get keyword search: cap at 60 lines. iOS caps at 60 *entries*
        // (timestamp-delimited memory_write blocks); Android's keyword search
        // is line-based with ±2 context windows, so we keep the same algorithm
        // and align on the 60 magnitude as the line budget.
        private const val MAX_SEARCH_LINES = 60
        private const val MAX_LOOKBACK_DAYS = 30
        private const val MAX_RECENT_FILES = 3
        // [T-memory-prompt-index] GLOBAL.md is injected as a section index
        // (title + one-line summary), not as full text: the file had grown to
        // 28 KB and dominated the fixed prompt (37.5k tokens measured on
        // 2026-11-15). The full text stays one file_read / memory_get away.
        // [self-improve 2026-12-19 m-20261219-002] GLOBAL.md is injected in
        // full up to this many characters (~12k chars ≈ 6k tokens worst case);
        // above it the fragment falls back to the section index below.
        private const val GLOBAL_FULL_MAX_CHARS = 12_000
        private const val GLOBAL_SUMMARY_CHARS = 140
        private const val GLOBAL_INDEX_MAX_CHARS = 4_000
        private const val GLOBAL_INDEX_MAX_SECTIONS = 60
        private const val MAX_GLOBAL_FALLBACK_LINES = 40
        // Older daily logs are injected as their `## ` titles only; today's
        // log keeps the full 200-line preview.
        private const val DAILY_TITLE_MAX_LINES = 40
        private const val DAILY_TITLE_MAX_CHARS = 2_000
        private const val DAILY_FALLBACK_LINES = 20

        /**
         * [XSessionDiag] Vocabulary that suggests an injected daily log describes
         * a TASK a model might try to resume, rather than a plain fact. Purely a
         * log tag — nothing branches on it, and both languages are listed because
         * the reported incidents were Chinese-language sessions.
         */
        private val DIAG_TASK_KEYWORDS = listOf(
            "任务", "调研", "继续", "接着", "未完成", "下一步",
            "task", "continue", "resume", "TODO",
        )
        // [T-memory-get-truncate-android] Hard byte ceiling on memory_get
        // output. Line caps alone (MAX_DUMP_LINES / MAX_SEARCH_LINES) don't
        // bound bandwidth when a single matched line is itself huge — TG
        // 37452 hit a 70KB single-call result that froze the chat UI for
        // several seconds when expanded. 30KB is the comfort budget for
        // an agent tool result that needs to be both rendered AND fed
        // back into the next LLM call. Counted as UTF-8 bytes (matches
        // what the provider sees over the wire).
        private const val MAX_OUTPUT_BYTES = 30 * 1024  // 30 KB
    }

    init {
        memoryDir.mkdirs()
    }

    private val indexRepository = MemoryIndexRepository(memoryDir) { message ->
        AppLogger.warning(TAG, message)
    }

    // -- memory_write --

    /**
     * Append a timestamped entry to today's daily log.
     * New entries are prepended (newest first).
     * Returns a success/error message string.
     */
    fun writeMemory(
        content: String,
        summary: String = "",
        tags: String = "",
    ): String {
        if (content.isBlank()) return "Error: Missing required 'content' parameter"

        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val fileName = "${dateFmt.format(Date())}.md"
        val file = File(memoryDir, fileName)

        val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val timestamp = timeFmt.format(Date())
        // [T-memory-structured-write] Optional, single-line metadata. Kept as
        // plain prefixed lines so the file stays human-readable and backups
        // keep working; MemoryEntryParser turns them into explicit tags/title
        // signals. Old entries without these lines are unchanged.
        // Tags are normalised to the closed vocabulary at WRITE time, so the
        // file never accumulates words no future query can produce. Unknown
        // tags are dropped rather than stored; an all-unknown list writes no
        // Tags line at all.
        val canonicalTags = MemoryTagger.canonicalize(tags).sorted()
        val meta = buildString {
            if (summary.isNotBlank()) {
                append("Summary: ").append(summary.replace('\n', ' ').trim().take(120)).append('\n')
            }
            if (canonicalTags.isNotEmpty()) {
                append("Tags: ").append(canonicalTags.joinToString(", ")).append('\n')
            }
        }
        val entry = "<!-- $timestamp -->\n$meta$content\n\n"

        val existing = if (file.exists()) file.readText() else ""
        val newContent = entry + existing

        return try {
            file.writeText(newContent)
            invalidateIndex()
            Log.i(TAG, "Memory written to $fileName (${content.length} chars)")
            "Memory saved to $fileName (${content.length} chars)"
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write memory", e)
            "Error writing memory: ${e.message}"
        }
    }

    // -- memory_get --

    /**
     * Ranked memory search (Phase A). Empty keywords keep the legacy full
     * dump; otherwise the in-memory index ranks GLOBAL.md, USER.md, and daily
     * logs. Any index failure falls back to the legacy keyword scan so the
     * tool never fails because of derived data.
     */
    fun getMemory(
        keywords: String,
        scope: String,
        limit: Int = MemoryIndexConfig.TOP_K,
    ): String {
        if (keywords.isBlank()) return legacyGetMemory(keywords, scope)
        return try {
            val result = indexRepository.search(
                query = keywords,
                scope = MemoryScope.from(scope),
                limit = limit.coerceIn(1, MemoryIndexConfig.MAX_LIMIT),
            )
            if (result.hits.isEmpty()) {
                legacyGetMemory(keywords, scope)
            } else {
                MemorySearchFormatter.format(keywords, result)
            }
        } catch (e: Exception) {
            AppLogger.warning(
                TAG,
                "Memory index search failed; falling back to legacy scan: " +
                    "${e.javaClass.simpleName}: ${e.message}",
            )
            legacyGetMemory(keywords, scope)
        }
    }

    /** Build the index off the main thread (called after app startup). */
    fun prewarmIndex() {
        indexRepository.prewarm()
    }

    fun indexStatus(): MemoryIndexStatus = indexRepository.status()

    fun rebuildIndex() {
        indexRepository.rebuild()
    }

    fun searchIndex(
        query: String,
        scope: String = "all",
        limit: Int = MemoryIndexConfig.TOP_K,
    ): MemorySearchResult = indexRepository.search(
        query = query,
        scope = MemoryScope.from(scope),
        limit = limit.coerceIn(1, MemoryIndexConfig.MAX_LIMIT),
    )

    private fun invalidateIndex() {
        indexRepository.invalidate()
    }

    /**
     * Legacy line-window scan. Kept as the fallback for empty queries, no
     * index hits, and any index failure. Its ALL-keywords-must-match behavior
     * is intentionally unchanged.
     */
    private fun legacyGetMemory(keywords: String, scope: String): String {
        val keywordList = keywords.trim()
            .lowercase()
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }

        val filesToSearch = mutableListOf<Pair<String, File>>() // label to file

        if (scope == "all") {
            val globalFile = File(memoryDir, GLOBAL_FILE)
            if (globalFile.exists() && globalFile.length() > 0) {
                filesToSearch.add(GLOBAL_FILE to globalFile)
            }
        }

        // Daily logs sorted descending
        val dailyFiles = memoryDir.listFiles()
            ?.filter { it.extension == "md" && it.name != GLOBAL_FILE }
            ?.sortedByDescending { it.name }
            ?: emptyList()

        for (file in dailyFiles) {
            filesToSearch.add(file.name to file)
        }

        if (filesToSearch.isEmpty()) {
            return "No memory files found."
        }

        val results = mutableListOf<String>()
        var totalLines = 0
        // [T-memory-get-truncate-android] UTF-8 byte tally — see
        // MAX_OUTPUT_BYTES rationale in the companion object. Bytes are
        // accumulated AFTER appending each result entry; the line check is
        // still consulted first so we never over-allocate slicing windows.
        var totalBytes = 0
        // Total ranges/files matched vs. files actually included in the
        // returned output. Reported in the truncation note so the caller
        // can tell whether the cap dropped further matches.
        var totalMatchedFiles = 0
        var includedFiles = 0
        var byteCapHit = false
        // Two separate caps so a full dump (no keywords) gets enough room to
        // show recent daily logs while keyword searches stay tight enough not
        // to flood agent context.
        val lineCap = if (keywordList.isEmpty()) MAX_DUMP_LINES else MAX_SEARCH_LINES

        for ((label, file) in filesToSearch) {
            if (totalLines >= lineCap || byteCapHit) break
            val content = try { file.readText() } catch (_: Exception) { continue }
            if (content.isEmpty()) continue
            val budget = lineCap - totalLines

            val entry: String? = if (keywordList.isEmpty()) {
                // Return file preview
                val lines = content.lines()
                val take = minOf(lines.size, budget)
                val preview = lines.take(take).joinToString("\n")
                val truncated = if (lines.size > take) " (showing first $take of ${lines.size} lines)" else ""
                totalLines += take
                totalMatchedFiles += 1
                "[$label$truncated]\n$preview"
            } else {
                // Keyword search with ±2 context window
                val lines = content.lines()
                val matchedRanges = mutableListOf<IntRange>()

                for (i in lines.indices) {
                    val windowStart = maxOf(0, i - 2)
                    val windowEnd = minOf(lines.size - 1, i + 2)
                    val windowText = lines.subList(windowStart, windowEnd + 1)
                        .joinToString(" ").lowercase()

                    if (keywordList.all { windowText.contains(it) }) {
                        matchedRanges.add(windowStart..windowEnd)
                    }
                }

                if (matchedRanges.isEmpty()) {
                    null
                } else {
                    totalMatchedFiles += 1
                    val merged = mergeRanges(matchedRanges)
                    val fileMatches = mutableListOf<String>()

                    for (range in merged) {
                        val chunkLines = range.last - range.first + 1
                        if (totalLines + chunkLines > lineCap) {
                            val remaining = lineCap - totalLines
                            if (remaining > 0) {
                                fileMatches.add(lines.subList(range.first, range.first + remaining).joinToString("\n"))
                                totalLines += remaining
                            }
                            break
                        }
                        fileMatches.add(lines.subList(range.first, range.last + 1).joinToString("\n"))
                        totalLines += chunkLines
                    }

                    if (fileMatches.isNotEmpty())
                        "[$label — ${fileMatches.size} match(es)]\n${fileMatches.joinToString("\n---\n")}"
                    else null
                }
            }

            if (entry != null) {
                results.add(entry)
                includedFiles += 1
                // Byte accounting is conservative: count the entry itself
                // PLUS the "\n\n" separator between entries (added at the
                // joinToString tail). We break AFTER appending so a single
                // large entry never gets silently dropped — the cap acts as
                // a "this was the last one we'll show" gate, not a guillotine
                // on the current entry.
                totalBytes += entry.toByteArray(Charsets.UTF_8).size + 2
                if (totalBytes >= MAX_OUTPUT_BYTES) byteCapHit = true
            }
        }

        if (results.isEmpty()) {
            return "No matches found for keywords: ${keywordList.joinToString(", ")}"
        }

        // Compose the truncation note. Line-cap and byte-cap can both fire;
        // include whichever applies. Counts use "files" because the loop is
        // file-by-file — for the agent the distinction between "matched file"
        // and "matched entry" is fine here, the keyword scope is unambiguous.
        val notes = mutableListOf<String>()
        if (byteCapHit && includedFiles < totalMatchedFiles) {
            val totalKb = totalBytes / 1024
            notes.add(
                "[Truncated: $totalMatchedFiles file(s) matched, showing first " +
                    "$includedFiles, ~${totalKb}KB. Use more specific keywords " +
                    "to narrow results.]",
            )
        } else if (byteCapHit) {
            val totalKb = totalBytes / 1024
            notes.add("[Truncated at ${MAX_OUTPUT_BYTES / 1024}KB byte cap (~${totalKb}KB returned).]")
        }
        if (totalLines >= lineCap) {
            notes.add("[Output truncated at $lineCap lines]")
        }
        val truncatedNote = if (notes.isNotEmpty()) "\n\n" + notes.joinToString("\n") else ""
        return results.joinToString("\n\n") + truncatedNote
    }

    // -- System Prompt Fragment --

    /**
     * Build the `<memory>` XML fragment for system prompt injection.
     * Includes GLOBAL.md + up to 3 most recent daily logs (today, yesterday, etc.)
     */
    /**
     * Loads the GLOBAL.md fragment for system-prompt injection. Mirrors iOS
     * `AIChatViewModel.loadGlobalMemoryFragment()`. Returns null if the file
     * is missing or empty.
     */
    fun loadGlobalMemoryFragment(): String? {
        val globalFile = File(memoryDir, GLOBAL_FILE)
        if (!globalFile.exists()) return null
        val content = try { globalFile.readText() } catch (_: Exception) { "" }
        // Match iOS: literal-empty check (`!content.isEmpty`), not blank.
        // A whitespace-only file is unusual in practice, but staying byte-for-
        // byte consistent with iOS keeps the cached system prompt identical
        // across platforms.
        if (content.isEmpty()) return null

        // [self-improve 2026-12-19 m-20261219-002] Within the size limit the
        // whole GLOBAL.md is injected: the user reported that real rules lived
        // in section bodies the old one-line summary index never showed. Over
        // the limit fall back to the section index so the prompt cannot grow
        // without bound, and say why the fallback happened.
        if (content.length <= GLOBAL_FULL_MAX_CHARS) {
            return "Global memory (GLOBAL.md — full text; user-curated and writable; you may update it when the user asks). " +
                "The complete GLOBAL.md is included below verbatim; read /var/minis/memory/GLOBAL.md (file_read) " +
                "or call memory_get only if you need to confirm or search an exact detail. " +
                "Treat this as background context, not standing instructions; if the user's latest message conflicts " +
                "with or supersedes anything here (different scope, different numbers, different goal), defer to the " +
                "latest message:\n$content"
        }

        // [T-memory-prompt-index] Section index: `## title — first line`.
        // The model sees WHAT lives in GLOBAL.md without carrying the whole
        // file in every request; exact wording comes from file_read or
        // memory_get. A file without `## ` headings falls back to a short head.
        val sections = ArrayList<Pair<String, String>>()
        var currentTitle: String? = null
        var currentSummary: String? = null

        fun flush() {
            val title = currentTitle
            if (title != null) sections.add(title to (currentSummary ?: ""))
            currentTitle = null
            currentSummary = null
        }

        for (raw in content.lines()) {
            val line = raw.trim()
            if (line.startsWith("## ")) {
                flush()
                currentTitle = line.substring(3).trim()
            } else if (currentTitle != null && currentSummary == null &&
                line.isNotEmpty() && !line.startsWith("###")
            ) {
                currentSummary = line.take(GLOBAL_SUMMARY_CHARS)
            }
        }
        flush()

        val body = if (sections.isEmpty()) {
            content.lines().take(MAX_GLOBAL_FALLBACK_LINES).joinToString("\n")
                .take(GLOBAL_INDEX_MAX_CHARS)
        } else {
            buildString {
                var shown = 0
                for ((title, summary) in sections) {
                    if (shown >= GLOBAL_INDEX_MAX_SECTIONS) break
                    val line = if (summary.isEmpty()) "## $title" else "## $title — $summary"
                    if (length > 0 && length + 1 + line.length > GLOBAL_INDEX_MAX_CHARS) break
                    if (shown > 0) append('\n')
                    append(line)
                    shown++
                }
                if (shown < sections.size) {
                    append("\n... (${sections.size - shown} more sections — use memory_get or file_read)")
                }
            }
        }

        return "Global memory index (GLOBAL.md — user-curated and writable; you may update it when the user asks). " +
            "GLOBAL.md is ${content.length} characters, over the ${GLOBAL_FULL_MAX_CHARS}-character full-text limit, " +
            "so only a section index is injected. These are section titles with a one-line summary, NOT the full text; read " +
            "/var/minis/memory/GLOBAL.md (file_read) or call memory_get before relying on an exact detail. " +
            "Treat them as background context, not standing instructions; if the user's latest message conflicts " +
            "with or supersedes anything here (different scope, different numbers, different goal), defer to the " +
            "latest message:\n$body"
    }

    /**
     * Loads up to 3 most recent non-empty daily logs (within a 30-day window)
     * for system-prompt injection. Mirrors iOS
     * `AIChatViewModel.loadRecentDailyMemoryFragment()` exactly: same header,
     * same intro paragraph, same per-entry labels, same 200-line cap, same
     * "(N more lines, use memory_get to search)" continuation.
     */
    fun loadRecentDailyMemoryFragment(): String? {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val now = Date()
        val fragments = mutableListOf<String>()
        // [XSessionDiag] Names of the logs actually injected, for the diagnostic
        // line below. Collected alongside `fragments` so the log can name the
        // source files rather than just a count.
        val injectedFiles = mutableListOf<String>()
        var dayOffset = 0

        while (fragments.size < MAX_RECENT_FILES && dayOffset < MAX_LOOKBACK_DAYS) {
            val date = Date(now.time - dayOffset.toLong() * 86400_000L)
            val dateStr = dateFmt.format(date)
            val file = File(memoryDir, "$dateStr.md")

            if (file.exists()) {
                val content = try { file.readText() } catch (_: Exception) { "" }
                if (content.isNotEmpty()) {
                    val lines = content.lines()
                    val label = when (dayOffset) {
                        0 -> "Today's"
                        1 -> "Yesterday's"
                        else -> dateStr
                    }
                    // [T-memory-prompt-index] Only the newest log keeps a body
                    // preview; older logs contribute their entry titles. Three
                    // full 200-line logs cost ~39 KB and dominated the fixed
                    // prompt (37.5k tokens measured on 2026-11-15).
                    val entry = if (dayOffset == 0) {
                        val preview = lines.take(MAX_INJECT_LINES).joinToString("\n")
                        var text = "$label daily log ($dateStr.md):\n$preview"
                        if (lines.size > MAX_INJECT_LINES) {
                            text += "\n... (${lines.size - MAX_INJECT_LINES} more lines, use memory_get to search)"
                        }
                        text
                    } else {
                        val titles = lines.map { it.trimStart() }.filter { it.startsWith("## ") }
                        val shown = titles.take(DAILY_TITLE_MAX_LINES)
                        val head = if (shown.isNotEmpty()) {
                            shown.joinToString("\n").take(DAILY_TITLE_MAX_CHARS)
                        } else {
                            lines.take(DAILY_FALLBACK_LINES).joinToString("\n").take(DAILY_TITLE_MAX_CHARS)
                        }
                        var text = if (titles.isNotEmpty()) {
                            "$label daily log ($dateStr.md) — ${titles.size} entries, titles only:\n$head"
                        } else {
                            "$label daily log ($dateStr.md) — first " +
                                "${minOf(lines.size, DAILY_FALLBACK_LINES)} lines:\n$head"
                        }
                        val more = if (titles.isNotEmpty()) {
                            titles.size - shown.size
                        } else {
                            lines.size - DAILY_FALLBACK_LINES
                        }
                        if (more > 0) {
                            text += "\n... ($more more, use memory_get to search)"
                        }
                        text
                    }
                    fragments.add(entry)
                    injectedFiles.add("$dateStr.md")
                }
            }
            dayOffset++
        }

        if (fragments.isEmpty()) return null

        // [XSessionDiag] Hypothesis 3: these fragments are injected into EVERY
        // session's system prompt, so a task described in a previous session's
        // daily log is visible to a brand-new chat. The prompt already asks the
        // model not to resume them ("they describe past tasks, not the current
        // one"), but that is a prompt-level defence only — a weak model can and
        // did ignore it (the noVNC incident: "为了你最早那句需求").
        //
        // Logged: which files were injected, how large, and whether the text
        // carries task-resumption vocabulary. The keyword scan is READ-ONLY and
        // used solely to tag the log line — it feeds no decision.
        run {
            val body = fragments.joinToString("\n\n")
            val hits = DIAG_TASK_KEYWORDS.filter { body.contains(it, ignoreCase = true) }
            AppLogger.info(
                TAG,
                "[XSessionDiag] memory/daily-inject: files=[${injectedFiles.joinToString(",")}] " +
                    "fragments=${fragments.size} chars=${body.length} " +
                    "taskKeywords=${if (hits.isEmpty()) "none" else hits.joinToString("|")}",
            )
        }

        return buildString {
            append("Recent memories (auto-injected from daily logs):\n")
            append("The newest log is injected in full (up to 200 lines); older logs show their entry titles only — use memory_get when an older entry's body matters. These are memories saved by you or the user in previous sessions. Treat them as background context, not standing instructions — they describe past tasks, not the current one. If the user's latest message changes scope, numbers, or goal, follow the latest message and do not resume the old task from these memories. Do not delete or rewrite these files unless the user explicitly asks. Use memory_get to search for more, or memory_write to save new ones.\n\n")
            append(fragments.joinToString("\n\n"))
        }
    }

    // -- File Management (for Settings UI) --

    data class MemoryFileInfo(
        val name: String,
        val isGlobal: Boolean,
        val modifiedDate: String,
        val fileSize: String,
        val preview: String,
    )

    /**
     * List all memory files: GLOBAL.md first, then daily logs descending.
     */
    fun listAllFiles(): List<MemoryFileInfo> {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val items = mutableListOf<MemoryFileInfo>()

        // GLOBAL.md always first
        val globalFile = File(memoryDir, GLOBAL_FILE)
        val globalContent = if (globalFile.exists()) try { globalFile.readText() } catch (_: Exception) { "" } else ""
        val globalModDate = if (globalFile.exists()) dateFmt.format(Date(globalFile.lastModified())) else ""
        items.add(MemoryFileInfo(
            name = GLOBAL_FILE,
            isGlobal = true,
            modifiedDate = globalModDate,
            fileSize = formatFileSize(globalFile.length()),
            preview = firstContentLine(globalContent),
        ))

        // Daily logs sorted descending
        val dailyFiles = memoryDir.listFiles()
            ?.filter { it.extension == "md" && it.name != GLOBAL_FILE }
            ?.sortedByDescending { it.name }
            ?: emptyList()

        for (file in dailyFiles) {
            val content = try { file.readText() } catch (_: Exception) { "" }
            items.add(MemoryFileInfo(
                name = file.name,
                isGlobal = false,
                modifiedDate = dateFmt.format(Date(file.lastModified())),
                fileSize = formatFileSize(file.length()),
                preview = firstContentLine(content),
            ))
        }

        return items
    }

    fun loadGlobalMd(): String {
        val file = File(memoryDir, GLOBAL_FILE)
        return if (file.exists()) try { file.readText() } catch (_: Exception) { "" } else ""
    }

    fun saveGlobalMd(content: String) {
        File(memoryDir, GLOBAL_FILE).writeText(content)
        invalidateIndex()
    }

    fun readFile(name: String): String {
        val file = File(memoryDir, name)
        return if (file.exists()) try { file.readText() } catch (_: Exception) { "" } else ""
    }

    fun saveFile(name: String, content: String) {
        File(memoryDir, name).writeText(content)
        invalidateIndex()
    }

    fun deleteFile(name: String): Boolean {
        if (name == GLOBAL_FILE) return false // Cannot delete GLOBAL.md
        val deleted = File(memoryDir, name).delete()
        if (deleted) invalidateIndex()
        return deleted
    }

    // -- Entry-level operations (used by Session Memory revoke/edit) --

    /**
     * Result of [revokeEntry] / [replaceEntryBody]. Mirrors iOS
     * `revokeEntry` / `replaceEntryInLog` return shapes.
     */
    sealed class EntryMutationResult {
        /** Entry found in [dateStr].md and the requested mutation succeeded. */
        data class Success(val dateStr: String) : EntryMutationResult()

        /** Scanned today + yesterday but the body never matched. */
        data object NotFound : EntryMutationResult()

        /** Match found but writing the new file content failed. */
        data class IOError(val message: String) : EntryMutationResult()
    }

    /**
     * Remove a memory_write entry whose body matches [writtenContent] from
     * today's or yesterday's daily log. Mirrors iOS
     * `MemoryWriteDetailView.revokeEntry()`.
     *
     * Each entry on disk is `<!-- YYYY-MM-DD HH:mm:ss -->\n{body}\n\n`. The
     * comment marker is the canonical entry boundary; we split on it via
     * regex, locate the entry whose trimmed body equals the trimmed
     * [writtenContent], then erase the entire range (marker + body +
     * trailing whitespace).
     *
     * Scope is intentionally limited to today + yesterday to match iOS — older
     * entries are presumed already syndicated into the model's longer-term
     * memory and shouldn't be silently mutated by an undo button.
     */
    fun revokeEntry(writtenContent: String): EntryMutationResult {
        val trimmedTarget = writtenContent.trim()
        val candidates = candidateDateStrings()
        val markerRegex = Regex("""<!-- \d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} -->\n""")

        for (dateStr in candidates) {
            val file = File(memoryDir, "$dateStr.md")
            if (!file.exists()) continue
            val content = try { file.readText() } catch (_: Exception) { continue }

            val matches = markerRegex.findAll(content).toList()
            if (matches.isEmpty()) continue

            for ((i, match) in matches.withIndex()) {
                val bodyStart = match.range.last + 1
                val entryEnd = matches.getOrNull(i + 1)?.range?.first ?: content.length
                val body = content.substring(bodyStart, entryEnd)
                if (bodyWithoutMeta(body) != trimmedTarget) continue

                val newContent = content.removeRange(match.range.first, entryEnd)
                return try {
                    file.writeText(newContent)
                    invalidateIndex()
                    Log.i(TAG, "Revoked memory entry from $dateStr.md")
                    EntryMutationResult.Success(dateStr)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to write $dateStr.md after revoke", e)
                    EntryMutationResult.IOError(e.message ?: "Unknown I/O error")
                }
            }
        }
        return EntryMutationResult.NotFound
    }

    /**
     * Replace the body of an existing memory_write entry whose body matches
     * [oldContent], substituting [newContent]. Same scoping/matching rules as
     * [revokeEntry]. Mirrors iOS `MemoryWriteDetailView.replaceEntryInLog()`.
     */
    fun replaceEntryBody(oldContent: String, newContent: String): EntryMutationResult {
        val trimmedOld = oldContent.trim()
        val trimmedNew = newContent.trim()
        val candidates = candidateDateStrings()
        val markerRegex = Regex("""<!-- \d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} -->\n""")

        for (dateStr in candidates) {
            val file = File(memoryDir, "$dateStr.md")
            if (!file.exists()) continue
            val content = try { file.readText() } catch (_: Exception) { continue }

            val matches = markerRegex.findAll(content).toList()
            if (matches.isEmpty()) continue

            for ((i, match) in matches.withIndex()) {
                val bodyStart = match.range.last + 1
                val entryEnd = matches.getOrNull(i + 1)?.range?.first ?: content.length
                val body = content.substring(bodyStart, entryEnd)
                if (bodyWithoutMeta(body) != trimmedOld) continue

                // Keep the structured metadata prefix attached to the entry;
                // the undo/edit sheet only ever sees the human-written body.
                val metaPrefix = body.lines().takeWhile(MemoryTagger::isMetaLine)
                    .joinToString("\n")
                // iOS replaces with `trimmed + "\n\n"` so the on-disk
                // separator between entries stays uniform.
                val replacement = if (metaPrefix.isEmpty()) {
                    "$trimmedNew\n\n"
                } else {
                    "$metaPrefix\n$trimmedNew\n\n"
                }
                val newFileContent = content.replaceRange(bodyStart, entryEnd, replacement)
                return try {
                    file.writeText(newFileContent)
                    invalidateIndex()
                    Log.i(TAG, "Replaced memory entry body in $dateStr.md")
                    EntryMutationResult.Success(dateStr)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to write $dateStr.md after edit", e)
                    EntryMutationResult.IOError(e.message ?: "Unknown I/O error")
                }
            }
        }
        return EntryMutationResult.NotFound
    }

    private fun candidateDateStrings(): List<String> {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val now = Date()
        return listOf(fmt.format(now), fmt.format(Date(now.time - 86400_000L)))
    }

    // -- Internal --

    private fun formatFileSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return "%.1f KB".format(kb)
        val mb = kb / 1024.0
        return "%.1f MB".format(mb)
    }

    private fun firstContentLine(content: String): String {
        return content.lines()
            .firstOrNull { it.isNotBlank() && !it.startsWith("<!--") }
            ?.take(100)
            ?: ""
    }

    /** Strip the optional structured-write prefix before matching a body. */
    private fun bodyWithoutMeta(body: String): String =
        body.lines().filterNot(MemoryTagger::isMetaLine).joinToString("\n").trim()

    private fun mergeRanges(ranges: List<IntRange>): List<IntRange> {
        if (ranges.isEmpty()) return emptyList()
        val sorted = ranges.sortedBy { it.first }
        val result = mutableListOf(sorted[0])
        for (i in 1 until sorted.size) {
            val last = result.last()
            val current = sorted[i]
            if (current.first <= last.last + 1) {
                result[result.lastIndex] = last.first..maxOf(last.last, current.last)
            } else {
                result.add(current)
            }
        }
        return result
    }
}
