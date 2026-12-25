package cc.duo.torrent

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.SystemClock.elapsedRealtime
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom

// Only v1 public magnet links. Never contact an xs/as URL or an explicit peer
// supplied by another application. Network use begins after the import dialog.
internal class Magnet(text: String) : SwarmInfo {
    override val hash: ByteArray
    override val trackers: List<String>
    override val length = 1L // Tracker placeholder until the file sizes are known.
    override val privateTorrent = false
    private val id = ByteArray(20).also { SecureRandom().nextBytes(it) }
    @Volatile var cancelled = false
    private var deadline = 0L

    init {
        require(text.length <= 32768 && text.startsWith("magnet:?", true))
        val fields = text.substringAfter('?').split('&').map { field ->
            field.substringBefore('=') to Uri.decode(field.substringAfter('=', ""))
        }
        val value = fields.first { (name, value) ->
            name == "xt" && value.startsWith("urn:btih:", true)
        }.second.substringAfterLast(':')
        hash = when {
            value.matches(Regex("[a-fA-F0-9]{40}")) ->
                ByteArray(20) { i -> value.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            value.matches(Regex("[a-zA-Z2-7]{32}")) -> {
                val bits = value.uppercase().map { "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".indexOf(it) }
                ByteArray(20) { i ->
                    var byte = 0
                    for (n in i * 8 until i * 8 + 8) {
                        byte = (byte shl 1) or ((bits[n / 5] shr (4 - n % 5)) and 1)
                    }
                    byte.toByte()
                }
            }
            else -> throw IllegalArgumentException()
        }
        trackers = fields.filter { it.first == "tr" }.map { it.second }
            .filter { it.length in 1..4096 }.distinct().take(24)
    }

    private fun running() = !cancelled && elapsedRealtime() < deadline

    fun resolve(context: Context, options: Options): ByteArray {
        deadline = elapsedRealtime() + 45000
        val manager = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        val mask = options.directMask
        require(mask != 0)
        Networks(manager, mask, options.roaming).use { paths ->
            val start = elapsedRealtime()
            while (running()) {
                val wifi = paths.current(0)
                val lane = if (wifi != null) 0 else 1
                val net = paths.current(lane)
                if (net == null || (lane == 1 && options.mask == 3 && elapsedRealtime() - start < 1500)) {
                    Thread.sleep(100)
                    continue
                }
                val pool = PeerPool()
                Discovery(net, this, id, pool) { length }.use {
                    fun valid() = running() && paths.current(lane) == net
                    while (valid()) {
                        val address = pool.nextPeer()
                        if (address == null) {
                            Thread.sleep(150)
                            continue
                        }
                        val info = runCatching { fetch(net, address, ::valid) }.getOrNull()
                        if (info != null && valid()) return wrap(info)
                    }
                }
            }
        }
        throw IllegalStateException()
    }

    private fun fetch(net: Network, remote: InetSocketAddress, valid: () -> Boolean): ByteArray {
        return Socket().use { socket ->
            net.bindSocket(socket)
            socket.soTimeout = 3500
            socket.connect(remote, 2200)
            val input = DataInputStream(socket.getInputStream().buffered())
            val out = DataOutputStream(socket.getOutputStream().buffered())
            val protocol = "\u0013BitTorrent protocol".toByteArray()
            out.write(protocol)
            out.write(ByteArray(8).apply { this[5] = 0x10 })
            out.write(hash)
            out.write(id)
            out.flush()
            val response = ByteArray(68).also(input::readFully)
            require(response.copyOfRange(0, 20).contentEquals(protocol))
            require(response[25].toInt() and 16 != 0 && hash.contentEquals(response.copyOfRange(28, 48)))

            fun send(type: Int, text: String) {
                val bytes = text.toByteArray()
                out.writeInt(bytes.size + 2)
                out.writeByte(20)
                out.writeByte(type)
                out.write(bytes)
            }

            fun message(type: Int): ByteArray {
                repeat(48) {
                    check(valid())
                    val size = input.readInt()
                    require(size in 0..65536)
                    val packet = ByteArray(size).also(input::readFully)
                    if (size >= 2 && packet[0].toInt() == 20 && packet[1].toInt() == type) {
                        return packet.copyOfRange(2, size)
                    }
                }
                throw IllegalArgumentException()
            }

            send(0, "d1:md11:ut_metadatai1eee")
            out.flush()
            val hello = Decoder(message(0)).root()
            val type = ((hello["m"] as Map<*, *>)["ut_metadata"] as Long)
            val size = hello["metadata_size"] as Long
            require(type in 1L..255L && size in 1..(8L * 1024 * 1024 - 65536))
            val info = ByteArray(size.toInt())
            val count = (info.size + 16383) / 16384
            for (base in 0 until count step 4) {
                check(valid())
                val pending = (base until minOf(base + 4, count)).toMutableSet()
                for (i in pending) send(type.toInt(), "d8:msg_typei0e5:piecei${i}ee")
                out.flush()
                while (pending.isNotEmpty()) {
                    val packet = message(1)
                    val (fields, start) = Decoder(packet).prefix()
                    require(fields["msg_type"] == 1L && fields["total_size"] == size)
                    val index = fields["piece"] as Long
                    require(index in 0L until count.toLong() && pending.remove(index.toInt()))
                    val offset = index.toInt() * 16384
                    require(packet.size - start == minOf(info.size - offset, 16384))
                    packet.copyInto(info, offset, start)
                }
            }
            require(MessageDigest.getInstance("SHA-1").digest(info).contentEquals(hash))
            info
        }
    }

    private fun wrap(info: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        fun emit(text: String) = out.write(text.toByteArray())
        emit("d")
        if (trackers.isNotEmpty()) {
            emit("13:announce-listl")
            trackers.forEach { emit("l${it.toByteArray().size}:${it}e") }
            emit("e")
        }
        emit("4:info")
        out.write(info)
        emit("e")
        return out.toByteArray().also { raw ->
            require(raw.size <= 8 * 1024 * 1024)
            val meta = Metadata(raw)
            require(meta.hash.contentEquals(hash) && !meta.privateTorrent)
        }
    }
}
