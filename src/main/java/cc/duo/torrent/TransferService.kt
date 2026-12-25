package cc.duo.torrent

import android.app.Service
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock.elapsedRealtime
import java.util.concurrent.Executors

class TransferService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var transfer: Transfer? = null
    @Volatile private var stopRequested = false
    private var timedOut = false
    private var lastNotification = 0L
    private val notifications by lazy { TransferNotifications(this) }
    private var remaining = 0L
    private var cellRemaining = 0L
    private var options = Options()
    private var wakeLock: PowerManager.WakeLock? = null
    private var renewAt = 0L

    override fun onBind(intent: Intent?) = null

    // A user-started socket transfer and its verification can continue with the
    // display off. A stalled worker cannot extend this lease without progress events.
    private fun keepAwake(now: Long) {
        if (stopRequested || now < renewAt) return
        val lock = wakeLock ?: getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DuoTorrent:Transfer")
            .apply { setReferenceCounted(false) }.also { wakeLock = it }
        lock.acquire(5 * 60_000L)
        renewAt = now + 4 * 60_000L
    }

    private fun releasePower() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        renewAt = 0
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == PAUSE) {
            stop()
            return START_NOT_STICKY
        }
        if (Client.running) return START_NOT_STICKY
        val item = intent?.getStringExtra(ITEM)?.let(Client::begin)
        if (item == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        options = Client.options
        remaining = options.budgetMiB * 1048576L
        cellRemaining = options.cellMiB * 1048576L
        stopRequested = false
        timedOut = false
        try {
            startForeground(TransferNotifications.ACTIVE, notifications.ongoing(item, Client.progress))
        } catch (_: IllegalStateException) {
            Client.finish(item, Progress("Пуск отложен Android", item.verified))
            Client.notice = "Android ограничил фоновую работу. Запустите загрузку из открытого приложения."
            stopSelf()
            return START_NOT_STICKY
        }
        launch(item)
        return START_NOT_STICKY
    }

    private fun launch(item: Item) {
        val config = options
        val total = remaining
        val mobile = cellRemaining
        notifications.clear(item.id)
        lastNotification = elapsedRealtime()
        keepAwake(lastNotification)
        worker.execute {
            var latest = Progress("Пауза", item.verified)
            try {
                val meta = Library(applicationContext).read(item.id)
                val job = Transfer(applicationContext, meta, config, total, mobile) { p ->
                    latest = p
                    Client.main.post {
                        if (Client.active != item.id) return@post
                        Client.progress = p
                        val now = elapsedRealtime()
                        if (!stopRequested && !p.complete && (p.elapsed == 0L || now - lastNotification >= 1500)) {
                            keepAwake(now)
                            notifications.update(item, p)
                            lastNotification = now
                        }
                    }
                }
                transfer = job
                if (stopRequested) job.stopped = true
                job.run()
            } catch (_: Exception) {
                latest = latest.copy(message = "Ошибка · пауза", online = 0, complete = false,
                    wifiRate = 0, cellRate = 0, wifiPeers = 0, cellPeers = 0)
                Client.main.post { Client.notice = "Проверьте доступ к сети и свободное место в «Загрузках»." }
            } finally {
                transfer = null
                val result = latest
                Client.main.post { advance(item, result) }
            }
        }
    }

    private fun advance(item: Item, result: Progress) {
        val outcome = if (timedOut && !result.complete) {
            result.copy(message = "Android ограничил время фоновой загрузки")
        } else result
        Client.finish(item, outcome)
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            // Aggregate counters only. Keep names, identifiers and network addresses private.
            val counters = with(outcome) {
                "ms=$elapsed verified=$verified requested=$requested mobileRequested=$cellRequested " +
                    "wifi=$wifi $wifiLinks cell=$cell $cellLinks released=$returned bad=$rejected " +
                    "peak=$peak parallel=$parallel completed=$complete relay=$relay"
            }
            getSharedPreferences("debug", MODE_PRIVATE).edit().putString("last", counters).apply()
        }
        // The entire queue shares the two request budgets. Zero in the engine
        // means unlimited, so never pass a spent limit as zero.
        val totalSpent = remaining > 0 && result.requested >= remaining
        if (remaining > 0) remaining -= result.requested
        if (cellRemaining > 0) {
            cellRemaining -= result.cellRequested
            if (cellRemaining <= 0 || result.cellCapped) {
                options = options.copy(mask = options.mask and 1)
                cellRemaining = 0
            }
        }
        val limited = totalSpent || options.mask == 0
        if (outcome.complete) {
            notifications.completed(item, limited && Client.queue.isNotEmpty())
        } else if (timedOut || !stopRequested) {
            notifications.interrupted(item, outcome.message)
        }
        if (!stopRequested && outcome.complete && Client.queue.isNotEmpty()) {
            if (limited) {
                Client.notice = "Очередь остановлена по лимиту сеанса"
            } else {
                val next = Client.begin(Client.queue.first())
                if (next != null) {
                    notifications.update(next, Client.progress)
                    launch(next)
                    return
                }
            }
        }
        releasePower()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stop() {
        stopRequested = true
        Client.requestStop()
        transfer?.stopped = true
        if (!Client.running) {
            stopSelf()
        } else if (!timedOut) {
            Client.items.find { it.id == Client.active }?.let { notifications.update(it, Client.progress) }
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        timedOut = true
        stop()
        releasePower()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopRequested = true
        transfer?.stopped = true
        releasePower()
        worker.shutdown()
        super.onDestroy()
    }

    companion object {
        const val ITEM = "item"
        const val PAUSE = "cc.duo.torrent.PAUSE"
        const val SHOW = "cc.duo.torrent.SHOW"
    }
}
