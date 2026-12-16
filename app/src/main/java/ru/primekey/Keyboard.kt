package ru.primekey

import android.content.Context
import android.graphics.*
import android.inputmethodservice.InputMethodService
import android.text.InputType
import android.view.*
import android.view.inputmethod.EditorInfo

val COLORS = intArrayOf(0xFFC4A1FF.toInt(), 0xFFFF9ECF.toInt(), 0xFF7FE7D4.toInt(), 0xFF8FC2FF.toInt(), 0xFFFFC48A.toInt())

class Keyboard : InputMethodService() {
    private lateinit var view: KeysView
    override fun onCreateInputView(): View = KeysView(this).also { view = it }
    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        val cls = info.inputType and InputType.TYPE_MASK_CLASS
        view.reset(cls == InputType.TYPE_CLASS_NUMBER || cls == InputType.TYPE_CLASS_PHONE)
    }
    override fun onFinishInputView(finishing: Boolean) {
        view.stop()
        Updater.auto(this)
    }
    fun type(s: String) { currentInputConnection?.commitText(s, 1) }
    fun delete() = sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
    fun enter() { if (!sendDefaultEditorAction(true)) sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER) }
}

class Key(val label: String, val weight: Float = 1f) { val rect = RectF() }

class KeysView(private val ime: Keyboard) : View(ime) {
    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var ru = true
    private var symbols = false
    private var shift = 0 // 0 нет, 1 одна буква, 2 капс
    private var rows = listOf<List<Key>>()
    private var pressed: Key? = null
    private var lastShift = 0L
    private var accent = COLORS[0]
    private val repeat = object : Runnable {
        override fun run() { ime.delete(); postDelayed(this, 50) }
    }

    fun reset(numbers: Boolean) {
        accent = COLORS[ime.getSharedPreferences("s", Context.MODE_PRIVATE).getInt("color", 0)]
        symbols = numbers
        build()
    }
    fun stop() { removeCallbacks(repeat); pressed = null }

    private fun chars(s: String) = s.map { Key(it.toString()) }
    private fun build() {
        val letters = if (ru) listOf("йцукенгшщзх", "фывапролджэ", "ячсмитьбюё")
                      else listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
        val set = if (symbols) listOf("1234567890", "@#₽_&-+()/", "*\"':;!?=%") else letters
        rows = listOf(
            chars(set[0]), chars(set[1]),
            (if (symbols) emptyList() else listOf(Key("⇧", 1.3f))) + chars(set[2]) + Key("⌫", 1.3f),
            listOf(Key(if (symbols) "АБВ" else "?123", 1.5f), Key("🌐"), Key(","),
                Key(if (ru) "Русский" else "English", 4f), Key("."), Key("↵", 1.5f))
        )
        layoutKeys()
        invalidate()
    }

    override fun onMeasure(w: Int, h: Int) =
        setMeasuredDimension(MeasureSpec.getSize(w), (232 * d).toInt() + paddingBottom)
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) = layoutKeys()
    override fun onApplyWindowInsets(i: WindowInsets): WindowInsets {
        @Suppress("DEPRECATION")
        setPadding(0, 0, 0, i.systemWindowInsetBottom)
        requestLayout()
        return i
    }

    private fun layoutKeys() {
        if (width == 0) return
        val rh = 56 * d
        val max = rows.take(2).maxOf { it.size }
        rows.forEachIndexed { r, row ->
            val total = row.sumOf { it.weight.toDouble() }.toFloat()
            val unit = width / maxOf(total, max.toFloat())
            var x = (width - total * unit) / 2
            for (k in row) {
                k.rect.set(x, 4 * d + r * rh, x + k.weight * unit, 4 * d + (r + 1) * rh)
                x += k.weight * unit
            }
        }
    }

    override fun onDraw(c: Canvas) {
        paint.shader = LinearGradient(0f, 0f, width.toFloat(), height.toFloat(),
            0xFF17131F.toInt(), mix(accent, 0.22f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        paint.shader = null
        for (k in rows.flatten()) {
            val r = RectF(k.rect).apply { inset(2.5f * d, 4 * d) }
            val strong = k === pressed || k.label == "↵" || (k.label == "⇧" && shift > 0)
            paint.color = when {
                strong -> accent
                k.label in listOf("⇧", "⌫", "?123", "АБВ", "🌐") -> (accent and 0xFFFFFF) or 0x40000000
                else -> 0x1FFFFFFF
            }
            c.drawRoundRect(r, 14 * d, 14 * d, paint)
            paint.color = if (strong) 0xFF17131F.toInt() else Color.WHITE
            paint.textAlign = Paint.Align.CENTER
            paint.textSize = (if (k.label.length > 2) 14 else 22) * d
            val text = if (k.label == "⇧" && shift == 2) "⇪" else shown(k)
            c.drawText(text, r.centerX(), r.centerY() - (paint.ascent() + paint.descent()) / 2, paint)
        }
    }

    private fun mix(color: Int, a: Float) = Color.rgb(
        (23 + (Color.red(color) - 23) * a).toInt(),
        (19 + (Color.green(color) - 19) * a).toInt(),
        (31 + (Color.blue(color) - 31) * a).toInt())

    private fun shown(k: Key) = if (shift > 0 && k.label.length == 1 && !symbols) k.label.uppercase() else k.label

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val i = e.actionIndex
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val k = rows.flatten().firstOrNull { it.rect.contains(e.getX(i), e.getY(i)) } ?: return true
                stop()
                pressed = k
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                press(k)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> stop()
        }
        invalidate()
        return true
    }

    private fun press(k: Key) {
        when (k.label) {
            "⌫" -> { ime.delete(); postDelayed(repeat, 400) }
            "↵" -> ime.enter()
            "⇧" -> {
                val now = System.currentTimeMillis()
                shift = if (shift == 1 && now - lastShift < 350) 2 else if (shift == 0) 1 else 0
                lastShift = now
            }
            "?123", "АБВ" -> { symbols = !symbols; build() }
            "🌐" -> { ru = !ru; symbols = false; build() }
            "Русский", "English" -> ime.type(" ")
            else -> { ime.type(shown(k)); if (shift == 1) shift = 0 }
        }
    }
}
