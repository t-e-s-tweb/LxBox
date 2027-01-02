package com.leadaxe.lxbox.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/// Журнал стартов VPN: кольцо, итог, гибель процесса; имён и адресов нет.
class StartJournalTest {
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("start_journal").toFile()
    }

    private fun begin(source: String, pid: Int = 1, elapsed: Long = 0) =
        StartJournal.begin(dir, source, pid, 1000, elapsed)

    private fun finish(id: Int, result: String, reason: String? = null, pid: Int = 1, elapsed: Long = 0) =
        StartJournal.finish(dir, id, pid, elapsed, result, reason, null)

    @Test
    fun `keeps the last twenty`() {
        repeat(25) { finish(begin("s$it"), StartJournal.STARTED) }
        val list = StartJournal.load(dir)
        assertEquals(StartJournal.SIZE, list.size)
        assertEquals("s5", list.first().getString("source"))
        assertEquals("s24", list.last().getString("source"))
    }

    @Test
    fun `the first result stays`() {
        val id = begin(StartSource.TILE, elapsed = 100)
        finish(id, StartJournal.REFUSED, "no_config", elapsed = 350)
        finish(id, StartJournal.CANCELLED, elapsed = 900)
        val o = StartJournal.load(dir).single()
        assertEquals("refused", o.getString("result"))
        assertEquals("no_config", o.getString("reason"))
        assertEquals(250, o.getLong("duration_ms"))
    }

    @Test
    fun `two starts at once keep their own results`() {
        val first = begin(StartSource.BOOT)
        val second = begin(StartSource.TILE)
        finish(second, StartJournal.IGNORED, "already_starting")
        finish(first, StartJournal.STARTED)
        assertEquals(listOf("started", "ignored"), StartJournal.load(dir).map { it.getString("result") })
    }

    @Test
    fun `a start of a dead process is closed by the next one`() {
        val id = begin(StartSource.BOOT, pid = 1)
        begin(StartSource.WATCHDOG, pid = 2)
        finish(id, StartJournal.STARTED, pid = 2) // номер тот же, процесс другой
        assertEquals(listOf("died", "starting"), StartJournal.load(dir).map { it.getString("result") })
    }

    @Test
    fun `a broken file does not stop the journal`() {
        File(dir, "start_journal.json").writeText("{oops")
        begin(StartSource.WINDOW)
        assertEquals(1, StartJournal.load(dir).size)
    }

    @Test
    fun `the core text gives no names and addresses`() {
        val cases = listOf(
            "initialize outbound[3] vless[My server srv.example.com]: lookup srv.example.com: no such host" to
                ("core_refused" to "outbound vless: name not found"),
            "start or reload service: initialize endpoint[0] wireguard[Дом]: dial tcp 1.2.3.4:443: i/o timeout" to
                ("core_refused" to "endpoint wireguard: timeout"),
            "start inbound/mixed[in]: listen tcp 127.0.0.1:2080: bind: address already in use" to
                ("core_refused" to "address already in use"),
            "secret 1.2.3.4" to ("core_refused" to ""),
            "android: missing vpn permission" to ("no_vpn_permission" to ""),
        )
        for ((text, want) in cases) assertEquals(text, want, StartJournal.coreReason(text))
    }

    @Test
    fun `the service sends VPN_ERROR only without the window and when events are on`() {
        assertTrue(ServiceErrorEvent.due(window = false, enabled = true))
        assertFalse(ServiceErrorEvent.due(window = true, enabled = true))
        assertFalse(ServiceErrorEvent.due(window = false, enabled = false))
    }

    /// Те же случаи, что у `maskNetworkAddresses` в окне.
    @Test
    fun `addresses in the event are masked`() {
        assertEquals("dial tcp ***:443: i/o timeout", ServiceErrorEvent.maskAddresses("dial tcp 1.2.3.4:443: i/o timeout"))
        assertEquals("dial tcp [***]:443: refused", ServiceErrorEvent.maskAddresses("dial tcp [2001:db8::1]:443: refused"))
        assertEquals("lookup ***: no such host", ServiceErrorEvent.maskAddresses("lookup srv.example.com: no such host"))
        assertEquals("via *** at 12:34:56", ServiceErrorEvent.maskAddresses("via fe80::1 at 12:34:56"))
    }
}
