package ru.primekey

import android.content.Context
import android.content.SharedPreferences
import android.graphics.*
import android.inputmethodservice.InputMethodService
import android.text.InputType
import android.view.*
import android.view.inputmethod.EditorInfo
import kotlin.math.abs
import kotlin.math.exp

val COLORS = intArrayOf(0xFFC4A1FF.toInt(), 0xFFFF9ECF.toInt(), 0xFF7FE7D4.toInt(), 0xFF8FC2FF.toInt(), 0xFFFFC48A.toInt())

class Keyboard : InputMethodService() {
    private var keys: KeysView? = null
    override fun onCreateInputView(): View = KeysView(this).also { keys = it }
    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        val cls = info.inputType and InputType.TYPE_MASK_CLASS
        keys?.start(cls == InputType.TYPE_CLASS_NUMBER || cls == InputType.TYPE_CLASS_PHONE, !restarting)
    }
    override fun onFinishInputView(finishing: Boolean) {
        keys?.stop()
        Updater.auto(this)
    }
    fun type(s: String) { currentInputConnection?.commitText(s, 1) }
    fun delete() = sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
    fun enter() { if (!sendDefaultEditorAction(true)) sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER) }
}

class Key(val label: String, val weight: Float = 1f, val alt: String? = null) {
    val rect = RectF()
    var glow = 0f
}

class Touch(val key: Key, val x: Float) {
    var dx = 0f
    var long = false
    var done = false
    var task: Runnable? = null
}

class KeysView(private val ime: Keyboard) : View(ime) {
    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val prefs = ime.getSharedPreferences("s", Context.MODE_PRIVATE)
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, k -> if (k != "checked") reload() }
    private val touches = HashMap<Int, Touch>()
    private var rows = listOf<List<Key>>()
    private var ru = true
    private var symbols = false
    private var shift = 0
    private var lastShift = 0L
    private var accent = COLORS[0]
    private var tau = 120f
    private var keyH = 54f
    private var lift = 0
    private var slide = 0f
    private var appear = 1f
    private var last = 0L
    private val head get() = 40 * d
    private val repeat = object : Runnable {
        override fun run() { ime.delete(); postDelayed(this, 50) }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }
    override fun onDetachedFromWindow() {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
        stop()
        super.onDetachedFromWindow()
    }

    fun start(numbers: Boolean, animate: Boolean) {
        stop()
        symbols = numbers
        if (animate) appear = 0f
        reload()
    }
    fun stop() {
        removeCallbacks(repeat)
        touches.values.forEach { t -> t.task?.let { removeCallbacks(it) } }
        touches.clear()
    }
    private fun reload() {
        accent = COLORS[prefs.getInt("color", 0)]
        tau = 15f + prefs.getInt("smooth", 60) * 1.8f
        keyH = prefs.getInt("height", 54).toFloat()
        lift = prefs.getInt("lift", 0)
        build()
        requestLayout()
    }

    private fun chars(s: String, alts: String) = s.mapIndexed { i, c ->
        Key(c.toString(), 1f, alts.getOrNull(i)?.toString())
    }
    private fun build() {
        val set = when {
            symbols -> listOf("1234567890", "@#₽_&-+()/", "*\"':;!?=%")
            ru -> listOf("йцукенгшщзх", "фывапролджэ", "ячсмитьбюё")
            else -> listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
        }
        val alts = when {
            symbols -> listOf("", "", "")
            ru -> listOf("1234567890%", "@#№₽_&-+()/", "*\"':;!ъ?=…")
            else -> listOf("1234567890", "@#\$_&-+()", "*\"':;!?")
        }
        rows = listOf(
            chars(set[0], alts[0]), chars(set[1], alts[1]),
            (if (symbols) emptyList() else listOf(Key("⇧", 1.3f))) + chars(set[2], alts[2]) + Key("⌫", 1.3f),
            listOf(Key(if (symbols) "АБВ" else "?123", 1.5f), Key("🌐"), Key(",", 1f, "?"),
                Key(" ", 4f), Key(".", 1f, "!"), Key("↵", 1.5f))
        )
        layoutKeys()
        invalidate()
    }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(
        MeasureSpec.getSize(w), (head + (keyH * 4 + 8 + lift) * d).toInt() + paddingBottom)
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) = layoutKeys()
    override fun onApplyWindowInsets(i: WindowInsets): WindowInsets {
        @Suppress("DEPRECATION")
        setPadding(0, 0, 0, i.systemWindowInsetBottom)
        requestLayout()
        return i
    }

    private fun layoutKeys() {
        if (width == 0) return
        val max = rows.take(2).maxOf { it.size }.toFloat()
        rows.forEachIndexed { r, row ->
            val total = row.sumOf { it.weight.toDouble() }.toFloat()
            val unit = width / maxOf(total, max)
            var x = (width - total * unit) / 2
            val y = head + r * keyH * d
            for (k in row) {
                k.rect.set(x, y, x + k.weight * unit, y + keyH * d)
                x += k.weight * unit
            }
        }
    }

    private fun shown(k: Key) = if (shift > 0 && !symbols) k.label.uppercase() else k.label
    private fun tint(color: Int, a: Int) = (color and 0xFFFFFF) or (a.coerceIn(0, 255) shl 24)
    private fun blend(a: Int, b: Int, t: Float) = Color.argb(
        (Color.alpha(a) + (Color.alpha(b) - Color.alpha(a)) * t).toInt(),
        (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt())

    private fun text(c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int) {
        paint.textSize = size * d
        paint.color = color
        c.drawText(s, x, y - (paint.ascent() + paint.descent()) / 2, paint)
    }

    override fun onDraw(c: Canvas) {
        val now = System.nanoTime()
        val dt = ((now - last) / 1_000_000f).coerceIn(0f, 32f)
        last = now
        val ease = 1f - exp(-dt / tau)
        var moving = false

        paint.shader = LinearGradient(0f, 0f, width.toFloat(), height.toFloat(),
            0xFF121019.toInt(), blend(0xFF121019.toInt(), accent, 0.24f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        paint.shader = null

        appear += (1f - appear) * ease
        slide -= slide * ease
        if (appear < 0.995f || abs(slide) > 0.005f) moving = true
        c.save()
        c.translate(slide * width * 0.3f, (1f - appear) * 40 * d)

        val held = touches.values.filter { !it.done }
        for (k in rows.flatten()) {
            val t = held.firstOrNull { it.key === k }
            val target = if (t != null) 1f else 0f
            k.glow += (target - k.glow) * (1f - exp(-dt / if (t != null) tau / 4 else tau))
            if (abs(target - k.glow) > 0.01f) moving = true else k.glow = target

            val r = RectF(k.rect).apply { inset(2.5f * d + k.glow * 2 * d, 4 * d + k.glow * 2 * d) }
            val strong = k.label == "↵" || (k.label == "⇧" && shift > 0)
            val special = k.label in listOf("⇧", "⌫", "?123", "АБВ", "🌐")
            val base = if (strong) accent else if (special) tint(accent, 55) else 0x22FFFFFF
            paint.color = blend(base, tint(accent, 230), k.glow)
            c.drawRoundRect(r, 13 * d, 13 * d, paint)

            val ink = if (strong) 0xFF121019.toInt() else Color.WHITE
            if (k.label == " ") {
                c.save()
                c.clipRect(r)
                text(c, if (ru) "‹  Русский  ›" else "‹  English  ›", r.centerX() + (t?.dx ?: 0f) * 0.5f, r.centerY(), 14f, tint(ink, 190))
                c.restore()
            } else {
                val label = if (k.label == "⇧" && shift == 2) "⇪" else shown(k)
                text(c, label, r.centerX(), r.centerY() + 2 * d, if (k.label.length > 1) 15f else 22f, ink)
                if (k.alt != null) text(c, k.alt, r.right - 8 * d, r.top + 9 * d, 10f, tint(ink, 120))
            }
        }
        for (t in held) {
            val k = t.key
            if (k.alt == null && (k.label.length != 1 || k.label == " " || k.label in "⇧⌫↵")) continue
            val cx = k.rect.centerX().coerceIn(30 * d, width - 30 * d)
            val y = k.rect.top
            paint.color = if (t.long) accent else 0xFF302A40.toInt()
            c.drawRoundRect(cx - 28 * d, y - 40 * d, cx + 28 * d, y + 6 * d, 16 * d, 16 * d, paint)
            text(c, if (t.long) k.alt!! else shown(k), cx, y - 17 * d, 28f, if (t.long) 0xFF121019.toInt() else Color.WHITE)
        }
        c.restore()
        if (moving) postInvalidateOnAnimation()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val i = e.actionIndex
        val id = e.getPointerId(i)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                touches.values.toList().forEach { finish(it) }
                val k = rows.flatten().firstOrNull { it.rect.contains(e.getX(i), e.getY(i)) } ?: return true
                val t = Touch(k, e.getX(i))
                touches[id] = t
                if (prefs.getBoolean("vibro", true)) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                down(t)
            }
            MotionEvent.ACTION_MOVE -> for (p in 0 until e.pointerCount) {
                val t = touches[e.getPointerId(p)] ?: continue
                t.dx = e.getX(p) - t.x
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                touches.remove(id)?.let { finish(it) }
                removeCallbacks(repeat)
            }
            MotionEvent.ACTION_CANCEL -> stop()
        }
        invalidate()
        return true
    }

    private fun down(t: Touch) {
        when (t.key.label) {
            "⌫" -> { ime.delete(); postDelayed(repeat, 400) }
            "⇧" -> {
                val now = System.currentTimeMillis()
                shift = if (shift == 1 && now - lastShift < 350) 2 else if (shift == 0) 1 else 0
                lastShift = now
            }
            "?123", "АБВ" -> { t.done = true; symbols = !symbols; build() }
            "🌐" -> { t.done = true; language(1f) }
            else -> if (t.key.alt != null) {
                val task = Runnable {
                    t.long = true
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    invalidate()
                }
                t.task = task
                postDelayed(task, prefs.getInt("hold", 300).toLong())
            }
        }
    }

    private fun finish(t: Touch) {
        t.task?.let { removeCallbacks(it) }
        if (t.done) return
        t.done = true
        when (t.key.label) {
            "⌫", "⇧" -> {}
            "↵" -> ime.enter()
            " " -> if (abs(t.dx) > 40 * d) language(if (t.dx < 0) 1f else -1f) else ime.type(" ")
            else -> {
                ime.type(if (t.long) t.key.alt!! else shown(t.key))
                if (shift == 1) shift = 0
            }
        }
    }

    private fun language(from: Float) {
        ru = !ru
        symbols = false
        slide = from
        build()
    }
}
