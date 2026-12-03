package com.follow.clash

import android.os.SystemClock
import android.provider.Settings
import android.util.AtomicFile
import com.follow.clash.common.GlobalState
import com.google.gson.JsonParser
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.Proxy
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class OlcRtcTunnel {
    private val lock = Any()
    private val cacheLock = Mutex()
    private var generation = 0L
    @Volatile private var job: Job? = null
    @Volatile private var prefetch: Job? = null
    @Volatile private var process: Process? = null
    @Volatile private var ready = false
    @Volatile private var retryAt = 0L

    val isReady: Boolean get() = ready && process?.isAlive == true

    fun prefetch(subscription: String) {
        prefetch?.cancel()
        prefetch = GlobalState.launch(Dispatchers.IO) {
            try {
                clientConfig(subscription, null)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Fetch again when the transport is needed.
            }
        }
    }

    fun start(subscription: String, retryInterval: Long) = synchronized(lock) {
        if (job?.isActive == true || SystemClock.elapsedRealtime() < retryAt) return@synchronized
        val run = ++generation
        job = GlobalState.launch(Dispatchers.IO) {
            var child: Process? = null
            try {
                val context = GlobalState.application
                val device = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
                    ?: error("Android device ID unavailable")
                val config = clientConfig(subscription, device)
                ensureActive()
                synchronized(lock) {
                    if (generation != run) return@launch
                    val binary = File(context.applicationInfo.nativeLibraryDir, "libolcrtc.so")
                    child = ProcessBuilder(binary.absolutePath)
                        .directory(context.cacheDir)
                        .redirectErrorStream(true)
                        .start()
                    process = child
                }
                val current = requireNotNull(child)
                current.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(config) }
                current.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line ->
                        if (line == "OLCRTC_READY" || line == "OLCRTC_UNREADY") synchronized(lock) {
                            if (generation == run) ready = line == "OLCRTC_READY"
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                synchronized(lock) {
                    if (generation == run) GlobalState.log("olcRTC connection unavailable")
                }
            } finally {
                child?.destroy()
                synchronized(lock) {
                    if (generation == run) {
                        process = null
                        ready = false
                        retryAt = SystemClock.elapsedRealtime() + retryInterval
                    }
                }
            }
        }
    }

    suspend fun stop(clearPrefetch: Boolean = false) {
        if (clearPrefetch) {
            prefetch?.cancel()
            prefetch = null
        }
        val old = synchronized(lock) {
            generation++
            ready = false
            retryAt = 0
            job?.cancel()
            job = null
            process.also { process = null }
        } ?: return
        withContext(Dispatchers.IO) {
            old.destroy()
            if (!old.waitFor(2, TimeUnit.SECONDS)) {
                old.destroyForcibly()
                old.waitFor(2, TimeUnit.SECONDS)
            }
        }
    }

    private suspend fun clientConfig(subscription: String, device: String?): String = cacheLock.withLock {
        val url = URI(subscription)
        check(url.scheme == "https" && url.host != null && url.userInfo == null &&
            url.query == null && url.fragment == null &&
            url.path.matches(Regex("/api/v1/subscriptions/[A-Za-z0-9_-]{32,}")))
        val token = url.path.substringAfterLast('/')
        val localPass = MessageDigest.getInstance("SHA-256")
            .digest("everens-olcrtc-local:$token".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val cache = AtomicFile(File(GlobalState.application.noBackupFilesDir, "olcrtc-$localPass"))
        val config = JsonParser.parseString(readCarrierConfig(subscription, cache)).asJsonObject
        check(config.has("room") && config.has("key"))
        config.addProperty("device", device)
        config.addProperty("socks_password", localPass)
        config.toString()
    }

    private fun readCarrierConfig(subscription: String, cache: AtomicFile): String {
        val conn = URI("$subscription/metadata?rooms=1").toURL().openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 5_000
            conn.readTimeout = 5_000
            conn.setRequestProperty("X-EverensProx-Features", "olcrtc")
            val response = conn.responseCode
            if (response == 403 || response == 404) {
                cache.delete()
                error("olcRTC account is unavailable")
            }
            if (response == 429 || response >= 500) throw IOException("olcRTC API unavailable")
            check(response == 200)
            val text = conn.inputStream.reader(Charsets.UTF_8).use { reader ->
                val data = CharArray(8193)
                var len = 0
                while (len < data.size) {
                    val read = reader.read(data, len, data.size - len)
                    if (read < 0) break
                    len += read
                }
                check(len in 1..8192)
                String(data, 0, len)
            }
            val config = JsonParser.parseString(text).asJsonObject
            check(config.has("room") && config.has("key"))
            val output = cache.startWrite()
            try {
                output.write(text.toByteArray(Charsets.UTF_8))
                cache.finishWrite(output)
            } catch (error: IOException) {
                cache.failWrite(output)
            }
            return text
        } catch (_: IOException) {
            return cache.readFully().toString(Charsets.UTF_8)
        } finally {
            conn.disconnect()
        }
    }
}
