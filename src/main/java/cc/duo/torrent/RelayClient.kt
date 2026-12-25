package cc.duo.torrent

import android.net.Network
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.Closeable
import java.io.DataInputStream
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection

// Accept an HTTPS origin only. Never take credentials, a path or a redirect from the user.
internal fun relayOrigin(input: String): String? {
    val url = runCatching { URI(input.trim()).parseServerAuthority() }.getOrNull() ?: return null
    val host = url.host?.lowercase() ?: return null
    if (!url.scheme.equals("https", true) || url.rawUserInfo != null ||
        url.rawQuery != null || url.rawFragment != null || url.rawPath !in listOf("", "/") ||
        host.length > 253 || '.' !in host || host.endsWith('.') || host.endsWith(".local") ||
        !host.substringAfterLast('.').first().isLetter() || url.rawAuthority.endsWith(':') ||
        (url.port != -1 && url.port !in 1..65535)) return null
    return if (url.port in listOf(-1, 443)) "https://$host" else "https://$host:${url.port}"
}

// Use a signed, fixed identifier. Never forward a URL, query string or passkey.
internal fun Metadata.relayTracker(): String {
    return if (!privateTorrent && "http://bt2.t-ru.org/ann" in trackers) "tru2" else "none"
}

internal object PhoneKey {
    private const val ALIAS = "duo-range-v1"

    @Synchronized fun open(): KeyStore {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(ALIAS)) {
            val generator = KeyPairGenerator.getInstance("EC", "AndroidKeyStore")
            generator.initialize(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256).build())
            generator.generateKeyPair()
        }
        return store
    }

    fun publicKey(store: KeyStore) = store.getCertificate(ALIAS).publicKey.encoded
    fun sign(store: KeyStore, value: String): String {
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(store.getKey(ALIAS, null) as PrivateKey)
        signer.update(value.toByteArray())
        return Base64.encodeToString(signer.sign(), Base64.NO_WRAP)
    }
}

// One HTTPS request at a time. Only the transfer thread can touch the native picker.
// A disconnected worker has its own queue, so late bytes cannot enter another range.
internal class RelayClient(private val network: Network, private val meta: Metadata, origin: String) : Closeable {
    private val base = requireNotNull(relayOrigin(origin))
    private val worker = Executors.newSingleThreadExecutor()
    private val chunks = ArrayBlockingQueue<ByteArray>(64)
    private val key by lazy { PhoneKey.open() }
    private val fingerprint by lazy {
        MessageDigest.getInstance("SHA-256").digest(PhoneKey.publicKey(key)).hex()
    }
    private val nonce = Regex("[0-9a-f]{48}")
    private var next = ""
    @Volatile private var closed = false
    @Volatile private var busy = true
    @Volatile private var connection: HttpsURLConnection? = null
    @Volatile var error: String? = null
        private set
    @Volatile var connected = false
        private set
    var requests = 0L
        private set
    @Volatile var responses = 0L
        private set

    init {
        require(!meta.privateTorrent && meta.stride % 16384 == 0)
        run { next = challenge() }
    }

    private fun run(task: () -> Unit) {
        busy = true
        worker.execute {
            try {
                task()
            } catch (_: Exception) {
                if (!closed && error == null) error = "Сервер · ошибка HTTPS"
            } finally {
                busy = false
            }
        }
    }

    private fun open(path: String): HttpsURLConnection {
        val url = URL("$base/duo/v1/$path")
        val conn = network.openConnection(url, Proxy.NO_PROXY) as HttpsURLConnection
        connection = conn
        check(!closed)
        conn.connectTimeout = 6500
        conn.readTimeout = 21000
        conn.instanceFollowRedirects = false
        conn.useCaches = false
        conn.setRequestProperty("Accept-Encoding", "identity")
        conn.setRequestProperty("X-Duo-Key", fingerprint)
        return conn
    }

    private fun checkResponse(conn: HttpsURLConnection, status: Int) {
        val code = conn.responseCode
        if (code != status) {
            error = when (code) {
                403 -> "Сервер · телефон не привязан"
                409 -> "Сервер · поток занят"
                503 -> "Сервер · нет доступного пира"
                else -> "Сервер · HTTP $code"
            }
            error("HTTP")
        }
    }

    private fun challenge(): String {
        val c = open("challenge")
        try {
            checkResponse(c, 200)
            return c.inputStream.limited(48).decodeToString().also { check(nonce.matches(it)) }
        } finally {
            c.disconnect()
            connection = null
        }
    }

    private fun fetch(start: Long, end: Long) {
        val info = meta.hash.hex()
        val tracker = meta.relayTracker()
        val message = "DUO2\n$next\n$info\n${meta.length}\n${meta.stride}\n$start\n$end\n$tracker"
        val signature = PhoneKey.sign(key, message)
        val c = open("data")
        try {
            c.setRequestProperty("Range", "bytes=$start-$end")
            c.setRequestProperty("X-Duo-Id", info)
            c.setRequestProperty("X-Duo-Length", meta.length.toString())
            c.setRequestProperty("X-Duo-Piece", meta.stride.toString())
            c.setRequestProperty("X-Duo-Tracker", tracker)
            c.setRequestProperty("X-Duo-Nonce", next)
            c.setRequestProperty("X-Duo-Signature", signature)
            check(!closed)
            checkResponse(c, 206)
            var remaining = (end - start + 1).toInt()
            check(c.contentLength == remaining && c.getHeaderField("Content-Range") ==
                "bytes $start-$end/${meta.length}" && c.contentEncoding == null)
            next = checkNotNull(c.getHeaderField("X-Duo-Next"))
            check(nonce.matches(next))
            responses++
            connected = true
            DataInputStream(c.inputStream.buffered(65536)).use { input ->
                while (!closed && remaining > 0) {
                    val block = ByteArray(minOf(16384, remaining))
                    input.readFully(block)
                    chunks.put(block)
                    remaining -= block.size
                }
            }
        } finally {
            c.disconnect()
            connection = null
        }
    }

    fun drain(ptr: Long): Long {
        var saved = 0L
        while (true) {
            val data = chunks.poll() ?: break
            check(Native.accept(ptr, data))
            saved += data.size
        }
        return saved
    }

    fun pump(ptr: Long) {
        // Read busy before draining: publication of a completed fetch happens after
        // its last put. Never cancel pending ownership while bytes remain queued.
        val working = busy
        drain(ptr)
        if (working) return
        if (error != null) {
            Native.cancelRange(ptr)
            connected = false
            return
        }
        val range = Native.reserve(ptr, if (requests == 0L) 512 * 1024 else 4 * 1024 * 1024) ?: return
        requests++
        run { fetch(range[0], range[1]) }
    }

    override fun close() {
        closed = true
        worker.shutdownNow()
        runCatching { connection?.disconnect() }
    }
}
