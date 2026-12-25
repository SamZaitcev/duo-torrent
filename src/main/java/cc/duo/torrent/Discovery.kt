package cc.duo.torrent

import android.net.Network
import android.os.SystemClock.elapsedRealtime
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.PriorityQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

internal class Discovery(
    private val net: Network,
    private val meta: SwarmInfo,
    private val id: ByteArray,
    private val pool: PeerPool,
    private val left: () -> Long,
) : Closeable {
    private val random = SecureRandom()
    private val workers = Executors.newScheduledThreadPool(4)
    private val sockets = mutableSetOf<Closeable>()
    private val key = random.nextInt()
    @Volatile private var closed = false

    init {
        meta.trackers.forEach { schedule(it, 0) }
        if (!meta.privateTorrent) {
            workers.scheduleWithFixedDelay({ runCatching { lookup() } }, 0, 120, TimeUnit.SECONDS)
        }
    }

    private fun schedule(tracker: String, delay: Long) {
        if (closed) return
        workers.schedule({
            val interval = runCatching {
                val url = URI(tracker)
                require(url.userInfo == null && url.fragment == null)
                when (url.scheme) {
                    "udp" -> udp(url, delay == 0L)
                    "http", "https" -> http(url, delay == 0L)
                    else -> return@schedule
                }
            }.getOrDefault(90L)
            schedule(tracker, interval.coerceIn(60L, 86400L))
        }, delay, TimeUnit.SECONDS)
    }

    override fun close() {
        closed = true
        workers.shutdownNow()
        synchronized(sockets) {
            sockets.forEach { runCatching { it.close() } }
        }
    }

    private fun <T : Closeable, R> T.tracked(block: (T) -> R): R = use {
        synchronized(sockets) {
            check(!closed)
            sockets.add(it)
        }
        try {
            block(it)
        } finally {
            synchronized(sockets) { sockets.remove(it) }
        }
    }

    private fun resolve(host: String, port: Int) =
        InetSocketAddress(net.getAllByName(host).first { it.isPublic() }, port)

    private fun http(url: URI, start: Boolean): Long {
        val secure = url.scheme == "https"
        val port = if (url.port != -1) url.port else if (secure) 443 else 80
        val remote = resolve(url.host, port)
        fun escape(bytes: ByteArray) = bytes.hex().chunked(2).joinToString("") { "%$it" }
        val remaining = left()
        val path = url.rawPath.ifEmpty { "/" } + "?" + (url.rawQuery?.let { "$it&" } ?: "") +
            "info_hash=${escape(meta.hash)}&peer_id=${escape(id)}&port=6881&compact=1" +
            "&uploaded=0&downloaded=${meta.length - remaining}&left=$remaining&numwant=150" +
            "&key=${key.toUInt()}" + if (start) "&event=started" else ""
        // Connect to the checked address, including after DNS changes. Never follow redirects.
        return Socket().tracked { raw ->
            net.bindSocket(raw)
            raw.soTimeout = 6500
            raw.connect(remote, 5000)
            val client = if (secure) {
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val tls = factory.createSocket(raw, url.host, port, true) as SSLSocket
                tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                tls.startHandshake()
                tls
            } else raw
            val request = "GET $path HTTP/1.0\r\nHost: ${url.rawAuthority}\r\n" +
                "User-Agent: DuoTorrent/0.4.0\r\nConnection: close\r\n\r\n"
            client.getOutputStream().write(request.toByteArray())
            val input = BufferedInputStream(client.getInputStream())
            val header = ByteArrayOutputStream()
            var tail = 0
            while (tail != 0x0d0a0d0a) {
                val b = input.read()
                require(b >= 0 && header.size() < 16384)
                header.write(b)
                tail = (tail shl 8) or b
            }
            require(header.toString("ISO-8859-1").substringBefore("\r\n").split(' ')[1] == "200")
            pool.tracker(input.limited(256 * 1024))
        }
    }

    private fun udp(url: URI, start: Boolean): Long {
        val remote = resolve(url.host, url.port)
        return DatagramSocket(null).tracked { socket ->
            net.bindSocket(socket)
            socket.connect(remote)
            socket.soTimeout = 4500
            fun exchange(connection: Long, action: Int, extra: ByteArray): ByteBuffer {
                val tx = random.nextInt()
                val packet = ByteBuffer.allocate(16 + extra.size)
                    .putLong(connection).putInt(action).putInt(tx).put(extra).array()
                socket.send(DatagramPacket(packet, packet.size))
                val reply = DatagramPacket(ByteArray(8192), 8192)
                socket.receive(reply)
                val data = ByteBuffer.wrap(reply.data, 0, reply.length)
                require(data.int == action && data.int == tx)
                return data
            }
            val connection = exchange(0x41727101980L, 0, byteArrayOf()).long
            val remaining = left()
            val announce = ByteBuffer.allocate(82).put(meta.hash).put(id)
                .putLong(meta.length - remaining).putLong(remaining).putLong(0)
                .putInt(if (start) 2 else 0).putInt(0).putInt(key).putInt(150).putShort(6881)
            val response = exchange(connection, 1, announce.array())
            val interval = response.int
            response.position(20)
            pool.compactList(response.array().copyOfRange(20, response.limit()), remote.address.address.size)
            interval.toLong()
        }
    }

    // Read-only, bounded BEP 5 search. No announcements or unsolicited replies.
    private fun lookup() {
        val id = ByteArray(20).also(random::nextBytes)
        val candidates = PriorityQueue<Pair<ByteArray, InetSocketAddress>> { a, b ->
            a.first.compareDistance(b.first)
        }
        val visited = hashSetOf<InetSocketAddress>()
        fun offer(node: ByteArray, address: InetSocketAddress?) {
            if (address != null && visited.size < 2048 && visited.add(address)) {
                candidates.add(node to address)
            }
        }
        val bootstrap = listOf("router.bittorrent.com", "router.utorrent.com", "dht.transmissionbt.com")
        for (host in bootstrap) {
            if (closed) return
            runCatching { offer(meta.hash, resolve(host, 6881)) }
        }
        DatagramSocket(null).tracked { socket ->
            net.bindSocket(socket)
            socket.soTimeout = 250
            val pending = mutableMapOf<InetSocketAddress, Pair<ByteArray, Long>>()
            val deadline = elapsedRealtime() + 30000
            var sent = 0
            val buffer = ByteArray(4096)
            while (!closed && elapsedRealtime() < deadline && pool.count.get() < 200) {
                pending.entries.removeAll { elapsedRealtime() - it.value.second > 2000 }
                while (sent < 200 && candidates.isNotEmpty() && pending.size < 12) {
                    val remote = candidates.remove().second
                    val tx = ByteArray(4).also(random::nextBytes)
                    val data = getPeersQuery(id, meta.hash, tx)
                    socket.send(DatagramPacket(data, data.size, remote))
                    pending[remote] = tx to elapsedRealtime()
                    sent++
                }
                if (pending.isEmpty()) break
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val address = packet.socketAddress as InetSocketAddress
                val expected = pending[address] ?: continue
                runCatching {
                    val msg = Decoder(buffer.copyOf(packet.length)).root()
                    require(expected.first.contentEquals(msg["t"] as ByteArray))
                    val result = msg["r"] as Map<*, *>
                    pending.remove(address)
                    (result["values"] as? List<*>)?.filterIsInstance<ByteArray>()?.forEach {
                        if (it.size == 6 || it.size == 18) pool.add(compact(it, 0, it.size - 2))
                    }
                    val nodes = result["nodes"] as? ByteArray ?: return@runCatching
                    for (i in 0..nodes.size - 26 step 26) {
                        offer(nodes.copyOfRange(i, i + 20), compact(nodes, i + 20, 4))
                    }
                }
            }
        }
    }

    private fun ByteArray.compareDistance(other: ByteArray): Int {
        for (i in indices) {
            val a = (this[i].toInt() xor meta.hash[i].toInt()) and 255
            val b = (other[i].toInt() xor meta.hash[i].toInt()) and 255
            if (a != b) return a - b
        }
        return 0
    }
}
