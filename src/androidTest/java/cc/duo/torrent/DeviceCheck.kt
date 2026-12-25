package cc.duo.torrent

import android.app.Activity
import android.app.Instrumentation
import android.app.NotificationManager
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock.elapsedRealtime
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Two local BitTorrent peers, with separate physical network handles. No public swarm. */
class DeviceCheck : Instrumentation() {
    private val stride = 256 * 1024
    private val data = ByteArray(4 * 1024 * 1024 - 93) { (it * 31 + it / 8192).toByte() }
    private val seen = ConcurrentHashMap.newKeySet<Long>()
    private val ready = CountDownLatch(2)

    private var mode: String? = null

    override fun onCreate(arguments: Bundle?) {
        mode = arguments?.getString("mode")
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = runCatching {
            when (mode) {
                "https" -> probe()
                "throughput" -> probe(2 * 1024 * 1024)
                "notifications" -> notifications()
                "pair" -> android.util.Base64.encodeToString(PhoneKey.publicKey(PhoneKey.open()),
                    android.util.Base64.NO_WRAP)
                "traffic" -> traffic()
                "slow" -> verify()
                null -> verify()
                else -> error("Unknown check")
            }
        }
        val report = result.getOrElse { it.stackTraceToString() }
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString("stream", report + "\n") })
    }

    // Explicit, opt-in measurement. The normal device check never contacts a server.
    private fun probe(length: Int = 128 * 1024): String {
        val manager = checkNotNull(targetContext.getSystemService(ConnectivityManager::class.java))
        val uid = android.os.Process.myUid()
        val before = android.net.TrafficStats.getUidRxBytes(uid)
        val sent = android.net.TrafficStats.getUidTxBytes(uid)
        val lengths = listOf(length, length)
        val reports = Networks(manager, 3, false).use { paths ->
            val start = elapsedRealtime()
            while ((paths.current(0) == null || paths.current(1) == null) && elapsedRealtime() - start < 12000) {
                Thread.sleep(100)
            }
            val workers = Executors.newFixedThreadPool(2)
            try {
                lengths.mapIndexed { lane, size ->
                    workers.submit<String> {
                        val label = listOf("wifi", "cell")[lane]
                        runCatching {
                            val network = checkNotNull(paths.current(lane))
                            val url = java.net.URL("https://speed.cloudflare.com/__down?bytes=$size")
                            val time = elapsedRealtime()
                            val connection = network.openConnection(url, java.net.Proxy.NO_PROXY)
                                as javax.net.ssl.HttpsURLConnection
                            try {
                                connection.connectTimeout = 5000
                                connection.readTimeout = 6500
                                connection.instanceFollowRedirects = false
                                connection.useCaches = false
                                val code = connection.responseCode
                                val first = elapsedRealtime() - time
                                val bytes = if (code == 200) connection.inputStream.limited(size).size else 0
                                val ms = elapsedRealtime() - time
                                check(paths.current(lane) == network)
                                "$label HTTPS $code, bytes=$bytes, headersMs=$first, elapsedMs=$ms"
                            } finally {
                                connection.disconnect()
                            }
                        }.getOrElse { "$label ${it.javaClass.simpleName}" }
                    }
                }.map { it.get(25, TimeUnit.SECONDS) }
            } finally {
                workers.shutdownNow()
            }
        }
        return "UID before rx=$before tx=$sent. " + reports.joinToString(". ")
    }

    private fun traffic(): String {
        val uid = android.os.Process.myUid()
        return "UID rx=${android.net.TrafficStats.getUidRxBytes(uid)} tx=${android.net.TrafficStats.getUidTxBytes(uid)}"
    }

    private fun fixture(): ByteArray {
        val name = "duo-test-${System.nanoTime()}.bin"
        val hashes = (data.indices step stride).fold(byteArrayOf()) { bytes, pos ->
            bytes + MessageDigest.getInstance("SHA-1")
                .digest(data.copyOfRange(pos, minOf(data.size, pos + stride)))
        }
        val prefix = "d4:infod6:lengthi${data.size}e4:name${name.length}:$name" +
            "12:piece lengthi${stride}e6:pieces${hashes.size}:"
        return prefix.toByteArray() + hashes + "7:privatei1eee".toByteArray()
    }

    private fun waitFor(description: String, condition: () -> Boolean) {
        val deadline = elapsedRealtime() + 12000
        while (!condition()) {
            check(elapsedRealtime() < deadline) { "Timed out: $description" }
            Thread.sleep(100)
        }
    }

    private fun onMain(condition: () -> Boolean): Boolean {
        var result = false
        runOnMainSync { result = condition() }
        return result
    }

    // Use private fixtures without trackers. Even the intentionally incomplete
    // one cannot announce to a tracker, use DHT, or contact any remote peer.
    private fun notifications(): String {
        val app = targetContext
        val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
        val library = Library(app)
        val items = mutableListOf<Item>()
        val prefs = app.getSharedPreferences("options", 0)
        check(prefs.getString("queue", "").isNullOrEmpty()) { "Existing queue" }
        fun start(item: Item) {
            app.startForegroundService(Intent(app, TransferService::class.java)
                .putExtra(TransferService.ITEM, item.id))
        }
        fun active() = manager.activeNotifications.firstOrNull { it.id == TransferNotifications.ACTIVE }
        fun completed(item: Item) = manager.activeNotifications.firstOrNull {
            it.tag == item.id && it.notification.channelId == TransferNotifications.COMPLETED
        }
        try {
            repeat(3) { idx ->
                val raw = fixture()
                val meta = Metadata(raw)
                check(meta.privateTorrent && meta.trackers.isEmpty())
                items += library.store(raw)
                if (idx > 0) Storage(app, meta).use { storage ->
                    val buffer = ByteBuffer.allocateDirect(stride)
                    repeat(meta.count) { i ->
                        buffer.clear()
                        buffer.put(data, i * stride, meta.size(i)).flip()
                        check(storage.commit(i, buffer))
                    }
                }
            }
            val activity = startActivitySync(Intent(app, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            waitFor("catalog") { onMain { Client.ready } }
            check(onMain { Client.queue.isEmpty() && !Client.running })
            start(items.first())
            waitFor("ongoing") { active()?.isOngoing == true && onMain { Client.progress.elapsed > 0 } }
            val pause = checkNotNull(active()).notification.actions.single()
            check(pause.title == "Пауза")
            pause.actionIntent.send()
            waitFor("paused") { active() == null && onMain { !Client.running } }
            check(manager.activeNotifications.none { it.tag == items.first().id })
            runOnMainSync { Client.schedule(listOf(items.last().id)) }
            start(items[1])
            val done = items.drop(1)
            waitFor("two results") {
                done.all { completed(it) != null } && active() == null &&
                    onMain { !Client.running && Client.queue.isEmpty() && !Client.scanning }
            }
            val files = library.files(done.map { it.copy(complete = true) })
            check(files.size == 2)
            for (file in files) {
                val actual = checkNotNull(app.contentResolver.openInputStream(file.uri)).use { it.readBytes() }
                check(actual.contentEquals(data))
            }
            for (item in done) {
                val result = checkNotNull(completed(item)).notification
                check(result.actions.single().title == "К файлам")
                result.actions.single().actionIntent.send()
                waitFor("open completed item") {
                    val root = uiAutomation.rootInActiveWindow
                    root?.packageName == app.packageName &&
                        root.findAccessibilityNodeInfosByText("Содержимое").isNotEmpty() &&
                        root.findAccessibilityNodeInfosByText(item.name).isNotEmpty()
                }
            }
            val renamed = "renamed-" + files.first().name
            library.rename(files.first(), renamed)
            check(library.files(done.map { it.copy(complete = true) }).any { it.name == renamed })
            runOnMainSync { activity.finish() }
            return "OK ongoing, pause, two queued completions, two file links, byte comparison and rename"
        } finally {
            if (onMain { items.any { it.id == Client.active } }) {
                app.startService(Intent(app, TransferService::class.java).setAction(TransferService.PAUSE))
                waitFor("cleanup") { onMain { !Client.running } }
            }
            if (onMain { Client.ready && Client.queue.any { id -> items.any { it.id == id } } }) {
                runOnMainSync { Client.schedule(Client.queue - items.map { it.id }.toSet()) }
            }
            items.forEach { item ->
                manager.cancel(item.id, 2)
                library.remove(library.item(library.read(item.id)), true)
            }
        }
    }

    private fun serve(socket: Socket, wait: Long) = socket.use {
        it.soTimeout = 16000
        it.tcpNoDelay = true
        val input = DataInputStream(it.getInputStream())
        val output = DataOutputStream(it.getOutputStream())
        val hello = ByteArray(68)
        input.readFully(hello)
        hello[48] = 87
        ready.countDown()
        check(ready.await(5, TimeUnit.SECONDS))
        output.write(hello)
        output.write(byteArrayOf(0, 0, 0, 3, 5, -1, -1, 0, 0, 0, 1, 1))
        var trickle = mode == "slow" && wait == 7L
        while (true) {
            val size = try { input.readInt() } catch (_: java.io.EOFException) { break }
            val id = input.readByte().toInt()
            if (id == 2) continue
            check(id == 6 && size == 13)
            val index = input.readInt()
            val offset = input.readInt()
            val count = input.readInt()
            val pos = stride * index + offset
            check(seen.add(pos.toLong())) { "Repeated offset $pos" }
            Thread.sleep(wait)
            val block = ByteBuffer.allocate(count + 13)
                .putInt(count + 9).put(7).putInt(index).putInt(offset).put(data, pos, count)
            if (trickle) {
                // Longer than the no-data deadline, but valid bytes keep arriving.
                repeat(3) { part ->
                    output.write(block.array(), part * 4096, 4096)
                    Thread.sleep(3200)
                }
                output.write(block.array(), 12288, block.capacity() - 12288)
                trickle = false
            } else output.write(block.array())
        }
    }

    private fun verify(): String {
        val meta = Metadata(fixture())
        val manager = checkNotNull(targetContext.getSystemService(ConnectivityManager::class.java))
        Networks(manager, 3, false).use { paths ->
            val start = elapsedRealtime()
            while ((paths.current(0) == null || paths.current(1) == null) && elapsedRealtime() - start < 15000) {
                Thread.sleep(100)
            }
            val wifi = checkNotNull(paths.current(0)).networkHandle
            val cell = checkNotNull(paths.current(1)).networkHandle
            check(wifi != cell)
            val workers = Executors.newFixedThreadPool(2)
            val loopback = InetAddress.getAllByName("localhost").first { it is java.net.Inet4Address }
            val server = ServerSocket(0, 4, loopback)
            server.soTimeout = 8000
            val seeds = listOf(2L, 7L).map { delay -> workers.submit { serve(server.accept(), delay) } }
            val storage = Storage(targetContext, meta)
            try {
                val ep = ByteBuffer.allocate(18).putLong(0).putInt(65535).put(loopback.address)
                    .putShort(server.localPort.toShort()).array()
                val ptr = Native.create(meta.length, stride, ByteArray(meta.count), 0, meta.hash,
                    ByteArray(40), 1, false, 0)
                var stats: LongArray
                try {
                    var written = 0
                    do {
                        check(elapsedRealtime() - start < 30000) { "Timed out, received $written" }
                        stats = Native.step(ptr, wifi, cell, ep)
                        val i = stats[6].toInt()
                        if (i < 0) continue
                        check(storage.commit(i, Native.buffer(ptr, i)))
                        Native.finish(ptr, i, true)
                        written += meta.size(i)
                    } while (written < data.size)
                } finally {
                    Native.close(ptr)
                }
                seeds.forEach { it.get(5, TimeUnit.SECONDS) }
                check(stats[0] > 0 && stats[1] > 0 && stats[0] + stats[1] == meta.length)
                check(stats[4] == meta.length && stats[5] == 0L)
                check(stats[13] == 1L && stats[14] == 1L && stats[15] + stats[16] == 0L)
                check(seen.size == 256)
                storage.close()
                Storage(targetContext, meta).use { reopened ->
                    check(reopened.restore { true }.all { it.toInt() == 1 })
                    reopened.publish()
                    val file = checkNotNull(reopened.firstUri)
                    val content = targetContext.contentResolver.openInputStream(file)!!.use { it.readBytes() }
                    check(data.contentEquals(content))
                }
                return "OK loopback with two handles, bytes=${stats[0]}+${stats[1]}, " +
                    "unique=${seen.size}, returned=${stats[5]}, verified=${meta.count}, published and compared"
            } finally {
                server.close()
                workers.shutdownNow()
                storage.close()
                storage.firstUri?.let { targetContext.contentResolver.delete(it, null, null) }
                targetContext.deleteSharedPreferences(meta.hash.hex())
                File(targetContext.filesDir, meta.hash.hex() + ".map").delete()
            }
        }
    }
}
