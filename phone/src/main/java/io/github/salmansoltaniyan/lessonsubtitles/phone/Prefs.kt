package io.github.salmansoltaniyan.lessonsubtitles.phone

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/** What happens when a lesson ends. */
enum class EndMode(val labelRes: Int) {
    OFF(R.string.end_mode_off),
    REPEAT_LESSON(R.string.end_mode_repeat),
    NEXT(R.string.end_mode_next),
    LOOP(R.string.end_mode_loop),
}

/** User settings that survive app restarts. */
object Prefs {
    private const val END_MODE = "end_mode"
    private const val OLD_REPEAT_LESSON = "repeat_lesson" // version 0.1.2
    private const val SPEED = "speed"
    private const val HOLD_TEXT = "hold_text_during_persian"
    private const val KEEP_WATCH_OPEN = "keep_watch_open"
    private const val LAST_QUEUE_ITEMS = "last_queue_items"
    private const val AUTO_OPEN_WATCH = "auto_open_watch"
    private const val LESSONS_FOLDER = "lessons_folder"
    private const val LAST_QUEUE = "last_queue"
    private const val LAST_LESSON = "last_lesson"
    private const val LAST_POSITION = "last_position"
    private const val SAVED_PERSIAN_FIRST = "saved_persian_first"
    private const val SAVED_AFTER_FA_MULT = "saved_after_fa_mult"
    private const val SAVED_AFTER_NL_MULT = "saved_after_nl_mult"
    private const val SAVED_LOOP = "saved_loop"
    private const val SAVED_NEWEST_FIRST = "saved_newest_first"
    private const val SAVED_ALL_FOLDERS = "saved_all_folders"
    private const val SAVED_ONLY_TODAY = "saved_only_today"
    private const val PAUSE_AFTER_NL = "lesson_pause_after_nl"
    private const val PAUSE_AFTER_FA = "lesson_pause_after_fa"
    private const val NL_REPEATS = "lesson_nl_repeats"

    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun endMode(context: Context): EndMode {
        val p = prefs(context)
        val saved = p.getString(END_MODE, null)
        if (saved != null) return EndMode.entries.firstOrNull { it.name == saved } ?: EndMode.NEXT
        return if (p.getBoolean(OLD_REPEAT_LESSON, false)) EndMode.REPEAT_LESSON else EndMode.NEXT
    }

    fun setEndMode(context: Context, mode: EndMode) =
        prefs(context).edit().putString(END_MODE, mode.name).apply()

    fun isEndModeKey(key: String?) = key == END_MODE

    /** Playback speeds offered to the user. */
    val SPEEDS = floatArrayOf(0.5f, 0.6f, 0.7f, 0.75f, 0.8f, 0.9f, 1f, 1.1f, 1.25f, 1.5f, 1.75f, 2f)

    /** Playback speed; 1 is normal. The pitch of the voice does not change. */
    fun speed(context: Context) = prefs(context).getFloat(SPEED, 1f)
    fun setSpeed(context: Context, speed: Float) = prefs(context).edit().putFloat(SPEED, speed).apply()
    fun isSpeedKey(key: String?) = key == SPEED

    /** Factors for the lesson's silences after Dutch / Persian segments (1 = as in the file). */
    val PAUSE_FACTORS = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 2.5f, 3f)

    /** Dutch repeats offered; 0 = as in the file. */
    val NL_REPEAT_CHOICES = intArrayOf(0, 1, 2, 3, 4)

    fun pauseAfterNl(context: Context) = prefs(context).getFloat(PAUSE_AFTER_NL, 1f)
    fun setPauseAfterNl(context: Context, value: Float) = prefs(context).edit().putFloat(PAUSE_AFTER_NL, value).apply()
    fun pauseAfterFa(context: Context) = prefs(context).getFloat(PAUSE_AFTER_FA, 1f)
    fun setPauseAfterFa(context: Context, value: Float) = prefs(context).edit().putFloat(PAUSE_AFTER_FA, value).apply()
    fun nlRepeats(context: Context) = prefs(context).getInt(NL_REPEATS, 0)
    fun setNlRepeats(context: Context, value: Int) = prefs(context).edit().putInt(NL_REPEATS, value).apply()

    fun shapeSettings(context: Context) =
        LessonShaper.Settings(pauseAfterNl(context), pauseAfterFa(context), nlRepeats(context))

    fun isShapeKey(key: String?) = key == PAUSE_AFTER_NL || key == PAUSE_AFTER_FA || key == NL_REPEATS

    /** Shows a speed as "0.8×", "1×", "1.25×". */
    fun speedLabel(speed: Float): String =
        java.math.BigDecimal(speed.toString()).stripTrailingZeros().toPlainString() + "×"

    /**
     * While a Persian segment is spoken, keep showing the text before it (Dutch, English, ...),
     * so the text only changes for the other languages.
     */
    fun holdTextDuringPersian(context: Context) = prefs(context).getBoolean(HOLD_TEXT, true)
    fun setHoldTextDuringPersian(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean(HOLD_TEXT, value).apply()
    fun isHoldTextKey(key: String?) = key == HOLD_TEXT

    /** While playing, open the watch app again when another app or the watch face covers it. */
    fun keepWatchOpen(context: Context) = prefs(context).getBoolean(KEEP_WATCH_OPEN, true)
    fun setKeepWatchOpen(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean(KEEP_WATCH_OPEN, value).apply()

    /** Open the app on the watch when playback starts. */
    fun autoOpenWatch(context: Context) = prefs(context).getBoolean(AUTO_OPEN_WATCH, true)
    fun setAutoOpenWatch(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean(AUTO_OPEN_WATCH, value).apply()

    /** The lessons folder picked by the user (a document tree URI). */
    fun lessonsFolder(context: Context): Uri? =
        prefs(context).getString(LESSONS_FOLDER, null)?.let(Uri::parse)
    fun setLessonsFolder(context: Context, uri: Uri) =
        prefs(context).edit().putString(LESSONS_FOLDER, uri.toString()).apply()

    // ---- Position of each lesson, to continue where the user stopped ----

    private fun positions(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences("positions", Context.MODE_PRIVATE)

    /** Where the user stopped in the lesson at [path] (0 if never played or finished). */
    fun lessonPosition(context: Context, path: String): Long = positions(context).getLong(path, 0)

    fun setLessonPosition(context: Context, path: String, positionMs: Long) {
        val edit = positions(context).edit()
        if (positionMs > 0) edit.putLong(path, positionMs) else edit.remove(path)
        edit.apply()
    }

    /** Where the user was: queue id (see PlayQueue.id), lesson path and position. */
    data class LastPlayed(val queueId: String, val lessonPath: String, val positionMs: Long)

    fun lastPlayed(context: Context): LastPlayed? {
        val p = prefs(context)
        val queue = p.getString(LAST_QUEUE, null) ?: return null
        val lesson = p.getString(LAST_LESSON, null) ?: return null
        return LastPlayed(queue, lesson, p.getLong(LAST_POSITION, 0))
    }

    /**
     * The queue that was played last, with its files, so the player can start it without scanning
     * the lessons folder (for example when the watch starts playback and the app is not open).
     */
    fun setLastQueue(context: Context, queue: PlayQueue) {
        val items = JSONArray()
        for (f in queue.items) {
            items.put(
                JSONObject()
                    .put("path", f.relPath).put("name", f.fileName).put("folder", f.folder)
                    .put("audio", f.audioUri.toString()).put("json", f.jsonUri?.toString() ?: "")
                    .put("tag", f.hasTag)
            )
        }
        val json = JSONObject().put("id", queue.id).put("title", queue.title).put("items", items)
        prefs(context).edit().putString(LAST_QUEUE_ITEMS, json.toString()).apply()
    }

    fun lastQueue(context: Context): PlayQueue? = try {
        val saved = prefs(context).getString(LAST_QUEUE_ITEMS, null)
        if (saved == null) {
            null
        } else {
            val json = JSONObject(saved)
            val items = json.getJSONArray("items")
            PlayQueue(
                id = json.getString("id"),
                title = json.optString("title"),
                items = (0 until items.length()).map { i ->
                    val o = items.getJSONObject(i)
                    LessonFile(
                        relPath = o.getString("path"),
                        fileName = o.getString("name"),
                        folder = o.optString("folder"),
                        audioUri = Uri.parse(o.getString("audio")),
                        jsonUri = o.optString("json").ifEmpty { null }?.let(Uri::parse),
                        hasTag = o.optBoolean("tag"),
                    )
                },
            ).takeIf { it.items.isNotEmpty() }
        }
    } catch (_: Exception) {
        null
    }

    fun setLastPlayed(context: Context, last: LastPlayed) = prefs(context).edit()
        .putString(LAST_QUEUE, last.queueId)
        .putString(LAST_LESSON, last.lessonPath)
        .putLong(LAST_POSITION, last.positionMs)
        .apply()

    // ---- Saved phrases player settings ----

    /** Default true: play Persian first, then Dutch. */
    fun savedPersianFirst(context: Context) = prefs(context).getBoolean(SAVED_PERSIAN_FIRST, true)
    fun setSavedPersianFirst(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean(SAVED_PERSIAN_FIRST, value).apply()

    /** Silence duration after Persian speech as a multiplier of its spoken duration. */
    fun savedAfterFaMultiplier(context: Context) = prefs(context).getFloat(SAVED_AFTER_FA_MULT, 1f).coerceAtLeast(0f)
    fun setSavedAfterFaMultiplier(context: Context, value: Float) =
        prefs(context).edit().putFloat(SAVED_AFTER_FA_MULT, value.coerceAtLeast(0f)).apply()

    /** Silence duration after Dutch speech as a multiplier of its spoken duration. */
    fun savedAfterNlMultiplier(context: Context) = prefs(context).getFloat(SAVED_AFTER_NL_MULT, 1f).coerceAtLeast(0f)
    fun setSavedAfterNlMultiplier(context: Context, value: Float) =
        prefs(context).edit().putFloat(SAVED_AFTER_NL_MULT, value.coerceAtLeast(0f)).apply()

    /** Whether Saved phrases playback loops continuously. */
    fun savedLoop(context: Context) = prefs(context).getBoolean(SAVED_LOOP, true)
    fun setSavedLoop(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean(SAVED_LOOP, value).apply()

    /** Default true: list and play from the newest saved phrase back to the oldest. */
    fun savedNewestFirst(context: Context) = prefs(context).getBoolean(SAVED_NEWEST_FIRST, true)
    fun setSavedNewestFirst(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean(SAVED_NEWEST_FIRST, value).apply()

    /** Default false: the Saved tab shows only the phrases of the current lessons folder. */
    fun savedAllFolders(context: Context) = prefs(context).getBoolean(SAVED_ALL_FOLDERS, false)
    fun setSavedAllFolders(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean(SAVED_ALL_FOLDERS, value).apply()

    /** Default false: the Saved tab shows (and plays) only the phrases saved today. Deletes nothing. */
    fun savedOnlyToday(context: Context) = prefs(context).getBoolean(SAVED_ONLY_TODAY, false)
    fun setSavedOnlyToday(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean(SAVED_ONLY_TODAY, value).apply()
}
