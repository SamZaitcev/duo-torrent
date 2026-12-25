package cc.duo.torrent

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

// All mutations of the visible model are serialized by the main looper.
// The foreground service owns just one transfer, independent of screen lifetime.
internal object Client {
    val main = Handler(Looper.getMainLooper())
    private val catalog = Executors.newSingleThreadExecutor()
    private val resolver = Executors.newSingleThreadExecutor()
    var magnet: Magnet? = null
        private set
    private lateinit var app: android.app.Application
    private lateinit var library: Library
    private val alerts by lazy { TransferNotifications(app) }
    private val prefs get() = app.getSharedPreferences("options", Context.MODE_PRIVATE)
    var items = listOf<Item>()
        private set
    var files = listOf<SavedFile>()
        private set
    var queue = listOf<String>()
        private set
    var options = Options()
        private set
    var ready = false
        private set
    var version = 0L
        private set
    var active: String? = null
        private set
    var last: String? = null
        private set
    var progress = Progress()
    var stopping = false
        private set
    var notice: String? = null
    var fileBusy = false
        private set
    var scanning = false
        private set
    var importing = 0
        private set
    private var rescan = false
    private var removing: String? = null
    private var counts = emptyMap<String, Int>()
    private var indexed = emptySet<String>()
    fun available(item: Item): Int? =
        if (item.id in indexed) counts[item.id] ?: 0 else null
    val running get() = active != null

    fun initialize(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext as android.app.Application
        catalog.execute {
            library = Library(app)
            // Older builds had an implicit server. Never silently reroute their SIM to peers.
            val savedMask = prefs.getInt("mask", 1)
            val origin = relayOrigin(prefs.getString("relayOrigin", "").orEmpty()).orEmpty()
            val relayEnabled = prefs.getBoolean("relayEnabled", false)
            val resetRoute = (!prefs.contains("relayEnabled") && savedMask and 2 != 0) ||
                (relayEnabled && origin.isEmpty())
            val config = Options(if (resetRoute) 1 else savedMask, prefs.getBoolean("roaming", false),
                prefs.getInt("maxPeers", 24), prefs.getInt("limit", 0), prefs.getInt("cellLimit", 0),
                relayEnabled && !resetRoute, origin)
            val savedQueue = prefs.getString("queue", "").orEmpty().split(',').distinct()
            val (existing, failed) = library.load()
            main.post {
                options = config
                items = existing
                queue = savedQueue.filter { id -> existing.any { it.id == id && !it.complete } }
                if (resetRoute) notice = "Включён только Wi-Fi. Выберите способ мобильной загрузки в разделе «Сеть»."
                if (failed > 0) notice = "Не удалось восстановить задач · $failed"
                ready = true
                version++
                refreshFiles()
            }
        }
    }

    fun configure(value: Options) {
        if (!ready || running || magnet != null) return
        if (value.relayEnabled && relayOrigin(value.relayOrigin) == null) return
        options = value
        prefs.edit().putInt("mask", value.mask)
            .putBoolean("relayEnabled", value.relayEnabled)
            .putString("relayOrigin", value.relayOrigin)
            .putBoolean("roaming", value.roaming)
            .putInt("maxPeers", value.maxPeers)
            .putInt("limit", value.budgetMiB)
            .putInt("cellLimit", value.cellMiB).apply()
        version++
    }

    fun resolve(link: Magnet) {
        if (options.relayEnabled && options.mask == 2) {
            notice = "Для magnet включите Wi-Fi или откройте файл .torrent"
            return
        }
        if (!ready || magnet != null || running) {
            notice = "Дождитесь окончания операции или приостановите загрузку"
            return
        }
        if (items.any { it.id == link.hash.hex() }) {
            notice = "Торрент уже есть в списке"
            return
        }
        val config = options
        magnet = link
        version++
        resolver.execute {
            val result = runCatching { link.resolve(app, config) }
            catalog.execute {
                val saved = result.mapCatching {
                    check(!link.cancelled)
                    library.store(it)
                }.getOrNull()
                main.post {
                    magnet = null
                    if (saved != null && items.none { it.id == saved.id }) items = listOf(saved) + items
                    notice = when {
                        saved != null -> "Торрент добавлен"
                        link.cancelled -> "Поиск отменён"
                        else -> "Не удалось получить метаданные. Проверьте сеть или выберите файл .torrent."
                    }
                    version++
                }
            }
        }
    }

    fun add(uris: List<Uri>) {
        if (uris.isEmpty()) return
        importing++
        version++
        catalog.execute {
            val result = uris.mapNotNull { uri -> runCatching { library.import(uri) }.getOrNull() }
            main.post {
                val fresh = result.distinctBy { it.id }.filter { new -> items.none { it.id == new.id } }
                items = fresh + items
                importing--
                notice = when {
                    result.size < uris.size -> "Добавлено · ${fresh.size}. Не удалось открыть · ${uris.size - result.size}"
                    fresh.isEmpty() -> "Торрент уже есть в списке"
                    else -> "Добавлено задач · ${fresh.size}"
                }
                version++
                if (fresh.any { it.complete }) refreshFiles()
            }
        }
    }

    fun refreshFiles() {
        if (!ready) return
        if (scanning) {
            rescan = true
            return
        }
        val snapshot = items.filter { it.complete }
        scanning = true
        version++
        catalog.execute {
            val result = runCatching { library.files(snapshot) }
            main.post {
                scanning = false
                result.onSuccess {
                    files = it
                    counts = it.groupingBy { file -> file.task }.eachCount()
                    indexed = snapshot.map { item -> item.id }.toSet()
                }.onFailure { notice = "Не удалось обновить список файлов" }
                version++
                if (rescan) {
                    rescan = false
                    refreshFiles()
                }
            }
        }
    }

    fun edit(item: Item, message: String, remove: Boolean = false, change: Library.() -> Unit) {
        if (fileBusy || active == item.id || item !in items) return
        if (remove) {
            removing = item.id
            dequeue(item.id)
        }
        fileBusy = true
        version++
        catalog.execute {
            val result = runCatching { library.change() }
            main.post {
                fileBusy = false
                removing = null
                if (result.isSuccess) {
                    if (remove) {
                        alerts.clear(item.id)
                        items = items.filterNot { it.id == item.id }
                        if (last == item.id) last = null
                    }
                    notice = message
                } else {
                    notice = "Не удалось завершить действие. Проверьте доступ к файлу и свободное место."
                }
                version++
                refreshFiles()
            }
        }
    }

    fun reset(item: Item) {
        if (fileBusy || item !in items || available(item) != 0) return
        fileBusy = true
        version++
        catalog.execute {
            val result = runCatching { library.resetMissing(item) }
            main.post {
                fileBusy = false
                result.onSuccess { fresh ->
                    alerts.clear(item.id)
                    items = items.map { if (it.id == fresh.id) fresh else it }
                    if (last == item.id) last = null
                    notice = "Торрент готов к повторной загрузке"
                }.onFailure { notice = "Не удалось подтвердить отсутствие файлов" }
                version++
                refreshFiles()
            }
        }
    }

    fun schedule(ids: List<String>) {
        val available = items.filterNot { it.complete || it.id == active || it.id == removing }.map { it.id }.toSet()
        queue = ids.distinct().filter { it in available }
        prefs.edit().putString("queue", queue.joinToString(",")).apply()
        version++
    }

    fun dequeue(id: String) = schedule(queue - id)

    fun begin(id: String): Item? {
        val item = items.find { it.id == id && !it.complete && it.id != removing } ?: return null
        active = id
        last = id
        stopping = false
        progress = Progress("Подготовка", item.verified)
        dequeue(id)
        return item
    }

    fun requestStop() {
        if (running) {
            stopping = true
            version++
        }
    }

    fun finish(item: Item, p: Progress) {
        items = items.map {
            if (it.id == item.id) it.copy(verified = p.verified, complete = p.complete) else it
        }
        active = null
        stopping = false
        progress = p
        version++
        if (p.complete) refreshFiles()
    }
}
