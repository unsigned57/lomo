package com.lomo.data.share

import android.net.ConnectivityManager
import android.net.Network

internal fun resolveLanShareEligibleNetworkSnapshots(
    connectivityManager: ConnectivityManager?,
    candidateNetworks: Set<Network> = emptySet(),
): List<LanShareActiveNetworkSnapshot> {
    val networkSnapshots =
        connectivityManager
            ?.run { selectLanShareEligibleNetworkSnapshots(toLanShareNetworkProbes(candidateNetworks)) }
            .orEmpty()
    val interfaceSnapshots = selectLanShareEligibleInterfaceFallbackSnapshots(enumerateLanShareInterfaceProbes())
    return mergeLanShareEligibleSnapshots(networkSnapshots, interfaceSnapshots)
}

internal fun selectLanShareEligibleNetworkSnapshots(
    probes: List<LanShareNetworkProbe>,
): List<LanShareActiveNetworkSnapshot> = probes
    .mapNotNull { probe -> probe.lanSharePriority()?.let { priority -> priority to probe } }
    .sortedWith(compareBy<Pair<Int, LanShareNetworkProbe>> { it.first }.thenByDescending { it.second.isActiveNetwork })
    .mapNotNull { (_, probe) ->
        val host = probe.bindHost ?: return@mapNotNull null
        LanShareActiveNetworkSnapshot(probe.networkKey, host, probe.network)
    }

internal fun selectLanShareEligibleInterfaceFallbackSnapshots(
    probes: List<LanShareInterfaceProbe>,
): List<LanShareActiveNetworkSnapshot> = probes
    .asSequence()
    .mapNotNull { probe ->
        val priority = probe.lanShareInterfacePriority() ?: return@mapNotNull null
        val bindHost = selectLanShareBindHostAddress(probe.addresses) ?: return@mapNotNull null
        priority to
            LanShareActiveNetworkSnapshot(
                networkKey = "if:${probe.name}",
                bindHost = bindHost,
            )
    }.sortedWith(
        compareBy<Pair<Int, LanShareActiveNetworkSnapshot>> { it.first }
            .thenBy { (_, snapshot) -> snapshot.networkKey },
    ).map { it.second }
    .toList()

internal fun mergeLanShareEligibleSnapshots(
    networkSnapshots: List<LanShareActiveNetworkSnapshot>,
    interfaceSnapshots: List<LanShareActiveNetworkSnapshot>,
): List<LanShareActiveNetworkSnapshot> {
    val claimedBindHosts = networkSnapshots.map { it.bindHost }.toSet()
    return networkSnapshots +
        interfaceSnapshots.filterNot { fallback -> fallback.bindHost in claimedBindHosts }
}
