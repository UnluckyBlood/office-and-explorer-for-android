package com.wampi.office

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

data class RecentDoc(
    val uri: String,
    val name: String,
    val kind: DocKind,
    val time: Long
)

object RecentStore {
    private const val PREFS = "recent_docs_v1"
    private const val KEY = "items"
    private const val LIMIT = 12

    fun list(context: Context): List<RecentDoc> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "[]") ?: "[]"
        return try {
            val array = JSONArray(raw)
            val result = ArrayList<RecentDoc>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val kind = runCatching { DocKind.valueOf(obj.optString("kind")) }.getOrDefault(DocKind.UNKNOWN)
                result.add(
                    RecentDoc(
                        uri = obj.optString("uri"),
                        name = obj.optString("name"),
                        kind = kind,
                        time = obj.optLong("time")
                    )
                )
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun add(context: Context, uri: Uri, name: String, kind: DocKind) {
        val current = list(context).filterNot { it.uri == uri.toString() }.toMutableList()
        current.add(0, RecentDoc(uri.toString(), name, kind, System.currentTimeMillis()))
        save(context, current.take(LIMIT))
    }

    fun renameLast(context: Context, uri: Uri, name: String, kind: DocKind) {
        add(context, uri, name, kind)
    }

    fun remove(context: Context, uri: String) {
        save(context, list(context).filterNot { it.uri == uri })
    }

    fun clear(context: Context) {
        save(context, emptyList())
    }

    private fun save(context: Context, items: List<RecentDoc>) {
        val array = JSONArray()
        items.forEach { item ->
            array.put(JSONObject().apply {
                put("uri", item.uri)
                put("name", item.name)
                put("kind", item.kind.name)
                put("time", item.time)
            })
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, array.toString()).apply()
    }
}
