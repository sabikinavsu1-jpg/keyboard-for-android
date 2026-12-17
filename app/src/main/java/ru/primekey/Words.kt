package ru.primekey

import android.content.Context
import kotlin.math.ln

/** Словарь: подсказки, автозамена с учётом соседних клавиш, вероятность следующей буквы */
class Words(c: Context, lang: String) {
    private val freq = HashMap<String, Int>(70000)
    private val prefix = HashMap<String, Int>(200000)
    private val byFirst = HashMap<Char, MutableList<String>>()
    private val near = HashMap<Char, String>()

    init {
        val abc = if (lang == "ru") 'а'..'я' else 'a'..'z'
        c.assets.open("$lang.txt").bufferedReader().useLines { lines ->
            lines.forEach { line ->
                val p = line.split(' ')
                val w = p[0]
                val n = p.getOrNull(1)?.toIntOrNull() ?: return@forEach
                if (w.all { it in abc || it == 'ё' }) {
                    freq[w] = n
                    for (i in 1..w.length) {
                        val s = w.substring(0, i)
                        prefix[s] = maxOf(prefix[s] ?: 0, n)
                    }
                }
            }
        }
        for (w in freq.keys) byFirst.getOrPut(w[0]) { mutableListOf() }.add(w)
        val rows = if (lang == "ru") listOf("йцукенгшщзх", "фывапролджэ", "ячсмитьбю")
                   else listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
        val pos = HashMap<Char, Pair<Float, Int>>()
        rows.forEachIndexed { r, row ->
            row.forEachIndexed { i, ch -> pos[ch] = Pair(i + (rows[0].length - row.length) / 2f, r) }
        }
        for ((a, p) in pos) near[a] = pos.filter { (b, q) ->
            a != b && kotlin.math.abs(p.first - q.first) <= 1.1f && kotlin.math.abs(p.second - q.second) <= 1
        }.keys.joinToString("")
    }

    fun known(w: String) = w in freq

    /** Слова пользователя: знакомые поднимаются выше, новые добавляются со второго раза */
    fun learn(w: String, n: Int) {
        if (w !in freq) {
            if (n < 2) return
            byFirst.getOrPut(w[0]) { mutableListOf() }.add(w)
        }
        freq[w] = (freq[w] ?: 0) + 300
        for (i in 1..w.length) {
            val s = w.substring(0, i)
            prefix[s] = maxOf(prefix[s] ?: 0, freq.getValue(w))
        }
    }

    /** Насколько вероятно такое начало слова */
    fun chance(s: String): Float = ln((prefix[s] ?: 0) + 1f)

    private fun cost(a: String, b: String): Float {
        val d = Array(a.length + 1) { FloatArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i.toFloat()
        for (j in 0..b.length) d[0][j] = j.toFloat()
        for (i in 1..a.length) for (j in 1..b.length) {
            val x = a[i - 1]
            val y = b[j - 1]
            val sub = when {
                x == y -> 0f
                (x == 'е' && y == 'ё') -> 0f
                near[x]?.contains(y) == true -> 0.45f
                else -> 1.2f
            }
            var v = minOf(d[i - 1][j - 1] + sub, d[i - 1][j] + 1f, d[i][j - 1] + 1f)
            if (i > 1 && j > 1 && x == b[j - 2] && a[i - 2] == y) v = minOf(v, d[i - 2][j - 2] + 0.7f)
            d[i][j] = v
        }
        return d[a.length][b.length]
    }

    /**
     * Кандидаты на исправление.
     * Умнее: исключаем само введённое слово, расширяем порог для коротких слов,
     * ранжируем по частоте с учётом «стоимости» правки и не отдаём явно плохие варианты.
     */
    private fun fixes(w: String): List<String> {
        if (w.length < 2) return emptyList()
        val firsts = ((near[w[0]] ?: "") + w[0] + w[1]).toSet()
        val limit = if (w.length < 5) 1.35f else 1.9f
        return firsts.asSequence()
            .flatMap { byFirst[it] ?: emptyList() }
            .filter { it != w && kotlin.math.abs(it.length - w.length) <= 1 }
            .mapNotNull { cand ->
                val k = cost(w, cand)
                if (k <= limit) cand to (ln(freq.getValue(cand) + 1f) - k * 6f) else null
            }
            .sortedByDescending { it.second }
            .take(3)
            .map { it.first }
            .toList()
    }

    fun correction(w: String): String? = if (known(w)) null else fixes(w).firstOrNull()

    /**
     * Подсказки над клавиатурой.
     * Умнее: неизвестное слово больше не показывается «подсказкой» само по себе —
     * вместо этого сразу видны реальные исправления и частые продолжения.
     */
    fun suggest(w: String): List<String> {
        if (w.isEmpty()) return emptyList()
        val completions = (byFirst[w[0]] ?: emptyList())
            .asSequence()
            .filter { it.length > w.length && it.startsWith(w) }
            .sortedByDescending { freq[it] ?: 0 }
            .take(5)
            .toList()
        val out = LinkedHashSet<String>()
        if (known(w)) out.add(w) else out.addAll(fixes(w))
        out.addAll(completions)
        return out.take(3).toList()
    }
}
