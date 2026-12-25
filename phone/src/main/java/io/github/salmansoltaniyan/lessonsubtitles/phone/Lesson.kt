package io.github.salmansoltaniyan.lessonsubtitles.phone

import android.net.Uri
import org.json.JSONObject

/** The written translation of a segment (timeline version 2). [lang] is a language code. */
data class Translation(val lang: String, val text: String) {
    val isRtl: Boolean get() = Languages.isRtl(lang)
}

/**
 * One spoken line of the lesson. Times are in seconds from the start of the MP3.
 * [lang] is a language code (nl, fa, en, de, ...); old timelines with names are mapped on parse.
 */
data class Segment(
    val start: Double,
    val speechEnd: Double,
    val end: Double,
    val row: Int,
    val tag: String,
    val lang: String,
    val text: String,
    val translation: Translation? = null,
) {
    val isPersian: Boolean get() = lang == Languages.PERSIAN
    val isRtl: Boolean get() = Languages.isRtl(lang)
}

object Languages {
    const val PERSIAN = "fa"

    private val NAME_TO_CODE = mapOf(
        "dutch" to "nl",
        "persian" to "fa",
        "farsi" to "fa",
        "english" to "en",
        "german" to "de",
    )
    private val RTL = setOf("fa", "ar", "he", "ur")

    /** A language code for [value], which may be a code ("nl") or an old name ("dutch"). */
    fun code(value: String?): String {
        val v = value?.trim()?.lowercase().orEmpty()
        if (v.isEmpty()) return "nl"
        return NAME_TO_CODE[v] ?: v
    }

    fun isRtl(code: String): Boolean = code(code) in RTL

    /** Short label for the UI, e.g. "NL", "FA". */
    fun label(code: String): String = code(code).uppercase()
}

/** An MP3 file plus its timeline (from the ID3 tag or an old JSON file next to it). */
data class Lesson(
    val audioUri: Uri,
    val title: String,
    /** The "audio" field of the JSON: the MP3 file name the timeline was made for. */
    val audioNameInJson: String,
    val durationSec: Double,
    val segments: List<Segment>,
) {
    /**
     * Index of the segment to show at [seconds]: the last segment whose start is <= [seconds].
     * A segment stays on screen until the next one starts (also during the pause after it).
     * Returns -1 before the first segment.
     */
    fun indexAt(seconds: Double): Int {
        var lo = 0
        var hi = segments.size - 1
        var found = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (segments[mid].start <= seconds) {
                found = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return found
    }

    /**
     * The segment to show for the spoken segment [index]: with [holdDuringPersian], a Persian
     * segment shows the last non-Persian segment before it instead (if there is one).
     */
    fun shownIndex(index: Int, holdDuringPersian: Boolean): Int {
        if (!holdDuringPersian || index < 0 || !segments[index].isPersian) return index
        for (i in index - 1 downTo 0) if (!segments[i].isPersian) return i
        return index
    }

    /**
     * The translation of segment [index]: its `translation` field, or for old timelines the text of
     * the nearest segment of the same row in another language (the one after it first). Null if none.
     */
    fun translationFor(index: Int): Translation? {
        val s = segments.getOrNull(index) ?: return null
        s.translation?.let { return it }
        var best: Segment? = null
        var bestScore = Int.MAX_VALUE
        for ((i, o) in segments.withIndex()) {
            if (o.row != s.row || o.lang == s.lang || o.text.isBlank()) continue
            val score = 2 * kotlin.math.abs(i - index) + if (i > index) 0 else 1
            if (score < bestScore) {
                bestScore = score
                best = o
            }
        }
        return best?.let { Translation(it.lang, it.text) }
    }

    companion object {
        fun parse(audioUri: Uri, title: String, json: String): Lesson {
            val root = JSONObject(json)
            val array = root.getJSONArray("segments")
            val segments = (0 until array.length()).map { i ->
                val o = array.getJSONObject(i)
                val end = o.optDouble("end", 0.0)
                Segment(
                    start = o.getDouble("start"),
                    speechEnd = o.optDouble("speech_end", end),
                    end = end,
                    row = o.optInt("row", 0),
                    tag = o.optString("tag", ""),
                    lang = Languages.code(o.optString("lang", "nl")),
                    text = o.optString("text", ""),
                    translation = o.optJSONObject("translation")?.let { t ->
                        val text = t.optString("text", "").trim()
                        if (text.isEmpty()) null else Translation(Languages.code(t.optString("lang", "fa")), text)
                    },
                )
            }.sortedBy { it.start }
            require(segments.isNotEmpty()) { "The JSON file has no segments." }
            return Lesson(
                audioUri = audioUri,
                title = title,
                audioNameInJson = root.optString("audio", ""),
                durationSec = root.optDouble("duration", segments.last().end),
                segments = segments,
            )
        }
    }
}
