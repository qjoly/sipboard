package dev.qjoly.sipboard

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/** One value of one source on a page; `span: "full"` takes the whole row, `"tile"` a small tile; `column` (from 1) pins it. */
@Serializable
data class Widget(val source: String, val key: String, val title: String? = null, val span: String? = null, val column: Int? = null)

/** The value that brings a page forward while it is on: `true`, a non-zero number, or "on". */
@Serializable
data class Focus(val source: String, val key: String)

@Serializable
data class Page(
    val id: String,
    val title: String,
    val columns: Int = 2,
    val widgets: List<Widget> = emptyList(),
    val focusWhen: Focus? = null,
)

/** Pages composed from several sources, set over HTTP (`/v1/pages`) and kept across restarts. */
object PanelPages {
    private var prefs: SharedPreferences? = null
    private val serializer = ListSerializer(Page.serializer())
    private val _pages = MutableStateFlow<List<Page>>(emptyList())
    val pages: StateFlow<List<Page>> = _pages

    @Synchronized
    fun init(ctx: Context) {
        if (prefs != null) return
        val p = ctx.applicationContext.getSharedPreferences("pages", Context.MODE_PRIVATE)
        prefs = p
        p.getString("pages", null)?.let { runCatching { PanelJson.decodeFromString(serializer, it) }.getOrNull() }?.let { _pages.value = it }
    }

    fun encode(): String = PanelJson.encodeToString(serializer, _pages.value)

    /** Replaces every page; returns an error message when the body is not a page list. */
    fun replace(body: String): String? {
        val pages = runCatching { PanelJson.decodeFromString(serializer, body) }.getOrElse { return "Expected a list of pages: ${it.message}" }
        if (pages.map { it.id }.toSet().size != pages.size) return "Page ids must be unique"
        _pages.value = pages
        prefs?.edit()?.putString("pages", encode())?.apply()
        return null
    }
}
