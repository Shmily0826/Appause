package com.appause.android.data.pro

import com.appause.android.BuildConfig

/**
 * Configuration for Appause Pro online activation (Plan B server side).
 *
 * Release builds use the deployed Cloudflare Worker. Debug builds use the same
 * production addresses by default and may opt in to a temporary local endpoint
 * at build time; debug-only overrides are not included in release values.
 * Activation is a one-time network call; daily use never touches the network.
 */
object ProConfig {
    /**
     * Activation server addresses, tried in order (see [FallbackHttpTransport]).
     *
     * Why two addresses? The original *.workers.dev address is blocked on most
     * networks in mainland China: in Dec 2026 HTTPS to it failed from 25/25 China
     * test nodes, while the same Cloudflare IP still answered on port 443 — the
     * block is on the workers.dev name, not on the server. The custom domain
     * points at the same Worker, so it is tried first; workers.dev stays as a
     * fallback for networks where the custom domain cannot be reached.
     */
    private val PRODUCTION_WORKER_BASE_URLS = listOf(
        "https://appause-api.echo-learn.uk",
        "https://appause-pro-worker.rng2018520.workers.dev"
    )

    val WORKER_BASE_URLS: List<String>
        get() {
            // Debug builds may point at a local test server at build time
            // (Gradle property appauseDebugWorkerUrl). Without one they use production.
            val debugOverride = if (BuildConfig.DEBUG) BuildConfig.DEBUG_WORKER_BASE_URL else ""
            return if (debugOverride.isNotBlank()) listOf(debugOverride) else PRODUCTION_WORKER_BASE_URLS
        }

    /** The primary address, for callers that make a single request (feedback). */
    val WORKER_BASE_URL: String
        get() = WORKER_BASE_URLS.first()
}
