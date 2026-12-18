package io.github.salmansoltaniyan.lessonsubtitles.phone

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Log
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

/**
 * A phrase saved from a lesson for review playback: the studied-language side ("foreign", e.g.
 * Dutch) and the Persian side ("native"). Either side may have no audio.
 */
data class SavedPhrase(
    val id: String,
    val lessonRelPath: String,
    val lessonTitle: String,
    val row: Int,
    val foreignText: String,
    val foreignLang: String,
    val foreignSlice: AudioSlice?,
    val nativeText: String,
    val nativeLang: String,
    val nativeSlice: AudioSlice?,
    val savedAtMs: Long,
    /** Where the phrase is stored: a lessons folder (tree URI) or [SavedPhrases.LOCAL]. Not written. */
    val source: String = "",
    /** Name of the lessons folder of [source], shown when phrases of all folders are listed. Not written. */
    val sourceName: String = "",
    /** The lesson audio, resolved on load for phrases of another lessons folder. Not written. */
    val audioUri: Uri? = null,
) {
    val primaryText: String get() = foreignText.ifEmpty { nativeText }

    fun samePhraseAs(other: SavedPhrase): Boolean =
        lessonRelPath == other.lessonRelPath &&
            foreignText == other.foreignText &&
            nativeText == other.nativeText
}

enum class SaveOutcome { SAVED, ALREADY_SAVED, NO_PAIR }

/**
 * Builds [SavedPhrase]s from a [Lesson] and persists them in `<lessons folder>/saved/saved_phrases.json`
 * (with an app-private fallback if no folder is set). Every lessons folder has its own file; the
 * Saved tab shows the current folder's phrases or, with [Prefs.savedAllFolders], those of every
 * folder the app has access to.
 */
object SavedPhrases {

    const val LOCAL = "local"

    private const val TAG = "SavedPhrases"
    private const val FILE_NAME = "saved_phrases.json"
    private const val TAIL_PAD_SEC = 0.08
    private val mutex = Mutex()

    /** Loaded phrases per source; the current folder's first. */
    private val bySource = LinkedHashMap<String, List<SavedPhrase>>()
    private var currentKey: String? = null
    private var showingAll = false
    private var onlyToday = false

    // ---- Building a phrase from the lesson ----

    /**
     * The phrase to save for the segment at [anchorIndex]: with a translation (timeline version 2)
     * only that segment and its translation; for old timelines the Dutch + Persian pair of its row.
     */
    fun extract(lesson: Lesson, file: LessonFile, anchorIndex: Int): SavedPhrase? {
        val anchor = lesson.segments.getOrNull(anchorIndex) ?: return null
        val translation = anchor.translation ?: return extractPairLegacy(lesson, file, anchor)
        val partner = findTranslationAudio(lesson, anchor, translation)

        val anchorText = anchor.text.trim()
        val anchorIsNative = anchor.isPersian && translation.lang != Languages.PERSIAN
        val anchorSlice = anchor.toSlice()
        val partnerSlice = partner?.toSlice()
        return SavedPhrase(
            id = UUID.randomUUID().toString(),
            lessonRelPath = file.relPath,
            lessonTitle = file.title,
            row = anchor.row,
            foreignText = if (anchorIsNative) translation.text else anchorText,
            foreignLang = if (anchorIsNative) translation.lang else anchor.lang,
            foreignSlice = if (anchorIsNative) partnerSlice else anchorSlice,
            nativeText = if (anchorIsNative) anchorText else translation.text,
            nativeLang = if (anchorIsNative) anchor.lang else translation.lang,
            nativeSlice = if (anchorIsNative) anchorSlice else partnerSlice,
            savedAtMs = System.currentTimeMillis(),
        )
    }

    /**
     * The spoken segment of [translation]: in the translation's language, with the translation as
     * its text (or [anchor]'s text as its translation). The one nearest [anchor], preferring its row.
     */
    private fun findTranslationAudio(lesson: Lesson, anchor: Segment, translation: Translation): Segment? {
        val wanted = normalize(translation.text)
        val anchorText = normalize(anchor.text)
        val matches = lesson.segments.filter { seg ->
            seg !== anchor && seg.lang == translation.lang && (
                normalize(seg.text) == wanted ||
                    seg.translation?.let { normalize(it.text) == anchorText } == true
                )
        }
        if (matches.isEmpty()) return null
        val sameRow = matches.filter { it.row == anchor.row }
        return (sameRow.ifEmpty { matches }).minByOrNull { kotlin.math.abs(it.start - anchor.start) }
    }

    private val TRAILING_PUNCTUATION = Regex("[\\s.,;:!?؟،…\"'«»]+$")
    private val SPACES = Regex("\\s+")

    private fun normalize(text: String): String =
        text.trim().lowercase().replace(SPACES, " ").replace(TRAILING_PUNCTUATION, "")

    /**
     * Old timelines (no translations): finds the Dutch + Persian pair for [anchor] inside its `row`.
     * Handles both `persian -> dutch` (e.g. e, a, a, b, e or q, k) and `dutch -> persian`
     * (e.g. word_nl, word_fa, sentence_nl, sentence_fa) layouts.
     */
    private fun extractPairLegacy(lesson: Lesson, file: LessonFile, anchor: Segment): SavedPhrase? {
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

        val foreignEntries = entries.filter { !it.seg.isPersian }
        val persianEntries = entries.filter { it.seg.isPersian }

        val anchorEntry = entries.firstOrNull { anchor in it.members } ?: entries.first()
        val foreignEntry: Entry?
        val persianEntry: Entry?

        if (anchorEntry.seg.isPersian) {
            persianEntry = anchorEntry
            val pos = persianEntries.indexOf(anchorEntry)
            foreignEntry = when {
                foreignEntries.isEmpty() -> null
                foreignEntries.size == persianEntries.size -> foreignEntries[pos]
                foreignEntries.size == 1 -> foreignEntries[0]
                else -> foreignEntries.minByOrNull { kotlin.math.abs(it.seg.start - anchorEntry.seg.start) }
            }
        } else {
            foreignEntry = anchorEntry
            val pos = foreignEntries.indexOf(anchorEntry)
            persianEntry = when {
                persianEntries.isEmpty() -> null
                persianEntries.size == foreignEntries.size -> persianEntries[pos]
                persianEntries.size == 1 -> persianEntries[0]
                else -> persianEntries.minByOrNull { kotlin.math.abs(it.seg.start - anchorEntry.seg.start) }
            }
        }

        val foreignSeg = foreignEntry?.seg
        val persianSeg = persianEntry?.seg
        if (foreignSeg == null && persianSeg == null) return null

        return SavedPhrase(
            id = UUID.randomUUID().toString(),
            lessonRelPath = file.relPath,
            lessonTitle = file.title,
            row = anchor.row,
            foreignText = foreignSeg?.text?.trim().orEmpty(),
            foreignLang = foreignSeg?.lang ?: "nl",
            foreignSlice = foreignSeg?.toSlice(),
            nativeText = persianSeg?.text?.trim().orEmpty(),
            nativeLang = Languages.PERSIAN,
            nativeSlice = persianSeg?.toSlice(),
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

    // ---- Loading and changing ----

    /** Loads the phrases of [treeUri] (and, if shown, of every other folder) into the Saved tab. */
    suspend fun load(context: Context, treeUri: Uri?): List<SavedPhrase> = mutex.withLock {
        bySource.clear()
        currentKey = null
        ensureLoadedLocked(context, treeUri)
        publishLocked()
    }

    /**
     * Applies the view settings ([Prefs.savedAllFolders], [Prefs.savedOnlyToday]) after they changed,
     * and returns the shown phrases.
     */
    suspend fun refreshView(context: Context, treeUri: Uri?): List<SavedPhrase> = mutex.withLock {
        ensureLoadedLocked(context, treeUri)
        publishLocked()
    }

    suspend fun add(context: Context, treeUri: Uri?, candidate: SavedPhrase): SaveOutcome = mutex.withLock {
        ensureLoadedLocked(context, treeUri)
        val key = keyOf(treeUri)
        val current = bySource[key].orEmpty()
        if (current.any { it.samePhraseAs(candidate) }) return SaveOutcome.ALREADY_SAVED
        val updated = current + candidate.copy(source = key, sourceName = sourceName(key))
        writeSource(context, key, updated)
        bySource[key] = updated
        publishLocked()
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

    suspend fun removeByIds(context: Context, treeUri: Uri?, ids: Set<String>): List<SavedPhrase> =
        removeShown(context, treeUri) { it.id in ids }

    /** Deletes the shown phrases saved before [minSavedAtMs]. */
    suspend fun keepSince(context: Context, treeUri: Uri?, minSavedAtMs: Long): List<SavedPhrase> =
        removeShown(context, treeUri) { it.savedAtMs < minSavedAtMs }

    /** Deletes every shown phrase (of all folders when they are all shown). */
    suspend fun clearAll(context: Context, treeUri: Uri?): List<SavedPhrase> =
        removeShown(context, treeUri) { true }

    /** Removes the shown phrases matching [remove] from the file each one is stored in. */
    private suspend fun removeShown(
        context: Context,
        treeUri: Uri?,
        remove: (SavedPhrase) -> Boolean,
    ): List<SavedPhrase> = mutex.withLock {
        ensureLoadedLocked(context, treeUri)
        val keys = if (showingAll) bySource.keys.toList() else listOf(keyOf(treeUri))
        for (key in keys) {
            val current = bySource[key] ?: continue
            val updated = current.filterNot { isShown(it) && remove(it) }
            if (updated.size == current.size) continue
            writeSource(context, key, updated)
            bySource[key] = updated
        }
        publishLocked()
    }

    /** Reads what is missing for the current view: the current folder, and the others if shown. */
    private suspend fun ensureLoadedLocked(context: Context, treeUri: Uri?) {
        val key = keyOf(treeUri)
        if (currentKey != key) {
            bySource.clear()
            currentKey = key
        }
        showingAll = Prefs.savedAllFolders(context)
        onlyToday = Prefs.savedOnlyToday(context)
        withContext(Dispatchers.IO) {
            if (key !in bySource) {
                // The current folder; falls back to the app-private file as before.
                val text = treeUri?.let { readTreeJson(context, it) } ?: readLocalJson(context)
                bySource[key] = text?.let { parseList(it, key, null) }.orEmpty()
            }
            if (!showingAll) return@withContext
            for (otherKey in allSourceKeys(context)) {
                if (otherKey in bySource) continue
                bySource[otherKey] = if (otherKey == LOCAL) {
                    readLocalJson(context)?.let { parseList(it, LOCAL, null) }.orEmpty()
                } else {
                    val tree = Uri.parse(otherKey)
                    readTreeJson(context, tree)?.let { parseList(it, otherKey, tree) }.orEmpty()
                        .let { resolveAudio(context, tree, it) }
                }
            }
        }
    }

    /** Puts the shown phrases (oldest first) into [LessonStore.savedPhrases]. */
    private fun publishLocked(): List<SavedPhrase> {
        val current = currentKey?.let { bySource[it] }.orEmpty()
        val all = if (!showingAll) {
            current
        } else {
            val seen = HashSet<String>()
            bySource.values.flatten()
                .filter { seen.add(it.id) } // the local file may also be the current folder's
                .sortedBy { it.savedAtMs }
        }
        val shown = all.filter(::isShown)
        LessonStore.savedPhrases.value = shown
        return shown
    }

    private fun isShown(phrase: SavedPhrase): Boolean = !onlyToday || phrase.savedAtMs >= startOfTodayMs()

    /** The lessons folders the app may still read, and the app-private file. */
    private fun allSourceKeys(context: Context): List<String> {
        val trees = context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission && DocumentsContract.isTreeUri(it.uri) }
            .map { it.uri.toString() }
        return (trees + LOCAL).distinct()
    }

    private fun keyOf(treeUri: Uri?): String = treeUri?.toString() ?: LOCAL

    /** "Lessons" for a tree like "primary:Music/Lessons". */
    private fun sourceName(key: String): String {
        if (key == LOCAL) return ""
        return try {
            DocumentsContract.getTreeDocumentId(Uri.parse(key)).substringAfterLast('/').substringAfterLast(':')
        } catch (_: Exception) {
            ""
        }
    }

    /** Finds the audio file of each phrase inside [treeUri] (they are not in the current library). */
    private fun resolveAudio(context: Context, treeUri: Uri, phrases: List<SavedPhrase>): List<SavedPhrase> {
        if (phrases.isEmpty()) return phrases
        val listings = HashMap<String, List<Library.Entry>>()
        fun list(docId: String) = listings.getOrPut(docId) {
            try {
                Library.children(context, treeUri, docId)
            } catch (_: Exception) {
                emptyList()
            }
        }

        val byPath = HashMap<String, Uri?>()
        val rootId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: Exception) {
            return phrases
        }
        return phrases.map { phrase ->
            val uri = byPath.getOrPut(phrase.lessonRelPath) {
                var docId: String? = rootId
                val parts = phrase.lessonRelPath.split('/').filter { it.isNotEmpty() }
                for (part in parts) {
                    val parent = docId ?: break
                    docId = list(parent).firstOrNull { it.name == part }?.id
                }
                docId?.takeIf { parts.isNotEmpty() }?.let { DocumentsContract.buildDocumentUriUsingTree(treeUri, it) }
            }
            if (uri != null) phrase.copy(audioUri = uri) else phrase
        }
    }

    // ---- Files ----

    private suspend fun writeSource(context: Context, key: String, phrases: List<SavedPhrase>) =
        withContext(Dispatchers.IO) {
            val json = serializeList(phrases)
            if (key != LOCAL) {
                try {
                    writeTreeJson(context, Uri.parse(key), json)
                    return@withContext
                } catch (e: Exception) {
                    // Another folder: never let its phrases overwrite the app-private file.
                    if (key != currentKey) {
                        Log.w(TAG, "Could not write saved phrases to $key", e)
                        return@withContext
                    }
                    // Current folder: fall back to app-private storage if SAF permissions are unavailable.
                }
            }
            File(context.filesDir, FILE_NAME).writeText(json, Charsets.UTF_8)
        }

    private fun readLocalJson(context: Context): String? {
        val f = File(context.filesDir, FILE_NAME)
        return if (f.exists()) f.readText(Charsets.UTF_8) else null
    }

    private fun readTreeJson(context: Context, treeUri: Uri): String? = try {
        val dirId = findDir(context, treeUri, create = false)
        val entry = dirId?.let { id ->
            Library.children(context, treeUri, id)
                .firstOrNull { !it.isDir && it.name.equals(FILE_NAME, ignoreCase = true) }
        }
        entry?.let {
            val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, it.id)
            context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { r -> r.readText() }
        }
    } catch (_: Exception) {
        null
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

    /** Reads the file; entries written before version 2 have dutch and persian fields. */
    private fun parseList(raw: String, key: String, treeUri: Uri?): List<SavedPhrase> = try {
        val name = sourceName(key)
        val root = JSONObject(raw)
        val array = root.optJSONArray("phrases") ?: JSONArray()
        (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            val isOld = !o.has("foreignText") && !o.has("nativeText")
            SavedPhrase(
                id = o.optString("id").ifEmpty { UUID.randomUUID().toString() },
                lessonRelPath = o.optString("lessonRelPath", ""),
                lessonTitle = o.optString("lessonTitle", ""),
                row = o.optInt("row", 0),
                foreignText = o.optString(if (isOld) "dutchText" else "foreignText", ""),
                foreignLang = Languages.code(o.optString("foreignLang", "nl")),
                foreignSlice = o.optJSONObject(if (isOld) "dutchSlice" else "foreignSlice")?.toSlice(),
                nativeText = o.optString(if (isOld) "persianText" else "nativeText", ""),
                nativeLang = Languages.code(o.optString("nativeLang", Languages.PERSIAN)),
                nativeSlice = o.optJSONObject(if (isOld) "persianSlice" else "nativeSlice")?.toSlice(),
                savedAtMs = o.optLong("savedAtMs", 0L),
                source = key,
                sourceName = name,
            )
        }
    } catch (e: Exception) {
        Log.w(TAG, "Could not read saved phrases of ${treeUri ?: key}", e)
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
                .put("foreignText", p.foreignText)
                .put("foreignLang", p.foreignLang)
                .put("nativeText", p.nativeText)
                .put("nativeLang", p.nativeLang)
                .put("savedAtMs", p.savedAtMs)
            p.foreignSlice?.let { s ->
                o.put("foreignSlice", JSONObject().put("startMs", s.startMs).put("endMs", s.endMs))
            }
            p.nativeSlice?.let { s ->
                o.put("nativeSlice", JSONObject().put("startMs", s.startMs).put("endMs", s.endMs))
            }
            array.put(o)
        }
        return JSONObject().put("phrases", array).toString(1)
    }
}
