package cc.duo.torrent

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock.elapsedRealtime
import android.os.SystemClock.uptimeMillis
import android.os.ParcelFileDescriptor
import android.util.AtomicFile
import java.io.File
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

internal data class Options(
    val mask: Int = 1,
    val roaming: Boolean = false,
    val maxPeers: Int = 24,
    val budgetMiB: Int = 0,
    val cellMiB: Int = 0,
    val relayEnabled: Boolean = false,
    val relayOrigin: String = "",
) {
    val directMask get() = if (relayEnabled) mask and 1 else mask
    fun downloadMask(privateTorrent: Boolean, stride: Int): Int =
        if (privateTorrent || stride % 16384 != 0) directMask else mask
}

internal data class Connections(val attempts: Long, val handshakes: Long, val timeouts: Long)

// Five one-second intervals. Use actual elapsed time even if a sample is delayed.
internal class RateWindow(start: Long) {
    private val times = LongArray(5) { start }
    private val bytes = LongArray(5)
    private var cursor = 0

    fun sample(now: Long, received: Long): Long {
        val rate = (received - bytes[cursor]) * 1000 / (now - times[cursor]).coerceAtLeast(1)
        times[cursor] = now
        bytes[cursor] = received
        cursor = (cursor + 1) % times.size
        return rate
    }
}

internal data class Progress(
    val message: String = "Готово к загрузке",
    val verified: Long = 0,
    val wifi: Long = 0,
    val cell: Long = 0,
    val online: Int = 0,
    val wifiPeers: Int = 0,
    val cellPeers: Int = 0,
    val sources: Int = 0,
    val requested: Long = 0,
    val returned: Long = 0,
    val rejected: Int = 0,
    val wifiLinks: Connections = Connections(0, 0, 0),
    val cellLinks: Connections = Connections(0, 0, 0),
    val complete: Boolean = false,
    val peak: Long = 0,
    val parallel: Int = 0,
    val elapsed: Long = 0,
    val cellCapped: Boolean = false,
    val cellRequested: Long = 0,
    val wifiRate: Long = 0,
    val cellRate: Long = 0,
    val relay: String? = null,
)

internal object Native {
    init { System.loadLibrary("swarm") }
    external fun create(length: Long, stride: Int, resume: ByteArray, budget: Long,
                        hash: ByteArray, ids: ByteArray, maxPeers: Int, exchange: Boolean,
                        cellBudget: Long): Long
    external fun checkpoint(ptr: Long, fd: Int, save: Boolean): Boolean
    external fun exchange(ptr: Long): ByteArray?
    external fun reserve(ptr: Long, limit: Int): LongArray?
    external fun accept(ptr: Long, block: ByteArray): Boolean
    external fun cancelRange(ptr: Long)
    external fun step(ptr: Long, wifi: Long, cell: Long, peers: ByteArray): LongArray
    external fun buffer(ptr: Long, index: Int): ByteBuffer
    external fun finish(ptr: Long, index: Int, valid: Boolean)
    external fun close(ptr: Long)
}

internal class Transfer(
    private val context: Context,
    private val meta: Metadata,
    private val options: Options,
    private val remaining: Long,
    private val cellRemaining: Long,
    private val publish: (Progress) -> Unit,
) {
    private val pool = PeerPool()
    private val partial = AtomicFile(File(context.filesDir, meta.hash.hex() + ".partial"))
    private val ids = ByteArray(40).also { ids ->
        SecureRandom().nextBytes(ids)
        for (i in 0..1) "-DT0100-".toByteArray().copyInto(ids, i * 20)
    }
    private var state = Progress()
    @Volatile private var verified = 0L
    @Volatile var stopped = false

    fun run() {
        Storage(context, meta).use { storage ->
            if (storage.complete) {
                publish(Progress("Сохранено в Download/DUO", meta.length, complete = true))
                return
            }
            val saved = storage.downloaded
            var lastCheck = elapsedRealtime()
            if (saved > 0) publish(Progress("Проверка сохранённых частей", saved))
            val resume = storage.restore(onChecked = { checked ->
                val now = elapsedRealtime()
                if (now - lastCheck >= 1600 && saved > 0) {
                    publish(Progress("Проверка · ${checked * 100 / saved}%", saved))
                    lastCheck = now
                }
            }) { !stopped }
            verified = storage.downloaded
            if (stopped) {
                publish(Progress("Пауза", verified))
                return
            }
            if (verified < meta.length) {
                val manager = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
                val enabled = options.downloadMask(meta.privateTorrent, meta.stride)
                if (enabled == 0) {
                    publish(Progress("Сервер недоступен для этой раздачи · включите Wi-Fi", verified))
                    return
                }
                Networks(manager, enabled, options.roaming).use { networks ->
                    download(storage, resume, networks)
                }
            }
            if (verified == meta.length) {
                publish(state.copy(message = "Сохранение файлов", verified = verified, online = 0,
                    wifiRate = 0, cellRate = 0, wifiPeers = 0, cellPeers = 0))
                storage.publish()
                partial.delete()
                state = state.copy(message = "Сохранено в Download/DUO", complete = true)
            }
            publish(state.copy(verified = verified, online = 0, wifiPeers = 0, cellPeers = 0,
                wifiRate = 0, cellRate = 0))
        }
    }

    private fun download(storage: Storage, resume: ByteArray, networks: Networks) {
        val ptr = Native.create(meta.length, meta.stride, resume, remaining,
            meta.hash, ids, options.maxPeers, !meta.privateTorrent, cellRemaining)
        val active = arrayOfNulls<Network>(2)
        val discovery = arrayOfNulls<Discovery>(2)
        val writer = Executors.newSingleThreadExecutor()
        val writing = ArrayDeque<Pair<Int, Future<Boolean>>>()
        var rejected = 0
        val start = elapsedRealtime()
        // Deep sleep should not consume the peer inactivity timeout.
        var lastData = uptimeMillis()
        var sample = start
        val wifiWindow = RateWindow(start)
        val cellWindow = RateWindow(start)
        var wifi = 0L
        var cell = 0L
        var wifiRate = 0L
        var cellRate = 0L
        var peak = 0L
        var parallel = 0
        var lastUpdate = 0L
        var reason = "Пауза"
        var cellCapped = false
        var relay: RelayClient? = null
        var webLinks = Connections(0, 0, 0)

        fun collect(wait: Boolean) {
            while (writing.isNotEmpty() && (wait || writing.first.second.isDone)) {
                val (index, future) = writing.removeFirst()
                val ok = future.get()
                Native.finish(ptr, index, ok)
                if (ok) verified += meta.size(index) else rejected++
            }
        }

        try {
            if (partial.baseFile.exists()) partial.openRead().use { file ->
                ParcelFileDescriptor.dup(file.fd).use { Native.checkpoint(ptr, it.fd, false) }
            }
            while (!stopped && verified < meta.length) {
                collect(false)
                if (verified == meta.length) break
                var mask = 0
                for (i in 0..1) {
                    val network = if (i == 1 && cellCapped) null else networks.current(i)
                    if (network != null) mask = mask or (1 shl i)
                    if (network == active[i]) continue
                    discovery[i]?.close()
                    active[i] = network
                    if (i == 1 && options.relayEnabled) {
                        relay?.close()
                        relay?.drain(ptr)
                        Native.cancelRange(ptr)
                        relay = network?.let { RelayClient(it, meta, options.relayOrigin) }
                        continue
                    }
                    discovery[i] = network?.let {
                        Discovery(it, meta, ids.copyOfRange(i * 20, i * 20 + 20), pool) {
                            meta.length - verified
                        }
                    }
                }
                relay?.pump(ptr)
                val web = relay
                if (web != null) webLinks = Connections(web.requests, web.responses, 0)
                val result = Native.step(ptr, active[0]?.networkHandle ?: 0,
                    if (options.relayEnabled) 0 else active[1]?.networkHandle ?: 0, pool.drain())
                repeat(result[10].toInt()) {
                    Native.exchange(ptr)?.let { pool.exchange(it) }
                }
                if (result[11] != 0L && !cellCapped) {
                    cellCapped = true
                    networks.release(1)
                }
                val now = elapsedRealtime()
                if (now - sample >= 1000) {
                    wifiRate = wifiWindow.sample(now, result[0])
                    cellRate = cellWindow.sample(now, result[1])
                    val delta = (result[0] - wifi) + (result[1] - cell)
                    peak = maxOf(peak, delta * 1000 / (now - sample))
                    if (result[0] > wifi && result[1] > cell) parallel++
                    sample = now
                    wifi = result[0]
                    cell = result[1]
                }
                val awake = uptimeMillis()
                if (result[0] + result[1] > state.wifi + state.cell) lastData = awake
                val index = result[6].toInt()
                if (index >= 0) {
                    val buffer = Native.buffer(ptr, index)
                    writing.addLast(index to writer.submit(Callable { storage.commit(index, buffer) }))
                }
                val message = when {
                    mask == 0 -> "Ожидание сети"
                    web?.connected == true -> "Загрузка · Сервер"
                    web != null && mask == 2 -> web.error ?: "Подключение к серверу"
                    result[2] + result[3] == 0L && pool.count.get() == 0 -> "Поиск пиров"
                    result[2] + result[3] == 0L -> "Подключение к пирам"
                    awake - lastData > 5000 -> "Ожидание данных"
                    else -> "Загрузка"
                }
                state = Progress(message, verified, result[0], result[1], mask, result[2].toInt(),
                    result[3].toInt(), pool.count.get(), result[4], result[5], rejected,
                    Connections(result[8], result[13], result[15]),
                    if (options.relayEnabled) webLinks else Connections(result[9], result[14], result[16]),
                    peak = peak, parallel = parallel, elapsed = now - start,
                    cellCapped = cellCapped, cellRequested = result[12],
                    wifiRate = if (mask and 1 != 0) wifiRate else 0,
                    cellRate = if (mask and 2 != 0 && !cellCapped) cellRate else 0,
                    relay = when {
                        !options.relayEnabled -> null
                        cellCapped -> "Лимит"
                        meta.privateTorrent || meta.stride % 16384 != 0 -> "Только Wi-Fi"
                        web == null -> "Нет сети"
                        web.error != null -> web.error
                        web.connected -> "Сервер · HTTPS"
                        else -> "Сервер · подключение"
                    })
                if (now - lastUpdate >= 400) {
                    publish(state)
                    lastUpdate = now
                }
                if (web?.error != null && mask == 2) {
                    reason = web.error ?: "Сервер недоступен"
                    break
                }
                if (cellCapped && options.mask == 2) {
                    reason = "Достигнут мобильный лимит"
                    break
                }
                if (result[7] != 0L) {
                    reason = "Достигнут лимит сеанса"
                    break
                }
                if (rejected >= 8) {
                    reason = "Слишком много повреждённых частей"
                    break
                }
                if (awake - lastData > 180000) {
                    reason = "Нет данных 3 минуты · пауза"
                    break
                }
            }
            // Stop the remote sender before waiting on disk. Completed network
            // blocks still in the queue belong in the same resume checkpoint.
            relay?.let { web ->
                web.close()
                state = state.copy(cell = state.cell + web.drain(ptr))
                Native.cancelRange(ptr)
            }
            relay = null
            collect(true)
            if (verified < meta.length) {
                val file = partial.startWrite()
                try {
                    ParcelFileDescriptor.dup(file.fd).use { check(Native.checkpoint(ptr, it.fd, true)) }
                    partial.finishWrite(file)
                } catch (e: Exception) {
                    partial.failWrite(file)
                    throw e
                }
            }
            state = state.copy(message = reason, rejected = rejected)
        } finally {
            relay?.close()
            discovery.forEach { it?.close() }
            // Direct buffers refer to C++ allocations, including on an I/O failure.
            writer.shutdown()
            while (!writer.awaitTermination(1, TimeUnit.SECONDS)) { /* drain before freeing */ }
            Native.close(ptr)
        }
    }
}
