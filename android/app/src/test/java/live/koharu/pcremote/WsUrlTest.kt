package live.koharu.pcremote

import live.koharu.pcremote.net.normalizeWsUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WsUrlTest {

    @Test
    fun httpsTunnelUrlsBecomeWssWithoutLanPort() {
        assertEquals("wss://brave-tiger-4821.trycloudflare.com/ws", normalizeWsUrl("https://brave-tiger-4821.trycloudflare.com"))
        assertEquals("wss://brave-tiger-4821.trycloudflare.com/ws", normalizeWsUrl("https://brave-tiger-4821.trycloudflare.com/"))
        assertEquals("wss://remote.koharu.live:8443/ws", normalizeWsUrl("https://remote.koharu.live:8443"))
        assertEquals("wss://remote.koharu.live/ws", normalizeWsUrl("wss://remote.koharu.live/ws"))
        assertEquals("wss://remote.koharu.live/ws", normalizeWsUrl("wss://remote.koharu.live"))
        // Bare domains default to TLS (wss), never the LAN :8765 port.
        assertEquals("wss://remote.koharu.live/ws", normalizeWsUrl("remote.koharu.live"))
        assertEquals("wss://abc.trycloudflare.com/ws", normalizeWsUrl("abc.trycloudflare.com"))
        assertEquals("wss://[::1]:8443/ws", normalizeWsUrl("https://[::1]:8443"))
    }

    @Test
    fun httpAndPlainLanHostsStayOnPlainWs() {
        assertEquals("ws://192.168.0.10:8765/ws", normalizeWsUrl("192.168.0.10:8765"))
        assertEquals("ws://192.168.0.10:8765/ws", normalizeWsUrl("192.168.0.10"))
        assertEquals("ws://192.168.0.10:8765/ws", normalizeWsUrl("http://192.168.0.10:8765"))
        assertEquals("ws://192.168.0.10:9000/ws", normalizeWsUrl("http://192.168.0.10:9000/"))
        assertEquals("ws://localhost:8765/ws", normalizeWsUrl("localhost"))
        assertEquals("ws://192.168.0.10:8765/ws", normalizeWsUrl("ws://192.168.0.10:8765"))
        assertEquals("ws://[::1]:8765/ws", normalizeWsUrl("[::1]"))
    }

    @Test
    fun rejectsUnparseableInput() {
        assertNull(normalizeWsUrl(""))
        assertNull(normalizeWsUrl("   "))
        assertNull(normalizeWsUrl("ftp://host"))
        assertNull(normalizeWsUrl("https://"))
        assertNull(normalizeWsUrl("wss://"))
    }
}
