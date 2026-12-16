package ru.primekey

import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.graphics.*
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import android.text.InputType
import android.view.*
import android.view.inputmethod.EditorInfo
import kotlin.math.abs
import kotlin.math.exp

val COLORS = intArrayOf(0xFFC4A1FF.toInt(), 0xFFFF9ECF.toInt(), 0xFF7FE7D4.toInt(), 0xFF8FC2FF.toInt(), 0xFFFFC48A.toInt())

class Keyboard : InputMethodService() {
    private var keys: KeysView? = null
    private val words = HashMap<String, Words>()
    private var secret = false
    private var undo: Pair<String, String>? = null // что напечатал, на что заменили
    private val clip by lazy { getSystemService(ClipboardManager::class.java) }
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { saveClip() }
    private val prefs by lazy { getSharedPreferences("s", Context.MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()
        clip.addPrimaryClipChangedListener(clipListener)
        Thread {
            for (l in listOf("ru", "en")) try {
                val w = Words(this, l)
                Handler(Looper.getMainLooper()).post { words[l] = w }
            } catch (_: Exception) {}
        }.start()
    }
    override fun onDestroy() {
        clip.removePrimaryClipChangedListener(clipListener)
        super.onDestroy()
    }
    private fun saveClip() {
        val c = clip.primaryClip ?: return
        if (c.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true) return
        val t = c.getItemAt(0)?.text?.toString()?.take(2000) ?: return
        if (t.isBlank()) return
        prefs.edit().putString("clips", JSONArray((listOf(t) + clips()).distinct().take(4)).toString()).apply()
    }
    fun clips(): List<String> {
        val a = JSONArray(prefs.getString("clips", "[]"))
        return List(a.length()) { a.getString(it) }
    }
    fun clearClips() { prefs.edit().remove("clips").apply() }

    fun dict(ru: Boolean) = if (secret) null else words[if (ru) "ru" else "en"]
    fun word(): String = currentInputConnection?.getTextBeforeCursor(40, 0)?.toString()
        ?.takeLastWhile { it.isLetter() } ?: ""
    private fun cased(src: String, w: String) =
        if (src.firstOrNull()?.isUpperCase() == true) w.replaceFirstChar { it.uppercase() } else w
    fun suggestions(ru: Boolean): List<String> {
        val w = word()
        if (w.isEmpty()) return emptyList()
        return dict(ru)?.suggest(w.lowercase())?.map { cased(w, it) } ?: emptyList()
    }
    fun pick(s: String) {
        val w = word()
        currentInputConnection?.deleteSurroundingText(w.length, 0)
        type("$s ")
    }
    /** Пробел или знак: сначала исправляем слово */
    fun separator(s: String, ru: Boolean) {
        val w = word()
        val fix = if (w.isEmpty()) null else dict(ru)?.correction(w.lowercase())?.let { cased(w, it) }
        if (fix != null) {
            currentInputConnection?.deleteSurroundingText(w.length, 0)
            type(fix + s)
            undo = w + s to fix + s
        } else type(s)
    }
    fun backspace() {
        val u = undo
        undo = null
        if (u != null && currentInputConnection?.getTextBeforeCursor(u.second.length, 0)?.toString() == u.second) {
            currentInputConnection?.deleteSurroundingText(u.second.length, 0)
            currentInputConnection?.commitText(u.first, 1)
        } else delete()
    }

    override fun onCreateInputView(): View = KeysView(this).also { keys = it }
    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        val cls = info.inputType and InputType.TYPE_MASK_CLASS
        val v = info.inputType and InputType.TYPE_MASK_VARIATION
        secret = cls == InputType.TYPE_CLASS_TEXT && (v == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            v == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD || v == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)
        undo = null
        saveClip()
        keys?.start(cls == InputType.TYPE_CLASS_NUMBER || cls == InputType.TYPE_CLASS_PHONE, !restarting)
    }
    override fun onFinishInputView(finishing: Boolean) {
        keys?.stop()
        Updater.auto(this)
    }
    fun type(s: String) { undo = null; currentInputConnection?.commitText(s, 1) }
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
    private var hints = listOf<String>()
    private var clipboard = false
    private val refresh = Runnable { hints = ime.suggestions(ru); invalidate() }
    private fun later() { removeCallbacks(refresh); postDelayed(refresh, 60) }
    private val head get() = 40 * d
    private val repeat = object : Runnable {
        override fun run() { ime.delete(); later(); postDelayed(this, 50) }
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
        clipboard = false
        hints = emptyList()
        later()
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
        rows = (if (symbols) emptyList() else listOf(chars("1234567890", ""))) + listOf(
            chars(set[0], alts[0]), chars(set[1], alts[1]),
            (if (symbols) emptyList() else listOf(Key("⇧", 1.3f))) + chars(set[2], alts[2]) + Key("⌫", 1.3f),
            listOf(Key(if (symbols) "АБВ" else "?123", 1.5f), Key("🌐"), Key(",", 1f, "?"),
                Key(" ", 4f), Key(".", 1f, "!"), Key("↵", 1.5f))
        )
        layoutKeys()
        invalidate()
    }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(
        MeasureSpec.getSize(w), (head + (keyH * 4 + (if (symbols) 0f else 42f) + 8 + lift) * d).toInt() + paddingBottom)
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) = layoutKeys()
    override fun onApplyWindowInsets(i: WindowInsets): WindowInsets {
        @Suppress("DEPRECATION")
        setPadding(0, 0, 0, i.systemWindowInsetBottom)
        requestLayout()
        return i
    }

    private fun layoutKeys() {
        if (width == 0) return
        val max = if (ru && !symbols) 11f else 10f
        var y = head
        rows.forEachIndexed { r, row ->
            val total = row.sumOf { it.weight.toDouble() }.toFloat()
            val unit = width / maxOf(total, max)
            val digits = !symbols && r == 0
            val u = if (digits) width / total else unit
            var x = (width - total * u) / 2
            val h = (if (digits) 42f else keyH) * d
            for (k in row) {
                k.rect.set(x, y, x + k.weight * u, y + h)
                x += k.weight * u
            }
            y += h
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

        text(c, "📋", 24 * d, head / 2, 18f, if (clipboard) accent else Color.WHITE)
        if (!clipboard) {
            val cell = (width - 48 * d) / 3
            hints.forEachIndexed { i, h ->
                c.save()
                c.clipRect(48 * d + i * cell, 0f, 48 * d + (i + 1) * cell, head)
                text(c, h, 48 * d + (i + .5f) * cell, head / 2, 16f, if (i == 1) accent else Color.WHITE)
                c.restore()
            }
        } else {
            text(c, "Очистить", width - 48 * d, head / 2, 14f, accent)
            val items = ime.clips()
            val h = (height - paddingBottom - head) / 4
            if (items.isEmpty()) text(c, "Буфер пуст", width / 2f, head + h, 16f, Color.GRAY)
            items.forEachIndexed { i, item ->
                paint.color = 0x22FFFFFF
                c.drawRoundRect(8 * d, head + i * h + 4 * d, width - 8 * d, head + (i + 1) * h - 4 * d, 13 * d, 13 * d, paint)
                val one = item.replace('\n', ' ')
                text(c, if (one.length > 34) one.take(34) + "…" else one, width / 2f, head + (i + .5f) * h, 15f, Color.WHITE)
            }
            return
        }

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
                val x = e.getX(i)
                val y = e.getY(i)
                if (y < head || clipboard) { panel(x, y); invalidate(); return true }
                val k = hit(x, y) ?: return true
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

    private fun panel(x: Float, y: Float) {
        if (y < head) {
            if (x < 48 * d) clipboard = !clipboard
            else if (clipboard) { if (x > width - 96 * d) ime.clearClips() }
            else hints.getOrNull(((x - 48 * d) / ((width - 48 * d) / 3)).toInt())?.let { ime.pick(it); later() }
        } else {
            val h = (height - paddingBottom - head) / 4
            ime.clips().getOrNull(((y - head) / h).toInt())?.let { ime.type(it); clipboard = false; later() }
        }
    }

    /** Как на iPhone: у границы букв выбираем ту, что продолжает слово */
    private fun hit(x: Float, y: Float): Key? {
        val all = rows.flatten()
        val k = all.firstOrNull { it.rect.contains(x, y) } ?: return null
        val dict = ime.dict(ru) ?: return k
        if (symbols || k.label.length != 1 || !k.label[0].isLetter()) return k
        val w = ime.word().lowercase()
        if (w.isEmpty()) return k
        val size = k.rect.width()
        if (abs(x - k.rect.centerX()) < size * 0.25f && abs(y - k.rect.centerY()) < k.rect.height() * 0.25f) return k
        return all.filter { it.label.length == 1 && it.label[0].isLetter() }.maxByOrNull {
            val dx = (x - it.rect.centerX()) / size
            val dy = (y - it.rect.centerY()) / k.rect.height()
            dict.chance(w + it.label) * 0.35f - (dx * dx + dy * dy) * 6f
        }
    }

    private fun down(t: Touch) {
        when (t.key.label) {
            "⌫" -> { ime.backspace(); later(); postDelayed(repeat, 400) }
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
            " " -> if (abs(t.dx) > 40 * d) language(if (t.dx < 0) 1f else -1f) else { ime.separator(" ", ru); later() }
            else -> {
                val out = if (t.long) t.key.alt!! else shown(t.key)
                if (out in listOf(",", ".", "?", "!")) ime.separator(out, ru) else ime.type(out)
                later()
                if (shift == 1) shift = 0
            }
        }
    }

    private fun language(from: Float) {
        ru = !ru
        symbols = false
        slide = from
        hints = emptyList()
        build()
    }
}
