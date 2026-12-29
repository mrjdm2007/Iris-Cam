package com.example.videocam

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** Which camera ID each built-in lens uses, plus the lenses the user added by hand. */
object LensStore {
    data class Lens(val name: String, val id: String)

    const val DEF_MAIN = "0"
    const val DEF_WIDE = "2"
    const val DEF_TELE = "3"
    const val DEF_ALL = "5"

    @Volatile var main = DEF_MAIN
        private set
    @Volatile var wide = DEF_WIDE
        private set
    @Volatile var tele = DEF_TELE
        private set
    @Volatile var all = DEF_ALL
        private set
    @Volatile var custom: List<Lens> = emptyList()
        private set

    private var prefs: SharedPreferences? = null

    @Synchronized
    fun load(c: Context) {
        if (prefs != null) return
        val p = c.applicationContext.getSharedPreferences("iris_lenses", Context.MODE_PRIVATE)
        prefs = p
        main = p.getString("main", DEF_MAIN) ?: DEF_MAIN
        wide = p.getString("wide", DEF_WIDE) ?: DEF_WIDE
        tele = p.getString("tele", DEF_TELE) ?: DEF_TELE
        all = p.getString("all", DEF_ALL) ?: DEF_ALL
        custom = runCatching {
            val a = JSONArray(p.getString("custom", "[]"))
            (0 until a.length()).map { a.getJSONObject(it).let { o -> Lens(o.getString("name"), o.getString("id")) } }
        }.getOrDefault(emptyList())
    }

    fun allIds(): List<String> = listOf(main, wide, tele, all) + custom.map { it.id }

    fun customName(id: String): String? = custom.firstOrNull { it.id == id }?.name

    fun setBuiltIn(slot: Int, id: String) {
        when (slot) {
            0 -> main = id
            1 -> wide = id
            2 -> tele = id
            else -> all = id
        }
        save()
    }

    fun setCustom(list: List<Lens>) {
        custom = list
        save()
    }

    /** Built-in IDs go back to their defaults. Added lenses stay, except any that now clash with a default. */
    fun resetIds() {
        main = DEF_MAIN; wide = DEF_WIDE; tele = DEF_TELE; all = DEF_ALL
        custom = custom.filterNot { it.id in listOf(main, wide, tele, all) }
        save()
    }

    private fun save() {
        val a = JSONArray()
        custom.forEach { a.put(JSONObject().put("name", it.name).put("id", it.id)) }
        prefs?.edit()?.putString("main", main)?.putString("wide", wide)?.putString("tele", tele)
            ?.putString("all", all)?.putString("custom", a.toString())?.apply()
    }
}
