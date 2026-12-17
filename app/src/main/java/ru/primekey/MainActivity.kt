package ru.primekey

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.*

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("s", Context.MODE_PRIVATE) }
    private val accent get() = COLORS[prefs.getInt("color", 0)]
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun shape(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

    private fun gradient(top: Int, bottom: Int) =
        GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(top, bottom)).apply { cornerRadius = 0f }

    private fun accentLine(radius: Int, alpha: Int) = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xFF241F33.toInt(), 0xFF1B1726.toInt())).apply {
        cornerRadius = dp(radius).toFloat()
        setStroke(dp(1), (accent and 0x00FFFFFF) or (alpha shl 24))
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        draw()
        if (intent.getBooleanExtra("mic", false)) mic()
        if (packageManager.canRequestPackageInstalls()) Updater.check(this, false)
    }

    private fun label(box: LinearLayout, s: String, size: Float, color: Int = Color.WHITE) =
        TextView(this).apply { text = s; textSize = size; setTextColor(color); setPadding(0, dp(6), 0, dp(6)); box.addView(this) }

    private fun card(root: LinearLayout, title: String) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = accentLine(22, 0x33)
        setPadding(dp(18), dp(14), dp(18), dp(16))
        label(this, title, 13f, accent)
        root.addView(this, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
    }

    private fun button(box: LinearLayout, s: String, action: () -> Unit) {
        val v = TextView(this).apply {
            text = s; textSize = 16f; setTextColor(Color.WHITE)
            background = shape(0x22FFFFFF, 14)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setOnClickListener { action() }
        }
        box.addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }

    private fun slider(box: LinearLayout, title: String, key: String, min: Int, max: Int, def: Int, unit: String) {
        val t = label(box, "", 16f)
        fun show(v: Int) { t.text = "$title: $v$unit" }
        val now = prefs.getInt(key, def)
        show(now)
        box.addView(SeekBar(this).apply {
            this.max = max - min
            progress = now - min
            progressTintList = ColorStateList.valueOf(accent)
            thumbTintList = ColorStateList.valueOf(accent)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) {
                    show(p + min)
                    if (user) prefs.edit().putInt(key, p + min).apply()
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        })
    }

    private fun mic() = requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 1)

    private fun draw() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(20), dp(16), dp(24)) }
        label(root, "AuraKey", 36f, accent)
        label(root, "умная клавиатура · ${BuildConfig.VERSION_NAME}", 13f, Color.GRAY)

        val test = card(root, "ПРОВЕРКА")
        test.addView(EditText(this).apply { hint = "Нажми и печатай"; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY) })

        val look = card(root, "ЦВЕТ")
        val line = LinearLayout(this)
        COLORS.forEachIndexed { i, color ->
            val dot = View(this).apply {
                background = shape(color, 22).apply { if (i == prefs.getInt("color", 0)) setStroke(dp(3), Color.WHITE) }
                setOnClickListener { prefs.edit().putInt("color", i).apply(); draw() }
            }
            line.addView(dot, LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(12) })
        }
        look.addView(line)

        val themes = card(root, "ТЕМА")
        listOf("Обычная", "Хакер", "Снег", "Лава", "Киберпанк").forEachIndexed { i, name ->
            val mark = if (i == prefs.getInt("theme", 0)) "●  " else "○  "
            button(themes, mark + name) { prefs.edit().putInt("theme", i).apply(); draw() }
        }

        val feel = card(root, "ОЩУЩЕНИЯ")
        slider(feel, "Плавность", "smooth", 0, 100, 60, "%")
        slider(feel, "Долгое нажатие", "hold", 150, 600, 300, " мс")
        feel.addView(Switch(this).apply {
            text = "Вибрация"; textSize = 16f; setTextColor(Color.WHITE)
            isChecked = prefs.getBoolean("vibro", true)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("vibro", on).apply() }
        })

        val size = card(root, "РАЗМЕР")
        slider(size, "Поднять снизу", "lift", 0, 140, 0, " dp")
        slider(size, "Высота клавиш", "height", 44, 68, 54, " dp")

        val setup = card(root, "НАСТРОЙКА")
        button(setup, "Включить клавиатуру") { startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) }
        button(setup, "Выбрать клавиатуру") { getSystemService(InputMethodManager::class.java).showInputMethodPicker() }
        button(setup, "Разрешить автообновление") {
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
        }
        button(setup, "Разрешить микрофон") { mic() }
        button(setup, "Проверить обновление") { Updater.check(this, true) }

        setContentView(ScrollView(this).apply {
            background = gradient(0xFF1A1526.toInt(), 0xFF0D0B12.toInt())
            fitsSystemWindows = true
            addView(root)
        })
    }
}
