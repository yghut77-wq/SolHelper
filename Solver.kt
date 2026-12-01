package com.solhelper

import org.json.JSONArray
import org.json.JSONObject

data class Card(val r: Int, val s: Char)
class Col(val hidden: Int, val up: List<Card>)

object Solver {
    private val RK = listOf("A", "2", "3", "4", "5", "6", "7", "8", "9", "10", "J", "Q", "K")
    private fun sym(s: Char) = when (s) { 'C' -> "♣"; 'S' -> "♠"; 'H' -> "♥"; else -> "♦" }
    private fun red(s: Char) = s == 'H' || s == 'D'
    private fun nm(c: Card) = RK[c.r - 1] + sym(c.s)

    private fun parse(x: String): Card? {
        val m = Regex("^(10|[A2-9JQK])([CSHD])$").find(x.trim().uppercase()) ?: return null
        return Card(RK.indexOf(m.groupValues[1]) + 1, m.groupValues[2][0])
    }

    private fun cards(a: JSONArray?): List<Card> {
        if (a == null) return emptyList()
        return (0 until a.length()).mapNotNull { parse(a.getString(it)) }
    }

    fun solve(j: JSONObject): String {
        val f = j.optJSONObject("foundations") ?: JSONObject()
        val found = "CSHD".associate { it to f.optInt(it.toString(), 0) }
        val waste = cards(j.optJSONArray("waste"))
        val stock = j.optBoolean("stock", true)
        val ta = j.getJSONArray("tableau")
        val tab = (0 until minOf(7, ta.length())).map {
            val o = ta.getJSONObject(it)
            Col(o.optInt("hidden", 0), cards(o.optJSONArray("up")))
        }

        fun fd(c: Card) = found[c.s] == c.r - 1
        fun can(c: Card, col: Col): Boolean {
            if (col.up.isEmpty()) return c.r == 13
            val t = col.up.last()
            return t.r == c.r + 1 && red(t.s) != red(c.s)
        }

        val out = mutableListOf<Pair<Int, String>>()
        val w = waste.lastOrNull()
        if (w != null) {
            if (fd(w)) out.add(40 to "انقل ${nm(w)} من الأوراق المسحوبة إلى الأساس")
            tab.forEachIndexed { j2, c ->
                if (can(w, c)) {
                    val sc = if (c.up.isEmpty()) 28 else 24
                    out.add(sc to "ضع ${nm(w)} من الأوراق المسحوبة على العمود ${j2 + 1}")
                }
            }
        }
        tab.forEachIndexed { i, col ->
            val n = col.up.size
            if (n > 0) {
                val top = col.up.last()
                if (fd(top)) {
                    val rev = n == 1 && col.hidden > 0
                    out.add((35 + (if (rev) 25 else 0)) to "انقل ${nm(top)} من العمود ${i + 1} إلى الأساس" + (if (rev) " (يكشف ورقة جديدة)" else ""))
                }
                col.up.forEachIndexed { k, c ->
                    val reveal = k == 0 && col.hidden > 0
                    val unlock = k > 0 && fd(col.up[k - 1])
                    tab.forEachIndexed { t, tc ->
                        if (t == i || !can(c, tc)) return@forEachIndexed
                        if (k == 0 && col.hidden == 0 && tc.up.isEmpty()) return@forEachIndexed
                        if (!reveal && !unlock) return@forEachIndexed
                        val sc = if (reveal) 50 + col.hidden * 3 else 30
                        val why = if (reveal) " (يكشف ورقة مخفية)" else " (يحرر ورقة للأساس)"
                        val more = if (n - k > 1) " وما فوقها" else ""
                        out.add(sc to "انقل ${nm(c)}$more من العمود ${i + 1} إلى العمود ${t + 1}$why")
                    }
                }
            }
        }
        out.sortByDescending { it.first }
        out.add((if (stock) 5 else 2) to (if (stock) "اسحب 3 أوراق من المخزون" else "أعد تدوير المخزون"))

        val sb = StringBuilder()
        sb.append("✅ ").append(out[0].second)
        out.drop(1).take(2).forEach { sb.append("\nبديل: ").append(it.second) }
        sb.append("\n\nقراءة: ")
        sb.append(tab.mapIndexed { i, c -> "${i + 1}:${c.hidden}■ " + c.up.joinToString(" ") { nm(it) } }.joinToString(" | "))
        return sb.toString()
    }
}
