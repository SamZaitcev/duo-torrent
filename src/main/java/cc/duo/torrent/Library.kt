package cc.duo.torrent

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.util.AtomicFile
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException
import java.util.Locale

internal data class Item(
    val id: String,
    val name: String,
    val size: Long,
    val entries: List<Entry>,
    val added: Long,
    val verified: Long,
    val complete: Boolean,
    val pieces: Int,
    val privateTorrent: Boolean,
)

internal data class SavedFile(
    val task: String,
    val index: Int,
    val name: String,
    val folder: String,
    val size: Long,
    val modified: Long,
    val mime: String,
    val uri: Uri,
)

internal fun mimeFor(name: String): String {
    val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
}

// Catalog work runs on a single I/O executor. Large piece hash lists are retained
// only while parsing one item or transferring it, never in the screen model.
internal class Library(sourceContext: Context) {
    private val context = sourceContext.applicationContext as android.app.Application
    private val dir = File(context.filesDir, "torrents").apply { mkdirs() }
    private val resolver = context.contentResolver
    private fun source(id: String): AtomicFile {
        require(id.matches(Regex("[a-f0-9]{40}")))
        return AtomicFile(File(dir, "$id.torrent"))
    }

    private fun prefs(id: String) = context.getSharedPreferences(id, Context.MODE_PRIVATE)

    fun read(id: String): Metadata = Metadata(source(id).readFully()).also {
        check(it.hash.hex() == id)
    }

    fun item(meta: Metadata): Item {
        val id = meta.hash.hex()
        return Storage(context, meta).use {
            Item(id, meta.name, meta.length, meta.entries, source(id).baseFile.lastModified(),
                it.downloaded, it.complete, meta.count, meta.privateTorrent)
        }
    }

    fun store(raw: ByteArray): Item {
        val meta = Metadata(raw)
        val file = source(meta.hash.hex())
        // A duplicate import may carry different tracker credentials. Keep the
        // original source and its private-tracker settings.
        if (file.baseFile.exists()) return item(read(meta.hash.hex()))
        file.replace(raw)
        return item(meta)
    }

    fun import(uri: Uri): Item {
        require(uri.scheme == "content")
        return store(checkNotNull(resolver.openInputStream(uri)).limited(8 * 1024 * 1024))
    }

    fun load(): Pair<List<Item>, Int> {
        val legacy = context.selected()
        var failed = 0
        if (legacy.baseFile.exists()) {
            runCatching {
                store(legacy.readFully())
                legacy.delete()
            }.onFailure { failed++ }
        }
        val items = dir.listFiles().orEmpty().filter { it.extension == "torrent" }.mapNotNull { file ->
            runCatching { item(read(file.nameWithoutExtension)) }
                .onFailure { failed++ }.getOrNull()
        }.sortedByDescending { it.added }
        return items to failed
    }

    private fun ref(id: String, index: Int): Uri? {
        val uri = prefs(id).getString(index.toString(), null)?.let(Uri::parse) ?: return null
        require(uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY)
        return uri
    }

    private val columns = arrayOf(MediaColumns.DISPLAY_NAME, MediaColumns.RELATIVE_PATH,
        MediaColumns.SIZE, MediaColumns.DATE_MODIFIED, MediaColumns.MIME_TYPE,
        MediaColumns.OWNER_PACKAGE_NAME, MediaColumns.IS_PENDING)

    private fun lookup(id: String, index: Int, pending: Boolean = false): SavedFile? {
        val uri = ref(id, index) ?: return null
        val cursor = resolver.query(uri, columns, null, null, null) ?: throw IOException()
        cursor.use {
            if (!it.moveToFirst()) return null
            if (it.getString(5) != context.packageName) {
                if (pending) throw SecurityException()
                return null
            }
            if (!pending && it.getInt(6) != 0) return null
            val name = it.getString(0)
            val mime = it.getString(4)?.takeUnless { type -> type == "application/octet-stream" }
            return SavedFile(id, index, name, it.getString(1).orEmpty(), it.getLong(2),
                it.getLong(3) * 1000, mime ?: mimeFor(name), uri)
        }
    }

    fun files(items: List<Item>): List<SavedFile> = buildList {
        for (item in items) {
            if (!item.complete) continue
            for (i in item.entries.indices) lookup(item.id, i)?.let(::add)
        }
    }

    private fun current(file: SavedFile): Uri {
        check(lookup(file.task, file.index) == file)
        return file.uri
    }

    fun rename(file: SavedFile, name: String) {
        require(name.isNotBlank() && name != "." && name != ".." && name.toByteArray().size <= 240)
        require(name.none { it.isISOControl() || it in "/\\:*?\"<>|" || it in '\u202a'..'\u202e' })
        val values = ContentValues().apply { put(MediaColumns.DISPLAY_NAME, name) }
        check(resolver.update(current(file), values, null, null) == 1)
    }

    fun copy(file: SavedFile, destination: Uri) {
        val source = current(file)
        require(destination.scheme == "content" && source != destination)
        val input = checkNotNull(resolver.openInputStream(source))
        input.use {
            checkNotNull(resolver.openOutputStream(destination, "w")).use { out ->
                check(input.copyTo(out, 256 * 1024) == file.size)
            }
        }
    }

    fun delete(file: SavedFile) {
        check(resolver.delete(current(file), null, null) == 1)
        check(prefs(file.task).edit().remove(file.index.toString()).commit())
    }

    fun resetMissing(item: Item): Item {
        check(item.complete)
        check(item.entries.indices.all { lookup(item.id, it, pending = true) == null })
        val original = read(item.id)
        clearProgress(item.id)
        return item(original)
    }

    private fun clearProgress(id: String) {
        AtomicFile(File(context.filesDir, "$id.map")).delete()
        AtomicFile(File(context.filesDir, "$id.partial")).delete()
        context.deleteSharedPreferences(id)
    }

    fun remove(item: Item, deleteData: Boolean) {
        check(item.complete == prefs(item.id).getBoolean("published", false))
        if (deleteData) {
            for (i in item.entries.indices) {
                val file = lookup(item.id, i, pending = true) ?: continue
                check(resolver.delete(file.uri, null, null) == 1)
                check(prefs(item.id).edit().remove(i.toString()).commit())
            }
        } else {
            // An unpublished MediaStore row cannot be left without its resume metadata.
            check(item.complete)
        }
        source(item.id).delete()
        clearProgress(item.id)
    }
}
