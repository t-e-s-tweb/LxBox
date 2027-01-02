package com.leadaxe.lxbox.vpn

import com.leadaxe.lxbox.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/// Список серверов виджетов: из конфига (VPN выключен) и от ядра.
class VpnWidgetTest {
    @Test
    fun `proxy skips prepare even when another app owns VPN`() {
        assertNull(vpnConsent<String>(false) { error("must not prepare") })
        assertNull(vpnConsent<String>(true) { null })
        assertEquals("dialog", vpnConsent(true) { "dialog" })
    }

    private val config = WidgetConfig(
        """
        {
          "route": {"final":"vpn-1"},
          "outbounds": [
            {"type":"urltest","tag":"vpn-1-auto","outbounds":["A","🇳🇱 B"]},
            {"type":"selector","tag":"Folder","outbounds":["A"]},
            {"type":"selector","tag":"vpn-2","outbounds":["direct-out","vpn-2-auto","C"],"default":"vpn-2-auto"},
            {"type":"selector","tag":"vpn-1","outbounds":["direct-out","vpn-1-auto","A","🇳🇱 B"],"default":"vpn-1-auto"},
            {"type":"selector","tag":"Empty","outbounds":[]},
            {"type":"direct","tag":"direct-out"}
          ]
        }
        """.trimIndent(),
    )
    private val labels = linkedMapOf("vpn-2" to "Work", "vpn-1" to "VPN ①", "off" to "Disabled")

    private fun saved(
        picks: Map<String, String>? = null,
        last: Map<String, String> = emptyMap(),
        sha: String = config.sha,
        names: Map<String, String> = labels,
    ) = WidgetServers.saved(config, picks?.let { PendingGroupPicks.Picks(sha, LinkedHashMap(it)) }, last, names)

    @Test
    fun `directions follow the home screen and the default route is shown first`() {
        val s = saved()
        assertEquals(listOf("vpn-2", "vpn-1"), s.groups.map { it.tag })
        assertEquals("vpn-1", s.group(null)!!.tag)
        assertEquals("vpn-1", s.group("removed")!!.tag)
        assertEquals("vpn-2", s.next(null))
        assertEquals("vpn-1", s.next("vpn-2"))
        assertTrue(s.contains("vpn-1", "A"))
        assertFalse(s.contains("vpn-1", "C"))
        assertFalse(s.contains("Folder", "A"))
    }

    @Test
    fun `without names from the window only selectors with an auto twin are shown`() {
        val s = saved(names = emptyMap())
        assertEquals(listOf("VPN ②", "VPN ①"), s.groups.map { it.title })
    }

    @Test
    fun `no servers give no group`() {
        for (text in listOf("{}", "", "not json")) {
            val s = WidgetServers.saved(WidgetConfig(text), null, emptyMap(), labels)
            assertNull(s.group(null))
            assertNull(s.next(null))
        }
    }

    @Test
    fun `auto goes first, special nodes are told by type`() {
        val nodes = saved().group("vpn-1")!!.nodes
        assertEquals(
            listOf(WidgetNodeKind.AUTO, WidgetNodeKind.DIRECT, WidgetNodeKind.NODE, WidgetNodeKind.NODE),
            nodes.map { it.kind },
        )
        assertEquals("🇳🇱" to "B", nodes.last().flag to nodes.last().name)
    }

    @Test
    fun `offline selection is what the core will start with`() {
        fun selected(s: WidgetServers) = s.group("vpn-1")!!.selected
        assertEquals("vpn-1-auto", selected(saved()))
        // cache.db ядра старше `default`.
        assertEquals("A", selected(saved(last = mapOf("vpn-1" to "A"))))
        assertEquals("vpn-1-auto", selected(saved(last = mapOf("vpn-1" to "gone"))))
        // Ждущий выбор старше cache.db, но только под свой конфиг.
        assertEquals("🇳🇱 B", selected(saved(mapOf("vpn-1" to "🇳🇱 B"), mapOf("vpn-1" to "A"))))
        assertEquals("A", selected(saved(mapOf("vpn-1" to "🇳🇱 B"), mapOf("vpn-1" to "A"), sha = "old")))
        // Пустая пара — выбор сменён, член даст `default`.
        assertEquals("vpn-1-auto", selected(saved(mapOf("vpn-1" to ""), mapOf("vpn-1" to "A"))))
    }

    @Test
    fun `renamed direction stays on the widget before and after the rebuild`() {
        val renamed = mapOf("vpn-2" to "work", "vpn-2-auto" to "work-auto")
        val names = linkedMapOf("work" to "Work", "vpn-1" to "VPN ①")
        // Конфиг ещё прежний, виджет уже помнит новый тег.
        val before = WidgetServers.saved(config, null, mapOf("vpn-2" to "C"), names, renamed)
        assertEquals(listOf("vpn-2", "vpn-1"), before.groups.map { it.tag })
        val g = before.group("work")!!
        assertEquals(listOf("vpn-2", "Work", "C"), listOf(g.tag, g.title, g.selected))
        // Касание имени запоминает нынешний тег.
        assertEquals("work", before.next("vpn-1"))
        assertEquals("vpn-1", before.next("work"))

        // То же от ядра, которое ещё не перезапускали.
        val core = listOf("vpn-1", "vpn-2").map {
            mapOf("tag" to it, "selectable" to true, "selected" to "C", "items" to listOf(item("C")), "itemsTotal" to 1)
        }
        val live = WidgetServers.fromCore(config, core, names, emptyMap(), renamed) { null }
        assertEquals("Work", live.group("work")!!.title)

        // Собран новый конфиг: выбор ждёт парой под новым тегом.
        val rebuilt = WidgetConfig(
            """{"route":{"final":"vpn-1"},"outbounds":[
              {"type":"selector","tag":"work","outbounds":["work-auto","C"],"default":"work-auto"},
              {"type":"selector","tag":"vpn-1","outbounds":["A"]}]}""",
        )
        val pending = PendingGroupPicks.Picks(rebuilt.sha, linkedMapOf("work" to "C"))
        val after = WidgetServers.saved(rebuilt, pending, mapOf("vpn-2" to "C"), names, renamed)
        assertEquals(listOf("work", "C"), after.group("work")!!.let { listOf(it.tag, it.selected) })
    }

    @Test
    fun `renames are joined, the returned tag is forgotten`() {
        val one = NativeCache.composeRenames(emptyMap(), mapOf("vpn-2" to "a"))
        assertEquals(mapOf("vpn-2" to "b", "a" to "b"), NativeCache.composeRenames(one, mapOf("a" to "b")))
        assertEquals(mapOf("a" to "vpn-2"), NativeCache.composeRenames(one, mapOf("a" to "vpn-2")))
    }

    private fun item(tag: String, ms: Int = 0, time: Long = 0L) =
        mapOf("tag" to tag, "urlTestDelay" to ms, "urlTestTime" to time)

    @Test
    fun `live list expands cut groups, follows auto and prefers the window measurements`() {
        val main = mapOf(
            "tag" to "vpn-1", "selectable" to true, "selected" to "vpn-1-auto",
            "items" to listOf(item("vpn-1-auto")), "itemsTotal" to 3,
        )
        val auto = mapOf("tag" to "vpn-1-auto", "selectable" to false, "selected" to "🇳🇱 B",
            "items" to emptyList<Any>(), "itemsTotal" to 0)
        val s = WidgetServers.fromCore(
            config, listOf(main, auto), labels,
            delays = mapOf("vpn-1" to mapOf("A" to -1), "vpn-2" to mapOf("A" to 50, "🇳🇱 B" to 90)),
        ) { tag ->
            assertEquals("vpn-1", tag)
            mapOf("items" to listOf(item("vpn-1-auto", 120, 7), item("A", 300, 7), item("🇳🇱 B", 0, 7)))
        }
        assertTrue(s.live)
        val g = s.groups.single()
        assertEquals("vpn-1-auto", g.selected)
        assertEquals("B", g.now!!.name)
        assertEquals(listOf(120, -1, 90), g.nodes.map { it.delay })
    }

    @Test
    fun `flag is split from the name only when there is a name`() {
        assertEquals("🇪🇪" to "Tallinn", WidgetServers.splitFlag("🇪🇪 Tallinn"))
        assertEquals("🇪🇪" to "Tallinn", WidgetServers.splitFlag("🇪🇪 | Tallinn"))
        assertEquals("🇪🇪" to "🇪🇪", WidgetServers.splitFlag("🇪🇪"))
        for (plain in listOf("Tallinn", "⚡ Fast", "🇪", "")) {
            assertEquals(null to plain, WidgetServers.splitFlag(plain))
        }
    }

    @Test
    fun `the list is cut by size and keeps the selected server and room for the last row`() {
        val all = (0 until 10).toList()
        fun size(i: Int, selected: Int) = if (i == selected) 15 else 10
        fun fit(selected: Int, max: Int) = WidgetViews.fit(10, selected, max, 12) { size(it, selected) }
        // Всё помещается — место под строку «остальные» не отнимается.
        assertEquals(all, fit(-1, 100))
        assertEquals(all, fit(4, 105))
        assertEquals(all, fit(9, 105))
        // Не поместилась одна — уступает место и ей, и строке.
        assertEquals((0..7).toList(), fit(-1, 99))
        assertEquals(listOf(0, 1, 2), fit(-1, 51))
        assertEquals(listOf(0, 1, 2, 9), fit(9, 57))
        assertEquals(listOf(0, 1, 2), fit(1, 47))
        assertEquals(emptyList<Int>(), WidgetViews.fit(0, -1, 100, 12) { 10 })
        for (selected in -1..9) for (max in 27..120) {
            val kept = fit(selected, max)
            val tail = if (kept.size < 10) 12 else 0
            assertTrue(kept.map { size(it, selected) }.sum() + tail <= max)
            assertEquals(kept.sorted().distinct(), kept)
            if (selected >= 0) assertTrue(selected in kept)
        }
    }

    @Test
    fun `the last row sets the same cells as a server and has no delay`() {
        val server = WidgetViews.rowTexts(row(WidgetNodeKind.NODE, 243, "🇪🇪"), "N")
        val more = WidgetViews.moreTexts("560 more")
        assertEquals(server.keys, more.keys)
        assertEquals(mapOf(R.id.widget_name to "560 more"), more.filterValues { it != "" })
    }

    private fun row(kind: WidgetNodeKind, delay: Int?, flag: String? = null) =
        WidgetNode("t", kind, "N", flag, delay)

    @Test
    fun `a row laid over any other row leaves nothing of it`() {
        val rows = WidgetNodeKind.values().flatMap { kind ->
            listOf(null, -1, 50, 243, 900).flatMap { ms -> listOf(row(kind, ms), row(kind, ms, "🇪🇪")) }
        }
        for (old in rows) for (new in rows) {
            val fresh = WidgetViews.rowTexts(new, new.name)
            // Рабочий стол накладывает новую строку на вид прежней.
            val view = WidgetViews.rowTexts(old, old.name).toMutableMap().apply { putAll(fresh) }
            assertEquals("$old -> $new", fresh, view)
        }
    }

    @Test
    fun `a row shows one delay and either a flag or an icon`() {
        val delays = listOf(R.id.widget_delay_good, R.id.widget_delay_fair, R.id.widget_delay_bad)
        fun shown(n: WidgetNode) = WidgetViews.rowTexts(n, n.name).filter { it.key in delays && it.value != "" }
        assertEquals(mapOf(R.id.widget_delay_good to "196 ms"), shown(row(WidgetNodeKind.NODE, 196)))
        assertEquals(mapOf(R.id.widget_delay_fair to "243 ms"), shown(row(WidgetNodeKind.AUTO, 243)))
        assertEquals(mapOf(R.id.widget_delay_bad to "ERR"), shown(row(WidgetNodeKind.NODE, -1)))
        assertEquals(emptyMap<Int, String>(), shown(row(WidgetNodeKind.DIRECT, null)))
        assertEquals(emptyMap<Int, String>(), shown(row(WidgetNodeKind.BLOCK, 50)))

        val flagged = row(WidgetNodeKind.NODE, null, "🇪🇪")
        assertEquals("🇪🇪", WidgetViews.rowTexts(flagged, "N")[R.id.widget_flag])
        assertEquals(0, WidgetViews.rowIcon(flagged))
        for (n in listOf(row(WidgetNodeKind.NODE, null), row(WidgetNodeKind.DIRECT, null, "🇪🇪"))) {
            assertEquals("", WidgetViews.rowTexts(n, "N")[R.id.widget_flag])
            assertTrue(WidgetViews.rowIcon(n) != 0)
        }
    }

    @Test
    fun `delay colours match the node list of the window`() {
        assertEquals(R.id.widget_delay_good, WidgetViews.delayCell(199))
        assertEquals(R.id.widget_delay_fair, WidgetViews.delayCell(200))
        assertEquals(R.id.widget_delay_fair, WidgetViews.delayCell(499))
        assertEquals(R.id.widget_delay_bad, WidgetViews.delayCell(500))
        assertEquals(R.id.widget_delay_bad, WidgetViews.delayCell(-1))
    }
}
