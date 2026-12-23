package com.lomo.data.engine

import com.lomo.nativebridge.ListingView
import com.lomo.nativebridge.PlatformAction
import com.lomo.nativebridge.WorkspaceTarget

internal fun List<PlatformAction>.requiresIndependentRead(mediaRoots: Set<String>): Boolean =
    all { it is PlatformAction.ListChildren && it.cursor != null } ||
        any { it is PlatformAction.Read || it is PlatformAction.ReadToExchange || it.readsMountedRoot(mediaRoots) }

internal fun PlatformAction.readCapabilityToken(): String = when (this) {
    is PlatformAction.Stat -> capabilityToken
    is PlatformAction.Inspect -> capabilityToken
    is PlatformAction.ListChildren -> capabilityToken
    is PlatformAction.ReadToExchange -> capabilityToken
    is PlatformAction.Read -> capabilityToken
    else -> error("read batches require read-only platform actions")
}

private fun PlatformAction.readsMountedRoot(mounts: Set<String>): Boolean {
    if (mounts.isEmpty()) return false
    val target = when (this) {
        is PlatformAction.Stat -> target

        is PlatformAction.Inspect -> target

        is PlatformAction.ListChildren -> {
            if (view == ListingView.NOTES) return false
            if (target == WorkspaceTarget.Root) return true
            target
        }

        is PlatformAction.Read -> WorkspaceTarget.Relative(path)

        else -> return false
    }
    return target is WorkspaceTarget.Relative && target.path.substringBefore('/') in mounts
}
