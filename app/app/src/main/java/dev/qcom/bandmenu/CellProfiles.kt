package dev.qcom.bandmenu

import android.content.Context
import dev.qcom.bandmenu.network.Rat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Cells chosen together, with their roles, under a name. */
data class CellProfile(val name: String, val plan: CellPlan)

/** The saved profiles, in the order they were made. Names are unique, whatever their case. */
object CellProfiles {
    private const val TAG = "CellProfiles"
    const val MAX_NAME = 40
    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences("cell_profiles", Context.MODE_PRIVATE)

    private val _list = MutableStateFlow<List<CellProfile>>(emptyList())
    val list: StateFlow<List<CellProfile>> = _list

    fun load(c: Context) { _list.value = decode(prefs(c).getString("list", null)) }

    private fun store(c: Context, l: List<CellProfile>) {
        _list.value = l
        prefs(c).edit().putString("list", encode(l)).apply()
    }

    /** What is kept of a typed name: "" isn't one. */
    fun clean(name: String) = name.trim().replace(Regex("\\s+"), " ").take(MAX_NAME).trim()

    fun find(name: String) = _list.value.firstOrNull { it.name.equals(clean(name), ignoreCase = true) }

    /** Adds a profile, or puts [plan] into the one of that name. */
    fun save(c: Context, name: String, plan: CellPlan) {
        val new = CellProfile(clean(name), plan)
        if (new.name.isEmpty() || plan.isEmpty) return
        val old = find(name)
        store(c, if (old == null) _list.value + new else _list.value.map { if (it === old) new else it })
    }

    /** False if another profile has that name, or it is empty. */
    fun rename(c: Context, profile: CellProfile, name: String): Boolean {
        val new = clean(name)
        val taken = find(new)
        if (new.isEmpty() || (taken != null && taken != profile)) return false
        store(c, _list.value.map { if (it == profile) it.copy(name = new) else it })
        return true
    }

    fun remove(c: Context, profile: CellProfile) = store(c, _list.value - profile)

    fun encode(l: List<CellProfile>): String = JSONArray(l.map { p ->
        JSONObject().put("name", p.name).put("cells", JSONArray(p.plan.cells.map { c ->
            JSONObject().put("rat", c.rat.name).put("channel", c.channel).put("pci", c.pci).put("band", c.band).put("scs", c.scsKhz)
        }))
    }).toString()

    /** A profile that can't be read is left out, not the whole list. */
    fun decode(text: String?): List<CellProfile> {
        val all = runCatching { JSONArray(text ?: "[]") }.onFailure { AppLog.w(TAG, "unreadable: ${it.message}") }.getOrNull() ?: return emptyList()
        return (0 until all.length()).mapNotNull { i ->
            runCatching {
                val o = all.getJSONObject(i)
                val cells = o.getJSONArray("cells").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.map { c ->
                    fun int(k: String) = if (c.isNull(k)) null else c.getInt(k)
                    PlanCell(Rat.valueOf(c.getString("rat")), c.getLong("channel"), int("pci"), int("band"), int("scs"))
                }
                CellProfile(clean(o.getString("name")), CellPlan(cells.filter { it.rat == Rat.LTE }, cells.filter { it.rat == Rat.NR }))
                    .takeIf { it.name.isNotEmpty() && !it.plan.isEmpty }
            }.onFailure { AppLog.w(TAG, "profile $i left out: ${it.message}") }.getOrNull()
        }
    }
}
