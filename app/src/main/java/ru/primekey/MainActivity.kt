package ru.primekey

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.*

class MainActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 120, 48, 48) }
        fun text(s: String) = box.addView(TextView(this).apply { text = s; textSize = 22f })
        fun button(s: String, f: () -> Unit) = Button(this).apply { text = s; setOnClickListener { f() }; box.addView(this) }
        text("AuraKey ${BuildConfig.VERSION_NAME}")
        button("1. Включить клавиатуру") { startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) }
        button("2. Выбрать клавиатуру") { getSystemService(InputMethodManager::class.java).showInputMethodPicker() }
        button("3. Разрешить автообновление") {
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
        }
        button("Проверить обновление") { Updater.check(this, true) }
        text("Цвет")
        val names = listOf("Лаванда", "Розовый", "Мята", "Небо", "Персик")
        names.forEachIndexed { i, n ->
            button(n) { getSharedPreferences("s", Context.MODE_PRIVATE).edit().putInt("color", i).apply() }.setTextColor(COLORS[i])
        }
        box.addView(EditText(this).apply { hint = "Проверить клавиатуру" })
        setContentView(ScrollView(this).apply { addView(box) })
        if (packageManager.canRequestPackageInstalls()) Updater.check(this, false)
    }
}
