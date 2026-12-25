package cc.duo.torrent

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

internal fun InputStream.limited(limit: Int): ByteArray = use {
    val result = ByteArrayOutputStream()
    val buffer = ByteArray(16384)
    while (true) {
        val n = read(buffer)
        if (n < 0) break
        require(result.size() + n <= limit)
        result.write(buffer, 0, n)
    }
    result.toByteArray()
}

internal fun ByteArray.hex() = joinToString("") { "%02x".format(Locale.ROOT, it) }

internal class Decoder(private val data: ByteArray) {
    private var pos = 0
    private var nodes = 0
    private var infoStart = 0
    private var infoEnd = 0

    fun prefix(): Pair<Map<*, *>, Int> {
        val fields = read(0) as Map<*, *>
        return fields to pos
    }

    fun root(): Map<*, *> {
        val value = read(0) as Map<*, *>
        require(pos == data.size)
        return value
    }

    // Hash the original encoded dictionary. Re-encoding changes some v1 torrents.
    fun infoHash(): ByteArray {
        require(infoEnd > infoStart)
        return MessageDigest.getInstance("SHA-1").run {
            update(data, infoStart, infoEnd - infoStart)
            digest()
        }
    }

    private fun token() = data[pos].toInt().toChar()

    private fun number(end: Char): Long {
        val start = pos
        while (token() != end) {
            require(pos - start < 20)
            pos++
        }
        val text = String(data, start, pos - start, Charsets.US_ASCII)
        pos++
        return text.toLong().also { require(it.toString() == text) }
    }

    private fun bytes(): ByteArray {
        val size = number(':')
        require(size in 0..(data.size - pos).toLong())
        val start = pos
        pos += size.toInt()
        return data.copyOfRange(start, pos)
    }

    private fun read(depth: Int): Any {
        require(depth <= 24 && ++nodes < 100000)
        return when (token()) {
            'i' -> {
                pos++
                number('e')
            }
            'l' -> {
                pos++
                val items = mutableListOf<Any>()
                while (token() != 'e') items.add(read(depth + 1))
                pos++
                items
            }
            'd' -> {
                pos++
                val items = mutableMapOf<String, Any>()
                while (token() != 'e') {
                    val key = bytes().toString(Charsets.ISO_8859_1)
                    require(key !in items)
                    val start = pos
                    items[key] = read(depth + 1)
                    if (depth == 0 && key == "info") {
                        infoStart = start
                        infoEnd = pos
                    }
                }
                pos++
                items
            }
            else -> bytes()
        }
    }
}

internal data class Entry(val path: String, val offset: Long, val length: Long)

internal interface SwarmInfo {
    val hash: ByteArray
    val length: Long
    val trackers: List<String>
    val privateTorrent: Boolean
}

internal class Metadata(raw: ByteArray) : SwarmInfo {
    override val hash: ByteArray
    val hashes: ByteArray
    val name: String
    val entries: List<Entry>
    override val length: Long
    val stride: Int
    override val trackers: List<String>
    override val privateTorrent: Boolean
    val count get() = hashes.size / 20
    fun size(index: Int) = minOf(stride.toLong(), length - stride.toLong() * index).toInt()

    private fun segment(raw: Any?): String {
        val text = (raw as ByteArray).decodeToString(throwOnInvalidSequence = true)
        require(text.isNotBlank() && text != "." && text != ".." && raw.size <= 240)
        require(text.none { it.isISOControl() || it in "/\\:*?\"<>|" || it in '\u202a'..'\u202e' })
        return text
    }

    init {
        val decoder = Decoder(raw)
        val root = decoder.root()
        val info = root["info"] as Map<*, *>
        hash = decoder.infoHash()
        name = segment(info["name.utf-8"] ?: info["name"])
        privateTorrent = info["private"] == 1L
        stride = (info["piece length"] as Long).also { require(it in 1..16777216L) }.toInt()
        hashes = info["pieces"] as ByteArray
        val files = info["files"] as? List<*>
        require((files == null) != (info["length"] == null))
        var offset = 0L
        val seen = hashSetOf<String>()
        require(files == null || files.size in 1..1024)
        entries = (files ?: listOf(info)).map { item ->
            val file = item as Map<*, *>
            val path = if (files == null) name else {
                val parts = (file["path.utf-8"] ?: file["path"]) as List<*>
                require(parts.size in 1..32)
                name + "/" + parts.joinToString("/") { segment(it) }
            }
            require(seen.add(path.lowercase(Locale.ROOT)))
            val size = file["length"] as Long
            require(size >= 0)
            Entry(path, offset, size).also { offset = Math.addExact(offset, size) }
        }
        length = offset
        require(length > 0 && hashes.size % 20 == 0 && (length - 1) / stride + 1 == count.toLong())
        trackers = buildList {
            fun addUrl(value: Any?) {
                if (value is ByteArray && value.size in 1..4096) add(value.decodeToString())
            }
            addUrl(root["announce"])
            (root["announce-list"] as? List<*>)?.forEach { (it as? List<*>)?.forEach(::addUrl) }
        }.distinct().take(24)
    }
}
