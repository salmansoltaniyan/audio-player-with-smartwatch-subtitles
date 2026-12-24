package io.github.salmansoltaniyan.lessonsubtitles.phone

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.PlayerMessage
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Changes how a lesson plays without changing the MP3, only by seeking inside it:
 * - longer silence after a segment: the segment's own silence (speech_end..end) is played again;
 * - shorter silence: the rest of the silence is skipped;
 * - Dutch repeats: each Dutch segment is played exactly N times (identical Dutch segments right
 *   after each other in the file count as one);
 * - row loop: the current row is played again and again until the loop is turned off.
 *
 * Decisions are taken a little before a segment's `end`, inside its silence, so a jump never cuts
 * the speech of the next segment. With the default settings and no loop nothing is done at all.
 */
@OptIn(UnstableApi::class)
class LessonShaper(
    private val player: ExoPlayer,
    private val onLoopChanged: (Boolean) -> Unit,
) {
    /** [nlRepeats] = 0 means "as in the file". The pause factors multiply the file's silences. */
    data class Settings(val nlPause: Float = 1f, val faPause: Float = 1f, val nlRepeats: Int = 0) {
        val isDefault: Boolean get() = nlPause == 1f && faPause == 1f && nlRepeats == 0
    }

    var settings = Settings()
        private set

    private var lesson: Lesson? = null
    private var segments: List<Segment> = emptyList()
    private var runStart = IntArray(0)
    private var runEnd = IntArray(0)

    /** Segment indexes of the looped row, or null. */
    private var loop: IntRange? = null

    private var message: PlayerMessage? = null
    private var generation = 0

    /** The segment whose decision is scheduled. */
    private var seg = -1

    /** How often the current Dutch run has been played, the current play included. */
    private var plays = 1

    /** Silence still to add to [seg]; -1 = not computed yet. */
    private var extraLeftMs = -1L

    /** Target of our own last seek: its position discontinuity is not a user seek. */
    private var ownSeekMs = Long.MIN_VALUE

    val isLooping: Boolean get() = loop != null

    private val active: Boolean get() = segments.isNotEmpty() && (!settings.isDefault || loop != null)

    fun setSettings(value: Settings) {
        if (value == settings) return
        settings = value
        resync()
    }

    /** The timeline of the lesson now in the player (null: none, or Saved mode). */
    fun setLesson(value: Lesson?) {
        if (value !== lesson) {
            lesson = value
            segments = value?.segments.orEmpty()
            computeRuns()
            setLoop(null)
        }
        resync()
    }

    /** Called for every seek discontinuity of the player. */
    fun onSeek(newPositionMs: Long) {
        if (ownSeekMs != Long.MIN_VALUE && abs(newPositionMs - ownSeekMs) <= SEEK_MATCH_MS) {
            ownSeekMs = Long.MIN_VALUE
            return
        }
        ownSeekMs = Long.MIN_VALUE
        // A seek by the user (seek bar, buttons, watch): leaving the looped row ends the loop.
        val l = loop
        if (l != null && indexAt(player.currentPosition) !in l) setLoop(null)
        resync()
    }

    /** Turns the row loop on (for the row being played) or off. Returns the new state. */
    fun toggleLoop(): Boolean {
        if (loop != null) {
            setLoop(null)
        } else if (segments.isNotEmpty()) {
            val k = indexAt(player.currentPosition).coerceAtLeast(0)
            val row = segments[k].row
            var first = k
            var last = k
            while (first > 0 && segments[first - 1].row == row) first--
            while (last < segments.lastIndex && segments[last + 1].row == row) last++
            setLoop(first..last)
        }
        resync()
        return loop != null
    }

    fun release() {
        cancelMessage()
    }

    // ---- Internals ----

    private fun setLoop(value: IntRange?) {
        if (value == loop) return
        loop = value
        onLoopChanged(value != null)
    }

    /** Identical Dutch (non-Persian) segments right after each other in one row form a run. */
    private fun computeRuns() {
        val n = segments.size
        runStart = IntArray(n)
        runEnd = IntArray(n)
        var i = 0
        while (i < n) {
            var j = i
            if (!segments[i].isPersian) {
                val text = normalize(segments[i].text)
                while (j + 1 < n && !segments[j + 1].isPersian && segments[j + 1].row == segments[i].row &&
                    normalize(segments[j + 1].text) == text
                ) j++
            }
            for (k in i..j) {
                runStart[k] = i
                runEnd[k] = j
            }
            i = j + 1
        }
    }

    private fun normalize(text: String) = text.trim().lowercase().replace(Regex("\\s+"), " ")

    private fun indexAt(positionMs: Long): Int = lesson?.indexAt(positionMs / 1000.0) ?: -1

    private fun ms(seconds: Double) = (seconds * 1000).toLong()

    private fun factor(s: Segment) = if (s.isPersian) settings.faPause else settings.nlPause

    /** The file's silence after [s] and the silence wanted, in ms. */
    private fun pauses(s: Segment): Pair<Long, Long> {
        val pause = max(0L, ms(s.end) - ms(s.speechEnd))
        return pause to (pause * factor(s)).toLong()
    }

    /** Where to decide what follows segment [k]: early in its silence when it is shortened, else just before its end. */
    private fun decisionPoint(k: Int): Long {
        val s = segments[k]
        val speechEnd = ms(s.speechEnd)
        val (pause, wanted) = pauses(s)
        return if (wanted < pause - LEAD_MS) speechEnd + wanted else max(speechEnd, ms(s.end) - LEAD_MS)
    }

    private fun isCut(k: Int): Boolean {
        val (pause, wanted) = pauses(segments[k])
        return wanted < pause - LEAD_MS
    }

    /** Starts over from the player's position. */
    private fun resync() {
        cancelMessage()
        if (!active) return
        val position = player.currentPosition
        var k = indexAt(position).coerceAtLeast(0)
        plays = k - runStart[k] + 1
        if (position > decisionPoint(k) && position >= ms(segments[k].start)) {
            // Already past the decision point of this segment: take care of the next one.
            k++
            if (k > segments.lastIndex) return
            plays = if (runStart[k] == runStart[k - 1]) plays + 1 else 1
        }
        seg = k
        extraLeftMs = -1
        schedule(k)
    }

    private fun schedule(k: Int) {
        cancelMessage()
        if (k !in segments.indices) return
        val gen = ++generation
        message = player.createMessage { _, _ -> if (gen == generation) decide(k) }
            .setLooper(Looper.getMainLooper())
            .setPosition(player.currentMediaItemIndex, decisionPoint(k))
            .setDeleteAfterDelivery(true)
            .send()
    }

    private fun cancelMessage() {
        generation++
        message?.cancel()
        message = null
    }

    /** Playback reached the decision point of segment [k]. */
    private fun decide(k: Int) {
        message = null
        if (k != seg || !active || k !in segments.indices) return
        val s = segments[k]
        val (pause, wanted) = pauses(s)
        if (extraLeftMs < 0) extraLeftMs = max(0L, wanted - pause)
        if (extraLeftMs > 0) {
            // Longer silence: play part of this segment's silence once more.
            val point = decisionPoint(k)
            val chunk = min(extraLeftMs, point - ms(s.speechEnd))
            if (chunk >= MIN_CHUNK_MS) {
                extraLeftMs -= chunk
                seek(point - chunk)
                schedule(k)
                return
            }
            extraLeftMs = 0
        }
        goNext(k)
    }

    private fun goNext(k: Int) {
        val s = segments[k]
        var next = k + 1
        var nextPlays = 1
        val repeats = settings.nlRepeats
        if (!s.isPersian && repeats > 0) {
            if (plays < repeats) {
                // Play the Dutch run once more: the file's next copy if there is one, else from its start.
                next = if (k + 1 <= runEnd[k]) k + 1 else runStart[k]
                nextPlays = plays + 1
            } else {
                next = runEnd[k] + 1
            }
        } else if (next <= segments.lastIndex && runStart[next] == runStart[k]) {
            nextPlays = plays + 1
        }
        loop?.let { if (next !in it) { next = it.first; nextPlays = 1 } }

        val natural = next == k + 1 && !isCut(k)
        seg = next
        plays = nextPlays
        extraLeftMs = -1
        if (next > segments.lastIndex) return // the lesson plays on to its end
        if (!natural) seek(ms(segments[next].start))
        schedule(next)
    }

    private fun seek(positionMs: Long) {
        ownSeekMs = positionMs
        player.seekTo(positionMs)
    }

    private companion object {
        /** Decisions are taken this long before a segment's end, inside its silence. */
        const val LEAD_MS = 80L
        /** Shorter silence pieces are not worth a seek. */
        const val MIN_CHUNK_MS = 40L
        const val SEEK_MATCH_MS = 30L
    }
}
