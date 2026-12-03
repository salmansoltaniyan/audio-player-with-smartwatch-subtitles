package io.github.salmansoltaniyan.lessonsubtitles.phone

import android.annotation.SuppressLint
import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.math.BigDecimal

/**
 * Saved tab: lists Dutch/Persian phrases bookmarked from lessons, supports single/multi delete,
 * configurable FA->NL / NL->FA order, per-language silence multipliers, and sliced playback.
 */
class SavedPanel(private val activity: MainActivity, root: View) {

    private val selectButton: Button = root.findViewById(R.id.savedSelectButton)
    private val playAllButton: Button = root.findViewById(R.id.savedPlayAllButton)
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
    private val adapter = SavedPhrasesAdapter(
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

        selectButton.setOnClickListener {
            if (adapter.selecting) {
                endSelection()
            } else if (LessonStore.savedPhrases.value.isNotEmpty()) {
                adapter.selecting = true
                updateSelectionUi()
            }
        }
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
                adapter.playingId = if (mode) playingId else null
                adapter.submit(phrases)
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

    private fun renderState(
        phrases: List<SavedPhrase>,
        mode: Boolean,
        playingId: String?,
        stepLabel: String,
    ) {
        val hasItems = phrases.isNotEmpty()
        selectButton.isEnabled = hasItems
        playAllButton.isEnabled = hasItems
        playerBar.visibility = if (hasItems) View.VISIBLE else View.GONE
        hint.text = if (!hasItems) {
            activity.getString(R.string.saved_hint_empty)
        } else {
            activity.resources.getQuantityString(R.plurals.saved_hint_count, phrases.size, phrases.size)
        }

        val currentPhrase = if (mode) phrases.firstOrNull { it.id == playingId } else null
        nowTitle.text = currentPhrase?.primaryText
            ?: phrases.firstOrNull()?.primaryText
            ?: ""
        nowSub.text = when {
            currentPhrase != null -> listOf(currentPhrase.persianText, stepLabel)
                .filter { it.isNotEmpty() }
                .joinToString(" · ")
            hasItems -> activity.getString(R.string.saved_step_ready)
            else -> ""
        }
        updateSelectionUi()
        refreshPlayState(activity.isPlayerPlaying())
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

    private fun deleteIds(ids: Set<String>) {
        activity.lifecycleScope.launch {
            val updated = SavedPhrases.removeByIds(activity, activity.lessonsFolder, ids)
            PlaybackService.instance?.syncSavedAfterRemoval(updated)
        }
    }
}

class SavedPhrasesAdapter(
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

        v.findViewById<TextView>(R.id.savedDutchText).apply {
            val label = phrase.dutchText.ifEmpty { "—" }
            text = if (isPlaying) "▶ $label" else label
            setTypeface(null, if (isPlaying) Typeface.BOLD else Typeface.NORMAL)
        }

        v.findViewById<TextView>(R.id.savedPersianText).apply {
            text = phrase.persianText
            visibility = if (phrase.persianText.isNotEmpty()) View.VISIBLE else View.GONE
        }

        v.findViewById<TextView>(R.id.savedMetaText).text = buildString {
            append(phrase.lessonTitle)
            phrase.persianSlice?.let { append(" · FA ").append("%.1fs".format(it.durationMs / 1000.0)) }
            phrase.dutchSlice?.let { append(" · NL ").append("%.1fs".format(it.durationMs / 1000.0)) }
        }

        v.findViewById<ImageButton>(R.id.savedRemoveButton).apply {
            visibility = if (selecting) View.GONE else View.VISIBLE
            setOnClickListener { onRemove(phrase) }
        }

        v.setOnClickListener { onClick(phrase) }
        v.setOnLongClickListener { onLongClick(phrase); true }
    }
}
