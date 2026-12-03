package com.follow.clash

import com.google.gson.JsonObject
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

internal enum class ManagedTransport(val key: String, val label: String) {
    VLESS("vless", "VLESS"),
    OLCRTC("olcrtc", "olcRTC"),
    WDTT("wdtt", "WDTT");

    fun route(suffix: String) = "$key route $suffix"
    fun preference(suffix: String) = "$label $suffix"
    fun proxy(suffix: String) = "$label transport $suffix"
}

internal class TransportRecovery {
    private data class Streak(val healthy: Boolean, val since: Long, val count: Int)

    private val samples = mutableMapOf<ManagedTransport, Streak>()
    private var recoveryAfter = 0L

    fun reset() {
        samples.clear()
        recoveryAfter = 0
    }

    fun record(transport: ManagedTransport, healthy: Boolean, now: Long) {
        val prior = samples[transport]
        samples[transport] = if (prior?.healthy == healthy) {
            prior.copy(count = prior.count + 1)
        } else {
            Streak(healthy, now, 1)
        }
    }

    fun choose(order: List<ManagedTransport>, active: ManagedTransport?, now: Long, mode: ConnectionMode): ManagedTransport? {
        val current = samples[active]
        val failed = current?.let { !it.healthy && it.count >= 2 && now - it.since >= mode.failureWindow } ?: false
        if (active == null || failed) return order.firstOrNull { samples[it]?.healthy == true }
        if (now < recoveryAfter) return active
        return order.takeWhile { it != active }.firstOrNull {
            samples[it]?.let { sample ->
                sample.healthy && sample.count >= 3 && now - sample.since >= mode.recoveryWindow
            } == true
        } ?: active
    }

    fun switched(now: Long, mode: ConnectionMode) {
        recoveryAfter = now + mode.recoveryWindow
    }

    fun forget(transport: ManagedTransport) {
        samples.remove(transport)
    }
}

internal class ManagedTransportFailover(
    private val status: WdttFailoverStatus,
    private val setRunning: suspend (ManagedTransport, Boolean, Boolean, Boolean) -> Boolean,
    private val vlessProbe: suspend (String, List<String>, String, () -> Boolean) -> Boolean,
    private val probe: suspend (String) -> Boolean,
    private val readProxies: suspend () -> JsonObject,
    private val select: suspend (String, String) -> Unit,
    private val autoWdttEnabled: (String) -> Boolean = { false },
) {
    private val recovery = TransportRecovery()
    private var preference: String? = null
    private var requestedPreference = false
    private var nextProbe = 0L

    fun reset() {
        preference = null
        requestedPreference = false
        recovery.reset()
        nextProbe = 0L
    }

    suspend fun tick(
        proxies: JsonObject,
        route: String,
        revision: Long,
        networkChanged: Boolean,
        now: Long,
        mode: ConnectionMode,
        current: () -> Boolean,
    ) {
        val suffix = route.removePrefix("VLESS / olcRTC / WDTT ")
        val selector = "Active transport $suffix"
        val selectorState = proxies.getAsJsonObject(selector) ?: return
        val currentRoute = selectorState.get("now").asString
        val chosen = proxies.getAsJsonObject(route).get("now").asString
        val order = ManagedTransport.entries.filter { member ->
            selectorState.getAsJsonArray("all").any { it.asString == member.route(suffix) }
        }
        val autoWdtt = autoWdttEnabled(suffix)
        val requestedWdtt = chosen == ManagedTransport.WDTT.preference(suffix)
        val candidates = when {
            requestedWdtt -> order.filter { it == ManagedTransport.WDTT }
            autoWdtt -> order
            else -> order.filterNot { it == ManagedTransport.WDTT }
        }
        val backups = candidates.filterNot { it == ManagedTransport.VLESS }
        if (networkChanged || preference != chosen) {
            val requested = !networkChanged && preference != null
            reset()
            preference = chosen
            requestedPreference = requested
        }
        if (chosen == "WARP $suffix") {
            order.filterNot { it == ManagedTransport.VLESS }.forEach { setRunning(it, false, false, false) }
            status.update(route, "activeTransport", "WARP")
            return
        }
        if (networkChanged) {
            if (currentRoute != "REJECT") select(selector, "REJECT")
            order.filterNot { it == ManagedTransport.VLESS }.forEach { setRunning(it, false, true, false) }
        }
        if (requestedWdtt) {
            if (currentRoute != ManagedTransport.WDTT.route(suffix) && currentRoute != "REJECT") {
                select(selector, "REJECT")
            }
            order.filterNot { it == ManagedTransport.WDTT }.forEach {
                setRunning(it, false, false, false)
            }
        }
        val staleWdtt = !requestedWdtt && !autoWdtt && currentRoute == ManagedTransport.WDTT.route(suffix)
        if (!networkChanged && staleWdtt) {
            if (currentRoute != "REJECT") select(selector, "REJECT")
            setRunning(ManagedTransport.WDTT, false, false, false)
        }
        if (now < nextProbe) return
        val preferred = candidates.firstOrNull { it.preference(suffix) == chosen }
        val priorities = listOfNotNull(preferred) + candidates.filterNot { it == preferred }
        val active = if (networkChanged || staleWdtt) null else candidates.firstOrNull { it.route(suffix) == currentRoute }
        val primary = priorities.firstOrNull() ?: return

        val vlessGroup = proxies.getAsJsonObject(ManagedTransport.VLESS.proxy(suffix))
        val vless = try {
            vlessGroup?.let {
                vlessProbe(ManagedTransport.VLESS.proxy(suffix), it.getAsJsonArray("all").map { member ->
                    member.asString
                }, it.get("testUrl").asString, current)
            }
        } catch (_: TimeoutCancellationException) {
            false
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
        if (!current()) return
        if (vless != null) status.primaryMeasured(vless, revision, route)
        if (primary == ManagedTransport.VLESS && active == null && vless == true) {
            if (preferenceIsCurrent(route, chosen, current)) {
                select(selector, primary.route(suffix))
                status.update(route, "activeTransport", primary.label)
                nextProbe = now + mode.primaryInterval
            }
            return
        }

        val needed = when {
            active == null || active == ManagedTransport.VLESS && vless == false -> backups
            else -> backups.filter { priorities.indexOf(it) <= priorities.indexOf(active) }
        }
        val ready = mutableListOf<ManagedTransport>()
        for (candidate in needed) {
            if (setRunning(candidate, true, false, preferred == candidate)) ready.add(candidate)
        }
        val measurements = coroutineScope { ready.map { candidate ->
            async { candidate to probe(candidate.proxy(suffix)) }
        }.awaitAll() }.toMap()
        if (!preferenceIsCurrent(route, chosen, current)) return

        for (candidate in priorities) {
            val healthy = if (candidate == ManagedTransport.VLESS) vless else measurements[candidate]
            if (healthy != null) recovery.record(candidate, healthy, now)
            else if (candidate in needed) recovery.record(candidate, false, now)
        }
        val preferredHealthy = if (preferred == ManagedTransport.VLESS) vless == true else measurements[preferred] == true
        val selected = if (requestedPreference && preferredHealthy) preferred else recovery.choose(priorities, active, now, mode)
        if (selected == preferred && selected != null) requestedPreference = false
        if (selected != active) {
            if (active != null) select(selector, "REJECT")
            if (selected != null && current()) select(selector, selected.route(suffix))
            recovery.switched(now, mode)
        }
        status.update(route, if (selected == null) "checking" else "activeTransport", selected?.label)
        for (backup in backups) {
            if (selected != null && priorities.indexOf(backup) > priorities.indexOf(selected)) {
                recovery.forget(backup)
                setRunning(backup, false, false, false)
            }
        }
        nextProbe = now + if (selected == primary && selected == active &&
            (selected == ManagedTransport.VLESS && vless == true || measurements[selected] == true)) {
            mode.primaryInterval
        } else {
            mode.confirmationInterval
        }
    }

    private suspend fun preferenceIsCurrent(route: String, chosen: String, current: () -> Boolean): Boolean =
        current() && readProxies().getAsJsonObject(route)?.get("now")?.asString == chosen && current()
}
