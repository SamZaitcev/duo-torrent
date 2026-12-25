package cc.duo.torrent

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.security.MessageDigest

class ProtocolTest {
    @Test fun onlyHttpsOrigins() {
        assertEquals("https://relay.example.org", relayOrigin(" HTTPS://Relay.Example.org:443/ "))
        assertEquals("https://edge.example.org:8443", relayOrigin("https://edge.example.org:8443"))
        for (invalid in listOf("", "relay.example.org", "http://example.org", "https://localhost",
            "https://user:pass@example.org", "https://example.org/login", "https://example.org?x",
            "https://example.org#host", "https://example.org:0", "https://example.org:65536",
            "https://example.org:", "https://example.org\\@test.example.org", "https://example.local")) {
            assertNull(invalid, relayOrigin(invalid))
        }
    }

    @Test fun directAndRelayedNetworksStaySeparate() {
        assertFalse(Options().relayEnabled)
        assertEquals(1, Options().mask)
        for (mask in 1..3) {
            val direct = Options(mask = mask)
            assertEquals(mask, direct.directMask)
            assertEquals(mask, direct.downloadMask(true, 8192))
            val server = direct.copy(relayEnabled = true, relayOrigin = "https://relay.example.org")
            assertEquals(mask, server.downloadMask(false, 16384))
            assertEquals(mask and 1, server.directMask)
            assertEquals(mask and 1, server.downloadMask(true, 16384))
            assertEquals(mask and 1, server.downloadMask(false, 8192))
        }
    }

    private val info = "d6:lengthi5e4:name1:x12:piece lengthi4e6:pieces40:${"a".repeat(40)}e"
    private fun torrent(data: String) = Metadata("d4:info${data}e".toByteArray())

    @Test fun relayOnlyRecognizesExactPublicTracker() {
        fun metadata(url: String, data: String = info): Metadata {
            return Metadata("d8:announce${url.length}:${url}4:info${data}e".toByteArray())
        }
        val tracker = "http://bt2.t-ru.org/ann"
        assertEquals("tru2", metadata(tracker).relayTracker())
        assertEquals("none", metadata(tracker, info.dropLast(1) + "7:privatei1ee").relayTracker())
        assertEquals("none", metadata("$tracker?key=example").relayTracker())
        assertEquals("none", metadata("http://bt2.t-ru.org.example/ann").relayTracker())
        assertEquals("none", torrent(info).relayTracker())
    }

    @Test fun slowBlocksAndIrregularIntervals() {
        val window = RateWindow(1000)
        assertEquals(16384L, window.sample(2000, 16384))
        assertEquals(8192L, window.sample(3000, 16384))
        window.sample(4000, 16384)
        window.sample(5000, 16384)
        assertEquals(3276L, window.sample(6000, 16384))
        assertEquals(0L, window.sample(7000, 16384))
        assertEquals(4096L, window.sample(9000, 16384 + 24576))
    }

    @Test fun originalInfoAndShortTail() {
        val t = torrent(info)
        assertArrayEquals(MessageDigest.getInstance("SHA-1").digest(info.toByteArray()), t.hash)
        assertEquals(2, t.count)
        assertEquals(1, t.size(1))
        assertEquals("x", t.name)
        assertFalse(t.privateTorrent)
    }

    @Test fun multipleFilesAcrossPieces() {
        val files = "5:filesld6:lengthi3e4:pathl1:aee" +
            "d6:lengthi2e4:pathl1:b1:ceee"
        val t = torrent(info.replace("6:lengthi5e", files).dropLast(1) + "7:privatei1ee")
        assertTrue(t.privateTorrent)
        assertEquals(listOf(Entry("x/a", 0, 3), Entry("x/b/c", 3, 2)), t.entries)
    }

    @Test fun rejectsBadSizesAndPaths() {
        for (invalid in listOf(info.replace("1:x", "2:.."), info.replace("1:x", "3:x/y"),
            info.replace("i4e", "i0e"), info.replace("i5e", "i4e"),
            info.replace("i5e", "i-5e"), info.replace("i5e", "i05e"),
            info.replace("4:name", "4:name1:y4:name"), info.dropLast(5))) {
            assertTrue(runCatching { torrent(invalid) }.isFailure)
        }
    }

    @Test fun boundedDecode() {
        assertTrue(runCatching { Decoder(("d1:a" + "l".repeat(40)).toByteArray()).root() }.isFailure)
        assertTrue(runCatching { Decoder("de0:".toByteArray()).root() }.isFailure)
        assertTrue(runCatching { ByteArray(9).inputStream().limited(8) }.isFailure)
    }

    @Test fun trackerAndExchangeShareOnePool() {
        val pool = PeerPool()
        val address = byteArrayOf(8, 8, 8, 8, 0x1a, 0xe1.toByte())
        val private = byteArrayOf(10, 0, 0, 1, 0x1a, 0xe1.toByte())
        val reply = "d8:intervali120e5:peers12:".toByteArray() + address + private + 'e'.code.toByte()
        assertEquals(120L, pool.tracker(reply))
        pool.exchange("d5:added6:".toByteArray() + address + 'e'.code.toByte())
        assertEquals(1, pool.count.get())
        assertArrayEquals(address, pool.drain().copyOfRange(12, 18))
        assertEquals(0, pool.drain().size)
        val local = listOf(byteArrayOf(127, 0, 0, 1), byteArrayOf(-87, -2, 1, 1),
            byteArrayOf(100, 64, 0, 1), byteArrayOf(-64, -88, 1, 1),
            ByteArray(16).apply { this[15] = 1 }, ByteArray(16).apply { this[0] = -3 })
        for (ip in local) {
            assertFalse(InetAddress.getByAddress(ip).isPublic())
        }
    }

    @Test fun dhtQueryUsesRawHashes() {
        val id = ByteArray(20) { it.toByte() }
        val hash = ByteArray(20) { (255 - it).toByte() }
        val tx = byteArrayOf(0, 1, 2, 3)
        val query = Decoder(getPeersQuery(id, hash, tx)).root()
        assertArrayEquals(tx, query["t"] as ByteArray)
        val args = query["a"] as Map<*, *>
        assertArrayEquals(hash, args["info_hash"] as ByteArray)
        assertArrayEquals(id, args["id"] as ByteArray)
    }
}
