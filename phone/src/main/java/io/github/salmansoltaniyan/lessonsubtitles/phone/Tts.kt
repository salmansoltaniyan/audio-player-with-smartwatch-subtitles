package io.github.salmansoltaniyan.lessonsubtitles.phone

import android.content.Context
import android.media.MediaMetadataRetriever
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/** Spoken text made on the phone with Android's text-to-speech, for a saved phrase without audio. */
data class TtsClip(val file: File, val durationMs: Long)

/** The result of making speech: a clip, or why there is none (for the user). */
sealed class TtsResult {
    data class Ok(val clip: TtsClip) : TtsResult()
    data class Error(val reason: String) : TtsResult()
}

/**
 * Turns text into audio files with the phone's text-to-speech engines (free and offline).
 * For each language the default engine is tried first, then every other installed engine, so a
 * Persian voice works as soon as any engine that speaks Persian is installed.
 * Files are cached in `files/tts`, so a phrase is only synthesized once.
 */
object Tts {
    private const val TAG = "Tts"
    private const val INIT_TIMEOUT_MS = 15_000L
    private const val SYNTH_TIMEOUT_MS = 30_000L

    private val mutex = Mutex()
    private val engines = LinkedHashMap<String, TextToSpeech?>() // package -> ready engine (null = failed)
    private var engineOrder: List<String>? = null
    private var defaultEngine: String? = null
    private val engineForLang = HashMap<String, String?>() // lang -> package, null = none speaks it
    private val durations = ConcurrentHashMap<String, Long>() // file path -> ms

    private fun dir(context: Context) = File(context.filesDir, "tts").apply { mkdirs() }

    private fun cacheFile(context: Context, text: String, lang: String): File {
        val digest = MessageDigest.getInstance("SHA-1").digest("$lang\n$text".toByteArray(Charsets.UTF_8))
        val name = digest.joinToString("") { "%02x".format(it) }
        return File(dir(context), "$lang-$name.wav")
    }

    /** The cached clip for [text], without synthesizing. */
    fun cached(context: Context, text: String, lang: String): TtsClip? {
        if (text.isBlank()) return null
        val f = cacheFile(context, text, lang)
        durations[f.path]?.let { if (f.exists()) return TtsClip(f, it) }
        if (!f.exists() || f.length() <= 44) return null
        val duration = durationMs(f)
        if (duration <= 0) return null
        durations[f.path] = duration
        return TtsClip(f, duration)
    }

    /** The clip for [text] in [lang], synthesized now if needed. */
    suspend fun clip(context: Context, text: String, lang: String): TtsResult {
        cached(context, text, lang)?.let { return TtsResult.Ok(it) }
        if (text.isBlank()) return TtsResult.Error("empty text")
        return mutex.withLock { clipLocked(context.applicationContext, text, lang) }
    }

    private suspend fun clipLocked(app: Context, text: String, lang: String): TtsResult {
        cached(app, text, lang)?.let { return TtsResult.Ok(it) }
        val pkg = engineFor(app, lang)
            ?: return TtsResult.Error(
                if (engineOrder(app).isEmpty()) "no text-to-speech engine found on the phone"
                else "no installed engine speaks ${Languages.label(lang)}"
            )
        val tts = engines[pkg] ?: return TtsResult.Error("engine $pkg did not start")
        tts.setLanguage(Locale.forLanguageTag(Languages.code(lang)))
        val target = cacheFile(app, text, lang)
        val tmp = File(target.path + ".tmp")
        val error = synthesize(tts, text, tmp)
        if (error != null) {
            tmp.delete()
            Log.w(TAG, "$pkg could not speak $lang: $error")
            return TtsResult.Error("$pkg: $error")
        }
        if (tmp.length() <= 44) {
            tmp.delete()
            return TtsResult.Error("$pkg made an empty file")
        }
        target.delete()
        tmp.renameTo(target)
        return cached(app, text, lang)?.let { TtsResult.Ok(it) }
            ?: TtsResult.Error("$pkg made a file that cannot be played")
    }

    /**
     * A report for the user: the engines found, which languages each speaks, and a test of each
     * language in [samples] (lang -> text). Also forgets earlier results, so newly installed
     * engines are found.
     */
    suspend fun report(context: Context, samples: Map<String, String>): Pair<String, List<TtsClip>> =
        mutex.withLock {
            val app = context.applicationContext
            engineOrder = null
            engineForLang.clear()
            val sb = StringBuilder()
            val order = engineOrder(app)
            if (order.isEmpty()) {
                sb.append("No text-to-speech engine found on this phone.\n")
            } else {
                sb.append("Engines (default first):\n")
                for (pkg in order) {
                    val tts = engine(app, pkg)
                    sb.append("• ").append(pkg)
                    if (pkg == defaultEngine) sb.append(" (default)")
                    if (tts == null) {
                        sb.append(": did not start\n")
                        continue
                    }
                    sb.append('\n')
                    for (lang in samples.keys) {
                        val status = try {
                            tts.isLanguageAvailable(Locale.forLanguageTag(Languages.code(lang)))
                        } catch (_: Exception) {
                            TextToSpeech.ERROR
                        }
                        sb.append("   ").append(Languages.label(lang)).append(": ")
                            .append(statusName(status)).append('\n')
                    }
                }
            }
            sb.append('\n')
            val clips = mutableListOf<TtsClip>()
            for ((lang, text) in samples) {
                val f = cacheFile(app, text, lang)
                f.delete()
                durations.remove(f.path)
                sb.append("Test ").append(Languages.label(lang)).append(": ")
                when (val r = clipLocked(app, text, lang)) {
                    is TtsResult.Ok -> {
                        clips += r.clip
                        sb.append("OK (").append(engineForLang[lang]).append(", ")
                            .append(r.clip.durationMs).append(" ms)\n")
                    }
                    is TtsResult.Error -> sb.append("FAILED: ").append(r.reason).append('\n')
                }
            }
            sb.toString().trim() to clips
        }

    private fun statusName(status: Int) = when (status) {
        TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE, TextToSpeech.LANG_COUNTRY_AVAILABLE,
        TextToSpeech.LANG_AVAILABLE -> "yes"
        TextToSpeech.LANG_MISSING_DATA -> "voice not downloaded"
        TextToSpeech.LANG_NOT_SUPPORTED -> "no"
        else -> "error"
    }

    /** The package of the first engine that speaks [lang], or null. */
    private suspend fun engineFor(context: Context, lang: String): String? {
        if (engineForLang.containsKey(lang)) return engineForLang[lang]
        val locale = Locale.forLanguageTag(Languages.code(lang))
        for (pkg in engineOrder(context)) {
            val tts = engine(context, pkg) ?: continue
            val available = try {
                tts.isLanguageAvailable(locale)
            } catch (_: Exception) {
                TextToSpeech.LANG_NOT_SUPPORTED
            }
            if (available >= TextToSpeech.LANG_AVAILABLE) {
                engineForLang[lang] = pkg
                return pkg
            }
        }
        Log.i(TAG, "No text-to-speech engine speaks $lang")
        engineForLang[lang] = null
        return null
    }

    /** Installed engines, the default one first. */
    private suspend fun engineOrder(context: Context): List<String> {
        engineOrder?.let { return it }
        // Any started engine can list the installed ones; start the default one if none is.
        val existing = engines.values.firstOrNull { it != null }
        val probe = existing ?: engine(context, null)
        defaultEngine = probe?.defaultEngine
        val all = probe?.engines?.map { it.name }.orEmpty()
        val order = (listOfNotNull(defaultEngine) + all).distinct()
        // A new probe was made with the default engine: keep it for that package.
        val default = defaultEngine
        if (existing == null && probe != null && default != null && engines[default] == null) {
            engines[default] = probe
        }
        engineOrder = order
        return order
    }

    private suspend fun engine(context: Context, pkg: String?): TextToSpeech? {
        if (pkg != null) engines[pkg]?.let { return it }
        val tts = withContext(Dispatchers.Main) {
            var created: TextToSpeech? = null
            val ready = withTimeoutOrNull(INIT_TIMEOUT_MS) {
                suspendCancellableCoroutine<Boolean> { cont ->
                    val listener = TextToSpeech.OnInitListener { status ->
                        if (cont.isActive) cont.resume(status == TextToSpeech.SUCCESS)
                    }
                    created = if (pkg == null) TextToSpeech(context, listener) else TextToSpeech(context, listener, pkg)
                }
            } ?: false
            if (ready) {
                created
            } else {
                Log.w(TAG, "Engine ${pkg ?: "(default)"} did not start")
                created?.shutdown()
                null
            }
        }
        if (pkg != null) engines[pkg] = tts
        return tts
    }

    /** Writes [text] to [out]; null on success, else the reason. */
    private suspend fun synthesize(tts: TextToSpeech, text: String, out: File): String? {
        val id = "tts-" + System.nanoTime()
        var started = false
        // withTimeoutOrNull returns null on timeout, so success is "" here (not null).
        val outcome = withTimeoutOrNull(SYNTH_TIMEOUT_MS) {
            suspendCancellableCoroutine<String> { cont ->
                // Only one synthesis runs at a time (mutex), so a callback without our id is ours too.
                fun ours(utteranceId: String?) = (utteranceId == null || utteranceId == id) && cont.isActive
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        started = true
                    }

                    override fun onDone(utteranceId: String?) {
                        if (ours(utteranceId)) cont.resume(SYNTH_OK)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        if (ours(utteranceId)) cont.resume("engine error")
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        if (ours(utteranceId)) cont.resume("engine error $errorCode")
                    }
                })
                val result = tts.synthesizeToFile(text, null, out, id)
                if (result != TextToSpeech.SUCCESS && cont.isActive) cont.resume("engine refused the text")
            }
        }
        return when (outcome) {
            SYNTH_OK -> null
            null -> "no answer from the engine after ${SYNTH_TIMEOUT_MS / 1000} s" +
                if (started) " (it started; file ${out.length()} bytes)" else " (it never started)"
            else -> outcome
        }
    }

    private const val SYNTH_OK = ""

    private fun durationMs(file: File): Long {
        val fromRetriever = try {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(file.path)
                r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            } finally {
                r.release()
            }
        } catch (_: Exception) {
            0L
        }
        return if (fromRetriever > 0) fromRetriever else wavDurationMs(file)
    }

    /** Duration from a plain PCM WAV header, if the retriever cannot read the file. */
    private fun wavDurationMs(file: File): Long = try {
        val header = ByteArray(44)
        val read = file.inputStream().use { it.read(header) }
        if (read < 44) {
            0L
        } else {
            val byteRate = (header[28].toInt() and 0xFF) or ((header[29].toInt() and 0xFF) shl 8) or
                ((header[30].toInt() and 0xFF) shl 16) or ((header[31].toInt() and 0xFF) shl 24)
            if (byteRate <= 0) 0L else (file.length() - 44) * 1000L / byteRate
        }
    } catch (_: Exception) {
        0L
    }
}
