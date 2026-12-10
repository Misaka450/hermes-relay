package com.hermesandroid.relay.ui

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Process-singleton invalidation bus for the Manage (dashboard) screen's
 * cached section payloads.
 *
 * Hermes 1.0 gateways push connection-scoped `*.changed` watcher signals
 * (cron / projects / platforms / pairing / skills) when server-owned
 * catalogs change underneath the client. The chat ViewModel owns the
 * gateway connection, but the cron/platform lists live in
 * `DashboardManagementScreen`'s process-lifetime payload cache — so the
 * ViewModel posts here and the screen, while composed, drops the matching
 * cache entries and reloads. Screen-not-composed emissions are dropped
 * (SharedFlow with no replay): the next visit loads fresh anyway via the
 * cache-miss path, so there is nothing to remember.
 *
 * Paths emitted here are the upstream request paths
 * (`DashboardManagementSection.path`), matched against the screen's
 * resolved request path per section.
 */
object DashboardRefreshBus {
    private val _invalidations = MutableSharedFlow<String>(
        replay = 0,
        extraBufferCapacity = 16,
    )
    val invalidations: SharedFlow<String> = _invalidations.asSharedFlow()

    /** Invalidate cached payloads for one upstream request [path]. */
    fun invalidatePath(path: String) {
        _invalidations.tryEmit(path)
    }

    /** Cron catalog changed on the server (`cron.changed`). */
    fun invalidateCron() = invalidatePath("/api/cron/jobs")

    /** Messaging platforms changed on the server (`platforms.changed`). */
    fun invalidatePlatforms() = invalidatePath("/api/messaging/platforms")
}
