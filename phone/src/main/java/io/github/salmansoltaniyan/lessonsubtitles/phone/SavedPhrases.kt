package io.github.salmansoltaniyan.lessonsubtitles.phone

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.UUID

/** A time range inside a lesson MP3, in milliseconds. */
data class AudioSlice(
    val startMs: Long,
    val endMs: Long,
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

/** A Dutch/Persian phrase pair saved from a lesson for review playback. */
data class SavedPhrase(
    val id: String,
    val lessonRelPath: String,
    val lessonTitle: String,
    val row: Int,
    val dutchText: String,
    val persianText: String,
    val dutchSlice: AudioSlice?,
    val persianSlice: AudioSlice?,
    val savedAtMs: Long,
) {
    val primaryText: String get() = dutchText.ifEmpty { persianText }

    fun samePhraseAs(other: SavedPhrase): Boolean =
        lessonRelPath == other.lessonRelPath &&
            row == other.row &&
            dutchText == other.dutchText &&
            persianText == other.persianText
}

enum class SaveOutcome { SAVED, ALREADY_SAVED, NO_PAIR }

/**
 * Extracts paired Dutch + Persian segments from a [Lesson] and persists them in
 * `<lessons folder>/saved/saved_phrases.json` (with an app-private fallback if no folder is set).
 */
object SavedPhrases {

    private const val FILE_NAME = "saved_phrases.json"
    private const val TAIL_PAD_SEC = 0.08
    private val mutex = Mutex()
    private var loadedForUri: String? = null

    /**
     * Finds the Dutch + Persian pair for the segment at [anchorIndex] inside its `row`.
     * Handles both `persian -> dutch` (e.g. e, a, a, b, e or q, k) and `dutch -> persian`
     * (e.g. word_nl, word_fa, sentence_nl, sentence_fa) layouts.
     */
    fun extractPair(
        lesson: Lesson,
        file: LessonFile,
        anchorIndex: Int,
    ): SavedPhrase? {
        val anchor = lesson.segments.getOrNull(anchorIndex) ?: return null
        val rowSegs = lesson.segments.filter { it.row == anchor.row }
        if (rowSegs.isEmpty()) return null

        // Collapse consecutive identical (lang, text) repetitions such as "a, a" into one entry.
        data class Entry(val seg: Segment, val members: List<Segment>)

        val entries = mutableListOf<Entry>()
        for (seg in rowSegs) {
            val prev = entries.lastOrNull()
            if (prev != null &&
                prev.seg.isPersian == seg.isPersian &&
                prev.seg.text.trim() == seg.text.trim()
            ) {
                entries[entries.lastIndex] = prev.copy(members = prev.members + seg)
            } else {
                entries += Entry(seg, listOf(seg))
            }
        }

        val dutchEntries = entries.filter { !it.seg.isPersian }
        val persianEntries = entries.filter { it.seg.isPersian }

        val anchorEntry = entries.firstOrNull { anchor in it.members } ?: entries.first()
        val dutchEntry: Entry?
        val persianEntry: Entry?

        if (anchorEntry.seg.isPersian) {
            persianEntry = anchorEntry
            val pos = persianEntries.indexOf(anchorEntry)
            dutchEntry = when {
                dutchEntries.isEmpty() -> null
                dutchEntries.size == persianEntries.size -> dutchEntries[pos]
                dutchEntries.size == 1 -> dutchEntries[0]
                else -> dutchEntries.minByOrNull { kotlin.math.abs(it.seg.start - anchorEntry.seg.start) }
            }
        } else {
            dutchEntry = anchorEntry
            val pos = dutchEntries.indexOf(anchorEntry)
            persianEntry = when {
                persianEntries.isEmpty() -> null
                persianEntries.size == dutchEntries.size -> persianEntries[pos]
                persianEntries.size == 1 -> persianEntries[0]
                else -> persianEntries.minByOrNull { kotlin.math.abs(it.seg.start - anchorEntry.seg.start) }
            }
        }

        val dutchSeg = dutchEntry?.seg
        val persianSeg = persianEntry?.seg
        if (dutchSeg == null && persianSeg == null) return null

        return SavedPhrase(
            id = UUID.randomUUID().toString(),
            lessonRelPath = file.relPath,
            lessonTitle = file.title,
            row = anchor.row,
            dutchText = dutchSeg?.text?.trim().orEmpty(),
            persianText = persianSeg?.text?.trim().orEmpty(),
            dutchSlice = dutchSeg?.toSlice(),
            persianSlice = persianSeg?.toSlice(),
            savedAtMs = System.currentTimeMillis(),
        )
    }

    private fun Segment.toSlice(): AudioSlice? {
        val startMs = (start * 1000.0).toLong().coerceAtLeast(0L)
        val rawEndSec = if (speechEnd > start) {
            if (end > speechEnd) minOf(speechEnd + TAIL_PAD_SEC, end) else speechEnd
        } else {
            end
        }
        val endMs = (rawEndSec * 1000.0).toLong()
        if (endMs <= startMs) return null
        return AudioSlice(startMs, endMs)
    }

    suspend fun load(context: Context, treeUri: Uri?): List<SavedPhrase> = mutex.withLock {
        val items = withContext(Dispatchers.IO) { readInternal(context, treeUri) }
        loadedForUri = treeUri?.toString() ?: "local"
        LessonStore.savedPhrases.value = items
        items
    }

    suspend fun add(context: Context, treeUri: Uri?, candidate: SavedPhrase): SaveOutcome = mutex.withLock {
        val current = ensureLoadedLocked(context, treeUri)
        if (current.any { it.samePhraseAs(candidate) }) return SaveOutcome.ALREADY_SAVED
        val updated = current + candidate
        withContext(Dispatchers.IO) { writeInternal(context, treeUri, updated) }
        LessonStore.savedPhrases.value = updated
        SaveOutcome.SAVED
    }

    fun ordered(phrases: List<SavedPhrase>, newestFirst: Boolean): List<SavedPhrase> =
        if (newestFirst) phrases.reversed() else phrases

    fun startOfTodayMs(): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    fun startOfYesterdayMs(): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
        add(Calendar.DAY_OF_YEAR, -1)
    }.timeInMillis

    suspend fun removeByIds(context: Context, treeUri: Uri?, ids: Set<String>): List<SavedPhrase> = mutex.withLock {
        val current = ensureLoadedLocked(context, treeUri)
        val updated = current.filterNot { it.id in ids }
        withContext(Dispatchers.IO) { writeInternal(context, treeUri, updated) }
        LessonStore.savedPhrases.value = updated
        updated
    }

    suspend fun keepSince(context: Context, treeUri: Uri?, minSavedAtMs: Long): List<SavedPhrase> = mutex.withLock {
        val current = ensureLoadedLocked(context, treeUri)
        val updated = current.filter { it.savedAtMs >= minSavedAtMs }
        withContext(Dispatchers.IO) { writeInternal(context, treeUri, updated) }
        LessonStore.savedPhrases.value = updated
        updated
    }

    suspend fun clearAll(context: Context, treeUri: Uri?): List<SavedPhrase> = mutex.withLock {
        val updated = emptyList<SavedPhrase>()
        withContext(Dispatchers.IO) { writeInternal(context, treeUri, updated) }
        LessonStore.savedPhrases.value = updated
        updated
    }

    private suspend fun ensureLoadedLocked(context: Context, treeUri: Uri?): List<SavedPhrase> {
        val key = treeUri?.toString() ?: "local"
        if (loadedForUri == key) return LessonStore.savedPhrases.value
        val items = withContext(Dispatchers.IO) { readInternal(context, treeUri) }
        loadedForUri = key
        LessonStore.savedPhrases.value = items
        return items
    }

    private fun readInternal(context: Context, treeUri: Uri?): List<SavedPhrase> {
        val text = readTreeJson(context, treeUri) ?: readLocalJson(context) ?: return emptyList()
        return parseList(text)
    }

    private fun writeInternal(context: Context, treeUri: Uri?, phrases: List<SavedPhrase>) {
        val json = serializeList(phrases)
        if (treeUri != null) {
            try {
                writeTreeJson(context, treeUri, json)
                return
            } catch (_: Exception) {
                // Fall back to app-private storage if SAF permissions are temporarily unavailable.
            }
        }
        File(context.filesDir, FILE_NAME).writeText(json, Charsets.UTF_8)
    }

    private fun readLocalJson(context: Context): String? {
        val f = File(context.filesDir, FILE_NAME)
        return if (f.exists()) f.readText(Charsets.UTF_8) else null
    }

    private fun readTreeJson(context: Context, treeUri: Uri?): String? {
        if (treeUri == null) return null
        return try {
            val dirId = findDir(context, treeUri, create = false) ?: return null
            val entry = Library.children(context, treeUri, dirId)
                .firstOrNull { !it.isDir && it.name.equals(FILE_NAME, ignoreCase = true) }
                ?: return null
            val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, entry.id)
            context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        } catch (_: Exception) {
            null
        }
    }

    private fun writeTreeJson(context: Context, treeUri: Uri, json: String) {
        val dirId = findDir(context, treeUri, create = true) ?: error("Could not create saved directory")
        val existing = Library.children(context, treeUri, dirId)
            .firstOrNull { !it.isDir && it.name.equals(FILE_NAME, ignoreCase = true) }
        val uri = if (existing != null) {
            DocumentsContract.buildDocumentUriUsingTree(treeUri, existing.id)
        } else {
            val dirUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, dirId)
            DocumentsContract.createDocument(context.contentResolver, dirUri, "application/json", FILE_NAME)
                ?: error("Could not create $FILE_NAME")
        }
        val stream = try {
            context.contentResolver.openOutputStream(uri, "wt")
        } catch (_: Exception) {
            context.contentResolver.openOutputStream(uri, "w")
        }
        stream!!.use { it.write(json.toByteArray(Charsets.UTF_8)) }
    }

    private fun findDir(context: Context, treeUri: Uri, create: Boolean): String? {
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        Library.children(context, treeUri, rootId)
            .firstOrNull { it.isDir && it.name.equals(Library.SAVED_DIR, ignoreCase = true) }
            ?.let { return it.id }
        if (!create) return null
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
        val created = DocumentsContract.createDocument(
            context.contentResolver, rootUri, Document.MIME_TYPE_DIR, Library.SAVED_DIR,
        ) ?: return null
        return DocumentsContract.getDocumentId(created)
    }

    private fun parseList(raw: String): List<SavedPhrase> = try {
        val root = JSONObject(raw)
        val array = root.optJSONArray("phrases") ?: return emptyList()
        (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            SavedPhrase(
                id = o.optString("id").ifEmpty { UUID.randomUUID().toString() },
                lessonRelPath = o.optString("lessonRelPath", ""),
                lessonTitle = o.optString("lessonTitle", ""),
                row = o.optInt("row", 0),
                dutchText = o.optString("dutchText", ""),
                persianText = o.optString("persianText", ""),
                dutchSlice = o.optJSONObject("dutchSlice")?.toSlice(),
                persianSlice = o.optJSONObject("persianSlice")?.toSlice(),
                savedAtMs = o.optLong("savedAtMs", 0L),
            )
        }
    } catch (_: Exception) {
        emptyList()
    }

    private fun JSONObject.toSlice(): AudioSlice? {
        val start = optLong("startMs", -1L)
        val end = optLong("endMs", -1L)
        return if (start >= 0L && end > start) AudioSlice(start, end) else null
    }

    private fun serializeList(phrases: List<SavedPhrase>): String {
        val array = JSONArray()
        for (p in phrases) {
            val o = JSONObject()
                .put("id", p.id)
                .put("lessonRelPath", p.lessonRelPath)
                .put("lessonTitle", p.lessonTitle)
                .put("row", p.row)
                .put("dutchText", p.dutchText)
                .put("persianText", p.persianText)
                .put("savedAtMs", p.savedAtMs)
            p.dutchSlice?.let { s ->
                o.put("dutchSlice", JSONObject().put("startMs", s.startMs).put("endMs", s.endMs))
            }
            p.persianSlice?.let { s ->
                o.put("persianSlice", JSONObject().put("startMs", s.startMs).put("endMs", s.endMs))
            }
            array.put(o)
        }
        return JSONObject().put("phrases", array).toString(1)
    }
}
