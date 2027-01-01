package io.github.salmansoltaniyan.lessonsubtitles.phone

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.session.DefaultMediaNotificationProvider
import org.json.JSONObject
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SilenceMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Plays the queue in the background (also with the screen off), loads the JSON timeline of the
 * current lesson, keeps the watch up to date and runs the watch's button commands.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    private lateinit var player: ExoPlayer
    private lateinit var mediaSourceFactory: DefaultMediaSourceFactory
    private var session: MediaSession? = null
    private lateinit var watch: WatchSender
    private val scope = MainScope()
    private val handler = Handler(Looper.getMainLooper())

    private var sentIndex = Int.MIN_VALUE
    private var sentPlaying = false
    private var sentLesson: Lesson? = null
    private var lastAutoOpenMs = 0L
    private var lastSaveMs = 0L
    private var holdText = true

    /** Longer/shorter silences, Dutch repeats and the row loop of the lesson being played. */
    private lateinit var shaper: LessonShaper

    private data class SavedStep(
        val phraseIndex: Int,
        val phrase: SavedPhrase,
        val isPause: Boolean,
        /** The Persian (native) side of the phrase, else the studied language. */
        val isNative: Boolean,
        /** Spoken with text-to-speech (no lesson audio for this side). */
        val isTts: Boolean = false,
    )

    /** Increased by every saved-playback request, so an older request still making speech gives up. */
    private var savedBuildToken = 0


    private var savedMode = false
    private var settingSavedSources = false
    private var savedSteps: List<SavedStep> = emptyList()
    private var sentSavedKey: String? = null
    private var sentSavedPlaying = false

    /** Opens the watch app again when it was covered while playing (see Prefs.keepWatchOpen). */
    private val reopenWatchApp = Runnable {
        if (player.isPlaying && Prefs.keepWatchOpen(this) && !LessonStore.watchVisible.value) {
            scope.launch { WatchLink.openAppOnWatch(this@PlaybackService) }
        }
    }

    /** The lesson that was playing before the last media item transition. */
    private var previousPath: String? = null

    /** Lesson and position at the last tick while playing; saved when the user switches lesson. */
    private var tickPath: String? = null
    private var tickPositionMs = 0L

    /** Parsed timelines by lesson path; cleared when a new queue is loaded. */
    private val timelines = HashMap<String, Lesson>()
    private var timelineJob: Job? = null

    private val tick = object : Runnable {
        override fun run() {
            tickPath = player.currentMediaItem?.mediaId
            tickPositionMs = player.currentPosition
            update()
            if (player.isPlaying) handler.postDelayed(this, TICK_MS)
        }
    }

    // Wearable listeners are called on the main thread.
    // Commands from the watch arrive through WatchCommandService, also when this service is not running.
    private val watchListener = MessageClient.OnMessageReceivedListener { event ->
        if (event.path != WatchProtocol.PATH_WATCH_STATE) return@OnMessageReceivedListener
        val visible = try {
            JSONObject(String(event.data, Charsets.UTF_8)).optBoolean("visible", false)
        } catch (_: Exception) {
            false
        }
        handler.removeCallbacks(reopenWatchApp)
        if (visible) {
            sendCurrent() // the watch app just opened: send it the current text
        } else if (player.isPlaying && Prefs.keepWatchOpen(this)) {
            handler.postDelayed(reopenWatchApp, REOPEN_WATCH_DELAY_MS)
        }
    }

    // Kept in a field: SharedPreferences only holds a weak reference to listeners.
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (Prefs.isEndModeKey(key)) applyEndMode()
        // The subtitle is found from the media position, so it stays in sync at any speed.
        if (Prefs.isSpeedKey(key)) player.setPlaybackSpeed(Prefs.speed(this))
        if (Prefs.isShapeKey(key)) shaper.setSettings(Prefs.shapeSettings(this))
        if (Prefs.isHoldTextKey(key)) {
            holdText = Prefs.holdTextDuringPersian(this)
            update()
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        holdText = Prefs.holdTextDuringPersian(this)
        // A new service starts with an empty player: a Saved session of an earlier service
        // (the app process may have outlived it) must not keep the screen in Saved mode.
        clearSavedState()

        // Index seeking makes "previous/next segment" land on the exact time, also in VBR MP3s.
        val extractors = DefaultExtractorsFactory()
            .setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)
        mediaSourceFactory = DefaultMediaSourceFactory(this, extractors)

        player = ExoPlayer.Builder(this, mediaSourceFactory)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true) // pause when the earphones disconnect
            .setWakeMode(C.WAKE_MODE_LOCAL)    // keep the CPU awake while playing (screen off)
            .build()

        applyEndMode()
        player.setPlaybackSpeed(Prefs.speed(this))
        shaper = LessonShaper(player) { looping -> LessonStore.loopRow.value = looping }
        shaper.setSettings(Prefs.shapeSettings(this))
        LessonStore.loopRow.value = false
        Prefs.prefs(this).registerOnSharedPreferenceChangeListener(prefsListener)

        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                handler.removeCallbacks(tick)
                handler.post(tick)
                if (isPlaying) {
                    maybeOpenWatchApp()
                } else {
                    handler.removeCallbacks(reopenWatchApp)
                    savePosition()
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK && !savedMode) shaper.onSeek(newPosition.positionMs)
                update()
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
                    if (settingSavedSources) return
                    // A lesson queue was loaded: leave Saved mode and drop any Saved playback still
                    // being prepared (text-to-speech), so it cannot replace the lesson later.
                    if (savedMode || LessonStore.savedMode.value) exitSavedMode() else savedBuildToken++
                    previousPath = player.currentMediaItem?.mediaId
                    timelines.clear() // a new queue: JSON files may have changed
                    loadTimeline()
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (savedMode) {
                    update()
                    return
                }
                // The previous lesson was played to its end: next time it starts from the beginning.
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
                ) {
                    previousPath?.let { Prefs.setLessonPosition(this@PlaybackService, it, 0) }
                } else if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK &&
                    previousPath != null && previousPath == tickPath
                ) {
                    // The user switched lesson while playing: remember where they were.
                    Prefs.setLessonPosition(this@PlaybackService, previousPath!!, tickPositionMs)
                }
                // Lesson buttons or the next lesson in the queue: continue where the user stopped in it.
                val path = mediaItem?.mediaId
                if (path != null && reason != Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT &&
                    reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED
                ) {
                    val resumeMs = Prefs.lessonPosition(this@PlaybackService, path)
                    if (resumeMs > 0) player.seekTo(resumeMs)
                }
                previousPath = path
                loadTimeline()
                savePosition()
            }
        })

        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, player)
            .setSessionActivity(openApp)
            .setCallback(SessionCallback())
            .build()

        watch = WatchSender(this, scope)
        Wearable.getMessageClient(this).addListener(watchListener)
    }

    private fun applyEndMode() {
        if (savedMode) {
            player.repeatMode = if (Prefs.savedLoop(this)) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF
            player.pauseAtEndOfMediaItems = false
            return
        }
        when (Prefs.endMode(this)) {
            EndMode.OFF -> {
                player.repeatMode = Player.REPEAT_MODE_OFF
                player.pauseAtEndOfMediaItems = true
            }
            EndMode.REPEAT_LESSON -> {
                player.repeatMode = Player.REPEAT_MODE_ONE
                player.pauseAtEndOfMediaItems = false
            }
            EndMode.NEXT -> {
                player.repeatMode = Player.REPEAT_MODE_OFF
                player.pauseAtEndOfMediaItems = false
            }
            EndMode.LOOP -> {
                player.repeatMode = Player.REPEAT_MODE_ALL
                player.pauseAtEndOfMediaItems = false
            }
        }
    }

    /** Publishes the current lesson and loads its JSON timeline. */
    private fun loadTimeline() {
        if (savedMode) {
            shaper.setLesson(null)
            update()
            return
        }
        val path = player.currentMediaItem?.mediaId
        val file = LessonStore.queue.value?.items?.firstOrNull { it.relPath == path }
        LessonStore.currentFile.value = file
        timelineJob?.cancel()

        val cached = path?.let { timelines[it] }
        LessonStore.lesson.value = cached
        shaper.setLesson(cached)
        if (cached != null || file == null) {
            update()
            return
        }
        timelineJob = scope.launch {
            val lesson = withContext(Dispatchers.IO) { readTimeline(file) }
            if (lesson != null) timelines[file.relPath] = lesson
            if (player.currentMediaItem?.mediaId == file.relPath && !savedMode) {
                LessonStore.lesson.value = lesson
                shaper.setLesson(lesson)
                update()
            }
        }
    }

    /**
     * The timeline of [file]: first the tag inside the MP3, then the JSON file next to it.
     * Null if neither exists or both are broken (the lesson then plays without subtitles).
     */
    private fun readTimeline(file: LessonFile): Lesson? {
        Id3Timeline.read(this, file.audioUri)?.let { json ->
            try {
                return Lesson.parse(file.audioUri, file.title, json)
            } catch (_: Exception) {
                // broken tag: try the JSON file
            }
        }
        val jsonUri = file.jsonUri ?: return null
        return try {
            val text = contentResolver.openInputStream(jsonUri)!!.bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
            Lesson.parse(file.audioUri, file.title, text)
        } catch (_: Exception) {
            null
        }
    }

    /** Finds the current segment and tells the screen and the watch when something changed. */
    private fun update() {
        if (savedMode) {
            updateSaved()
            return
        }
        val lesson = LessonStore.lesson.value
        val positionMs = player.currentPosition
        LessonStore.positionMs.value = positionMs
        LessonStore.durationMs.value = player.duration.takeIf { it != C.TIME_UNSET } ?: 0L

        val spoken = lesson?.indexAt(positionMs / 1000.0) ?: -1
        val index = lesson?.shownIndex(spoken, holdText) ?: -1
        val playing = player.isPlaying
        if (index != sentIndex || playing != sentPlaying || lesson !== sentLesson) {
            sentIndex = index
            sentPlaying = playing
            sentLesson = lesson
            LessonStore.currentIndex.value = index
            watch.send(lesson?.segments?.getOrNull(index), playing, lesson?.translationFor(index))
        }

        val now = SystemClock.elapsedRealtime()
        if (playing && now - lastSaveMs > SAVE_EVERY_MS) savePosition()
    }

    /** Remembers the queue, lesson and position so the app can continue there next time. */
    private fun savePosition() {
        if (savedMode) return
        lastSaveMs = SystemClock.elapsedRealtime()
        val queue = LessonStore.queue.value ?: return
        val path = player.currentMediaItem?.mediaId ?: return
        var positionMs = player.currentPosition
        val durationMs = player.duration
        // Stopped at the very end: next time start from the beginning.
        if (durationMs != C.TIME_UNSET && positionMs >= durationMs - FINISHED_MARGIN_MS) positionMs = 0
        Prefs.setLastPlayed(this, Prefs.LastPlayed(queue.id, path, positionMs))
        Prefs.setLessonPosition(this, path, positionMs)
    }

    private fun sendCurrent() {
        if (savedMode) {
            val step = savedSteps.getOrNull(player.currentMediaItemIndex)
            watch.send(savedWatchSegment(step), player.isPlaying, savedWatchTranslation(step))
            return
        }
        val lesson = LessonStore.lesson.value
        val index = LessonStore.currentIndex.value
        watch.send(lesson?.segments?.getOrNull(index), player.isPlaying, lesson?.translationFor(index))
    }

    val hasMedia: Boolean get() = player.mediaItemCount > 0

    /** Buttons on the watch. Moving to a segment also starts playback. */
    fun handleCommand(command: String) {
        if (command == "save") {
            saveCurrentPhrase()
            return
        }
        if (player.mediaItemCount == 0) return
        if (command == "loop") {
            val on = toggleLoopRow()
            scope.launch {
                WatchLink.sendSaveFeedback(this@PlaybackService, if (on == null) "loop_none" else if (on) "loop_on" else "loop_off")
            }
            return
        }
        if (command == "toggle") {
            if (player.isPlaying) {
                player.pause()
            } else {
                if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                player.play()
            }
            return
        }
        if (savedMode) {
            when (command) {
                "repeat" -> stepSavedPhrase(0)
                "prev" -> stepSavedPhrase(-1)
                "next" -> stepSavedPhrase(+1)
            }
            return
        }
        val lesson = LessonStore.lesson.value ?: return
        val index = lesson.indexAt(player.currentPosition / 1000.0)
        when (command) {
            "repeat" -> playSegment(lesson, index.coerceAtLeast(0))
            "prev" -> playSegment(lesson, (index - 1).coerceAtLeast(0))
            "next" -> if (index + 1 < lesson.segments.size) playSegment(lesson, index + 1)
        }
    }

    /** Turns the loop of the current row on or off. Null when there is no lesson timeline (or in Saved mode). */
    fun toggleLoopRow(): Boolean? {
        if (savedMode || LessonStore.lesson.value == null) return null
        return shaper.toggleLoop()
    }

    /** Saves the shown segment with its translation (or, for old timelines, its Dutch/Persian pair), notifying the watch and optional callback. */
    fun saveCurrentPhrase(onDone: ((SaveOutcome) -> Unit)? = null) {
        if (savedMode) {
            scope.launch {
                WatchLink.sendSaveFeedback(this@PlaybackService, "already_saved")
                onDone?.invoke(SaveOutcome.ALREADY_SAVED)
            }
            return
        }
        val lesson = LessonStore.lesson.value
        val file = LessonStore.currentFile.value
        if (lesson == null || file == null) {
            scope.launch {
                WatchLink.sendSaveFeedback(this@PlaybackService, "no_pair")
                onDone?.invoke(SaveOutcome.NO_PAIR)
            }
            return
        }
        val spoken = lesson.indexAt(player.currentPosition / 1000.0)
        val shown = lesson.shownIndex(spoken, holdText)
        val anchor = if (shown >= 0) shown else spoken
        val candidate = SavedPhrases.extract(lesson, file, anchor)
        if (candidate == null) {
            scope.launch {
                WatchLink.sendSaveFeedback(this@PlaybackService, "no_pair")
                onDone?.invoke(SaveOutcome.NO_PAIR)
            }
            return
        }
        scope.launch {
            val outcome = try {
                SavedPhrases.add(this@PlaybackService, Prefs.lessonsFolder(this@PlaybackService), candidate)
            } catch (_: Exception) {
                WatchLink.sendSaveFeedback(this@PlaybackService, "error")
                onDone?.invoke(SaveOutcome.NO_PAIR)
                return@launch
            }
            if (outcome == SaveOutcome.SAVED) prepareTts(candidate)
            val status = when (outcome) {
                SaveOutcome.SAVED -> "saved"
                SaveOutcome.ALREADY_SAVED -> "already_saved"
                SaveOutcome.NO_PAIR -> "no_pair"
            }
            WatchLink.sendSaveFeedback(this@PlaybackService, status)
            onDone?.invoke(outcome)
        }
    }

    /** Phrase sides that have text but no lesson audio: they are spoken with text-to-speech. */
    private fun ttsNeeds(phrases: List<SavedPhrase>): List<Pair<String, String>> = phrases.flatMap { p ->
        listOfNotNull(
            if (p.nativeSlice == null && p.nativeText.isNotBlank()) p.nativeText to p.nativeLang else null,
            if (p.foreignSlice == null && p.foreignText.isNotBlank()) p.foreignText to p.foreignLang else null,
        )
    }.distinct()

    /** Makes the text-to-speech audio of [phrase] in the background, so it plays at once later. */
    fun prepareTts(phrase: SavedPhrase) {
        val needs = ttsNeeds(listOf(phrase))
        if (needs.isEmpty()) return
        scope.launch { for ((text, lang) in needs) Tts.clip(this@PlaybackService, text, lang) }
    }

    /**
     * Plays [phrases] as clipped lesson slices interspersed with proportional silence gaps. A side
     * without lesson audio is spoken with text-to-speech; missing speech is made first (in the
     * background, then playback starts).
     */
    fun playSaved(phrases: List<SavedPhrase>, startPhraseId: String? = null, autoPlay: Boolean = true): Boolean {
        val token = ++savedBuildToken
        val missing = ttsNeeds(phrases).filter { (text, lang) -> Tts.cached(this, text, lang) == null }
        if (missing.isEmpty()) return buildSaved(phrases, startPhraseId, autoPlay)

        LessonStore.savedStepLabel.value = getString(R.string.saved_preparing_voice)
        scope.launch {
            val errors = LinkedHashMap<String, Int>() // reason -> count
            for ((text, lang) in missing) {
                if (token != savedBuildToken) return@launch
                val result = Tts.clip(this@PlaybackService, text, lang)
                if (result is TtsResult.Error) {
                    val reason = "${Languages.label(lang)}: ${result.reason}"
                    errors[reason] = (errors[reason] ?: 0) + 1
                }
            }
            if (errors.isNotEmpty() && token == savedBuildToken) {
                val details = errors.entries.joinToString("\n") { (reason, n) -> if (n > 1) "$reason (×$n)" else reason }
                Toast.makeText(
                    this@PlaybackService,
                    getString(R.string.saved_tts_failed, details),
                    Toast.LENGTH_LONG,
                ).show()
            }
            if (token != savedBuildToken) return@launch
            if (!buildSaved(phrases, startPhraseId, autoPlay)) {
                LessonStore.savedStepLabel.value = ""
                Toast.makeText(this@PlaybackService, R.string.saved_no_playable, Toast.LENGTH_LONG).show()
            }
        }
        return true
    }

    private fun buildSaved(phrases: List<SavedPhrase>, startPhraseId: String?, autoPlay: Boolean): Boolean {
        val uriByPath = HashMap<String, Uri>()
        Prefs.lastQueue(this)?.items?.forEach { uriByPath[it.relPath] = it.audioUri }
        LessonStore.queue.value?.items?.forEach { uriByPath[it.relPath] = it.audioUri }
        LessonStore.library.value.forEach { uriByPath[it.relPath] = it.audioUri }

        val persianFirst = Prefs.savedPersianFirst(this)
        val faMult = Prefs.savedAfterFaMultiplier(this)
        val nlMult = Prefs.savedAfterNlMultiplier(this)

        val sources = mutableListOf<MediaSource>()
        val steps = mutableListOf<SavedStep>()

        fun appendPart(phraseIdx: Int, phrase: SavedPhrase, uri: Uri?, isNative: Boolean, mult: Float) {
            val slice = if (isNative) phrase.nativeSlice else phrase.foreignSlice
            val text = if (isNative) phrase.nativeText else phrase.foreignText
            val lang = if (isNative) phrase.nativeLang else phrase.foreignLang
            val builder = MediaItem.Builder()
                .setMediaId("saved:${phrase.id}:$lang")
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(phrase.primaryText)
                        .setArtist(phrase.lessonTitle)
                        .build()
                )
            val durationMs: Long
            val isTts: Boolean
            if (slice != null && slice.durationMs > 0L) {
                // The lesson audio of this side; skipped if the lesson file cannot be found.
                if (uri == null) return
                builder.setUri(uri).setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(slice.startMs)
                        .setEndPositionMs(slice.endMs)
                        .build()
                )
                durationMs = slice.durationMs
                isTts = false
            } else {
                val clip = Tts.cached(this, text, lang) ?: return
                builder.setUri(Uri.fromFile(clip.file))
                durationMs = clip.durationMs
                isTts = true
            }
            sources += mediaSourceFactory.createMediaSource(builder.build())
            steps += SavedStep(phraseIdx, phrase, isPause = false, isNative = isNative, isTts = isTts)

            if (mult > 0f) {
                val pauseMs = (durationMs * mult).toLong()
                if (pauseMs >= 100L) {
                    sources += SilenceMediaSource(pauseMs * 1000L)
                    steps += SavedStep(phraseIdx, phrase, isPause = true, isNative = isNative, isTts = isTts)
                }
            }
        }

        val ordered = SavedPhrases.ordered(phrases, Prefs.savedNewestFirst(this))
        for ((idx, phrase) in ordered.withIndex()) {
            // Phrases of another lessons folder carry their own audio; the rest are in the library.
            val uri = phrase.audioUri ?: uriByPath[phrase.lessonRelPath]
            if (persianFirst) {
                appendPart(idx, phrase, uri, isNative = true, mult = faMult)
                appendPart(idx, phrase, uri, isNative = false, mult = nlMult)
            } else {
                appendPart(idx, phrase, uri, isNative = false, mult = nlMult)
                appendPart(idx, phrase, uri, isNative = true, mult = faMult)
            }
        }

        if (sources.isEmpty()) return false

        savedMode = true
        shaper.setLesson(null)
        savedSteps = steps
        sentSavedKey = null
        LessonStore.savedMode.value = true
        applyEndMode()

        val startStep = startPhraseId?.let { id -> steps.indexOfFirst { it.phrase.id == id } }?.coerceAtLeast(0) ?: 0
        settingSavedSources = true
        try {
            player.setMediaSources(sources, startStep, 0L)
        } finally {
            settingSavedSources = false
        }
        player.prepare()
        if (autoPlay) player.play()
        updateSaved()
        return true
    }

    /** Moves [delta] phrases (0 = restart current phrase) while in Saved mode. */
    fun stepSavedPhrase(delta: Int) {
        if (!savedMode || savedSteps.isEmpty()) return
        val curPhraseIdx = savedSteps.getOrNull(player.currentMediaItemIndex)?.phraseIndex ?: 0
        val phraseIndices = savedSteps.map { it.phraseIndex }.distinct()
        val pos = phraseIndices.indexOf(curPhraseIdx).coerceAtLeast(0)
        var targetPos = pos + delta
        if (targetPos < 0) {
            targetPos = if (player.repeatMode == Player.REPEAT_MODE_ALL) phraseIndices.lastIndex else 0
        } else if (targetPos > phraseIndices.lastIndex) {
            targetPos = if (player.repeatMode == Player.REPEAT_MODE_ALL) 0 else phraseIndices.lastIndex
        }
        val targetPhraseIdx = phraseIndices[targetPos]
        val stepIdx = savedSteps.indexOfFirst { it.phraseIndex == targetPhraseIdx }.coerceAtLeast(0)
        player.seekTo(stepIdx, 0L)
        player.play()
        updateSaved()
    }

    fun refreshSavedIfActive() {
        if (!savedMode) return
        val currentId = savedSteps.getOrNull(player.currentMediaItemIndex)?.phrase?.id
        val wasPlaying = player.isPlaying
        playSaved(LessonStore.savedPhrases.value, currentId, autoPlay = wasPlaying)
    }

    fun syncSavedAfterRemoval(updated: List<SavedPhrase>) {
        if (!savedMode) return
        if (updated.isEmpty()) {
            player.pause()
            player.clearMediaItems()
            exitSavedMode()
            return
        }
        val currentId = savedSteps.getOrNull(player.currentMediaItemIndex)?.phrase?.id
        val wasPlaying = player.isPlaying
        if (!playSaved(updated, currentId, autoPlay = wasPlaying)) {
            player.pause()
            player.clearMediaItems()
            exitSavedMode()
        }
    }

    private fun exitSavedMode() {
        clearSavedState()
        applyEndMode()
    }

    private fun clearSavedState() {
        savedBuildToken++
        savedMode = false
        savedSteps = emptyList()
        sentSavedKey = null
        LessonStore.savedMode.value = false
        LessonStore.savedPlayingId.value = null
        LessonStore.savedStepLabel.value = ""
    }

    private fun updateSaved() {
        val step = savedSteps.getOrNull(player.currentMediaItemIndex)
        val playing = player.isPlaying
        LessonStore.savedPlayingId.value = step?.phrase?.id
        LessonStore.savedStepLabel.value = when {
            step == null -> ""
            step.isNative && step.isPause -> getString(R.string.saved_step_fa_pause)
            step.isNative -> getString(R.string.saved_step_fa)
            step.isPause -> getString(R.string.saved_step_nl_pause)
            else -> getString(R.string.saved_step_nl)
        } + if (step != null && step.isTts && !step.isPause) " " + getString(R.string.saved_step_tts) else ""
        val key = step?.let { "${it.phrase.id}:${it.isNative}" }
        if (key != sentSavedKey || playing != sentSavedPlaying) {
            sentSavedKey = key
            sentSavedPlaying = playing
            watch.send(savedWatchSegment(step), playing, savedWatchTranslation(step))
        }
    }

    private fun savedWatchSegment(step: SavedStep?): Segment? {
        val s = step ?: return null
        val p = s.phrase
        val showNative = if (s.isNative) p.nativeText.isNotEmpty() else p.foreignText.isEmpty()
        val text = if (showNative) p.nativeText else p.foreignText
        if (text.isEmpty()) return null
        val lang = if (showNative) p.nativeLang else p.foreignLang
        return Segment(0.0, 0.0, 0.0, s.phrase.row, "", lang, text)
    }

    /** The other side of the saved phrase whose text the watch shows. */
    private fun savedWatchTranslation(step: SavedStep?): Translation? {
        val shown = savedWatchSegment(step) ?: return null
        val p = step!!.phrase
        val (text, lang) = if (shown.text == p.nativeText) p.foreignText to p.foreignLang else p.nativeText to p.nativeLang
        return if (text.isBlank()) null else Translation(lang, text)
    }

    private fun playSegment(lesson: Lesson, index: Int) {
        player.seekTo((lesson.segments[index].start * 1000).toLong())
        player.play()
    }

    /** Opens the app on the watch when playback starts, unless it is already open. */
    private fun maybeOpenWatchApp() {
        if (!Prefs.autoOpenWatch(this) || LessonStore.watchVisible.value) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastAutoOpenMs < AUTO_OPEN_COOLDOWN_MS) return
        lastAutoOpenMs = now
        scope.launch { WatchLink.openAppOnWatch(this@PlaybackService) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_PLAY_FROM_WATCH) return super.onStartCommand(intent, flags, startId)
        // Started with startForegroundService: become a foreground service right away. The media
        // notification uses the same id, so it replaces this one when playback starts.
        try {
            startForegroundNow()
        } catch (_: Exception) {
            // Android did not allow a foreground service now (background start limits).
            if (player.mediaItemCount == 0) stopSelf()
            return START_NOT_STICKY
        }
        if (!playLastQueue()) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /** Plays the current lesson, or loads the last played queue and continues it. */
    private fun playLastQueue(): Boolean {
        if (player.mediaItemCount > 0) {
            if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
            player.play()
            return true
        }
        val resume = lastQueueItems() ?: return false
        player.setMediaItems(resume.mediaItems, resume.startIndex, resume.startPositionMs)
        player.prepare()
        player.play()
        return true
    }

    /** The last played queue, lesson and position; also publishes the queue (loadTimeline() reads it). */
    private fun lastQueueItems(): MediaSession.MediaItemsWithStartPosition? {
        val queue = Prefs.lastQueue(this) ?: return null
        if (queue.items.isEmpty()) return null
        val last = Prefs.lastPlayed(this)
        val start = queue.items.indexOfFirst { it.relPath == last?.lessonPath }.coerceAtLeast(0)
        val positionMs = Prefs.lessonPosition(this, queue.items[start].relPath)
        LessonStore.queue.value = queue // before the media items
        return MediaSession.MediaItemsWithStartPosition(queue.items.map { it.toMediaItem() }, start, positionMs)
    }

    private inner class SessionCallback : MediaSession.Callback {
        /**
         * Play was pressed (headset / Bluetooth button, system media controls) while the player is
         * empty, for example after Android stopped the service a while after pausing: continue
         * the last lesson where the user stopped.
         */
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val resume = lastQueueItems()
                ?: return Futures.immediateFailedFuture(UnsupportedOperationException("No lesson played yet"))
            return Futures.immediateFuture(resume)
        }
    }

    private fun startForegroundNow() {
        val channelId = DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(channelId) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(channelId, getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
        val notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_nav_player)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.now_playing))
            .setSilent(true)
            .build()
        ServiceCompat.startForeground(
            this,
            DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID,
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0,
        )
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep playing when the app is swiped away; stop the service if nothing is playing.
        if (!player.playWhenReady || player.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        handler.removeCallbacks(reopenWatchApp)
        savePosition()
        clearSavedState()
        shaper.release()
        LessonStore.loopRow.value = false
        handler.removeCallbacks(tick)
        Prefs.prefs(this).unregisterOnSharedPreferenceChangeListener(prefsListener)
        Wearable.getMessageClient(this).removeListener(watchListener)
        scope.cancel()
        session?.release()
        session = null
        player.release()
        super.onDestroy()
    }

    companion object {
        /** Start action used by WatchCommandService: continue the last lesson. */
        const val ACTION_PLAY_FROM_WATCH = "io.github.salmansoltaniyan.lessonsubtitles.PLAY_FROM_WATCH"

        /** The running service, if any. Only used on the main thread. */
        var instance: PlaybackService? = null
            private set

        private const val REOPEN_WATCH_DELAY_MS = 3_000L
        private const val TICK_MS = 100L
        private const val SAVE_EVERY_MS = 5_000L
        private const val AUTO_OPEN_COOLDOWN_MS = 30_000L
        private const val FINISHED_MARGIN_MS = 2_000L
    }
}
