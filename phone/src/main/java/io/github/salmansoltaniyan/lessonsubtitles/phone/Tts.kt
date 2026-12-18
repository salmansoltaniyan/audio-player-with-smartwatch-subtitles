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
import kotlin.coroutines.resume

/** Spoken text made on the phone with Android's text-to-speech, for a saved phrase without audio. */
data class TtsClip(val file: File, val durationMs: Long)

/**
 * Turns text into audio files with the phone's text-to-speech engines (free and offline).
 * For each language the default engine is tried first, then every other installed engine, so a
 * Persian voice works as soon as any engine that speaks Persian is installed.
 * Files are cached in `files/tts`, so a phrase is only synthesized once.
 */
object Tts {
    private const val TAG = "Tts"
    private const val INIT_TIMEOUT_MS = 5_000L
    private const val SYNTH_TIMEOUT_MS = 20_000L

    private val mutex = Mutex()
    private val engines = LinkedHashMap<String, TextToSpeech?>() // package -> ready engine (null = failed)
    private var engineOrder: List<String>? = null
    private val engineForLang = HashMap<String, String?>() // lang -> package, null = none speaks it
    private val durations = java.util.concurrent.ConcurrentHashMap<String, Long>() // file path -> ms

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
        durations[f.path]?.let { return TtsClip(f, it) }
        if (!f.exists() || f.length() <= 44) return null
        val duration = durationMs(f)
        if (duration <= 0) return null
        durations[f.path] = duration
        return TtsClip(f, duration)
    }

    /** The clip for [text] in [lang], synthesized now if needed; null if no engine speaks [lang]. */
    suspend fun clip(context: Context, text: String, lang: String): TtsClip? {
        cached(context, text, lang)?.let { return it }
        if (text.isBlank()) return null
        return mutex.withLock {
            cached(context, text, lang)?.let { return@withLock it }
            val app = context.applicationContext
            val tts = engineFor(app, lang) ?: return@withLock null
            val target = cacheFile(app, text, lang)
            val tmp = File(target.path + ".tmp")
            if (synthesize(tts, text, tmp) && tmp.length() > 44) {
                tmp.renameTo(target)
                cached(app, text, lang)
            } else {
                tmp.delete()
                null
            }
        }
    }

    /** True if some installed engine can speak [lang]. */
    suspend fun canSpeak(context: Context, lang: String): Boolean =
        mutex.withLock { engineFor(context.applicationContext, lang) != null }

    private suspend fun engineFor(context: Context, lang: String): TextToSpeech? {
        val locale = Locale.forLanguageTag(Languages.code(lang))
        if (engineForLang.containsKey(lang)) {
            val pkg = engineForLang[lang] ?: return null
            return engines[pkg]?.also { it.setLanguage(locale) }
        }
        for (pkg in engineOrder(context)) {
            val tts = engine(context, pkg) ?: continue
            val available = try {
                tts.isLanguageAvailable(locale)
            } catch (_: Exception) {
                TextToSpeech.LANG_NOT_SUPPORTED
            }
            if (available >= TextToSpeech.LANG_AVAILABLE) {
                tts.setLanguage(locale)
                engineForLang[lang] = pkg
                return tts
            }
        }
        Log.i(TAG, "No text-to-speech engine speaks $lang")
        engineForLang[lang] = null
        return null
    }

    /** Installed engines, the default one first. */
    private suspend fun engineOrder(context: Context): List<String> {
        engineOrder?.let { return it }
        val probe = engine(context, null)
        val default = probe?.defaultEngine
        val all = probe?.engines?.map { it.name }.orEmpty()
        val order = (listOfNotNull(default) + all).distinct()
        // The probe was made with the default engine: keep it for that package.
        if (probe != null && default != null && !engines.containsKey(default)) engines[default] = probe
        engineOrder = order
        return order
    }

    private suspend fun engine(context: Context, pkg: String?): TextToSpeech? {
        if (pkg != null && engines.containsKey(pkg)) return engines[pkg]
        val tts = withContext(Dispatchers.Main) {
            withTimeoutOrNull(INIT_TIMEOUT_MS) {
                suspendCancellableCoroutine<TextToSpeech?> { cont ->
                    var created: TextToSpeech? = null
                    val listener = TextToSpeech.OnInitListener { status ->
                        if (cont.isActive) cont.resume(if (status == TextToSpeech.SUCCESS) created else null)
                    }
                    created = if (pkg == null) TextToSpeech(context, listener) else TextToSpeech(context, listener, pkg)
                }
            }
        }
        if (pkg != null) engines[pkg] = tts
        return tts
    }

    private suspend fun synthesize(tts: TextToSpeech, text: String, out: File): Boolean {
        val id = "tts-" + System.nanoTime()
        return withTimeoutOrNull(SYNTH_TIMEOUT_MS) {
            suspendCancellableCoroutine<Boolean> { cont ->
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        if (utteranceId == id && cont.isActive) cont.resume(true)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        if (utteranceId == id && cont.isActive) cont.resume(false)
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        if (utteranceId == id && cont.isActive) cont.resume(false)
                    }
                })
                val result = tts.synthesizeToFile(text, null, out, id)
                if (result != TextToSpeech.SUCCESS && cont.isActive) cont.resume(false)
            }
        } ?: false
    }

    private fun durationMs(file: File): Long = try {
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
}
