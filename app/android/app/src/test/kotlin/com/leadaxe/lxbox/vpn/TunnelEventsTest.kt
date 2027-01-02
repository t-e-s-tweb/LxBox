package com.leadaxe.lxbox.vpn

import com.leadaxe.lxbox.vpn.VpnStatus.Started
import com.leadaxe.lxbox.vpn.VpnStatus.Starting
import com.leadaxe.lxbox.vpn.VpnStatus.Stopped
import com.leadaxe.lxbox.vpn.VpnStatus.Stopping
import org.junit.Assert.assertEquals
import org.junit.Test

/// События туннеля по переходам статуса: каждое один раз.
class TunnelEventsTest {
    private data class Step(val to: VpnStatus, val error: String? = null, val revoked: Boolean = false)

    private fun run(vararg steps: Step): List<String> {
        var at = Stopped
        return steps.flatMap { s ->
            TunnelEvents.of(at, s.to, s.error, s.revoked).also { at = s.to }
        }.map { e -> listOfNotNull(e.name, e.extras["reason"] ?: e.extras["code"]).joinToString(":") }
    }

    @Test
    fun `start and stop`() = assertEquals(
        listOf("VPN_CONNECTED", "VPN_DISCONNECTED:user"),
        run(Step(Starting), Step(Started), Step(Stopping), Step(Stopped)),
    )

    @Test
    fun `restart gives a pair for each tunnel`() = assertEquals(
        listOf("VPN_CONNECTED", "VPN_DISCONNECTED:user", "VPN_CONNECTED"),
        run(Step(Starting), Step(Started), Step(Stopping), Step(Stopped), Step(Starting), Step(Started)),
    )

    @Test
    fun `a failed start and its late repeat`() = assertEquals(
        listOf("VPN_ERROR:tunnel_error", "VPN_DISCONNECTED:error"),
        run(Step(Starting), Step(Stopped, "boom"), Step(Stopped, "late")),
    )

    @Test
    fun `the slot is taken by another app`() = assertEquals(
        listOf("VPN_CONNECTED", "VPN_REVOKED", "VPN_DISCONNECTED:revoked"),
        run(Step(Starting), Step(Started), Step(Stopped, "taken", revoked = true), Step(Stopped, "taken", revoked = true)),
    )

    @Test
    fun `a start cancelled by Stop`() = assertEquals(
        listOf("VPN_DISCONNECTED:user"),
        run(Step(Starting), Step(Stopping), Step(Stopped)),
    )

    /// Те же случаи, что у `maskNetworkAddresses` в Dart.
    @Test
    fun `addresses in the error are masked`() {
        val message = TunnelEvents.of(Started, Stopped, "dial tcp 1.2.3.4:443: i/o timeout", false).first().extras["message"]
        assertEquals("dial tcp ***:443: i/o timeout", message)
        assertEquals("dial tcp [***]:443: refused", TunnelEvents.maskAddresses("dial tcp [2001:db8::1]:443: refused"))
        assertEquals("lookup ***: no such host", TunnelEvents.maskAddresses("lookup srv.example.com: no such host"))
        assertEquals("via *** at 12:34:56", TunnelEvents.maskAddresses("via fe80::1 at 12:34:56"))
    }
}
