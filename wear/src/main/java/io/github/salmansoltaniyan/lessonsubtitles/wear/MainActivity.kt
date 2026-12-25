package io.github.salmansoltaniyan.lessonsubtitles.wear

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Shows the text of the segment the phone is playing.
 * Buttons: previous / repeat / next segment. Long-press repeat: loop the row on / off.
 * Tap the text: save phrase (or play if idle). Long-press the text: play / pause. Bezel: previous / next.
 * Swipe up on the text: show its translation for a few seconds (swipe down: back).
 */
class MainActivity : ComponentActivity(), MessageClient.OnMessageReceivedListener {

    private lateinit var root: View
    private lateinit var subtitle: TextView
    private lateinit var status: TextView

    private val handler = Handler(Looper.getMainLooper())
    private var saveBanner: String? = null
    private val clearSaveBanner = Runnable {
        saveBanner = null
        refreshStatus()
    }

    private var lastSeq = Long.MIN_VALUE
    private var playing = false
    private var hasText = false
    private var updating = false
    private var lastRotaryMs = 0L

    /** The text and translation the phone sent last; the translation is shown after a swipe up. */
    private var currentText = ""
    private var currentLang = ""
    private var translation = ""
    private var translationLang = ""
    private var showingTranslation = false
    private val hideTranslation = Runnable { showText() }

    private val channelCallback = object : ChannelClient.ChannelCallback() {
        override fun onChannelOpened(channel: ChannelClient.Channel) {
            if (channel.path == Protocol.PATH_APK) receiveUpdate(channel)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        root = findViewById(R.id.root)
        subtitle = findViewById(R.id.subtitle)
        status = findViewById(R.id.status)
        status.setText(R.string.waiting)

        findViewById<View>(R.id.prevButton).setOnClickListener { command(it, "prev") }
        findViewById<View>(R.id.repeatButton).apply {
            setOnClickListener { command(it, "repeat") }
            // Long-press: loop the current row until long-pressed again.
            setOnLongClickListener {
                command(it, "loop")
                true
            }
        }
        findViewById<View>(R.id.nextButton).setOnClickListener { command(it, "next") }
        subtitle.setOnClickListener { view ->
            if (hasText) saveCommand(view) else command(view, "toggle")
        }
        subtitle.setOnLongClickListener { view ->
            command(view, "toggle")
            true
        }
        val minSwipePx = SWIPE_MIN_DP * resources.displayMetrics.density
        val swipes = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                val start = e1 ?: return false
                val dy = e2.y - start.y
                val dx = e2.x - start.x
                if (kotlin.math.abs(dy) < minSwipePx || kotlin.math.abs(dy) < kotlin.math.abs(dx)) return false
                if (dy < 0) showTranslation() else showText()
                return true
            }
        })
        subtitle.setOnTouchListener { view, event ->
            if (!swipes.onTouchEvent(event)) return@setOnTouchListener false
            // A swipe: cancel the touch so it is not also taken as a tap (save).
            val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
            view.onTouchEvent(cancel)
            cancel.recycle()
            true
        }

        // Galaxy Watch touch bezel / rotating crown arrive as rotary scroll events.
        root.setOnGenericMotionListener { _, event -> onRotary(event) }

        // Registered for the whole life of the activity, so text keeps updating
        // even while the activity is in the background.
        Wearable.getMessageClient(applicationContext).addListener(this)
        Wearable.getChannelClient(applicationContext).registerChannelCallback(channelCallback)
    }

    override fun onResume() {
        super.onResume()
        root.requestFocus() // rotary events go to the focused view
        // Tell the phone we are on screen; it answers with the current text.
        PhoneLink.state(this, visible = true)
        // An update may be waiting for the "install unknown apps" permission.
        lifecycleScope.launch { installPendingUpdate() }
    }

    override fun onPause() {
        PhoneLink.state(this, visible = false)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(clearSaveBanner)
        handler.removeCallbacks(hideTranslation)
        Wearable.getMessageClient(applicationContext).removeListener(this)
        Wearable.getChannelClient(applicationContext).unregisterChannelCallback(channelCallback)
        super.onDestroy()
    }

    // ---- Subtitles from the phone ----

    override fun onMessageReceived(event: MessageEvent) {
        when (event.path) {
            Protocol.PATH_SUBTITLE -> {
                val message = try {
                    JSONObject(String(event.data, Charsets.UTF_8))
                } catch (e: Exception) {
                    Log.w(TAG, "Bad message", e)
                    return
                }
                val seq = message.optLong("seq")
                if (seq < lastSeq) return // an older message that arrived late
                lastSeq = seq

                val text = message.optString("text", "")
                val lang = message.optString("lang", "dutch")
                val isPlaying = message.optBoolean("playing", false)
                val translationText = message.optString("translation", "")
                val translationLanguage = message.optString("translation_lang", "")
                runOnUiThread {
                    translation = translationText
                    translationLang = translationLanguage
                    show(text, lang, isPlaying)
                }
            }

            Protocol.PATH_SAVE_FEEDBACK -> {
                val statusKey = try {
                    JSONObject(String(event.data, Charsets.UTF_8)).optString("status", "")
                } catch (_: Exception) {
                    ""
                }
                runOnUiThread { showSaveFeedback(statusKey) }
            }
        }
    }

    private fun show(text: String, lang: String, isPlaying: Boolean) {
        playing = isPlaying
        hasText = text.isNotEmpty()
        val sameText = text == currentText
        currentText = text
        currentLang = lang
        // A new text replaces the translation that was shown for the previous one.
        if (!(showingTranslation && sameText)) showText()
        refreshStatus()
        refreshKeepScreenOn()
    }

    private fun showText() {
        handler.removeCallbacks(hideTranslation)
        showingTranslation = false
        setSubtitle(currentText, currentLang)
    }

    private fun showTranslation() {
        if (!hasText) return
        if (translation.isEmpty()) {
            subtitle.performHapticFeedback(HapticFeedbackConstants.REJECT)
            showTemporaryBanner(getString(R.string.no_translation), SAVE_BANNER_MS)
            return
        }
        subtitle.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        showingTranslation = true
        setSubtitle(translation, translationLang)
        handler.removeCallbacks(hideTranslation)
        handler.postDelayed(hideTranslation, TRANSLATION_MS)
    }

    private fun setSubtitle(text: String, lang: String) {
        subtitle.text = text
        subtitle.textDirection =
            if (lang.lowercase() in RTL_LANGS) View.TEXT_DIRECTION_RTL
            else View.TEXT_DIRECTION_LTR
        subtitle.setTextColor(if (showingTranslation) TRANSLATION_COLOR else TEXT_COLOR)
    }

    private fun refreshStatus() {
        status.text = when {
            updating -> status.text // set by the update code
            saveBanner != null -> saveBanner
            playing -> ""
            !hasText -> getString(R.string.waiting)
            else -> getString(R.string.paused)
        }
    }

    private fun saveCommand(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        showTemporaryBanner(getString(R.string.saving), SAVE_TIMEOUT_MS)
        PhoneLink.command(this, "save")
    }

    private fun showSaveFeedback(statusKey: String) {
        val textRes = when (statusKey) {
            "saved" -> {
                subtitle.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                R.string.saved_ok
            }
            "already_saved" -> R.string.already_saved
            "loop_on" -> {
                subtitle.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                R.string.loop_on
            }
            "loop_off" -> R.string.loop_off
            "loop_none" -> {
                subtitle.performHapticFeedback(HapticFeedbackConstants.REJECT)
                R.string.loop_none
            }
            "no_pair" -> {
                subtitle.performHapticFeedback(HapticFeedbackConstants.REJECT)
                R.string.nothing_to_save
            }
            else -> {
                subtitle.performHapticFeedback(HapticFeedbackConstants.REJECT)
                R.string.save_failed
            }
        }
        showTemporaryBanner(getString(textRes), SAVE_BANNER_MS)
    }

    private fun showTemporaryBanner(message: String, durationMs: Long) {
        handler.removeCallbacks(clearSaveBanner)
        saveBanner = message
        refreshStatus()
        handler.postDelayed(clearSaveBanner, durationMs)
    }

    /** Keep the screen on while the lesson plays or an update is being received. */
    private fun refreshKeepScreenOn() {
        if (playing || updating) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // ---- Controls ----

    private fun command(view: View, command: String) {
        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        PhoneLink.command(this, command)
    }

    private fun onRotary(event: MotionEvent): Boolean {
        if (event.action != MotionEvent.ACTION_SCROLL ||
            !event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)
        ) return false
        // Positive = clockwise.
        val delta = -event.getAxisValue(MotionEvent.AXIS_SCROLL)
        val now = SystemClock.elapsedRealtime()
        if (delta != 0f && now - lastRotaryMs > ROTARY_DEBOUNCE_MS) {
            lastRotaryMs = now
            command(root, if (delta > 0) "next" else "prev")
        }
        return true
    }

    // ---- Update sent by the phone ----

    private fun receiveUpdate(channel: ChannelClient.Channel) {
        updating = true
        status.setText(R.string.receiving_update)
        refreshKeepScreenOn()
        PhoneLink.updateStatus(this, "receiving the update…")
        lifecycleScope.launch {
            try {
                ApkUpdate.receive(applicationContext, channel)
                status.setText(R.string.installing_update)
                installPendingUpdate()
            } catch (e: Exception) {
                Log.w(TAG, "Update failed", e)
                PhoneLink.updateStatus(this@MainActivity, "update failed: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                updating = false
                refreshStatus()
                refreshKeepScreenOn()
            }
        }
    }

    private suspend fun installPendingUpdate() {
        try {
            ApkUpdate.installPending(this)
        } catch (e: Exception) {
            Log.w(TAG, "Install failed", e)
            PhoneLink.updateStatus(this, "install failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private companion object {
        const val TAG = "WearSubtitles"
        const val ROTARY_DEBOUNCE_MS = 400L
        const val SAVE_TIMEOUT_MS = 2500L
        const val SAVE_BANNER_MS = 2000L
        const val TRANSLATION_MS = 5000L
        const val SWIPE_MIN_DP = 30f
        val TEXT_COLOR = 0xFFFFFFFF.toInt()
        val TRANSLATION_COLOR = 0xFFFFD54F.toInt()
        /** Right-to-left languages, by code or by the old names. */
        val RTL_LANGS = setOf("fa", "persian", "farsi", "ar", "he", "ur")
    }
}
