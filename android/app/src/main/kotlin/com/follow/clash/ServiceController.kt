package com.follow.clash

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import com.follow.clash.common.GlobalState
import com.follow.clash.common.intent
import com.follow.clash.core.Core
import com.follow.clash.service.ManagedService
import com.follow.clash.service.NetworkObserver
import com.follow.clash.service.ProxyService
import com.follow.clash.service.ServiceConfig
import com.follow.clash.service.VpnService
import com.follow.clash.service.models.VpnOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume

object ServiceController {
    private val lock = Mutex()
    private val connectionPreferences by lazy {
        GlobalState.application.getSharedPreferences("connection_policy", Context.MODE_PRIVATE)
    }
    @Volatile
    private var selectedConnectionMode: ConnectionMode? = null
    internal val connectionMode: ConnectionMode
        get() = selectedConnectionMode ?: ConnectionMode.fromName(connectionPreferences.getString("mode", null))

    internal fun managedAutoWdtt(suffix: String): Boolean =
        connectionPreferences.getBoolean("managed_auto_wdtt$suffix", false)

    internal fun setManagedAutoWdtt(suffix: String, enabled: Boolean) {
        connectionPreferences.edit().putBoolean("managed_auto_wdtt$suffix", enabled).apply()
    }

    internal suspend fun setConnectionMode(mode: ConnectionMode) = lock.withLock {
        connectionPreferences.edit().putString("mode", mode.name).apply()
        selectedConnectionMode = mode
        if (wdttRetryAt != 0L && wdttRetryAt != Long.MAX_VALUE) {
            wdttRetryAt = SystemClock.elapsedRealtime() + mode.retryInterval
        }
    }
    private val wdtt = WdttTunnel(::handleWdttFailure)
    private val olcrtc = OlcRtcTunnel()
    private var failoverJob: Job? = null
    private var byeDpiJob: Job? = null
    @Volatile
    private var failover: WdttFailover? = null

    fun failoverStatus(): Map<String, Any?>? {
        val status = failover?.status ?: return null
        val network = NetworkObserver.state.value
        return status.snapshot() + ("byeDpiUnavailable" to status.byeDpiUnavailable(network.cellular, network.revision))
    }
    private var wdttRetryAt = 0L
    private var binding: ManagedServiceBinding? = null

    @Volatile
    internal var runtime: ServiceRuntime? = null
        private set

    private fun clearBinding() {
        binding?.unbind()
        binding = null
    }

    // The Core listens exactly while a run exists, so every path that ends one closes it.
    private fun release() {
        clearBinding()
        runtime = null
        Core.stopListener()
    }

    fun invokeMethod(data: String, callback: (ByteArray) -> Unit): Result<Unit> = runCatching {
        Core.invokeMethod(data) { result ->
            callback(result ?: ByteArray(0))
        }
    }

    suspend fun quickSetup(
        initParams: String,
        setupParams: String,
    ): Result<String> = runCatching {
        NetworkObserver.start()
        suspendCancellableCoroutine { continuation ->
            Core.quickSetup(initParams, setupParams) { result ->
                continuation.resume(result.orEmpty())
            }
        }
    }

    fun setEventListener(callback: ((ByteArray) -> Unit)?): Result<Unit> = runCatching {
        Core.updateEventListener(callback)
    }

    suspend fun start(options: VpnOptions): Boolean = lock.withLock {
        val replaceTunnel = runtime?.let { it.vpn == options.enable && it.matchesWdtt(options) } != true
        if (replaceTunnel) stopWdtt()
        ServiceConfig.updateVpnOptions(options)
        val nextIntent = if (options.enable) {
            VpnService::class.intent
        } else {
            ProxyService::class.intent
        }

        if (binding?.component != nextIntent.component) {
            if (binding != null) {
                tearDownServices()
            }
            lateinit var nextBinding: ManagedServiceBinding
            nextBinding = ManagedServiceBinding(nextIntent) { message ->
                handleServiceDisconnected(nextBinding, message)
            }
            binding = nextBinding
            nextBinding.bind().onFailure { error ->
                GlobalState.log("Unable to bind background service: $error")
                release()
                return@withLock false
            }
        }

        val currentBinding = binding ?: return@withLock false
        val result = currentBinding.useService<Unit> { service ->
            service.start()
            if (replaceTunnel) options.wdttLink?.let { link ->
                if (!options.wdttFallback) {
                    wdtt.start(link, allowManualCaptcha = true)
                }
            }
        }
        if (result.isFailure) {
            stopWdtt()
            GlobalState.log("Unable to start background service: ${result.exceptionOrNull()}")
            if (options.wdttLink != null) {
                GlobalState.application.showToast(GlobalState.application.getString(R.string.wdtt_failed))
            }
            currentBinding.stopIfConnected()
                .onFailure { error ->
                    GlobalState.log("Unable to clean up failed background service start: $error")
                }
            release()
            return@withLock false
        }

        Core.startListener()
        runtime = if (!replaceTunnel) runtime else ServiceRuntime(
            vpn = options.enable,
            startedAtMillis = runtime?.startedAtMillis ?: System.currentTimeMillis(),
            wdttLink = options.wdttLink,
            wdttFallback = options.wdttFallback,
            transportSubscription = options.transportSubscription,
        )
        if (replaceTunnel && options.wdttLink != null) {
            byeDpiJob = GlobalState.launch { ByeDpi.monitor() }
        }
        if (replaceTunnel && (options.wdttFallback || options.transportSubscription != null)) {
            options.transportSubscription?.let(olcrtc::prefetch)
            startFailover(requireNotNull(runtime))
        }
        true
    }

    suspend fun stop() = lock.withLock {
        tearDownServices()
        release()
    }

    private suspend fun tearDownServices() {
        stopWdtt()
        binding?.useService { service -> service.stop() }
            ?.onFailure { error ->
                GlobalState.log("Unable to stop background service: $error")
            }
        clearBinding()
        stopServices()
    }

    private suspend fun stopWdtt() {
        byeDpiJob?.cancelAndJoin()
        byeDpiJob = null
        failoverJob?.cancel()
        failoverJob = null
        failover = null
        wdttRetryAt = 0
        wdtt.stop()
        olcrtc.stop(clearPrefetch = true)
    }

    private fun startFailover(active: ServiceRuntime) {
        val monitor = WdttFailover(reconcile = { needed, networkChanged ->
            lock.withLock {
                if (runtime !== active) return@withLock false
                if (!needed) olcrtc.stop()
                reconcileWdtt(active.wdttLink, needed, networkChanged, false)
            }
        }, connectionMode = { connectionMode }, autoWdtt = { suffix -> managedAutoWdtt(suffix) }, managedReconcile = { transport, needed, networkChanged, manual ->
            lock.withLock {
                if (runtime !== active) return@withLock false
                when (transport) {
                    ManagedTransport.VLESS -> true
                    ManagedTransport.WDTT -> reconcileWdtt(active.wdttLink, needed, networkChanged, manual)
                    ManagedTransport.OLCRTC -> {
                        if (!needed || networkChanged) olcrtc.stop()
                        if (needed) active.transportSubscription?.let {
                            olcrtc.start(it, connectionMode.retryInterval)
                        }
                        olcrtc.isReady
                    }
                }
            }
        })
        failover = monitor
        failoverJob = GlobalState.launch {
            monitor.run()
        }
    }

    private suspend fun reconcileWdtt(link: String?, needed: Boolean, networkChanged: Boolean, manual: Boolean): Boolean {
        if (!needed || networkChanged) {
            wdtt.stop()
            if (networkChanged && wdttRetryAt != Long.MAX_VALUE) wdttRetryAt = 0
        }
        if (link != null && needed && !wdtt.isRunning && SystemClock.elapsedRealtime() >= wdttRetryAt) {
            wdttRetryAt = SystemClock.elapsedRealtime() + connectionMode.retryInterval
            startWdttFallback(link, manual)
        }
        return wdtt.isReady
    }

    private suspend fun startWdttFallback(link: String, manual: Boolean) {
        try {
            wdtt.start(link, allowManualCaptcha = manual)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            GlobalState.log("WDTT backup could not start")
            GlobalState.application.showToast(GlobalState.application.getString(R.string.wdtt_failed))
        }
    }

    private suspend fun handleWdttFailure(client: Process, message: String, retryable: Boolean) {
        val token = lock.withLock {
            val active = runtime ?: return
            if (!wdtt.owns(client)) return
            GlobalState.log(message)
            GlobalState.application.showToast(GlobalState.application.getString(
                if (active.wdttFallback && retryable) R.string.wdtt_retry else R.string.wdtt_failed,
            ))
            if (active.wdttFallback) {
                wdtt.stop()
                wdttRetryAt = if (retryable) SystemClock.elapsedRealtime() + connectionMode.retryInterval else Long.MAX_VALUE
                return
            }
            val token = ServiceState.captureRequestToken()
            tearDownServices()
            release()
            token
        }
        ServiceState.handleServiceLost(token)
    }

    // A service the system started itself — always-on VPN, or the sticky restart
    // after the process was killed — outlives every binding this process holds, so
    // unbinding alone leaves the tunnel up while the app reports it stopped.
    private fun stopServices() {
        listOf(VpnService::class.intent, ProxyService::class.intent).forEach { intent ->
            runCatching { GlobalState.application.stopService(intent) }
                .onFailure { error ->
                    GlobalState.log("Unable to stop ${intent.component?.className}: $error")
                }
        }
    }

    private fun handleServiceDisconnected(
        disconnectedBinding: ManagedServiceBinding,
        message: String,
    ) {
        val token = ServiceState.captureRequestToken()
        GlobalState.launch {
            val wasCurrent = lock.withLock {
                if (binding !== disconnectedBinding) {
                    return@withLock false
                }
                stopWdtt()
                GlobalState.log("Background service disconnected: $message")
                release()
                true
            }
            if (wasCurrent) {
                ServiceState.handleServiceLost(token)
            }
        }
    }
}

private class ManagedServiceBinding(
    private val intent: Intent,
    private val onDisconnected: (String) -> Unit,
) : ServiceConnection {
    val component: ComponentName?
        get() = intent.component

    private val serviceState = MutableStateFlow<Result<ManagedService>?>(null)

    @Volatile
    private var isBound = false

    suspend fun bind(): Result<Unit> = runCatching {
        withContext(Dispatchers.Main.immediate) {
            serviceState.value = null
            isBound = GlobalState.application.bindService(
                intent,
                this@ManagedServiceBinding,
                Context.BIND_AUTO_CREATE,
            )
            check(isBound) { "bindService() failed" }
        }
    }

    suspend fun <R> useService(
        connectionTimeoutMillis: Long = 5_000,
        block: suspend (ManagedService) -> R,
    ): Result<R> = runCatching {
        val service = withTimeout(connectionTimeoutMillis) {
            serviceState.filterNotNull().first().getOrThrow()
        }
        withContext(Dispatchers.Default) {
            block(service)
        }
    }

    suspend fun stopIfConnected(): Result<Unit> = runCatching {
        val service = serviceState.value?.getOrNull() ?: return@runCatching
        withContext(Dispatchers.Default) {
            service.stop()
        }
    }

    fun unbind() {
        serviceState.value = null
        if (!isBound) return
        isBound = false
        Handler(Looper.getMainLooper()).post {
            runCatching {
                GlobalState.application.unbindService(this)
            }.onFailure { error ->
                GlobalState.log("Unable to unbind background service: $error")
            }
        }
    }

    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
        runCatching {
            when (binder) {
                is VpnService.LocalBinder -> binder.service
                is ProxyService.LocalBinder -> binder.service
                null -> error("Binder is empty")
                else -> error("Unsupported service binder: ${binder.javaClass.name}")
            }
        }.onSuccess { service ->
            serviceState.value = Result.success(service)
        }.onFailure { error ->
            disconnect(error.message.orEmpty())
        }
    }

    override fun onServiceDisconnected(name: ComponentName?) {
        disconnect("Service disconnected")
    }

    override fun onBindingDied(name: ComponentName?) {
        disconnect("Service binding died")
    }

    override fun onNullBinding(name: ComponentName?) {
        disconnect("Service returned an empty binder")
    }

    private fun disconnect(message: String) {
        serviceState.value = Result.failure(IllegalStateException(message))
        onDisconnected(message)
    }
}
