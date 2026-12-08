package pl.iptv.tv.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.widget.Toast
import pl.iptv.tv.data.Prefs

/**
 * (po 7.46) Wejścia telewizora (HDMI, AV…): lista z `TvInputManager` i przełączenie przez kanał „passthrough” wejścia
 * (`TvContract.buildChannelUriForPassthroughInput` – obsługuje go aplikacja TV systemu). Bez wejść (box, telefon) albo bez
 * aplikacji TV – systemowa lista wejść ([SystemTools.INPUT_INTENTS]).
 */
object TvInputs {
    const val TITLE = "Wejście TV (HDMI)"
    const val NONE = "To urządzenie nie ma wejść TV – otwieram ustawienia wejść"
    const val NOTHING = "Brak wejść TV i ustawień wejść na tym urządzeniu"

    data class Input(val id: String, val label: String, val hdmi: Boolean)

    var inputsForTest: List<Input>? = null
    /** Ostatnio uruchomione (testy). */
    var lastOpened: String? = null

    fun list(c: Context): List<Input> {
        inputsForTest?.let { return it }
        return runCatching {
            val m = c.getSystemService(Context.TV_INPUT_SERVICE) as? android.media.tv.TvInputManager ?: return emptyList()
            m.tvInputList.filter { it.isPassthroughInput && !it.isHidden(c) }.map { i ->
                val label = runCatching { i.loadCustomLabel(c)?.toString() }.getOrNull().takeUnless { it.isNullOrBlank() }
                    ?: runCatching { i.loadLabel(c).toString() }.getOrDefault(i.id)
                Input(i.id, label, i.type == android.media.tv.TvInputInfo.TYPE_HDMI)
            }.sortedWith(compareBy({ !it.hdmi }, { it.label }))
        }.getOrDefault(emptyList())
    }

    fun intentFor(id: String): Intent =
        Intent(Intent.ACTION_VIEW, android.media.tv.TvContract.buildChannelUriForPassthroughInput(id)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun open(c: Context, input: Input): Boolean {
        val ok = runCatching { c.startActivity(intentFor(input.id)) }.isSuccess
        if (ok) { lastOpened = input.id; runCatching { Prefs.lastTvInput = input.id } }
        return ok
    }

    /** Następne wejście po ostatnio wybranym (w kółko); bez wejść – systemowa lista. */
    fun next(c: Context): Boolean {
        val l = list(c)
        if (l.isEmpty()) return systemList(c)
        val last = runCatching { Prefs.lastTvInput }.getOrDefault("")
        val i = l.indexOfFirst { it.id == last }
        val target = l[(i + 1).mod(l.size)]
        toast(c, target.label)
        return open(c, target) || systemList(c)
    }

    /** Systemowa lista wejść albo okno wyboru (gdy aplikacja może je pokazać). */
    fun choose(c: Context): Boolean {
        val l = list(c)
        val a = c as? Activity
        if (l.isEmpty() || a == null) return systemList(c)
        CardSheet.actions(a, TITLE, l.map { inp ->
            CardSheet.Action(inp.label, PlayerIcon.TVSET, description = if (inp.id == Prefs.lastTvInput) "Ostatnio wybrane" else "") { open(a, inp) }
        } + CardSheet.Action("Lista wejść systemu", PlayerIcon.SETTINGS) { systemList(a) })
        return true
    }

    fun systemList(c: Context): Boolean {
        for (act in SystemTools.INPUT_INTENTS) {
            val i = Intent(act).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { i.resolveActivity(c.packageManager) != null }.getOrDefault(false) && runCatching { c.startActivity(i) }.isSuccess) {
                lastOpened = act; return true
            }
        }
        toast(c, NOTHING)
        return false
    }

    private fun toast(c: Context, s: String) = runCatching { I18n.makeToast(c, s, Toast.LENGTH_SHORT).show() }
}
