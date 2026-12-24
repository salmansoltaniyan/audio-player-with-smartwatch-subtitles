package io.github.salmansoltaniyan.lessonsubtitles.phone

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * State shared between the screen (MainActivity) and the background player (PlaybackService).
 * Both run in the same process.
 */
object LessonStore {
    /** All lessons found in the lessons folder. */
    val library = MutableStateFlow<List<LessonFile>>(emptyList())

    /** The user's playlists. */
    val playlists = MutableStateFlow<List<Playlist>>(emptyList())

    /** Saved phrases extracted from lessons. */
    val savedPhrases = MutableStateFlow<List<SavedPhrase>>(emptyList())

    /** Whether the player is currently playing the Saved phrases queue. */
    val savedMode = MutableStateFlow(false)

    /** Id of the SavedPhrase currently being played in Saved mode, or null. */
    val savedPlayingId = MutableStateFlow<String?>(null)

    /** Short status label for the active step in Saved mode (e.g. "Persian", "Pause"). */
    val savedStepLabel = MutableStateFlow("")

    /** Whether the current row of the lesson is being looped. Written by PlaybackService. */
    val loopRow = MutableStateFlow(false)

    /** The lessons loaded into the player. Set by MainActivity before it sets the media items. */
    val queue = MutableStateFlow<PlayQueue?>(null)

    /** The lesson being played. Written by PlaybackService. */
    val currentFile = MutableStateFlow<LessonFile?>(null)

    /** Timeline of the lesson being played, or null (not loaded yet / no JSON). Written by PlaybackService. */
    val lesson = MutableStateFlow<Lesson?>(null)

    /** Index of the segment being shown, -1 if none. Written by PlaybackService. */
    val currentIndex = MutableStateFlow(-1)

    /** Playback position and duration in milliseconds. Written by PlaybackService. */
    val positionMs = MutableStateFlow(0L)
    val durationMs = MutableStateFlow(0L)

    /** Whether a watch was reachable the last time we looked; null = unknown. */
    val watchConnected = MutableStateFlow<Boolean?>(null)

    /** Whether the watch app is open on the watch screen (reported by the watch). */
    val watchVisible = MutableStateFlow(false)

    /** versionCode of the watch app, once the watch has reported it. */
    val watchVersion = MutableStateFlow<Int?>(null)
}
