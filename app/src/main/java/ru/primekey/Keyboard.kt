package ru.primekey

import android.content.ClipboardManager
import android.content.Context
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.Translation
import org.json.JSONObject
import android.widget.OverScroller
import android.speech.*
import android.os.Bundle
import android.content.pm.PackageManager
import android.content.Intent
import android.Manifest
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
                val user = json("user_$l")
                user.keys().forEach { w.learn(it, user.getInt(it)) }
                Handler(Looper.getMainLooper()).post { words[l] = w }
            } catch (_: Exception) {}
        }.start()
    }
    override fun onDestroy() {
        clip.removePrimaryClipChangedListener(clipListener)
        speech?.destroy()
        translators.values.forEach { it.close() }
        super.onDestroy()
    }
    private fun saveClip() {
        val c = clip.primaryClip ?: return
        if (c.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true) return
        val t = c.getItemAt(0)?.text?.toString()?.take(2000) ?: return
        if (t.isBlank() || clips().firstOrNull() == t) return
        store(listOf(t to System.currentTimeMillis()) + entries().filter { it.first != t })
    }
    private fun entries(): List<Pair<String, Long>> {
        val a = JSONArray(prefs.getString("clips", "[]"))
        val week = System.currentTimeMillis() - 7 * 86_400_000L
        return List(a.length()) { a.optJSONObject(it) }.mapNotNull { o ->
            o?.let { it.getString("t") to it.getLong("at") }
        }.filter { it.second > week }
    }
    private fun store(l: List<Pair<String, Long>>) {
        val a = JSONArray()
        l.take(50).forEach { a.put(JSONObject().put("t", it.first).put("at", it.second)) }
        prefs.edit().putString("clips", a.toString()).apply()
    }
    fun clips() = entries().map { it.first }
    fun removeClip(i: Int) = store(entries().filterIndexed { n, _ -> n != i })
    fun clearClips() = store(emptyList())

    private fun json(k: String) = JSONObject(prefs.getString(k, "{}")!!)
    private fun before() = currentInputConnection?.getTextBeforeCursor(60, 0)?.toString() ?: ""
    private fun learn(word: String, ru: Boolean) {
        val w = word.lowercase()
        val d = dict(ru) ?: return
        if (w.length < 2 || !w.all { it.isLetter() }) return
        val l = if (ru) "ru" else "en"
        val user = json("user_$l")
        val n = user.optInt(w) + 1
        val edit = prefs.edit().putString("user_$l", user.put(w, n).toString())
        d.learn(w, n)
        val prev = before().trimEnd().dropLast(w.length).trimEnd().takeLastWhile { it.isLetter() }.lowercase()
        if (prev.isNotEmpty()) {
            val pairs = json("pairs")
            val next = pairs.optJSONObject(prev) ?: JSONObject()
            pairs.put(prev, next.put(w, next.optInt(w) + 1))
            edit.putString("pairs", pairs.toString())
        }
        edit.apply()
    }
    private fun nextWords(): List<String> {
        val t = before()
        if (secret || !t.endsWith(" ")) return emptyList()
        val next = json("pairs").optJSONObject(t.trimEnd().takeLastWhile { it.isLetter() }.lowercase()) ?: return emptyList()
        return next.keys().asSequence().sortedByDescending { next.getInt(it) }.take(3).toList()
    }

    private val translators = HashMap<String, Translator>()
    /** Офлайн-переводчик Google (ML Kit): модель скачивается один раз */
    fun translate(to: String, done: (String, String?) -> Unit) {
        val src = before500()
        if (src.isBlank()) return done(src, "")
        val t = translators.getOrPut(to) {
            Translation.getClient(TranslatorOptions.Builder().setSourceLanguage("ru").setTargetLanguage(to).build())
        }
        t.downloadModelIfNeeded().onSuccessTask { _ -> t.translate(src) }
            .addOnSuccessListener { if (src == before500()) done(src, it) }
            .addOnFailureListener { done(src, null) }
    }
    private fun before500() = currentInputConnection?.getTextBeforeCursor(500, 0)?.toString() ?: ""
    fun replace(src: String, out: String) {
        if (src != before500()) return
        currentInputConnection?.deleteSurroundingText(src.length, 0)
        type(out)
    }

    private var speech: SpeechRecognizer? = null
    fun listen(ru: Boolean, status: (String) -> Unit) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            startActivity(Intent(this, MainActivity::class.java).putExtra("mic", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { status("Голосовой ввод недоступен"); return }
        speech?.destroy()
        speech = SpeechRecognizer.createSpeechRecognizer(this).also { r ->
            r.setRecognitionListener(object : RecognitionListener {
                private fun first(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                override fun onPartialResults(b: Bundle?) { first(b)?.let { currentInputConnection?.setComposingText(it, 1) } }
                override fun onResults(b: Bundle?) {
                    first(b)?.let { type("$it ") }
                    status("")
                }
                override fun onError(error: Int) {
                    currentInputConnection?.finishComposingText()
                    status("Не расслышал")
                }
                override fun onReadyForSpeech(params: Bundle?) = status("🎤 Говорите…")
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (ru) "ru-RU" else "en-US")
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true))
        }
    }
    fun stopListening() { speech?.stopListening() }

    fun dict(ru: Boolean) = if (secret) null else words[if (ru) "ru" else "en"]
    fun word(): String = currentInputConnection?.getTextBeforeCursor(40, 0)?.toString()
        ?.takeLastWhile { it.isLetter() } ?: ""
    private fun cased(src: String, w: String) =
        if (src.firstOrNull()?.isUpperCase() == true) w.replaceFirstChar { it.uppercase() } else w
    fun suggestions(ru: Boolean): List<String> {
        val w = word()
        if (w.isEmpty()) return nextWords()
        return dict(ru)?.suggest(w.lowercase())?.map { cased(w, it) } ?: emptyList()
    }
    fun pick(s: String) {
        val w = word()
        currentInputConnection?.deleteSurroundingText(w.length, 0)
        type("$s ")
        learn(s, s.any { it in 'а'..'я' || it in 'А'..'Я' })
    }
    /** Пробел или знак: сначала исправляем слово */
    fun separator(s: String, ru: Boolean) {
        val w = word()
        val fix = if (w.isEmpty()) null else dict(ru)?.correction(w.lowercase())?.let { cased(w, it) }
        if (fix != null) {
            currentInputConnection?.deleteSurroundingText(w.length, 0)
            type(fix + s)
            undo = w + s to fix + s
        } else {
            type(s)
            learn(w, ru)
        }
    }
    fun backspace() {
        val u = undo
        undo = null
        if (u != null && currentInputConnection?.getTextBeforeCursor(u.second.length, 0)?.toString() == u.second) {
            currentInputConnection?.deleteSurroundingText(u.second.length, 0)
            currentInputConnection?.commitText(u.first, 1)
            val typed = u.first.takeWhile { it.isLetter() }
            val ru = typed.any { it in 'а'..'я' || it in 'А'..'Я' }
            repeat(2) { learn(typed, ru) }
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
        speech?.cancel()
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
    var px = x
    var py = 0f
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
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, k -> if (k != "checked" && k != "lang" && k != "clips" && k != "pairs" && !k.orEmpty().startsWith("user_")) reload() }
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
    private var mode = 0 // 0 клавиши, 1 буфер, 2 смайлы, 3 математика
    private var translating = false
    private var source = ""
    private var result = ""
    private val langs = listOf("en", "de", "fr", "es", "it", "tr", "uk", "zh")
    private val lang get() = langs[prefs.getInt("lang", 0)]
    private val math = ("+ − × ÷ = ≠ ≈ ± √ ∛ ² ³ ⁴ ⁿ ⁻ ¹ ₁ ₂ ₃ ₄ ₙ ½ ⅓ ¼ ¾ / ^ ( ) [ ] { } | < > ≤ ≥ ° ℃ ℉ % ‰ " +
        "π ∞ ∑ ∏ ∫ ∂ ∆ ∇ α β γ δ θ λ μ ρ σ φ ω Ω ∠ ⊥ ∥ △ ∼ ≅ → ⇒ ⇔ ↑ ↓ ∈ ∉ ⊂ ∪ ∩ ∅ ∀ ∃ ′ ″ · ⃗ sin cos tg ctg log ln lg lim").split(" ")
    private val grid get() = if (mode == 3) math else emoji
    private var status = ""
    private var off = 0f
    private var downX = 0f
    private var downY = 0f
    private var lastY = 0f
    private var dragged = false
    private var tracker: VelocityTracker? = null
    private val scroller = OverScroller(ime)
    private val emoji = ("😀 😃 😄 😁 😆 😅 🤣 😂 🙂 🙃 😉 😊 😇 🥰 😍 🤩 😘 😗 😚 😋 😛 😜 🤪 😝 🤑 🤗 🤭 🤫 🤔 🤐 🤨 😐 😑 😶 😏 😒 🙄 😬 😌 😔 " +
        "😪 🤤 😴 😷 🤒 🤕 🤢 🤮 🥵 🥶 🥴 😵 🤯 🤠 🥳 😎 🤓 🧐 😕 😟 🙁 😮 😯 😲 😳 🥺 😦 😨 😰 😥 😢 😭 😱 😖 😣 😞 😓 😩 😫 🥱 😤 😡 😠 🤬 " +
        "😈 💀 💩 🤡 👻 👽 🤖 😺 🙈 🙉 🙊 👍 👎 👌 ✌️ 🤞 🤟 🤘 🤙 👈 👉 👆 👇 ✋ 👋 💪 🙏 👏 🤝 👀 🔥 ✨ ⭐ 🎉 🎁 💯 ✅ ❌ ❗ ❓ 💤 " +
        "❤️ 🧡 💛 💚 💙 💜 🖤 🤍 💔 💕 💖 💘 🌹 🌸 🌞 🌙 ⚡ ❄️ 🍕 🍔 🍟 🍓 🍎 🍌 🎂 ☕ 🍺 🚗 ✈️ 🏠 📱 💻 🎮 🎧 ⚽ 🐶 🐱 🐻 🐼 🦊").split(" ")
    private val punct = ".,?!:;…—«»()\"-@#"
    private val refresh = Runnable {
        if (translating) {
            result = ""
            ime.translate(lang) { src, out ->
                source = src
                result = out ?: ""
                status = if (out == null) "Нет модели: нужен интернет один раз" else ""
                invalidate()
            }
        } else hints = ime.suggestions(ru)
        invalidate()
    }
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
        mode = 0
        status = ""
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

        text(c, "📋", 20 * d, head / 2, 18f, if (mode == 1) accent else Color.WHITE)
        text(c, "😊", 60 * d, head / 2, 18f, if (mode == 2) accent else Color.WHITE)
        text(c, "√x", 100 * d, head / 2, 17f, if (mode == 3) accent else Color.WHITE)
        text(c, "文A", 140 * d, head / 2, 15f, if (translating) accent else Color.WHITE)
        if (mode != 0) {
            text(c, "⌨", width * .6f, head / 2, 20f, accent)
            text(c, if (mode == 1) "Очистить" else "⌫", width - 48 * d, head / 2, 15f, accent)
            if (scroller.computeScrollOffset()) { off = scroller.currY.toFloat(); moving = true }
            c.save()
            c.clipRect(0f, head, width.toFloat(), height.toFloat() - paddingBottom)
            c.translate(0f, head - off)
            if (mode == 1) {
                val items = ime.clips()
                if (items.isEmpty()) text(c, "Буфер пуст", width / 2f, 60 * d, 16f, Color.GRAY)
                items.forEachIndexed { i, item ->
                    val y = i * 52 * d
                    paint.color = 0x22FFFFFF
                    c.drawRoundRect(8 * d, y + 3 * d, width - 8 * d, y + 49 * d, 14 * d, 14 * d, paint)
                    val one = item.replace('\n', ' ')
                    text(c, if (one.length > 32) one.take(32) + "…" else one, width / 2f - 16 * d, y + 26 * d, 15f, Color.WHITE)
                    text(c, "✕", width - 32 * d, y + 26 * d, 16f, accent)
                }
            } else grid.forEachIndexed { i, e ->
                text(c, e, (i % 8 + .5f) * width / 8, (i / 8 + .5f) * 48 * d, if (mode == 3) 21f else 26f, Color.WHITE)
            }
            c.restore()
            if (moving) postInvalidateOnAnimation()
            return
        }
        if (status.isNotEmpty()) text(c, status, (width + 160 * d) / 2, head / 2, 12f, accent)
        else if (translating) {
            text(c, "→" + lang.uppercase(), 182 * d, head / 2, 14f, accent)
            val max = ((width / d - 210) / 8).toInt().coerceAtLeast(6)
            val shown = if (result.length > max) result.take(max) + "…" else result
            text(c, shown.ifEmpty { "Пиши по-русски" }, (width + 205 * d) / 2, head / 2, 14f, Color.WHITE)
        } else {
            val cell = (width - 160 * d) / 3
            hints.forEachIndexed { i, h ->
                c.save()
                c.clipRect(160 * d + i * cell, 0f, 160 * d + (i + 1) * cell, head)
                text(c, h, 160 * d + (i + .5f) * cell, head / 2, 16f, if (i == 1) accent else Color.WHITE)
                c.restore()
            }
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
                text(c, "🎤", r.right - 16 * d, r.centerY(), 12f, Color.WHITE)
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
            if (k.label == "." && t.long) {
                val w = width / 8f
                val y = k.rect.top - 96 * d
                paint.color = 0xFF302A40.toInt()
                c.drawRoundRect(0f, y, width.toFloat(), y + 96 * d, 16 * d, 16 * d, paint)
                punct.forEachIndexed { i, ch ->
                    text(c, ch.toString(), (i % 8 + .5f) * w, y + (i / 8 + .5f) * 48 * d, 22f,
                        if (i == pickPunct(t)) accent else Color.WHITE)
                }
                continue
            }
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
                if (mode != 0 && y >= head) {
                    scroller.forceFinished(true)
                    downX = x; downY = y; lastY = y; dragged = false
                    tracker = VelocityTracker.obtain().also { it.addMovement(e) }
                    return true
                }
                if (y < head) { header(x); invalidate(); return true }
                val k = hit(x, y) ?: return true
                val t = Touch(k, e.getX(i))
                touches[id] = t
                if (prefs.getBoolean("vibro", true)) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                down(t)
            }
            MotionEvent.ACTION_MOVE -> if (tracker != null) {
                tracker?.addMovement(e)
                if (abs(e.y - downY) > 8 * d) dragged = true
                if (dragged) off = (off + lastY - e.y).coerceIn(0f, maxOff())
                lastY = e.y
            } else for (p in 0 until e.pointerCount) {
                val t = touches[e.getPointerId(p)] ?: continue
                t.dx = e.getX(p) - t.x
                t.px = e.getX(p)
                t.py = e.getY(p)
                if (t.key.label == " " && !t.long && abs(t.dx) > 20 * d) t.task?.let { removeCallbacks(it) }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val v = tracker
                if (v != null) {
                    if (dragged) {
                        v.computeCurrentVelocity(1000)
                        scroller.fling(0, off.toInt(), 0, -v.yVelocity.toInt(), 0, 0, 0, maxOff().toInt())
                    } else tap(downX, downY - head + off)
                    v.recycle()
                    tracker = null
                }
                touches.remove(id)?.let { finish(it) }
                removeCallbacks(repeat)
            }
            MotionEvent.ACTION_CANCEL -> { tracker?.recycle(); tracker = null; stop() }
        }
        invalidate()
        return true
    }

    private fun header(x: Float) {
        val icon = (x / (40 * d)).toInt()
        if (icon < 3 || (mode != 0 && x < width - 96 * d)) {
            stop()
            mode = if (icon < 3 && icon + 1 != mode) icon + 1 else 0
            off = 0f
            scroller.forceFinished(true)
            later()
        } else if (mode == 1) { ime.clearClips(); off = 0f }
        else if (mode != 0) ime.backspace()
        else if (icon == 3) {
            translating = !translating
            status = ""
            later()
        } else if (translating) {
            if (x < 205 * d) prefs.edit().putInt("lang", (prefs.getInt("lang", 0) + 1) % langs.size).apply()
            else if (result.isNotEmpty()) ime.replace(source, result)
            status = ""
            later()
        } else hints.getOrNull(((x - 160 * d) / ((width - 160 * d) / 3)).toInt())?.let { ime.pick(it); later() }
    }
    private fun maxOff(): Float {
        val all = if (mode == 1) ime.clips().size * 52 * d else (grid.size + 7) / 8 * 48 * d
        return maxOf(0f, all - (height - paddingBottom - head))
    }
    private fun tap(x: Float, y: Float) {
        if (mode != 1) grid.getOrNull((y / (48 * d)).toInt() * 8 + (x * 8 / width).toInt().coerceIn(0, 7))?.let { ime.type(it) }
        else {
            val i = (y / (52 * d)).toInt()
            val item = ime.clips().getOrNull(i) ?: return
            if (x > width - 60 * d) { ime.removeClip(i); off = off.coerceIn(0f, maxOff()) }
            else { ime.type(item); mode = 0; later() }
        }
    }
    private fun pickPunct(t: Touch): Int {
        val top = t.key.rect.top - 96 * d
        val row = if (t.py != 0f && t.py < top + 48 * d) 0 else 1
        return row * 8 + (t.px * 8 / width).toInt().coerceIn(0, 7)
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
            else -> if (t.key.alt != null || t.key.label == " ") {
                val task = Runnable {
                    t.long = true
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    if (t.key.label == " ") ime.listen(ru) { status = it; invalidate() }
                    invalidate()
                }
                t.task = task
                postDelayed(task, prefs.getInt("hold", 300).toLong() + if (t.key.label == " ") 200 else 0)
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
            " " -> if (t.long) ime.stopListening() else if (abs(t.dx) > 40 * d) language(if (t.dx < 0) 1f else -1f) else { ime.separator(" ", ru); later() }
            else -> {
                val out = if (!t.long) shown(t.key) else if (t.key.label == ".") punct[pickPunct(t)].toString() else t.key.alt!!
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
