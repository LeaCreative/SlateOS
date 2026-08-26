package slate.app.apps

import org.json.JSONArray
import org.json.JSONObject
import slate.app.apps.NavChrome.pageBars
import slate.app.apps.NavChrome.sectionBars
import slate.app.link.LinkLog
import slate.app.settings.WatchUiTheme
import slate.dsl.displayList
import slate.generated.SdpWire
import slate.host.AppManifest
import slate.host.HostInbound
import slate.host.HostOutbound
import slate.host.KotlinSlateApp
import slate.host.PriorityClass
import slate.host.RefreshPolicy
import slate.wire.Align
import slate.wire.Style
import slate.wire.pal
import slate.wire.rgb

/**
 * Notifications sub-app — outline rows matching the watch's local shade.
 *
 * Windowed paging (4 rows), not SCROLL_REGION: content Y is a u8, so a long
 * scroll list wraps and redraws overlapping buttons (same class as the old
 * settings-row overlap). Launcher already uses this pattern.
 */
class NotificationsApp : KotlinSlateApp() {
    override val manifest = AppManifest(
        id = ID,
        name = "Notifications",
        version = "1.1.0",
        minProtocolVersion = 1,
        defaultPriority = PriorityClass.NORMAL,
        refresh = RefreshPolicy.OnChange,
    )

    private var items: List<Row> = emptyList()
    private var detailKey: String? = null
    private var windowStart: Int = 0

    data class Row(
        val key: String,
        val title: String,
        val text: String,
        val monogram: Char,
        val actions: List<Pair<String, String>>,
    )

    override fun onFocus(out: MutableList<HostOutbound>) {
        windowStart = 0
        detailKey = null
        LinkLog.i("Notifications: onFocus — ${items.size} item(s)")
        out.push(buildScreen())
    }

    override fun onRender(out: MutableList<HostOutbound>) {
        out.push(buildScreen())
    }

    override fun onSystemEvent(msg: HostInbound.SystemEvent, out: MutableList<HostOutbound>) {
        if (msg.source != SOURCE) return
        parseSnapshot(msg.jsonPayload)
        if (isFocused) {
            out.push(buildScreen())
        } else {
            out.invalidate()
        }
    }

    override fun onInput(msg: HostInbound.Input, out: MutableList<HostOutbound>): Boolean {
        when (msg.op) {
            SdpWire.InputOp.BACK -> {
                if (detailKey != null) {
                    detailKey = null
                    out.push(buildScreen())
                    return true
                }
                out += HostOutbound.RelinquishFocus
                return true
            }
            SdpWire.InputOp.SWIPE -> {
                if (detailKey != null) return false
                when (msg.dir) {
                    SdpWire.SwipeDir.RIGHT -> {
                        out += HostOutbound.RelinquishFocus
                        return true
                    }
                    SdpWire.SwipeDir.UP -> return pageDown(out)
                    SdpWire.SwipeDir.DOWN -> return pageUp(out)
                    else -> Unit
                }
            }
            SdpWire.InputOp.TAP -> {
                val id = msg.elemId
                if (detailKey == null) {
                    val idx = id - ID_ROW0
                    if (idx !in 0 until VISIBLE) return false
                    val absolute = windowStart + idx
                    if (absolute !in items.indices) return false
                    detailKey = items[absolute].key
                    out.push(buildScreen())
                    return true
                }
                when (id) {
                    ID_DISMISS -> {
                        emitAction(out, detailKey!!, "dismiss")
                        detailKey = null
                        out.push(buildScreen())
                        return true
                    }
                    ID_SNOOZE -> {
                        emitAction(out, detailKey!!, "snooze")
                        detailKey = null
                        out.push(buildScreen())
                        return true
                    }
                    in ID_ACTION0 until ID_ACTION0 + 8 -> {
                        val row = items.find { it.key == detailKey } ?: return true
                        val ai = id - ID_ACTION0
                        val act = row.actions.getOrNull(ai) ?: return true
                        emitAction(out, row.key, act.first)
                        return true
                    }
                }
            }
        }
        return false
    }

    private fun pageUp(out: MutableList<HostOutbound>): Boolean {
        if (windowStart <= 0) return true
        windowStart = (windowStart - VISIBLE).coerceAtLeast(0)
        out.push(buildScreen())
        return true
    }

    private fun pageDown(out: MutableList<HostOutbound>): Boolean {
        if (windowStart + VISIBLE >= items.size) return true
        windowStart =
            (windowStart + VISIBLE).coerceAtMost(
                (items.size - VISIBLE).coerceAtLeast(0),
            )
        out.push(buildScreen())
        return true
    }

    private fun emitAction(out: MutableList<HostOutbound>, key: String, actionId: String) {
        out += HostOutbound.AdapterCommand(
            adapter = "notifications",
            command = "action",
            payloadJson = JSONObject().put("key", key).put("actionId", actionId).toString(),
        )
        if (actionId == "dismiss" || actionId == "snooze") {
            items = items.filterNot { it.key == key }
            if (windowStart >= items.size && windowStart > 0) {
                windowStart = (windowStart - VISIBLE).coerceAtLeast(0)
            }
        }
    }

    private fun parseSnapshot(json: String) {
        try {
            val root = JSONObject(json)
            val arr = root.optJSONArray("items") ?: JSONArray()
            val next = ArrayList<Row>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val acts = ArrayList<Pair<String, String>>()
                val aa = o.optJSONArray("actions") ?: JSONArray()
                for (j in 0 until aa.length()) {
                    val a = aa.getJSONObject(j)
                    acts += a.getString("id") to a.getString("title")
                }
                next += Row(
                    key = o.getString("key"),
                    title = o.optString("title"),
                    text = o.optString("text"),
                    monogram = o.optString("monogram", "?").firstOrNull() ?: '?',
                    actions = acts,
                )
            }
            items = next
            if (detailKey != null && items.none { it.key == detailKey }) {
                detailKey = null
            }
            if (windowStart >= items.size && items.isNotEmpty()) {
                windowStart = ((items.size - 1) / VISIBLE) * VISIBLE
            } else if (items.isEmpty()) {
                windowStart = 0
            }
        } catch (_: Throwable) {
            // keep previous
        }
    }

    private fun buildScreen(): ByteArray {
        val detail = detailKey?.let { k -> items.find { it.key == k } }
        return if (detail != null) buildDetail(detail) else buildList()
    }

    private fun buildList(): ByteArray = displayList {
        val chrome = WatchUiTheme.uiChrome
        palette(0, rgb(0x0000))
        palette(1, rgb(chrome))
        clear(pal(0))
        sectionBars(NavChrome.Section.Face)
        textScaled(
            font = 1, x = 120, y = 10, align = Align.CENTER,
            color = pal(1), scale = 2, text = "Notifications",
        )
        if (items.isEmpty()) {
            textScaled(
                font = 1, x = 120, y = 110, align = Align.CENTER,
                color = pal(1), scale = 2, text = "None",
            )
        } else {
            val pageCount = (items.size + VISIBLE - 1) / VISIBLE
            val pageIndex = windowStart / VISIBLE
            pageBars(pageCount, pageIndex)
            val end = minOf(windowStart + VISIBLE, items.size)
            for (i in windowStart until end) {
                val top = LIST_TOP + (i - windowStart) * ROW_PITCH
                val row = items[i]
                element(
                    id = ID_ROW0 + (i - windowStart),
                    x = ROW_X, y = top, w = ROW_W, h = ROW_H,
                    flags = SdpWire.ElemFlags.EMIT_TOUCH,
                ) {
                    rectRound(ROW_X, top, ROW_W, ROW_H, 8, pal(1), Style.STROKE)
                    textScaled(
                        font = 1, x = 16, y = top + TEXT_Y, align = Align.LEFT,
                        color = pal(1), scale = 2,
                        text = LauncherApp.fitLabel(row.title.ifBlank { row.monogram.toString() }, 16),
                    )
                }
            }
        }
        commit()
    }

    private fun buildDetail(row: Row): ByteArray = displayList {
        val chrome = WatchUiTheme.uiChrome
        palette(0, rgb(0x0000))
        palette(1, rgb(chrome))
        clear(pal(0))
        textScaled(
            font = 1, x = 16, y = 12, align = Align.LEFT,
            color = pal(1), scale = 2, text = LauncherApp.fitLabel(row.title, 16),
        )
        val body = row.text.take(72)
        var line = 0
        var off = 0
        while (off < body.length && line < 4) {
            val end = (off + 16).coerceAtMost(body.length)
            textScaled(
                font = 1, x = 16, y = 48 + line * 24, align = Align.LEFT,
                color = pal(1), scale = 2, text = body.substring(off, end),
            )
            off = end
            line++
        }

        var x = 8
        val y = 160
        element(id = ID_DISMISS, x = x, y = y, w = 70, h = 36) {
            rectRound(x, y, 70, 36, 8, pal(1), Style.STROKE)
            textScaled(
                font = 1, x = x + 35, y = y + 11, align = Align.CENTER,
                color = pal(1), scale = 2, text = "Del",
            )
        }
        x += 78
        element(id = ID_SNOOZE, x = x, y = y, w = 70, h = 36) {
            rectRound(x, y, 70, 36, 8, pal(1), Style.STROKE)
            textScaled(
                font = 1, x = x + 35, y = y + 11, align = Align.CENTER,
                color = pal(1), scale = 2, text = "Zzz",
            )
        }
        row.actions.filter { it.first != "dismiss" && it.first != "snooze" }
            .take(2)
            .forEachIndexed { i, act ->
                val ax = 8 + i * 116
                val ay = 200
                element(id = ID_ACTION0 + i, x = ax, y = ay, w = 108, h = 32) {
                    rectRound(ax, ay, 108, 32, 8, pal(1), Style.STROKE)
                    textScaled(
                        font = 1, x = ax + 54, y = ay + 9, align = Align.CENTER,
                        color = pal(1), scale = 2, text = act.second.take(8),
                    )
                }
            }
        commit()
    }

    companion object {
        const val ID = "slate.ref.notifications"
        const val SOURCE = "notifications"
        private const val ID_ROW0 = 100
        private const val ID_DISMISS = 10
        private const val ID_SNOOZE = 11
        private const val ID_ACTION0 = 20
        private const val LIST_TOP = 36
        private const val VISIBLE = 4
        private const val ROW_PITCH = 48
        private const val ROW_H = 44
        private const val ROW_X = 8
        private const val ROW_W = 224
        private const val TEXT_Y = 15
    }
}
