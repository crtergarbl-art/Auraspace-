package com.auraspace.app.agent

import com.auraspace.app.model.ControllerLease
import com.auraspace.app.model.ControllerType
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicReference

sealed class LeaseAcquireResult {
    data class Acquired(val lease: ControllerLease) : LeaseAcquireResult()
    data class Conflict(val activeLease: ControllerLease) : LeaseAcquireResult()
}

/**
 * Coordinates access across multiple AI agents, programmable bots, scripts, and UI users
 * to prevent conflicting simultaneous actions while supporting clean handoffs.
 */
class ControllerCoordinator {

    private val activeLeaseRef = AtomicReference<ControllerLease?>(null)
    val executionMutex = Mutex()

    fun currentLease(nowMs: Long = System.currentTimeMillis()): ControllerLease? {
        val current = activeLeaseRef.get() ?: return null
        if (current.isExpired(nowMs)) {
            activeLeaseRef.compareAndSet(current, null)
            return null
        }
        return current
    }

    @Synchronized
    fun acquireLease(
        controllerId: String,
        controllerType: ControllerType,
        sessionId: String = "",
        ttlMs: Long = DEFAULT_LEASE_TTL_MS
    ): LeaseAcquireResult {
        val cleanId = controllerId.trim().ifBlank { "default_controller" }
        val now = System.currentTimeMillis()
        val existing = currentLease(now)
        if (existing != null && existing.controllerId != cleanId) {
            return LeaseAcquireResult.Conflict(existing)
        }
        val clampedTtl = ttlMs.coerceIn(5_000L, 3_600_000L)
        val lease = ControllerLease(
            controllerId = cleanId,
            controllerType = controllerType,
            sessionId = sessionId,
            acquiredAtMs = existing?.acquiredAtMs ?: now,
            expiresAtMs = now + clampedTtl
        )
        activeLeaseRef.set(lease)
        return LeaseAcquireResult.Acquired(lease)
    }

    @Synchronized
    fun releaseLease(controllerId: String): Boolean {
        val existing = currentLease() ?: return false
        val cleanId = controllerId.trim()
        if (cleanId.isNotEmpty() && existing.controllerId != cleanId) {
            return false
        }
        activeLeaseRef.set(null)
        return true
    }

    fun verifyMutationAllowed(controllerId: String): Pair<Boolean, ControllerLease?> {
        val holder = currentLease() ?: return true to null
        val cleanId = controllerId.trim()
        return if (cleanId.isNotEmpty() && holder.controllerId == cleanId) {
            true to holder
        } else {
            false to holder
        }
    }

    companion object {
        const val DEFAULT_LEASE_TTL_MS = 120_000L
    }
}
