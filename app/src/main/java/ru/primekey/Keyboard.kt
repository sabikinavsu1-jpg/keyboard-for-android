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
    private fun before() = tail(60)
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
    var lang = "en"
    var draft: StringBuilder? = null // набранное в окне перевода
    var onDraft: () -> Unit = {}
    private fun translate(src: String, done: (String) -> Unit) {
        val t = translators.getOrPut(lang) {
            Translation.getClient(TranslatorOptions.Builder().setSourceLanguage("ru").setTargetLanguage(lang).build())
        }
        t.downloadModelIfNeeded().onSuccessTask { _ -> t.translate(src) }.addOnSuccessListener { done(it) }
    }
    /** Перевод сразу пишется в поле приложения */
    fun push() {
        onDraft()
        val src = draft?.toString() ?: return
        if (src.isBlank()) { currentInputConnection?.setComposingText("", 1); return }
        translate(src) { if (draft?.toString() == src) currentInputConnection?.setComposingText(it, 1) }
    }
    fun closeTranslate() {
        currentInputConnection?.finishComposingText()
        draft = null
    }
    private fun erase(n: Int) {
        val t = draft
        if (t == null) currentInputConnection?.deleteSurroundingText(n, 0)
        else { t.setLength((t.length - n).coerceAtLeast(0)); push() }
    }
    private fun tail(n: Int) = draft?.toString()?.takeLast(n)
        ?: currentInputConnection?.getTextBeforeCursor(n, 0)?.toString() ?: ""

    private var speech: SpeechRecognizer? = null
    fun listen(ru: Boolean, heard: (String) -> Unit, level: (Float) -> Unit, end: (String) -> Unit) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            startActivity(Intent(this, MainActivity::class.java).putExtra("mic", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            end("")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { end("Голосовой ввод недоступен"); return }
        speech?.destroy()
        speech = SpeechRecognizer.createSpeechRecognizer(this).also { r ->
            r.setRecognitionListener(object : RecognitionListener {
                private fun first(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                override fun onPartialResults(b: Bundle?) { first(b)?.let { heard(it) } }
                override fun onResults(b: Bundle?) {
                    first(b)?.let { type("$it ") }
                    end("")
                }
                override fun onError(error: Int) {
                    end("Не расслышал")
                }
                override fun onReadyForSpeech(params: Bundle?) = heard("")
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) = level(rmsdB)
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
    fun cancelVoice() { speech?.cancel() }

    private var plain = false // пароли, почта, адреса: ничего не менять
    fun capsNeeded(): Boolean {
        if (plain) return false
        val t = tail(4)
        return t.isEmpty() || t.endsWith("\n") || (t.endsWith(" ") && t.trimEnd().lastOrNull()?.let { it in ".!?…" } == true)
    }
    /** Запятая перед союзом и точка или вопрос по двойному пробелу */
    private fun punctuate(s: String, w: String): Boolean {
        if (plain) return false
        val t = tail(200)
        if (s == " " && w.isEmpty() && t.length > 1 && t.endsWith(" ") && t[t.length - 2].isLetterOrDigit()) {
            val first = t.trimEnd().split('.', '!', '?', '\n').last().trim().substringBefore(' ').lowercase()
            val mark = if (first in listOf("где", "когда", "почему", "зачем", "как", "кто", "сколько", "куда", "разве")) "?" else "."
            erase(1)
            type("$mark ")
            undo = "  " to "$mark "
            return true
        }
        if (w.lowercase() in listOf("а", "но", "чтобы", "если", "потому", "хотя", "который", "которая", "которое", "которые")) {
            val before = t.dropLast(w.length)
            val prev = before.trimEnd().takeLastWhile { it.isLetter() }.lowercase()
            if (before.endsWith(" ") && prev.isNotEmpty() && prev !in listOf("и", "а", "но", "или", "не", "вот", "ну", "да", "только", "даже")) {
                erase(w.length + 1)
                type(", $w$s")
                undo = " $w$s" to ", $w$s"
                return true
            }
        }
        return false
    }

    fun dict(ru: Boolean) = if (secret) null else words[if (ru) "ru" else "en"]
    fun word(): String = tail(40).takeLastWhile { it.isLetter() }
    private fun cased(src: String, w: String) =
        if (src.firstOrNull()?.isUpperCase() == true) w.replaceFirstChar { it.uppercase() } else w
    fun suggestions(ru: Boolean): List<String> {
        val w = word()
        if (w.isEmpty()) return nextWords()
        return dict(ru)?.suggest(w.lowercase())?.map { cased(w, it) } ?: emptyList()
    }
    fun pick(s: String) {
        val w = word()
        erase(w.length)
        type("$s ")
        learn(s, s.any { it in 'а'..'я' || it in 'А'..'Я' })
    }
    /** Пробел или знак: сначала исправляем слово */
    fun separator(s: String, ru: Boolean) {
        val w = word()
        if (punctuate(s, w)) return
        val fix = if (w.isEmpty()) null else dict(ru)?.correction(w.lowercase())?.let { cased(w, it) }
        if (fix != null) {
            erase(w.length)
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
        if (u != null && tail(u.second.length) == u.second) {
            erase(u.second.length)
            type(u.first)
            val typed = u.first.takeWhile { it.isLetter() }
            val ru = typed.any { it in 'а'..'я' || it in 'А'..'Я' }
            if (typed.isNotEmpty()) repeat(2) { learn(typed, ru) }
        } else delete()
    }

    override fun onCreateInputView(): View = KeysView(this).also { keys = it }
    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        val cls = info.inputType and InputType.TYPE_MASK_CLASS
        val v = info.inputType and InputType.TYPE_MASK_VARIATION
        plain = cls != InputType.TYPE_CLASS_TEXT || v == InputType.TYPE_TEXT_VARIATION_URI ||
            v == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS || v == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS ||
            v == InputType.TYPE_TEXT_VARIATION_PASSWORD || v == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
            v == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        secret = cls == InputType.TYPE_CLASS_TEXT && (v == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            v == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD || v == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)
        undo = null
        draft = null
        saveClip()
        keys?.start(cls == InputType.TYPE_CLASS_NUMBER || cls == InputType.TYPE_CLASS_PHONE, !restarting)
    }
    override fun onFinishInputView(finishing: Boolean) {
        keys?.stop()
        speech?.cancel()
        Updater.auto(this)
    }
    fun type(s: String) {
        undo = null
        val t = draft
        if (t == null) currentInputConnection?.commitText(s, 1) else { t.append(s); push() }
    }
    fun delete() { if (draft == null) sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL) else erase(1) }
    fun enter() {
        val t = draft
        if (t != null && t.isNotBlank()) {
            translate(t.toString()) {
                currentInputConnection?.setComposingText(it, 1)
                currentInputConnection?.finishComposingText()
            }
            t.clear()
            onDraft()
        } else if (!sendDefaultEditorAction(true)) sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
    }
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
    private var voice = false
    private var theme = 0
    private var heard = ""
    private var level = 0f
    private var wave = 0f
    private val langs = listOf("en", "de", "fr", "es", "it", "tr", "uk", "zh")
    private fun allEmoji(): List<String> {
        val out = LinkedHashSet<String>(basic)
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            val ranges = listOf(0x1F600..0x1F64F, 0x1F910..0x1F9FF, 0x1F440..0x1F4FF, 0x1F300..0x1F43F,
                0x1F500..0x1F5FF, 0x1F680..0x1F6FF, 0x2300..0x2B55)
            for (range in ranges) for (cp in range) if (cp !in 0x1F3FB..0x1F3FF &&
                android.icu.lang.UCharacter.hasBinaryProperty(cp, android.icu.lang.UProperty.EMOJI_PRESENTATION))
                out.add(String(Character.toChars(cp)))
        }
        for (code in "RU KZ UA BY UZ KG TJ AM AZ GE US GB DE FR IT ES TR CN JP KR IN BR CA PL".split(" "))
            out.add(code.map { String(Character.toChars(0x1F1E6 + (it - 'A'))) }.joinToString(""))
        return out.filter { paint.hasGlyph(it) }
    }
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
    private val emoji by lazy { allEmoji() }
    private val basic = ("😀 😃 😄 😁 😆 😅 🤣 😂 🙂 🙃 😉 😊 😇 🥰 😍 🤩 😘 😗 😚 😋 😛 😜 🤪 😝 🤑 🤗 🤭 🤫 🤔 🤐 🤨 😐 😑 😶 😏 😒 🙄 😬 😌 😔 " +
        "😪 🤤 😴 😷 🤒 🤕 🤢 🤮 🥵 🥶 🥴 😵 🤯 🤠 🥳 😎 🤓 🧐 😕 😟 🙁 😮 😯 😲 😳 🥺 😦 😨 😰 😥 😢 😭 😱 😖 😣 😞 😓 😩 😫 🥱 😤 😡 😠 🤬 " +
        "😈 💀 💩 🤡 👻 👽 🤖 😺 🙈 🙉 🙊 👍 👎 👌 ✌️ 🤞 🤟 🤘 🤙 👈 👉 👆 👇 ✋ 👋 💪 🙏 👏 🤝 👀 🔥 ✨ ⭐ 🎉 🎁 💯 ✅ ❌ ❗ ❓ 💤 " +
        "❤️ 🧡 💛 💚 💙 💜 🖤 🤍 💔 💕 💖 💘 🌹 🌸 🌞 🌙 ⚡ ❄️ 🍕 🍔 🍟 🍓 🍎 🍌 🎂 ☕ 🍺 🚗 ✈️ 🏠 📱 💻 🎮 🎧 ⚽ 🐶 🐱 🐻 🐼 🦊").split(" ")
    private val punct = "&%+\"-:'@;/()#!,?"
    private var autoShift = false
    private val refresh = Runnable {
        hints = ime.suggestions(ru)
        if (ime.capsNeeded() && shift == 0) { shift = 1; autoShift = true }
        else if (!ime.capsNeeded() && autoShift && shift == 1) { shift = 0; autoShift = false }
        invalidate()
    }
    private fun later() { removeCallbacks(refresh); postDelayed(refresh, 60) }
    private val bar get() = if (translating) 56 * d else 0f
    private val head get() = bar + 40 * d
    private val mid get() = bar + 20 * d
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
        voice = false
        translating = false
        ime.lang = langs[prefs.getInt("lang", 0)]
        ime.onDraft = { later(); invalidate() }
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
        theme = prefs.getInt("theme", 0)
        accent = if (theme == 0) COLORS[prefs.getInt("color", 0)]
            else intArrayOf(0xFF39FF6A.toInt(), 0xFFBFE6FF.toInt(), 0xFFFF6A1F.toInt(), 0xFF00F0FF.toInt())[theme - 1]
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

        drawScene(c)
        if (translating) {
            paint.color = 0xFF2A2B31.toInt()
            c.drawRoundRect(6 * d, 5 * d, width - 6 * d, bar - 3 * d, 14 * d, 14 * d, paint)
            text(c, "RU → " + ime.lang.uppercase(), 48 * d, bar / 2, 13f, accent)
            val typed = ime.draft?.toString().orEmpty()
            val max = ((width / d - 140) / 8.5f).toInt().coerceAtLeast(6)
            text(c, if (typed.isEmpty()) "Введите текст" else typed.takeLast(max) + "|", width / 2f + 20 * d, bar / 2, 15f,
                if (typed.isEmpty()) Color.GRAY else Color.WHITE)
            text(c, "✕", width - 26 * d, bar / 2, 16f, Color.GRAY)
        }
        icon(c, 0, 20 * d, mid, if (mode == 1) accent else Color.LTGRAY)
        icon(c, 1, 60 * d, mid, if (mode == 2) accent else Color.LTGRAY)
        text(c, "√x", 100 * d, mid, 17f, if (mode == 3) accent else Color.WHITE)
        text(c, "文A", 140 * d, mid, 15f, if (translating) accent else Color.WHITE)
        if (mode != 0) {
            text(c, "⌨", width * .6f, mid, 20f, accent)
            text(c, if (mode == 1) "Очистить" else "⌫", width - 48 * d, mid, 15f, accent)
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
                if ((i / 8 + 1) * 48 * d >= off && i / 8 * 48 * d <= off + height) text(c, e, (i % 8 + .5f) * width / 8, (i / 8 + .5f) * 48 * d, if (mode == 3) 21f else 26f, Color.WHITE)
            }
            c.restore()
            if (moving) postInvalidateOnAnimation()
            return
        }
        if (status.isNotEmpty()) text(c, status, (width + 160 * d) / 2, mid, 12f, accent)
        else {
            val cell = (width - 160 * d) / 3
            hints.forEachIndexed { i, h ->
                c.save()
                c.clipRect(160 * d + i * cell, 0f, 160 * d + (i + 1) * cell, head)
                text(c, h, 160 * d + (i + .5f) * cell, mid, 16f, if (i == 1) accent else Color.WHITE)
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

            val r = RectF(k.rect).apply { inset(3 * d + k.glow * d, 5 * d + k.glow * d) }
            val strong = k.label == "↵" || (k.label == "⇧" && shift > 0)
            val special = k.label in listOf("⇧", "⌫", "?123", "АБВ", "🌐", ",", ".")
            val base = if (strong) accent else if (special) 0xFF282A31.toInt() else 0xFF3B3D46.toInt()
            val round = (if (theme == 1 || theme == 4) 4 else if (theme == 2) 14 else 9) * d
            if (theme == 0) {
                paint.color = 0xFF0B0C0E.toInt()
                c.drawRoundRect(r.left, r.top + 2 * d, r.right, r.bottom + 2 * d, round, round, paint)
            }
            // в темах клавиши полупрозрачные, чтобы было видно анимацию
            val fill = if (theme == 0 || strong) base else tint(if (theme == 3) 0xFF3A1208.toInt() else 0xFF101820.toInt(), 185)
            paint.color = blend(fill, accent, k.glow * 0.75f)
            c.drawRoundRect(r, round, round, paint)
            if (theme != 0) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = (1.2f + k.glow * 2) * d
                paint.color = tint(if (theme == 4 && special) 0xFFFF2BD6.toInt() else accent, 110 + (145 * k.glow).toInt())
                c.drawRoundRect(r, round, round, paint)
                paint.style = Paint.Style.FILL
            }

            val ink = if (strong) 0xFF121019.toInt() else if (theme == 1) accent else Color.WHITE
            if (k.label == " ") {
                c.save()
                c.clipRect(r)
                text(c, if (ru) "Русский" else "English", r.centerX() + (t?.dx ?: 0f) * 0.5f, r.centerY(), 13f, Color.GRAY)
                icon(c, 2, r.right - 18 * d, r.centerY(), Color.GRAY)
                c.restore()
            } else if (k.label == "🌐") icon(c, 3, r.centerX(), r.centerY(), ink)
            else {
                val label = if (k.label == "⇧" && shift == 2) "⇪" else shown(k)
                text(c, label, r.centerX(), r.centerY() + d, if (k.label.length > 1) 15f else 23f, ink)
                if (k.alt != null) text(c, k.alt, r.right - 7 * d, r.top + 9 * d, 9f, tint(ink, 110))
            }
        }
        for (t in held) {
            val k = t.key
            if (k.label == "." && t.long) {
                val w = 36 * d
                val left = punctLeft(k)
                val y = k.rect.top - 96 * d
                paint.color = 0xFF303034.toInt()
                c.drawRoundRect(left - 6 * d, y - 6 * d, left + 8 * w + 6 * d, y + 102 * d, 10 * d, 10 * d, paint)
                val sel = pickPunct(t)
                paint.color = 0xFF4A4A50.toInt()
                val sx = left + (sel % 8) * w
                val sy = y + (sel / 8) * 48 * d
                c.drawRoundRect(sx + d, sy + d, sx + w - d, sy + 47 * d, 7 * d, 7 * d, paint)
                punct.forEachIndexed { i, ch ->
                    text(c, ch.toString(), left + (i % 8 + .5f) * w, y + (i / 8 + .5f) * 48 * d, 23f, Color.WHITE)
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
        wave += ((if (voice) 1f else 0f) - wave) * ease
        if (voice || wave > 0.02f) { drawVoice(c); moving = true }
        if (moving) postInvalidateOnAnimation() else if (theme != 0 && isShown) postInvalidateDelayed(33)
    }

    private fun drawScene(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val time = (android.os.SystemClock.uptimeMillis() % 3_600_000L) / 1000f
        fun part(v: Float) = v - kotlin.math.floor(v)
        val colors = when (theme) {
            1 -> 0xFF000000.toInt() to 0xFF031A0A.toInt()
            2 -> 0xFF0A1424.toInt() to 0xFF27405F.toInt()
            3 -> 0xFF120302.toInt() to 0xFF7A1A00.toInt()
            4 -> 0xFF0B0320.toInt() to 0xFF2B0845.toInt()
            else -> 0xFF17181C.toInt() to 0xFF17181C.toInt()
        }
        paint.shader = LinearGradient(0f, 0f, 0f, h, colors.first, colors.second, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, h, paint)
        paint.shader = null
        when (theme) {
            1 -> for (col in 0 until 22) {
                val head = part(col * 0.618f + time * (0.12f + part(col * 0.37f) * 0.25f)) * (h + 140 * d)
                for (i in 0 until 9) {
                    val ch = "01ABCDEF#$%<>"[(col * 7 + i * 3 + (time * 6).toInt()) % 13].toString()
                    text(c, ch, (col + .5f) * w / 22, head - i * 15 * d, 12f, tint(accent, 200 - i * 22))
                }
            }
            2 -> for (i in 0 until 80) {
                val size = 1f + part(i * 0.731f) * 2.5f
                val x = part(i * 0.618f) * w + kotlin.math.sin(time + i) * 10 * d
                paint.color = tint(Color.WHITE, 70 + (size * 45).toInt())
                c.drawCircle(x, part(i * 0.414f + time * size * 0.04f) * h, size * d, paint)
            }
            3 -> {
                // пузыри лавы и летящие искры
                for (i in 0 until 7) {
                    paint.color = tint(0xFFFF4500.toInt(), 45)
                    val x = part(i * 0.618f) * w + kotlin.math.sin(time * 0.7f + i) * 30 * d
                    c.drawCircle(x, h + kotlin.math.sin(time * 0.9f + i * 2) * 30 * d, (35 + i * 7) * d, paint)
                }
                for (i in 0 until 45) {
                    val life = part(i * 0.414f + time * (0.1f + part(i * 0.73f) * 0.2f))
                    paint.color = tint(if (i % 3 == 0) 0xFFFFD23F.toInt() else accent, (255 * (1 - life)).toInt())
                    c.drawCircle(part(i * 0.618f) * w + kotlin.math.sin(time * 2 + i) * 8 * d, h * (1 - life), (1.5f + i % 3) * d, paint)
                }
            }
            4 -> {
                // неоновая сетка, бегущая на зрителя, и луч сканера
                paint.strokeWidth = 1.2f * d
                val horizon = h * 0.3f
                paint.color = tint(0xFFFF2BD6.toInt(), 110)
                for (i in 0 until 10) {
                    val p = part(i / 10f + time * 0.15f)
                    val y = horizon + p * p * (h - horizon)
                    c.drawLine(0f, y, w, y, paint)
                }
                for (i in -7..7) c.drawLine(w / 2 + i * w / 30, horizon, w / 2 + i * w / 5, h, paint)
                paint.color = tint(accent, 60)
                val scan = part(time * 0.3f) * h
                c.drawRect(0f, scan, w, scan + 3 * d, paint)
            }
        }
    }

    /** Свои значки вместо эмодзи: 0 буфер, 1 смайл, 2 микрофон, 3 глобус */
    private fun icon(c: Canvas, kind: Int, x: Float, y: Float, color: Int, k: Float = 1f) {
        val u = d * k
        paint.color = color
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.7f * u
        paint.strokeCap = Paint.Cap.ROUND
        when (kind) {
            0 -> {
                c.drawRoundRect(x - 7 * u, y - 7 * u, x + 7 * u, y + 9 * u, 3 * u, 3 * u, paint)
                c.drawRoundRect(x - 3 * u, y - 9 * u, x + 3 * u, y - 5 * u, u, u, paint)
                c.drawLine(x - 3 * u, y + u, x + 3 * u, y + u, paint)
            }
            1 -> {
                c.drawCircle(x, y, 9 * u, paint)
                c.drawPoint(x - 3 * u, y - 2 * u, paint)
                c.drawPoint(x + 3 * u, y - 2 * u, paint)
                c.drawArc(x - 5 * u, y - 4 * u, x + 5 * u, y + 5 * u, 35f, 110f, false, paint)
            }
            2 -> {
                c.drawRoundRect(x - 3 * u, y - 9 * u, x + 3 * u, y + 2 * u, 3 * u, 3 * u, paint)
                c.drawArc(x - 6 * u, y - 6 * u, x + 6 * u, y + 5 * u, 0f, 180f, false, paint)
                c.drawLine(x, y + 5 * u, x, y + 8 * u, paint)
            }
            else -> {
                c.drawCircle(x, y, 9 * u, paint)
                c.drawOval(x - 4 * u, y - 9 * u, x + 4 * u, y + 9 * u, paint)
                c.drawLine(x - 9 * u, y, x + 9 * u, y, paint)
            }
        }
        paint.style = Paint.Style.FILL
    }

    private fun drawVoice(c: Canvas) {
        val w = width.toFloat()
        val top = height * (1f - wave)
        paint.color = 0xF5141519.toInt()
        c.drawRoundRect(0f, top, w, top + height, 24 * d, 24 * d, paint)
        val cy = top + height * 0.45f
        val time = System.nanoTime() / 1.6e8
        val loud = (level / 10f).coerceIn(0.08f, 1f)
        paint.color = accent
        for (i in -16..16) {
            val x = w / 2 + i * w / 36 * wave
            val h = (4 + 46 * loud * (1 - abs(i) / 18f) * abs(kotlin.math.sin(time + i * 0.7)).toFloat()) * d
            c.drawRoundRect(x - 2.5f * d, cy - h, x + 2.5f * d, cy + h, 3 * d, 3 * d, paint)
        }
        c.drawCircle(w / 2, cy, (30 + 8 * loud) * d, paint)
        icon(c, 2, w / 2, cy, 0xFF141519.toInt(), 2f)
        text(c, "Говорите", w / 2, top + 30 * d, 18f, Color.WHITE)
        text(c, heard.takeLast(36), w / 2, cy + 76 * d, 16f, Color.LTGRAY)
        text(c, "Отпустите пробел, чтобы вставить", w / 2, top + height - paddingBottom - 22 * d, 12f, Color.GRAY)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val i = e.actionIndex
        val id = e.getPointerId(i)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                touches.values.toList().forEach { finish(it) }
                val x = e.getX(i)
                val y = e.getY(i)
                if (voice) { ime.cancelVoice(); voice = false; invalidate(); return true }
                if (y < bar) {
                    if (x > width - 52 * d) toggleTranslate()
                    else if (x < 100 * d) {
                        val n = (prefs.getInt("lang", 0) + 1) % langs.size
                        prefs.edit().putInt("lang", n).apply()
                        ime.lang = langs[n]
                        ime.push()
                    }
                    invalidate()
                    return true
                }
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
        else if (icon == 3) toggleTranslate()
        else hints.getOrNull(((x - 160 * d) / ((width - 160 * d) / 3)).toInt())?.let { ime.pick(it); later() }
    }
    private fun toggleTranslate() {
        translating = !translating
        if (translating) ime.draft = StringBuilder() else ime.closeTranslate()
        status = ""
        requestLayout()
        layoutKeys()
        later()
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
    private fun punctLeft(k: Key) = (k.rect.centerX() - 234 * d).coerceIn(6 * d, maxOf(6 * d, width - 294 * d))
    /** Сразу выбрана запятая; палец вверх даёт верхний ряд, в стороны двигает выбор */
    private fun pickPunct(t: Touch): Int {
        val row = if (t.py != 0f && t.py < t.key.rect.top - 12 * d) 0 else 1
        val col = (6 + Math.round(t.dx / (28 * d))).coerceIn(0, 7)
        return row * 8 + col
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
                    if (t.key.label == " ") {
                        voice = true
                        heard = ""
                        status = ""
                        ime.listen(ru, { heard = it }, { level = it }) { error ->
                            voice = false
                            status = error
                            invalidate()
                        }
                    }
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
