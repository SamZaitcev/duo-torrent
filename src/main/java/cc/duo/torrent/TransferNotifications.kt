package cc.duo.torrent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

internal class TransferNotifications(private val context: Context) {
    private val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))

    init {
        // Preserve the original channel ID so upgrades keep the user's sound settings.
        manager.createNotificationChannels(listOf(
            NotificationChannel(TRANSFERS, "Ход загрузки", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Скорость, прогресс и остановка очереди"
                setShowBadge(false)
            },
            NotificationChannel(COMPLETED, "Загрузка завершена", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Файлы раздачи проверены и сохранены"
            },
        ))
    }

    fun enabled(channel: String) = manager.areNotificationsEnabled() &&
        (manager.getNotificationChannel(channel)?.importance ?: 0) > NotificationManager.IMPORTANCE_NONE

    private fun open(item: Item): PendingIntent {
        // Extras alone don't distinguish pending intents when several downloads finish.
        val intent = Intent(context, MainActivity::class.java).apply {
            action = TransferService.SHOW
            identifier = item.id
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivity(context, 0, intent, FLAGS)
    }

    private fun base(item: Item, channel: String, icon: Int, title: String): Notification.Builder {
        val public = Notification.Builder(context, channel)
            .setSmallIcon(icon)
            .setContentTitle("DUO Torrent")
            .setContentText(title)
            .build()
        return Notification.Builder(context, channel)
            .setSmallIcon(icon)
            .setColor(0xffc93b0a.toInt())
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setContentIntent(open(item))
    }

    fun ongoing(item: Item, p: Progress): Notification {
        val percent = (100.0 * p.verified / item.size).toInt().coerceIn(0, 100)
        val pause = PendingIntent.getService(context, 0,
            Intent(context, TransferService::class.java).setAction(TransferService.PAUSE), FLAGS)
        val speed = p.wifiRate + p.cellRate
        val status = when {
            Client.stopping -> "Сохранение прогресса"
            speed > 0 -> "${amount(speed)}/с"
            else -> p.message
        }
        val progress = "$percent% · ${amount(p.verified)} из ${amount(item.size)}"
        val eta = if (speed > 0 && p.verified < item.size && !Client.stopping) {
            " · ${remainingTime((item.size - p.verified) / speed)}"
        } else ""
        val info = buildString {
            appendLine(progress)
            append("$status$eta")
            if (!Client.stopping && p.elapsed > 0) {
                append("\nWi-Fi · ${amount(p.wifiRate)}/с")
                val mobile = if (p.relay == null) "Моб." else "Сервер"
                append("    $mobile · ${amount(p.cellRate)}/с")
                if (p.relay != null && p.cellRate == 0L) append("\n${p.relay}")
                append("\nПиров · ${p.wifiPeers + p.cellPeers}")
                append("    В очереди · ${Client.queue.size}")
            }
        }
        val builder = base(item, TRANSFERS, R.drawable.notice, "Идёт загрузка")
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setContentTitle(item.name)
            .setContentText("$status · $progress")
            .setStyle(Notification.BigTextStyle().bigText(info))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setProgress(100, percent, false)
        if (!Client.stopping) {
            builder.addAction(Notification.Action.Builder(null, "Пауза", pause).build())
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    fun update(item: Item, p: Progress) {
        if (enabled(TRANSFERS)) manager.notify(ACTIVE, ongoing(item, p))
    }

    fun completed(item: Item, queueLimited: Boolean) {
        if (!enabled(COMPLETED)) return
        val summary = "${fileCount(item.entries.size)} · ${amount(item.size)} · Download/DUO"
        val status = if (queueLimited) "\nОчередь остановлена по лимиту сеанса" else ""
        val done = base(item, COMPLETED, R.drawable.check, "Загрузка завершена")
            .setContentTitle("Загрузка завершена")
            .setContentText(item.name)
            .setStyle(Notification.BigTextStyle().bigText("${item.name}\n$summary$status"))
            .setAutoCancel(true)
            .addAction(Notification.Action.Builder(null, "К файлам", open(item)).build())
            .build()
        // The foreground notification is removed on stop. This one belongs to the item.
        manager.notify(item.id, RESULT, done)
    }

    fun interrupted(item: Item, reason: String) {
        if (!enabled(TRANSFERS)) return
        val note = base(item, TRANSFERS, R.drawable.pause, "Загрузка приостановлена")
            .setContentTitle("Загрузка приостановлена")
            .setContentText(reason)
            .setStyle(Notification.BigTextStyle().bigText("${item.name}\n$reason"))
            .setAutoCancel(true)
            .build()
        manager.notify(item.id, RESULT, note)
    }

    fun clear(id: String) = manager.cancel(id, RESULT)

    companion object {
        const val ACTIVE = 1
        const val TRANSFERS = "downloads"
        const val COMPLETED = "completed"
        private const val RESULT = 2
        private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    }
}

internal fun remainingTime(seconds: Long) = when {
    seconds >= 3600 -> "Осталось около ${seconds / 3600} ч ${seconds / 60 % 60} мин"
    seconds >= 60 -> "Осталось около ${seconds / 60} мин"
    else -> "Осталось меньше минуты"
}
