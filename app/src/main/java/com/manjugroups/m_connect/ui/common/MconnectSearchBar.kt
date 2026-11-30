package com.manjugroups.m_connect.ui.common

import android.content.Context
import android.os.Build
import android.os.Parcel
import android.os.Parcelable
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.util.AttributeSet
import android.util.SparseArray
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.annotation.DrawableRes
import com.manjugroups.m_connect.R

/**
 * The app's one search field (AX-259). Every list/picker search uses this.
 *
 * 48dp bar: leading search icon, single-line input (IME action Search), a clear
 * (x) button shown only while there is text, an optional small loading spinner
 * and an optional trailing action (e.g. filters) with an "active" dot.
 *
 * - [setOnQueryChanged]: debounced (default 300ms, 0 = immediate), trimmed,
 *   main thread, never the same value twice in a row, cancelled on detach.
 * - [setOnSearch]: keyboard Search runs it at once, flushes any pending
 *   debounced query first, hides the keyboard and clears focus.
 * - Other IME actions (a migrated field that had no actionSearch keeps its
 *   old android:imeOptions, e.g. "normal" or "actionDone") flush the pending
 *   query and then get the platform default (Done hides the keyboard, Next
 *   moves focus), so they behave as the old EditText did.
 * - The clear button empties the field, delivers "" at once and keeps focus.
 * - XML passthroughs: android:inputType, android:imeOptions (default
 *   actionSearch), android:maxLength, android:importantForAutofill (default
 *   auto, like a plain EditText).
 * - Visual tokens are shared field tokens: @dimen/field_height,
 *   @dimen/field_corner_radius, @drawable/bg_mconnect_field,
 *   TextAppearance.Mconnect.Field.
 *
 * Give the bar an android:id in XML so its text survives a configuration change.
 */
class MconnectSearchBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    /** The inner input, for the rare screen that needs focus/IME hooks of its own. */
    val editText: EditText
    private val clearButton: ImageButton
    private val loading: ProgressBar
    private val trailing: FrameLayout
    private val trailingButton: ImageButton
    private val trailingBadge: View

    private var queryListener: ((String) -> Unit)? = null
    private var searchListener: ((String) -> Unit)? = null
    private var clearListener: (() -> Unit)? = null
    private var debounceMs: Long = MconnectSearchQuery.DEFAULT_DEBOUNCE_MS
    private val gate = SearchDispatchGate()
    private var silent = false
    private val pending = Runnable { deliver(query) }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setAddStatesFromChildren(true)
        minimumHeight = resources.getDimensionPixelSize(R.dimen.search_bar_height)
        if (background == null) setBackgroundResource(R.drawable.bg_mconnect_field)
        LayoutInflater.from(context).inflate(R.layout.view_mconnect_search_bar, this, true)

        editText = findViewById(R.id.msbInput)
        clearButton = findViewById(R.id.msbClear)
        loading = findViewById(R.id.msbLoading)
        trailing = findViewById(R.id.msbTrailing)
        trailingButton = findViewById(R.id.msbTrailingButton)
        trailingBadge = findViewById(R.id.msbTrailingBadge)

        val a = context.obtainStyledAttributes(attrs, R.styleable.MconnectSearchBar, defStyleAttr, 0)
        a.getString(R.styleable.MconnectSearchBar_msb_hint)?.let { editText.hint = it }
        val inputType = a.getInt(R.styleable.MconnectSearchBar_android_inputType, InputType.TYPE_CLASS_TEXT)
        val ime = a.getInt(R.styleable.MconnectSearchBar_android_imeOptions, EditorInfo.IME_ACTION_SEARCH)
        val trailingIcon = a.getResourceId(R.styleable.MconnectSearchBar_msb_trailingIcon, 0)
        val trailingDesc = a.getString(R.styleable.MconnectSearchBar_msb_trailingContentDescription)
        val maxLength = a.getInt(R.styleable.MconnectSearchBar_android_maxLength, -1)
        val autofill = a.getInt(R.styleable.MconnectSearchBar_android_importantForAutofill, -1)
        a.recycle()
        editText.inputType = inputType
        editText.imeOptions = ime
        editText.isSingleLine = true
        if (maxLength >= 0) editText.filters = arrayOf(InputFilter.LengthFilter(maxLength))
        // Autofill: same default as a plain EditText ("auto") unless the
        // layout says otherwise, so each migrated field keeps its old setting.
        if (autofill >= 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            editText.importantForAutofill = autofill
        }
        if (trailingIcon != 0) {
            trailingButton.setImageResource(trailingIcon)
            trailingButton.contentDescription = trailingDesc
            trailing.visibility = View.VISIBLE
        }

        editText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                updateClearVisibility()
                if (silent) return
                schedule()
            }
        })
        editText.setOnEditorActionListener { _, actionId, event ->
            val configured = editText.imeOptions and EditorInfo.IME_MASK_ACTION
            val enterKey = event?.keyCode == KeyEvent.KEYCODE_ENTER
            if (enterKey && event?.action != KeyEvent.ACTION_DOWN) {
                // Swallow the matching key-up only when the down was ours.
                return@setOnEditorActionListener configured == EditorInfo.IME_ACTION_SEARCH
            }
            val isSearch = actionId == EditorInfo.IME_ACTION_SEARCH ||
                (enterKey && configured == EditorInfo.IME_ACTION_SEARCH)
            if (isSearch) {
                submit()
                return@setOnEditorActionListener true
            }
            // Any other action (Done / Next / Go, used by fields whose old
            // EditText had no actionSearch): deliver what is typed, then let
            // the platform do its default (Done hides the keyboard, Next moves
            // focus) exactly as the old field did.
            flush()
            false
        }
        clearButton.setOnClickListener {
            removeCallbacks(pending)
            silent = true
            editText.text?.clear()
            silent = false
            updateClearVisibility()
            deliver("")
            clearListener?.invoke()
            editText.requestFocus()
        }
        updateClearVisibility()
    }

    // ---- query ---------------------------------------------------------------

    /** The trimmed current text. Setting it is silent (see [setQuery]). */
    var query: String
        get() = MconnectSearchQuery.normalize(editText.text)
        set(value) = setQuery(value, notify = false)

    /** The raw, untrimmed text in the field. */
    val rawText: String get() = editText.text?.toString().orEmpty()

    /**
     * Puts [text] in the field. With notify = false no listener runs (and the
     * value becomes the baseline, so it is not delivered later either); with
     * notify = true the query listener gets it at once.
     */
    fun setQuery(text: CharSequence?, notify: Boolean = false) {
        removeCallbacks(pending)
        val value = text?.toString().orEmpty()
        if (editText.text?.toString() != value) {
            silent = true
            editText.setText(value)
            editText.setSelection(editText.text?.length ?: 0)
            silent = false
        }
        updateClearVisibility()
        if (notify) {
            gate.reset(null)
            deliver(query)
        } else {
            gate.reset(query)
        }
    }

    /** Empties the field. notify = true delivers "" to the query listener. */
    fun clear(notify: Boolean = false) = setQuery("", notify)

    // ---- listeners -----------------------------------------------------------

    /**
     * Live query listener: trimmed text, after [debounceMs] of no typing
     * (0 = on every change), on the main thread, never the same value twice in
     * a row. Pending calls are dropped when the bar leaves the window.
     */
    fun setOnQueryChanged(
        debounceMs: Long = MconnectSearchQuery.DEFAULT_DEBOUNCE_MS,
        listener: (String) -> Unit,
    ) {
        this.debounceMs = debounceMs
        queryListener = listener
        if (gate.lastDispatched == null) gate.reset(query)
    }

    /** Keyboard Search action (or Enter). Runs at once with the trimmed text. */
    fun setOnSearch(listener: (String) -> Unit) {
        searchListener = listener
    }

    /** Extra hook after the clear (x) button has emptied the field. */
    fun setOnCleared(listener: (() -> Unit)?) {
        clearListener = listener
    }

    // ---- appearance ----------------------------------------------------------

    fun setHint(hint: CharSequence?) {
        editText.hint = hint
    }

    fun setHint(resId: Int) {
        editText.setHint(resId)
    }

    /** Shows a small spinner (e.g. while a server search is in flight). */
    fun setLoading(isLoading: Boolean) {
        loading.visibility = if (isLoading) View.VISIBLE else View.GONE
    }

    /**
     * Adds (or replaces) the trailing action, e.g. a filter icon. Pass icon 0
     * to remove it.
     */
    fun setTrailingAction(
        @DrawableRes icon: Int,
        contentDescription: CharSequence?,
        onClick: ((View) -> Unit)?,
    ) {
        if (icon == 0) {
            trailing.visibility = View.GONE
            trailingButton.setOnClickListener(null)
            return
        }
        trailingButton.setImageResource(icon)
        trailingButton.contentDescription = contentDescription
        trailingButton.setOnClickListener(onClick?.let { cb -> View.OnClickListener { cb(it) } })
        trailing.visibility = View.VISIBLE
    }

    /** The "filters active" dot on the trailing action. */
    fun setTrailingBadge(visible: Boolean) {
        trailingBadge.visibility = if (visible) View.VISIBLE else View.GONE
    }

    /** The trailing button, for callers that anchor a popup to it. */
    val trailingActionView: View get() = trailingButton

    fun focusAndShowKeyboard() {
        editText.requestFocus()
        editText.setSelection(editText.text?.length ?: 0)
        editText.post {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    fun hideKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(editText.windowToken, 0)
    }

    /**
     * AX-266: opt-in "done with this search" — hides the keyboard AND drops
     * focus, so the box doesn't pull the keyboard back when its screen is shown
     * again. Call it when a result is picked or the screen navigates away. The
     * bar never calls it on a query change: typing keeps the keyboard.
     */
    fun dismissKeyboard() {
        hideKeyboard()
        editText.clearFocus()
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        editText.isEnabled = enabled
        clearButton.isEnabled = enabled
        trailingButton.isEnabled = enabled
    }

    // ---- internals -----------------------------------------------------------

    private fun updateClearVisibility() {
        clearButton.visibility = if (editText.text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    private fun schedule() {
        removeCallbacks(pending)
        if (queryListener == null) return
        if (MconnectSearchQuery.isImmediate(debounceMs)) deliver(query)
        else postDelayed(pending, debounceMs)
    }

    private fun deliver(value: String) {
        val listener = queryListener ?: return
        if (gate.markDispatched(value)) listener(value)
    }

    private fun flush() {
        removeCallbacks(pending)
        deliver(query)
    }

    private fun submit() {
        flush()
        searchListener?.invoke(query)
        dismissKeyboard() // keyboard Search = submit: hide + drop focus (AX-259/AX-266)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(pending)
        super.onDetachedFromWindow()
    }

    // ---- state ---------------------------------------------------------------

    override fun dispatchSaveInstanceState(container: SparseArray<Parcelable>) {
        dispatchFreezeSelfOnly(container)
    }

    override fun dispatchRestoreInstanceState(container: SparseArray<Parcelable>) {
        dispatchThawSelfOnly(container)
    }

    override fun onSaveInstanceState(): Parcelable {
        val state = SavedState(super.onSaveInstanceState())
        state.text = rawText
        return state
    }

    override fun onRestoreInstanceState(state: Parcelable?) {
        if (state !is SavedState) {
            super.onRestoreInstanceState(state)
            return
        }
        super.onRestoreInstanceState(state.superState)
        val restored = state.text.orEmpty()
        if (restored != rawText) {
            // Same as the old EditText restore: the screen's listener hears it.
            silent = true
            editText.setText(restored)
            editText.setSelection(restored.length)
            silent = false
            updateClearVisibility()
            schedule()
        }
    }

    private class SavedState : BaseSavedState {
        var text: String? = null

        constructor(superState: Parcelable?) : super(superState)

        private constructor(parcel: Parcel) : super(parcel) {
            text = parcel.readString()
        }

        override fun writeToParcel(out: Parcel, flags: Int) {
            super.writeToParcel(out, flags)
            out.writeString(text)
        }

        companion object {
            @JvmField
            val CREATOR: Parcelable.Creator<SavedState> = object : Parcelable.Creator<SavedState> {
                override fun createFromParcel(source: Parcel): SavedState = SavedState(source)
                override fun newArray(size: Int): Array<SavedState?> = arrayOfNulls(size)
            }
        }
    }
}
