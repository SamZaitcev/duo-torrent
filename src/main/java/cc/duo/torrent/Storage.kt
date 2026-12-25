package cc.duo.torrent

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.system.Os
import android.util.AtomicFile
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.BitSet

internal fun AtomicFile.replace(data: ByteArray) {
    val stream = startWrite()
    try {
        stream.write(data)
        finishWrite(stream)
    } catch (e: Exception) {
        failWrite(stream)
        throw e
    }
}

internal fun Context.selected() = AtomicFile(File(filesDir, "selected.torrent"))

internal class Storage(context: Context, private val meta: Metadata) : Closeable {
    private val resolver = context.contentResolver
    private val task = meta.hash.hex()
    private val prefs = context.getSharedPreferences(task, Context.MODE_PRIVATE)
    private val checkpoint = AtomicFile(File(context.filesDir, "$task.map"))
    private val saved = runCatching { BitSet.valueOf(checkpoint.readFully()) }.getOrDefault(BitSet())
    private val descriptors = linkedMapOf<Int, ParcelFileDescriptor>()
    private val digest = MessageDigest.getInstance("SHA-1")
    private var dirty = 0

    val downloaded: Long
        get() {
            var n = 0L
            var i = saved.nextSetBit(0)
            while (i in 0 until meta.count) {
                n += meta.size(i)
                i = saved.nextSetBit(i + 1)
            }
            return n
        }
    val complete get() = prefs.getBoolean("published", false)
    val firstUri get() = prefs.getString("0", null)?.let(Uri::parse)

    private fun uri(index: Int, create: Boolean): Uri? {
        val key = index.toString()
        prefs.getString(key, null)?.let { return Uri.parse(it) }
        if (!create) return null
        val path = meta.entries[index].path
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, path.substringAfterLast('/'))
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/DUO/" + path.substringBeforeLast('/', ""))
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
        check(prefs.edit().putString(key, uri.toString()).commit())
        return uri
    }

    private fun file(index: Int, write: Boolean): ParcelFileDescriptor? {
        descriptors[index]?.let { return it }
        if (descriptors.size == 16) descriptors.remove(descriptors.keys.first())?.close()
        val uri = uri(index, write) ?: return null
        val fd = try {
            resolver.openFileDescriptor(uri, "rw")
        } catch (_: java.io.FileNotFoundException) {
            // Android can expire a pending item after a long pause.
            check(prefs.edit().remove(index.toString()).commit())
            if (write) throw java.io.IOException()
            return null
        }
        return fd?.also { descriptors[index] = it }
    }

    private fun transfer(index: Int, buffer: ByteBuffer, write: Boolean): Boolean {
        var offset = meta.stride.toLong() * index
        val end = buffer.limit()
        var i = meta.entries.indexOfFirst { it.offset + it.length > offset }
        while (buffer.position() < end) {
            val entry = meta.entries[i]
            val local = offset - entry.offset
            val n = minOf(end - buffer.position().toLong(), entry.length - local).toInt()
            if (n > 0) {
                val fd = file(i, write)?.fileDescriptor ?: return false
                buffer.limit(buffer.position() + n)
                while (buffer.hasRemaining()) {
                    val pos = offset - entry.offset
                    val count = if (write) Os.pwrite(fd, buffer, pos) else Os.pread(fd, buffer, pos)
                    if (count <= 0) return false
                    offset += count
                }
            }
            i++
        }
        return true
    }

    private fun valid(index: Int, buffer: ByteBuffer): Boolean {
        digest.update(buffer)
        val hash = digest.digest()
        return hash.indices.all { hash[it] == meta.hashes[index * 20 + it] }
    }

    fun restore(onChecked: (Long) -> Unit = {}, running: () -> Boolean): ByteArray {
        val resume = ByteArray(meta.count)
        if (saved.isEmpty) return resume
        val buffer = ByteBuffer.allocateDirect(meta.stride)
        var checked = 0L
        var i = saved.nextSetBit(0)
        while (i in resume.indices && running()) {
            buffer.clear().limit(meta.size(i))
            if (transfer(i, buffer, false) && valid(i, buffer.apply { flip() })) {
                resume[i] = 1
            } else {
                saved.clear(i)
                dirty++
            }
            checked += meta.size(i)
            onChecked(checked)
            i = saved.nextSetBit(i + 1)
        }
        return resume
    }

    fun commit(index: Int, buffer: ByteBuffer): Boolean {
        if (!valid(index, buffer)) return false
        buffer.rewind()
        check(transfer(index, buffer, true))
        saved.set(index)
        if (++dirty >= 16) flush()
        return true
    }

    private fun flush() {
        if (dirty == 0) return
        checkpoint.replace(saved.toByteArray())
        dirty = 0
    }

    fun publish() {
        check(saved.nextClearBit(0) >= meta.count)
        close()
        val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        for (i in meta.entries.indices) {
            check(resolver.update(checkNotNull(uri(i, true)), values, null, null) == 1)
        }
        check(prefs.edit().putBoolean("published", true).commit())
    }

    override fun close() {
        descriptors.values.forEach { it.close() }
        descriptors.clear()
        flush()
    }
}
