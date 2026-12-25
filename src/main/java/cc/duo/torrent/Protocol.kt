package cc.duo.torrent

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

// Metadata and remote peer lists cannot direct sockets to local services.
internal fun InetAddress.isPublic(): Boolean {
    if (isAnyLocalAddress || isLoopbackAddress || isLinkLocalAddress ||
        isSiteLocalAddress || isMulticastAddress) return false
    val a = address
    val first = a[0].toInt() and 255
    val second = a[1].toInt() and 255
    if (a.size == 16) return first in 0x20..0x3f
    return first in 1..223 && !(first == 100 && second in 64..127) &&
        !(first == 198 && second in 18..19)
}

internal fun compact(data: ByteArray, offset: Int, width: Int): InetSocketAddress? {
    if (offset + width + 2 > data.size) return null
    val ip = InetAddress.getByAddress(data.copyOfRange(offset, offset + width))
    val port = ByteBuffer.wrap(data, offset + width, 2).short.toInt() and 65535
    return if (ip.isPublic() && port >= 1024) InetSocketAddress(ip, port) else null
}

internal class PeerPool {
    private val incoming = ConcurrentLinkedQueue<InetSocketAddress>()
    private val seen = hashSetOf<InetAddress>()
    val count = AtomicInteger()

    @Synchronized fun add(address: InetSocketAddress?) {
        if (address != null && seen.size < 2048 && seen.add(address.address)) {
            incoming.add(address)
            count.incrementAndGet()
        }
    }

    fun compactList(data: ByteArray, width: Int = 4) {
        for (i in data.indices step width + 2) add(compact(data, i, width))
    }

    fun exchange(data: ByteArray) {
        runCatching {
            val reply = Decoder(data).root()
            (reply["added"] as? ByteArray)?.let { compactList(it.take(50 * 6).toByteArray()) }
            (reply["added6"] as? ByteArray)?.let { compactList(it.take(50 * 18).toByteArray(), 16) }
        }
    }

    fun tracker(data: ByteArray): Long {
        val reply = Decoder(data).root()
        require("failure reason" !in reply)
        when (val peers = reply["peers"]) {
            is ByteArray -> compactList(peers)
            is List<*> -> peers.filterIsInstance<Map<*, *>>().forEach { p ->
                val ip = (p["ip"] as? ByteArray)?.decodeToString() ?: return@forEach
                val port = p["port"] as? Long ?: return@forEach
                if (port !in 1024..65535 || !ip.matches(Regex("[0-9.]+"))) return@forEach
                val address = runCatching { InetAddress.getByName(ip) }.getOrNull()
                if (address?.isPublic() == true) add(InetSocketAddress(address, port.toInt()))
            }
        }
        (reply["peers6"] as? ByteArray)?.let { compactList(it, 16) }
        return maxOf(reply["interval"] as? Long ?: 1800L, reply["min interval"] as? Long ?: 0L)
    }

    fun nextPeer(): InetSocketAddress? = incoming.poll()

    fun drain(): ByteArray {
        if (incoming.isEmpty()) return EMPTY
        val out = ByteArrayOutputStream()
        while (true) {
            val peer = incoming.poll() ?: break
            if (peer.address.address.size == 4) out.write(V4_PREFIX)
            out.write(peer.address.address)
            out.write(peer.port shr 8)
            out.write(peer.port)
        }
        return out.toByteArray()
    }

    companion object {
        private val V4_PREFIX = ByteArray(12) { if (it >= 10) -1 else 0 }
        private val EMPTY = ByteArray(0)
    }
}

internal fun getPeersQuery(id: ByteArray, hash: ByteArray, transaction: ByteArray): ByteArray =
    "d1:ad2:id20:".toByteArray() + id + "9:info_hash20:".toByteArray() + hash +
        "e1:q9:get_peers1:t4:".toByteArray() + transaction + "1:y1:qe".toByteArray()
