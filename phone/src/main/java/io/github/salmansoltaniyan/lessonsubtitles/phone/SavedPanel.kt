package io.github.salmansoltaniyan.lessonsubtitles.phone

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Typeface
import android.media.MediaPlayer
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.widget.PopupMenu
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.math.BigDecimal

/**
 * Saved tab: lists phrases bookmarked from lessons (of the current lessons folder or of all of them),
 * supports newest/oldest order,
 * single/multi/date-based/all delete, configurable FA->NL / NL->FA order, per-language silence
 * multipliers, and sliced playback.
 */
class SavedPanel(private val activity: MainActivity, root: View) {

    private val sortDirectionButton: ImageButton = root.findViewById(R.id.savedOrderDirectionButton)
    private val playAllButton: Button = root.findViewById(R.id.savedPlayAllButton)
    private val moreButton: ImageButton = root.findViewById(R.id.savedMoreButton)
    private val selectionBar: View = root.findViewById(R.id.savedSelectionBar)
    private val selectionCount: TextView = root.findViewById(R.id.savedSelectionCount)
    private val orderSwitch: MaterialSwitch = root.findViewById(R.id.savedOrderSwitch)
    private val afterFaInput: EditText = root.findViewById(R.id.savedAfterFaInput)
    private val afterNlInput: EditText = root.findViewById(R.id.savedAfterNlInput)
    private val loopCheck: CheckBox = root.findViewById(R.id.savedLoopCheck)
    private val hint: TextView = root.findViewById(R.id.savedHint)
    private val list: RecyclerView = root.findViewById(R.id.savedList)
    private val playerBar: View = root.findViewById(R.id.savedPlayerBar)
    private val nowTitle: TextView = root.findViewById(R.id.savedNowTitle)
    private val nowSub: TextView = root.findViewById(R.id.savedNowSub)
    private val playPauseButton: Button = root.findViewById(R.id.savedPlayPauseButton)

    private val selected = mutableSetOf<String>()
    private var newestFirst = Prefs.savedNewestFirst(activity)
    private var allFolders = Prefs.savedAllFolders(activity)
    private var onlyToday = Prefs.savedOnlyToday(activity)
    private val adapter = SavedPhrasesAdapter(
        showFolder = { allFolders },
        onClick = ::onItemClick,
        onLongClick = ::onItemLongClick,
        onRemove = ::confirmDeleteOne,
    )

    init {
        list.layoutManager = LinearLayoutManager(activity)
        list.adapter = adapter

        orderSwitch.isChecked = Prefs.savedPersianFirst(activity)
        orderSwitch.setOnCheckedChangeListener { _, checked ->
            commitAllMultipliers()
            Prefs.setSavedPersianFirst(activity, checked)
            PlaybackService.instance?.refreshSavedIfActive()
        }

        loopCheck.isChecked = Prefs.savedLoop(activity)
        loopCheck.setOnCheckedChangeListener { _, checked ->
            commitAllMultipliers()
            Prefs.setSavedLoop(activity, checked)
            PlaybackService.instance?.refreshSavedIfActive()
        }

        afterFaInput.setText(formatMultiplier(Prefs.savedAfterFaMultiplier(activity)))
        afterNlInput.setText(formatMultiplier(Prefs.savedAfterNlMultiplier(activity)))
        wireMultiplierInput(afterFaInput, isPersian = true)
        wireMultiplierInput(afterNlInput, isPersian = false)

        sortDirectionButton.setOnClickListener {
            newestFirst = !newestFirst
            Prefs.setSavedNewestFirst(activity, newestFirst)
            activity.toast(activity.getString(if (newestFirst) R.string.saved_sort_newest_first else R.string.saved_sort_oldest_first))
            refreshView()
            PlaybackService.instance?.refreshSavedIfActive()
        }
        moreButton.setOnClickListener { showMoreMenu() }

        root.findViewById<Button>(R.id.savedSelectAllButton).setOnClickListener {
            val allIds = LessonStore.savedPhrases.value.map { it.id }
            if (selected.size == allIds.size) selected.clear() else selected.addAll(allIds)
            updateSelectionUi()
        }
        root.findViewById<Button>(R.id.savedDeleteSelectedButton).setOnClickListener { confirmDeleteSelected() }
        root.findViewById<Button>(R.id.savedCancelSelectionButton).setOnClickListener { endSelection() }

        playAllButton.setOnClickListener { toggleOrStartPlayback(startId = null) }
        playPauseButton.setOnClickListener { toggleOrStartPlayback(startId = LessonStore.savedPlayingId.value) }
        root.findViewById<Button>(R.id.savedPrevButton).setOnClickListener { stepPhrase(-1) }
        root.findViewById<Button>(R.id.savedNextButton).setOnClickListener { stepPhrase(+1) }

        activity.lifecycleScope.launch {
            combine(
                LessonStore.savedPhrases,
                LessonStore.savedMode,
                LessonStore.savedPlayingId,
                LessonStore.savedStepLabel,
            ) { phrases, mode, playingId, stepLabel ->
                Quad(phrases, mode, playingId, stepLabel)
            }.collect { (phrases, mode, playingId, stepLabel) ->
                selected.retainAll(phrases.map { it.id }.toSet())
                if (phrases.isEmpty() && adapter.selecting) endSelection()
                renderState(phrases, mode, playingId, stepLabel)
            }
        }
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    fun onBack(): Boolean {
        if (!adapter.selecting) return false
        endSelection()
        return true
    }

    fun refreshPlayState(isPlaying: Boolean) {
        val activePlaying = LessonStore.savedMode.value && isPlaying
        val label = if (activePlaying) R.string.pause else R.string.play
        playPauseButton.setText(label)
        playAllButton.setText(if (activePlaying) R.string.pause else R.string.play)
    }

    private fun refreshView() {
        renderState(
            LessonStore.savedPhrases.value,
            LessonStore.savedMode.value,
            LessonStore.savedPlayingId.value,
            LessonStore.savedStepLabel.value,
        )
    }

    private fun renderState(
        phrases: List<SavedPhrase>,
        mode: Boolean,
        playingId: String?,
        stepLabel: String,
    ) {
        val ordered = SavedPhrases.ordered(phrases, newestFirst)
        adapter.playingId = if (mode) playingId else null
        adapter.submit(ordered)

        val hasItems = ordered.isNotEmpty()
        sortDirectionButton.isEnabled = hasItems
        sortDirectionButton.alpha = if (hasItems) 1f else 0.4f
        playAllButton.isEnabled = hasItems
        playerBar.visibility = if (hasItems) View.VISIBLE else View.GONE

        val sortLabel = activity.getString(
            if (newestFirst) R.string.saved_sort_newest_first else R.string.saved_sort_oldest_first
        ) + (if (allFolders) " · " + activity.getString(R.string.saved_scope_all) else "") +
            (if (onlyToday) " · " + activity.getString(R.string.saved_scope_today) else "")
        hint.text = if (!hasItems) {
            activity.getString(
                when {
                    onlyToday -> R.string.saved_hint_empty_today
                    allFolders -> R.string.saved_hint_empty_all
                    else -> R.string.saved_hint_empty
                }
            )
        } else {
            activity.resources.getQuantityString(R.plurals.saved_hint_count, ordered.size, ordered.size, sortLabel)
        }

        val currentPhrase = if (mode) ordered.firstOrNull { it.id == playingId } else null
        nowTitle.text = currentPhrase?.primaryText
            ?: ordered.firstOrNull()?.primaryText
            ?: ""
        nowSub.text = when {
            currentPhrase != null -> listOf(currentPhrase.nativeText, stepLabel)
                .filter { it.isNotEmpty() }
                .joinToString(" · ")
            hasItems -> activity.getString(R.string.saved_step_ready)
            else -> ""
        }
        updateSelectionUi()
        refreshPlayState(activity.isPlayerPlaying())
    }

    private fun showMoreMenu() {
        val phrases = LessonStore.savedPhrases.value
        PopupMenu(activity, moreButton).apply {
            menu.add(0, MENU_ALL_FOLDERS, 0, R.string.saved_menu_all_folders).apply {
                isCheckable = true
                isChecked = allFolders
            }
            menu.add(0, MENU_ONLY_TODAY, 1, R.string.saved_menu_only_today).apply {
                isCheckable = true
                isChecked = onlyToday
            }
            menu.add(0, MENU_CHECK_TTS, 7, R.string.saved_menu_check_tts)
            if (phrases.isNotEmpty()) {
                menu.add(0, MENU_SELECT, 2, R.string.saved_menu_select)
                menu.add(0, MENU_KEEP_TODAY, 3, R.string.saved_menu_keep_today)
                menu.add(0, MENU_KEEP_TWO_DAYS, 4, R.string.saved_menu_keep_two_days)
                menu.add(0, MENU_DELETE_ALL, 5, R.string.saved_menu_delete_all)
            }
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    MENU_ALL_FOLDERS -> {
                        allFolders = !allFolders
                        Prefs.setSavedAllFolders(activity, allFolders)
                        activity.toast(activity.getString(if (allFolders) R.string.saved_scope_all else R.string.saved_scope_current))
                        applyView()
                        true
                    }
                    MENU_CHECK_TTS -> {
                        checkTts()
                        true
                    }
                    MENU_ONLY_TODAY -> {
                        onlyToday = !onlyToday
                        Prefs.setSavedOnlyToday(activity, onlyToday)
                        activity.toast(activity.getString(if (onlyToday) R.string.saved_scope_today else R.string.saved_scope_any_day))
                        applyView()
                        true
                    }
                    MENU_SELECT -> {
                        adapter.selecting = true
                        updateSelectionUi()
                        true
                    }
                    MENU_KEEP_TODAY -> {
                        confirmKeepSince(SavedPhrases.startOfTodayMs(), R.string.saved_keep_today_confirm)
                        true
                    }
                    MENU_KEEP_TWO_DAYS -> {
                        confirmKeepSince(SavedPhrases.startOfYesterdayMs(), R.string.saved_keep_two_days_confirm)
                        true
                    }
                    MENU_DELETE_ALL -> {
                        confirmDeleteAll(phrases.size)
                        true
                    }
                    else -> false
                }
            }
            show()
        }
    }

    /** Lists the text-to-speech engines and tests Persian and Dutch; plays the test sentences. */
    private fun checkTts() {
        activity.toast(activity.getString(R.string.saved_tts_checking))
        activity.lifecycleScope.launch {
            val (report, clips) = Tts.report(
                activity,
                linkedMapOf(Languages.PERSIAN to "این یک آزمایش است", "nl" to "Dit is een test"),
            )
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.saved_tts_check_title)
                .setMessage(report)
                .setPositiveButton(R.string.ok, null)
                .setNeutralButton(R.string.saved_tts_open_settings) { _, _ ->
                    try {
                        activity.startActivity(Intent("com.android.settings.TTS_SETTINGS"))
                    } catch (_: Exception) {
                        activity.startActivity(Intent(android.provider.Settings.ACTION_SETTINGS))
                    }
                }
                .show()
            playOneAfterAnother(clips.map { it.file })
        }
    }

    private fun playOneAfterAnother(files: List<java.io.File>) {
        val file = files.firstOrNull() ?: return
        try {
            MediaPlayer().apply {
                setDataSource(file.path)
                setOnCompletionListener {
                    it.release()
                    playOneAfterAnother(files.drop(1))
                }
                prepare()
                start()
            }
        } catch (_: Exception) {
            playOneAfterAnother(files.drop(1))
        }
    }

    /** Shows the phrases for the current view settings; saved playback follows what is shown. */
    private fun applyView() {
        endSelection()
        activity.lifecycleScope.launch {
            val shown = SavedPhrases.refreshView(activity, activity.lessonsFolder)
            PlaybackService.instance?.syncSavedAfterRemoval(shown)
        }
    }

    private fun wireMultiplierInput(edit: EditText, isPersian: Boolean) {
        edit.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitMultiplier(edit, isPersian)
                v.clearFocus()
                true
            } else {
                false
            }
        }
        edit.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) commitMultiplier(edit, isPersian)
        }
    }

    private fun commitMultiplier(edit: EditText, isPersian: Boolean) {
        val raw = edit.text.toString().trim().replace(',', '.')
        val parsed = raw.toFloatOrNull()?.coerceIn(0f, 10f)
            ?: if (isPersian) Prefs.savedAfterFaMultiplier(activity) else Prefs.savedAfterNlMultiplier(activity)
        val prev = if (isPersian) Prefs.savedAfterFaMultiplier(activity) else Prefs.savedAfterNlMultiplier(activity)
        edit.setText(formatMultiplier(parsed))
        if (parsed != prev) {
            if (isPersian) Prefs.setSavedAfterFaMultiplier(activity, parsed)
            else Prefs.setSavedAfterNlMultiplier(activity, parsed)
            PlaybackService.instance?.refreshSavedIfActive()
        }
    }

    private fun commitAllMultipliers() {
        commitMultiplier(afterFaInput, isPersian = true)
        commitMultiplier(afterNlInput, isPersian = false)
    }

    private fun formatMultiplier(value: Float): String =
        if (value == 0f) "0" else BigDecimal(value.toString()).stripTrailingZeros().toPlainString()

    private fun toggleOrStartPlayback(startId: String?) {
        commitAllMultipliers()
        val phrases = LessonStore.savedPhrases.value
        if (phrases.isEmpty()) return
        val service = PlaybackService.instance
        if (service == null) {
            activity.toast(activity.getString(R.string.player_not_ready))
            return
        }
        if (LessonStore.savedMode.value && (startId == null || startId == LessonStore.savedPlayingId.value)) {
            service.handleCommand("toggle")
            return
        }
        if (!service.playSaved(phrases, startId, autoPlay = true)) {
            activity.toast(activity.getString(R.string.saved_no_playable))
        }
    }

    private fun stepPhrase(delta: Int) {
        commitAllMultipliers()
        val phrases = LessonStore.savedPhrases.value
        if (phrases.isEmpty()) return
        val service = PlaybackService.instance ?: run {
            activity.toast(activity.getString(R.string.player_not_ready))
            return
        }
        if (!LessonStore.savedMode.value) {
            if (!service.playSaved(phrases, null, autoPlay = true)) {
                activity.toast(activity.getString(R.string.saved_no_playable))
            }
        } else {
            service.stepSavedPhrase(delta)
        }
    }

    private fun onItemClick(phrase: SavedPhrase) {
        if (adapter.selecting) {
            toggleSelection(phrase)
        } else {
            commitAllMultipliers()
            val service = PlaybackService.instance ?: run {
                activity.toast(activity.getString(R.string.player_not_ready))
                return
            }
            if (!service.playSaved(LessonStore.savedPhrases.value, phrase.id, autoPlay = true)) {
                activity.toast(activity.getString(R.string.saved_no_playable))
            }
        }
    }

    private fun onItemLongClick(phrase: SavedPhrase) {
        adapter.selecting = true
        toggleSelection(phrase)
    }

    private fun toggleSelection(phrase: SavedPhrase) {
        if (!selected.remove(phrase.id)) selected += phrase.id
        updateSelectionUi()
    }

    private fun updateSelectionUi() {
        if (!adapter.selecting) {
            selectionBar.visibility = View.GONE
            adapter.selected = emptySet()
            adapter.refresh()
            return
        }
        selectionBar.visibility = View.VISIBLE
        selectionCount.text = activity.getString(R.string.selection_count, selected.size)
        adapter.selected = selected.toSet()
        adapter.refresh()
    }

    private fun endSelection() {
        selected.clear()
        adapter.selecting = false
        updateSelectionUi()
    }

    private fun confirmDeleteOne(phrase: SavedPhrase) {
        MaterialAlertDialogBuilder(activity)
            .setMessage(R.string.saved_delete_one_confirm)
            .setPositiveButton(R.string.delete) { _, _ -> deleteIds(setOf(phrase.id)) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmDeleteSelected() {
        if (selected.isEmpty()) return
        val ids = selected.toSet()
        MaterialAlertDialogBuilder(activity)
            .setMessage(activity.getString(R.string.saved_delete_confirm, ids.size))
            .setPositiveButton(R.string.delete) { _, _ ->
                deleteIds(ids)
                endSelection()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmKeepSince(cutoffMs: Long, messageRes: Int) {
        val phrases = LessonStore.savedPhrases.value
        val toKeep = phrases.count { it.savedAtMs >= cutoffMs }
        val toDelete = phrases.size - toKeep
        if (toDelete <= 0) {
            activity.toast(activity.getString(R.string.saved_nothing_older))
            return
        }
        MaterialAlertDialogBuilder(activity)
            .setMessage(activity.getString(messageRes, toDelete, toKeep))
            .setPositiveButton(R.string.delete) { _, _ ->
                activity.lifecycleScope.launch {
                    val updated = SavedPhrases.keepSince(activity, activity.lessonsFolder, cutoffMs)
                    endSelection()
                    PlaybackService.instance?.syncSavedAfterRemoval(updated)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmDeleteAll(count: Int) {
        MaterialAlertDialogBuilder(activity)
            .setMessage(activity.getString(R.string.saved_delete_all_confirm, count))
            .setPositiveButton(R.string.delete) { _, _ ->
                activity.lifecycleScope.launch {
                    val updated = SavedPhrases.clearAll(activity, activity.lessonsFolder)
                    endSelection()
                    PlaybackService.instance?.syncSavedAfterRemoval(updated)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun deleteIds(ids: Set<String>) {
        activity.lifecycleScope.launch {
            val updated = SavedPhrases.removeByIds(activity, activity.lessonsFolder, ids)
            PlaybackService.instance?.syncSavedAfterRemoval(updated)
        }
    }

    private companion object {
        const val MENU_SELECT = 1
        const val MENU_KEEP_TODAY = 2
        const val MENU_KEEP_TWO_DAYS = 3
        const val MENU_DELETE_ALL = 4
        const val MENU_ALL_FOLDERS = 5
        const val MENU_ONLY_TODAY = 6
        const val MENU_CHECK_TTS = 7
    }
}

class SavedPhrasesAdapter(
    private val showFolder: () -> Boolean,
    private val onClick: (SavedPhrase) -> Unit,
    private val onLongClick: (SavedPhrase) -> Unit,
    private val onRemove: (SavedPhrase) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var items: List<SavedPhrase> = emptyList()
    var selecting = false
    var selected: Set<String> = emptySet()
    var playingId: String? = null

    @SuppressLint("NotifyDataSetChanged")
    fun submit(list: List<SavedPhrase>) {
        items = list
        notifyDataSetChanged()
    }

    @SuppressLint("NotifyDataSetChanged")
    fun refresh() = notifyDataSetChanged()

    override fun getItemCount() = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
        object : RecyclerView.ViewHolder(
            LayoutInflater.from(parent.context).inflate(R.layout.item_saved_phrase, parent, false)
        ) {}

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val phrase = items[position]
        val v = holder.itemView
        val isPlaying = phrase.id == playingId

        v.findViewById<CheckBox>(R.id.savedCheck).apply {
            visibility = if (selecting) View.VISIBLE else View.GONE
            isChecked = phrase.id in selected
        }

        v.findViewById<TextView>(R.id.savedForeignText).apply {
            val label = phrase.foreignText.ifEmpty { "—" }
            text = if (isPlaying) "▶ $label" else label
            setTypeface(null, if (isPlaying) Typeface.BOLD else Typeface.NORMAL)
            textDirection = direction(phrase.foreignLang)
        }

        v.findViewById<TextView>(R.id.savedNativeText).apply {
            text = phrase.nativeText
            visibility = if (phrase.nativeText.isNotEmpty()) View.VISIBLE else View.GONE
            textDirection = direction(phrase.nativeLang)
        }

        v.findViewById<TextView>(R.id.savedMetaText).text = buildString {
            if (showFolder() && phrase.sourceName.isNotEmpty()) append(phrase.sourceName).append(" / ")
            append(phrase.lessonTitle)
            phrase.nativeSlice?.let {
                append(" · ").append(Languages.label(phrase.nativeLang)).append(' ')
                append("%.1fs".format(it.durationMs / 1000.0))
            }
            phrase.foreignSlice?.let {
                append(" · ").append(Languages.label(phrase.foreignLang)).append(' ')
                append("%.1fs".format(it.durationMs / 1000.0))
            }
            // Sides without lesson audio are spoken with text-to-speech.
            if (phrase.nativeSlice == null && phrase.nativeText.isNotBlank()) {
                append(" · ").append(Languages.label(phrase.nativeLang)).append(" TTS")
            }
            if (phrase.foreignSlice == null && phrase.foreignText.isNotBlank()) {
                append(" · ").append(Languages.label(phrase.foreignLang)).append(" TTS")
            }
        }

        v.findViewById<ImageButton>(R.id.savedRemoveButton).apply {
            visibility = if (selecting) View.GONE else View.VISIBLE
            setOnClickListener { onRemove(phrase) }
        }

        v.setOnClickListener { onClick(phrase) }
        v.setOnLongClickListener { onLongClick(phrase); true }
    }

    private fun direction(lang: String): Int =
        if (Languages.isRtl(lang)) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR
}
