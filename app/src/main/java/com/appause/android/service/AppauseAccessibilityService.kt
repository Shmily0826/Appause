package com.appause.android.service

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.appause.android.util.AppLogger
import com.appause.android.util.PersistentLog
import android.view.accessibility.AccessibilityEvent
import androidx.core.app.NotificationCompat
import com.appause.android.AppauseApp
import com.appause.android.BuildConfig
import com.appause.android.R
import com.appause.android.data.settings.TemporaryPassWakePolicy
import com.appause.android.interception.BurstTracker
import com.appause.android.interception.InterceptionDecider
import com.appause.android.interception.InterceptionManager
import com.appause.android.interception.PostGroupDecision
import com.appause.android.interception.PreGroupDecision
import com.appause.android.service.ForegroundChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.cancel

/**
 * AppauseAccessibilityService — detects foreground app changes and triggers cooldowns.
 *
 * How it works:
 * 1. System sends TYPE_WINDOW_STATE_CHANGED events when Activities appear.
 * 2. We read the event's packageName to know which app is in the foreground.
 * 3. We filter out irrelevant events (Appause, launcher, system UI, duplicates).
 * 4. We check if the app belongs to any configured group (via Repository).
 * 5. If yes, we launch PauseActivity to show the cooldown screen.
 *
 * Limitations:
 * - Events fire for EVERY Activity transition across ALL apps.
 * - Some OEM ROMs may not include packageName or may kill the service.
 * - We handle null packageName and missing groups gracefully.
 *
 * IMPORTANT: This is an accessibility feature, NOT a monitoring tool.
 * We only read package names — we never read UI content or user data.
 */
internal object HomeTransitionPolicy {
    fun shouldDeferImmediateHandling(isHomePackage: Boolean, pauseShown: Boolean): Boolean =
        isHomePackage && pauseShown

    /**
     * Event times are monotonic. A newer real-app event means a launcher event
     * was delivered late and must not confirm a Home transition.
     */
    fun shouldConfirm(
        homePackage: String,
        lastObservedNavigationPackage: String?,
        pauseShown: Boolean,
        homeEventTime: Long,
        latestRealForegroundEventTime: Long,
        currentForegroundPackage: String? = null,
        allowStaleForegroundFallback: Boolean = false
    ): Boolean {
        if (lastObservedNavigationPackage != homePackage ||
            !pauseShown
        ) {
            return false
        }
        // Accessibility delivery can lag the actual task switch on HyperOS.
        // A positive foreground query therefore outranks a still-pending Home
        // event, even when the target's accessibility event has not arrived.
        if (!allowStaleForegroundFallback &&
            currentForegroundPackage != null &&
            currentForegroundPackage != homePackage
        ) {
            return false
        }
        // After the watchdog has released the logical guard, a late target
        // event can arrive behind the real launcher transition. A foreground
        // query that already resolves the launcher is stronger evidence than
        // that stale event and must still permit fail-open dismissal.
        if (allowStaleForegroundFallback && currentForegroundPackage == homePackage) {
            return true
        }
        return homeEventTime <= 0L || latestRealForegroundEventTime <= homeEventTime
    }

    fun shouldDismissForConfirmedHome(
        homePackage: String,
        currentForegroundPackage: String?,
        pausePresentationActive: Boolean,
        allowStaleForegroundFallback: Boolean = false
    ): Boolean = (pausePresentationActive || allowStaleForegroundFallback) &&
        (allowStaleForegroundFallback ||
            currentForegroundPackage == null ||
            currentForegroundPackage == homePackage)

    /**
     * Some HyperOS HOME transitions deliver only a SystemUI event while a
     * full-screen 2032 overlay is attached. That event is only a trigger;
     * the foreground query must still name a resolved launcher before we
     * remove the overlay.
     */
    fun shouldConfirmSystemUiHome(
        pausePresentationActive: Boolean,
        currentForegroundPackage: String?,
        homePackages: Set<String>
    ): Boolean = pausePresentationActive &&
        currentForegroundPackage != null &&
        currentForegroundPackage in homePackages

    fun shouldDismissForSystemDialog(
        reason: String?,
        pausePresentationActive: Boolean
    ): Boolean = pausePresentationActive && reason == "homekey"

    fun shouldIgnoreLateSystemHomeTarget(
        packageName: String,
        dismissedTargetPackage: String?,
        currentForegroundPackage: String?,
        homePackages: Set<String>,
        ageMs: Long,
        graceMs: Long
    ): Boolean = ageMs in 0..graceMs &&
        packageName == dismissedTargetPackage &&
        currentForegroundPackage in homePackages

    fun shouldDeferHomeConfirmationDuringRecents(ageMs: Long, graceMs: Long): Boolean =
        ageMs in 0..graceMs

    /**
     * Sanitises a UsageStats foreground answer before it is used as evidence
     * about whether the user is still in the target app.
     *
     * HyperOS reports **Appause itself** as the foreground app while an
     * accessibility overlay is attached (diagnosed in v0.5.23: opening xhs
     * produced `event=com.xingin.xhs` while `getForegroundPackage()` returned
     * Appause). That answer is "the query cannot tell", NOT evidence that the
     * target is still on screen — so it must not be allowed to veto a Home
     * confirmation. Returning null lets the caller fall back to the trusted
     * accessibility event stream (v0.5.24 "trust the event").
     */
    fun resolveForegroundEvidence(
        rawForegroundPackage: String?,
        appausePackage: String?
    ): String? = rawForegroundPackage?.takeUnless { it == appausePackage }
}

/** Ordered, short-circuiting membership predicate for an active pause UI. */
internal object PausePresentationPolicy {
    fun isActive(
        includeTarget: Boolean,
        targetPresent: () -> Boolean,
        overlayShowing: () -> Boolean,
        overlayAttached: () -> Boolean,
        activityVisible: () -> Boolean,
        pauseShown: () -> Boolean
    ): Boolean = (includeTarget && targetPresent()) ||
        overlayShowing() ||
        overlayAttached() ||
        activityVisible() ||
        pauseShown()
}

/** Serializes foreground handlers shared by accessibility events and polling. */
internal class ForegroundChangeSingleFlight {
    private val mutex = Mutex()

    suspend fun <T> run(block: suspend () -> T): T {
        mutex.lock()
        return try {
            block()
        } finally {
            mutex.unlock()
        }
    }
}

/**
 * open so orchestration tests can subclass it and swap the cooldown
 * presentation for a recording test double (the real overlay hosts a Compose
 * frame loop that cannot run under Robolectric's looper). Production
 * behavior is unchanged.
 */
open class AppauseAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "AppauseA11yService"
        private const val NOTIFICATION_CHANNEL_ID = "appause_monitoring"
        private const val NOTIFICATION_ID = 1

        /**
         * Raw backing field for [pauseShown]. Do NOT read this directly —
         * always go through [pauseShown], whose getter runs the staleness
         * watchdog described below.
         *
         * @Volatile so the broadcast-thread PauseAlarmReceiver sees the latest
         * value when it reads this flag off the main thread.
         */
        @Volatile
        private var pauseGuardRaised: Boolean = false

        /** elapsedRealtime() when [pauseGuardRaised] was last set to true. */
        @Volatile
        private var pauseGuardRaisedAt: Long = 0L

        /** True after the max-hold watchdog has released the logical guard. */
        @Volatile
        private var pauseGuardWatchdogExpired: Boolean = false

        /**
         * True while PauseActivity is actually on screen (onStart..onStop).
         *
         * Deliberately tied to the *visible* window rather than to
         * onCreate/onDestroy: on HyperOS an anti-tamper app (e.g. 小红书) can
         * re-front itself and bury PauseActivity without destroying it. A
         * created-but-covered Activity is not a pause screen the user can see,
         * so it must not keep the guard raised.
         */
        @Volatile
        var pauseActivityVisible: Boolean = false

        /**
         * The package currently being intercepted by a cooldown screen.
         *
         * Lets handleForegroundChange detect "the user swiped away from the
         * cooldown without continuing" and release the guard. On HyperOS a
         * TYPE_ACCESSIBILITY_OVERLAY that the user navigated away from can be
         * hidden but NOT removed, so overlayAttached stays true and the
         * watchdog (which only releases a guard with NO window attached) can't
         * free it — pauseShown sticks true forever and every later open reads
         * "SKIP: cooldown overlay is showing" (the "completely stops popping
         * up" symptom). Tracking the target lets us dismiss the overlay the
         * moment a different real app becomes foreground.
         */
        @Volatile
        var pauseTargetPackage: String? = null

        /** Clear every field that makes a pause presentation appear active. */
        internal fun releasePauseGuard(watchdogExpired: Boolean) {
            pauseGuardRaised = false
            pauseTargetPackage = null
            pauseGuardWatchdogExpired = watchdogExpired
        }

        /**
         * Guard flag: true while the cooldown screen is showing.
         * Prevents re-triggering interception while a cooldown is in progress.
         *
         * WATCHDOG (this was a real bug): the flag used to be cleared in
         * exactly two places — OverlayManager.dismiss() and
         * PauseActivity.onDestroy(). When the overlay failed to attach and the
         * fallback Activity was killed or buried before either ran, the flag
         * stayed true forever, every later interception was silently skipped
         * ("SKIP: cooldown overlay is showing"), and the app looked like it had
         * simply stopped working.
         *
         * The getter therefore checks the flag against reality: if neither the
         * overlay view nor a visible PauseActivity exists, and the grace period
         * for the fallback launch has elapsed, the guard is released.
         */
        var pauseShown: Boolean
            get() {
                if (!pauseGuardRaised) return false
                val elapsed = SystemClock.elapsedRealtime() - pauseGuardRaisedAt
                // The decision core lives in PauseGuardPolicy (pure, unit-tested);
                // only the side effects of a release remain here. Read points are
                // unchanged — the watchdog still fires exactly when this getter runs.
                return when (PauseGuardPolicy.evaluate(
                    elapsedMs = elapsed,
                    overlayAttached = OverlayManager.overlayAttached,
                    pauseActivityVisible = pauseActivityVisible,
                    overlayCanBeHiddenByTarget = OverlayManager.overlayCanBeHiddenByTarget
                )) {
                    PauseGuardPolicy.GuardAction.KEEP,
                    PauseGuardPolicy.GuardAction.KEEP_WITHIN_GRACE -> true
                    PauseGuardPolicy.GuardAction.RELEASE_MAX -> {
                        instance?.let { PersistentLog.log(it, "Overlay", "guard released target=$pauseTargetPackage reason=max hold exceeded") }
                        releasePauseGuard(watchdogExpired = true)
                        lastDecision = "WATCHDOG: released stale guard (exceeded max hold)"
                        AppLogger.w(TAG, "Pause guard watchdog: exceeded max hold — releasing guard")
                        false
                    }
                    PauseGuardPolicy.GuardAction.RELEASE_STALE -> {
                        instance?.let { PersistentLog.log(it, "Overlay", "guard released target=$pauseTargetPackage reason=no visible pause") }
                        releasePauseGuard(watchdogExpired = false)
                        lastDecision = "WATCHDOG: released a stale cooldown guard (nothing on screen)"
                        AppLogger.w(TAG, "Pause guard watchdog: no overlay and no visible PauseActivity — releasing guard")
                        false
                    }
                }
            }
            set(value) {
                pauseGuardRaised = value
                if (value) {
                    pauseGuardRaisedAt = SystemClock.elapsedRealtime()
                    pauseGuardWatchdogExpired = false
                } else {
                    releasePauseGuard(watchdogExpired = false)
                }
            }

        /** Recently cancelled target; only exit-specific evidence may suppress its events. */
        @Volatile
        var justCancelledPackage: String? = null

        /**
         * Last seen foreground package. Used to skip duplicate events.
         * When the same package appears in consecutive events (Activity switch
         * within the same app), we skip it to avoid re-triggering the cooldown.
         *
         * Lives in the companion object (not instance-private) because
         * [noteCancelled] — called from OverlayManager on Cancel — needs to
         * reset it so an immediate re-open of the same app re-triggers the
         * cooldown instead of being swallowed as a stale echo.
         */
        @Volatile
        var lastForegroundPackage: String? = null

        /**
         * Package seen in the PREVIOUS handleForegroundChange() call (event
         * stream OR poller). Used by the dedup guards (steps 2.6 / 5) to tell a
         * genuine re-open ("left app → came back", previous package differs)
         * apart from an in-app Activity switch ("feed → note", previous package
         * is the same app). Unlike [lastForegroundPackage] — which is only
         * updated inside certain decision branches and can go stale when an OEM
         * ROM swallows the "app left" window event — this is updated on EVERY
         * call, so it never lies about what we saw most recently.
         */
        @Volatile
        var lastEventForeground: String? = null

        /**
         * Static handle to the running service instance. Lets the Settings
         * screen toggle the monitoring notification
         * at runtime without restarting the service.
         */
        @Volatile
        var instance: AppauseAccessibilityService? = null

        /**
         * Process-local lifecycle evidence. UNKNOWN is intentional after a
         * process restart: the system setting may still be enabled, but this
         * process must not claim a live connection before onServiceConnected.
         */
        private val _processState = MutableStateFlow(AccessibilityProcessState.UNKNOWN)
        val processState: StateFlow<AccessibilityProcessState> = _processState.asStateFlow()

        /** Deadlines for the active post-leave grace periods, keyed by package. */
        private val _leaveCooldownDeadlines = MutableStateFlow<Map<String, Long>>(emptyMap())
        internal val leaveCooldownDeadlines: StateFlow<Map<String, Long>> =
            _leaveCooldownDeadlines.asStateFlow()

        /**
         * A live service instance is stronger evidence than a stale process
         * marker. The instance is set only by service connection/event
         * evidence and cleared by onDestroy, so this does not trust the
         * system-enabled setting by itself.
         */
        fun currentProcessState(): AccessibilityProcessState =
            effectiveProcessState(_processState.value, instance != null)

        internal fun effectiveProcessState(
            processState: AccessibilityProcessState,
            hasLiveInstance: Boolean
        ): AccessibilityProcessState =
            if (hasLiveInstance) AccessibilityProcessState.CONNECTED
            else AccessibilityProcessState.DISCONNECTED

        // ── Diagnostics counters ──
        // Plain in-memory fields read by the Diagnostics screen (debug builds).
        // They exist so a tester without adb can see whether the service is
        // actually alive and receiving foreground events — the single most
        // common cause of "I granted the permission but nothing is intercepted"
        // is that the ROM killed the service while the system toggle stays ON.

        /** When onServiceConnected last ran (0 = never in this process). */
        @Volatile
        var connectedAt: Long = 0L

        /** How many TYPE_WINDOW_STATE_CHANGED events we have received. */
        @Volatile
        var eventCount: Long = 0L

        /** Package of the most recent accessibility event. */
        @Volatile
        var lastEventPackage: String? = null

        /** Timestamp of the most recent accessibility event. */
        @Volatile
        var lastEventAt: Long = 0L

        /** Outcome of the last interception decision, e.g. "SKIP: not in any group". */
        @Volatile
        var lastDecision: String? = null

        /**
         * Last interception decision for a *controlled* (grouped) app. Unlike
         * [lastDecision], this is NOT overwritten by launcher/Recents/system
         * events, so the Diagnostics report always shows what happened to the
         * app the user actually cares about — even after they navigated away
         * (e.g. opened xhs, then jumped back to Appause to read the report).
         */
        @Volatile
        var lastTargetDecision: String? = null

        /**
         * How the last cooldown screen was shown — for the Diagnostics screen.
         *   "overlay_ok"            → TYPE_ACCESSIBILITY_OVERLAY added successfully
         *   "fallback_pauseactivity"→ overlay addView failed, fell back to PauseActivity
         *   null                    → nothing intercepted yet this session
         */
        @Volatile
        var lastOverlayResult: String? = null

        // Keep a bounded evidence window, not an unconditional bypass.
        private var pauseExitAtUptime = 0L
        private val cancelClearHandler = Handler(Looper.getMainLooper())
        fun noteCancelled(packageName: String) {
            justCancelledPackage = packageName
            pauseExitAtUptime = SystemClock.uptimeMillis()
            redirectClearHandler.removeCallbacksAndMessages(null)
            redirectedFromPackage = null
            // Reset the last-foreground tracker so an immediate re-open of the
            // same app is treated as a genuine new foreground (not a stale echo).
            // Without this, lastForegroundPackage would still equal the cancelled
            // app, and a quick tap to re-open it would be mistaken for the stale
            // post-cancel event and silently skipped. After reset, the re-open
            // flows through the normal foreground check (step 6.5) and re-cools.
            lastForegroundPackage = null
            cancelClearHandler.removeCallbacksAndMessages(null)
            // Evidence can arrive after the navigation animation has settled.
            cancelClearHandler.postDelayed({ justCancelledPackage = null }, PauseExitPolicy.EVIDENCE_WINDOW_MS)
        }

        /** Clear the Cancel marker when a genuine reopen is accepted. */
        fun clearCancelledPackage() {
            cancelClearHandler.removeCallbacksAndMessages(null)
            justCancelledPackage = null
        }

        /**
         * The target app the user just left by tapping a recommended app on the
         * pause screen. Events for it are ignored until the timeout below clears it.
         */
        @Volatile
        var redirectedFromPackage: String? = null
        private val redirectClearHandler = Handler(Looper.getMainLooper())

        /** Share the exit guard with Cancel, while allowing a confirmed quick reopen. */
        fun noteRedirected(packageName: String) {
            clearCancelledPackage()
            redirectedFromPackage = packageName
            pauseExitAtUptime = SystemClock.uptimeMillis()
            redirectClearHandler.removeCallbacksAndMessages(null)
            redirectClearHandler.postDelayed({ redirectedFromPackage = null }, PauseExitPolicy.EVIDENCE_WINDOW_MS)
        }
    }

    /** Coroutine scope for async work (survives individual event cancellations). */
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val foregroundChangeSingleFlight = ForegroundChangeSingleFlight()

    /**
     * UsageStats can lag behind a launcher window-state event on HyperOS. Keep
     * a short, event-based confirmation window so a real Home/Recents
     * transition can release an overlay even when the first UsageStats read
     * still names the app that was just left.
     */
    private val homeTransitionHandler = Handler(Looper.getMainLooper())
    private var pendingHomeTransition: Runnable? = null
    @Volatile
    private var lastObservedNavigationPackage: String? = null
    @Volatile
    private var latestRealForegroundEventTime: Long = 0L

    // HyperOS can report the launcher while a fast Recents return is still
    // settling. The bounded wait gives the foreground query time to confirm
    // the real destination; the event-only path remains capped at 750 ms.
    private val HOME_TRANSITION_SETTLE_MS = 750L

    /**
     * The overlay manager that shows the cooldown screen.
     * Uses TYPE_ACCESSIBILITY_OVERLAY to draw above all apps —
     * this works reliably on every OEM ROM (MIUI, ColorOS, etc.)
     * without needing the SYSTEM_ALERT_WINDOW permission.
     */
    private val overlayManager = OverlayManager()

    /** Lifecycle-bound receiver for Android's system-dialog navigation signal. */
    private var closeSystemDialogsReceiver: BroadcastReceiver? = null

    /**
     * A Home broadcast can dismiss before the target's already-queued window
     * event is delivered. Recheck that one event against the real foreground
     * once; a genuine reopen names the target and is allowed through.
     */
    @Volatile
    private var systemHomeDismissedTarget: String? = null
    @Volatile
    private var systemHomeDismissedAtUptime: Long = 0L
    private val SYSTEM_HOME_LATE_EVENT_GRACE_MS = 750L
    @Volatile
    private var recentAppsTransitionAtUptime: Long = 0L
    private val RECENTS_HOME_CONFIRMATION_GUARD_MS = 1_000L

    /** Launcher packages resolved dynamically (covers all OEM launchers). */
    private var homePackages: Set<String> = emptySet()

    /**
     * Burst fingerprint for Recents-replay detection (OEM "phantom pause
     * screen" guard). Pure logic with an injected clock — see BurstTracker
     * for why the fingerprint counts only REAL (non-system, non-launcher)
     * packages and why the threshold is 3.
     */
    private val burstTracker = BurstTracker()

    /**
     * Cache of "is this package part of the system image?" lookups.
     *
     * PackageManager.getApplicationInfo is far too slow to call on every
     * accessibility event, and the answer never changes while we are running.
     */
    private val systemImageCache = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    // The timer/signal maps below are ConcurrentHashMap, NOT plain mutableMapOf:
    // overlay button callbacks write into them from Dispatchers.IO while
    // accessibility events read them on the main thread (same cross-thread
    // model as SessionState). A plain HashMap can corrupt its internal buckets
    // under concurrent put and spin the CPU at 100%.
    /**
     * Scheduled re-remind timers (in-app periodic nudge), keyed by package.
     *
     * A self-rescheduling loop started when the user enters the app; it pops
     * the cooldown again every N minutes of wall-clock time while the user is
     * still in the app, and stops only when the session is re-armed.
     */
    private val reRemindJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()

    /**
     * Per-package signal completed when the user taps Continue (or Cancel) on a
     * re-remind pop. The re-remind loop awaits this before starting the next
     * interval, so the wait is measured from "user continued" rather than from
     * "overlay appeared".
     */
    private val reRemindContinue = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    /** Signalled when the user taps Continue on the INITIAL cooldown, so the
     *  first re-remind pop is anchored to that tap (not to session start). */
    private val initialContinueSignal = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    /** One bounded wake per persisted Temporary Pass; no broad polling. */
    private val temporaryPassExpiryJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()

    /**
     * Away cooldown timers (3-min "leave window"), keyed by package.
     *
     * When the user leaves a bypassed app, we start this timer instead of
     * clearing the bypass immediately. If they return within LEAVE_COOLDOWN_MS,
     * the timer is cancelled and the session resumes seamlessly. If it fires,
     * the session is re-armed (bypass cleared, next open re-cools).
     *
     * This replaces the old "clear bypass on any switch" logic that caused the
     * cooldown to re-pop on every in-app detour (gallery/chooser/player).
     */
    private val leaveTimers = java.util.concurrent.ConcurrentHashMap<String, Job>()

    /**
     * Guards against starting a session/loop twice for the same package. The
     * initial cooldown's Countdown-finish AND its Continue tap both want to
     * begin the session, but only the first must win — otherwise the loop is
     * cancelled and re-scheduled (resetting the clock to the later event).
     */
    private val sessionState = SessionState()

    /** How long a user can be away before the session is re-armed. */
    private val LEAVE_COOLDOWN_MS = 3 * 60 * 1000L

    /**
     * Foreground poller state.
     *
     * The accessibility event stream (TYPE_WINDOW_STATE_CHANGED) is sufficient
     * for most transitions, but it has two gaps:
     *  1. When the user OPENS an app from its icon, the event can fire BEFORE
     *     UsageStatsManager records the app as foreground, so the "confirm real
     *     foreground" guard (step 6.5) sees the launcher and wrongly skips the
     *     interception ("open doesn't restrict, only switch does").
     *  2. Some OEM ROMs drop or delay window events entirely.
     *
     * The poller asks the system "what app is really on top right now?" every
     * ~1.5s via ForegroundChecker. Because it reads the genuine foreground, it
     * never false-positives on media notifications, and it reliably catches the
     * "open" case once usage stats settle. It only runs when usage access is
     * granted (ForegroundChecker returns null otherwise → no-op).
     */
    private var pollJob: Job? = null
    private val POLL_INTERVAL_MS = 1500L
    private var lastPolledPackage: String? = null
    private var lastDiagnosticSkip: Pair<String, String>? = null

    /**
     * Log an interception decision AND remember it, so the Diagnostics screen
     * can show why the last app was (or was not) intercepted without the tester
     * needing adb.
     */
    private fun decide(message: String) {
        lastDecision = message
        AppLogger.d(TAG, message)
    }

    /**
     * Like [decide], but also records the decision against the controlled app
     * so it survives later launcher/Recents events that would otherwise scroll
     * [lastDecision] off the Diagnostics screen.
     */
    private fun decideTarget(packageName: String, message: String) {
        lastDecision = message
        lastTargetDecision = message
        AppLogger.d(TAG, message)
        lastDiagnosticSkip = null
        recordInterception(packageName, message, knownTarget = true)
    }

    private fun recordInterception(packageName: String, reason: String, knownTarget: Boolean = false) {
        if (!BuildConfig.DEBUG) return
        if (!knownTarget) {
            val skip = packageName to reason
            if (skip == lastDiagnosticSkip) return
            lastDiagnosticSkip = skip
        }
        serviceScope.launch(Dispatchers.IO) {
            val repository = (applicationContext as AppauseApp).repository
            // Keep browsing unrelated apps out of the diagnostic file.
            if (knownTarget || runCatching { repository.findGroupForPackage(packageName) }.getOrNull() != null) {
                PersistentLog.log(applicationContext, "Intercept", "$packageName: $reason")
            }
        }
    }

    /**
     * Is this package background noise for burst detection?
     *
     * Enumerating OEM component names one by one turned out to be whack-a-mole:
     * HyperOS fires a DIFFERENT mix of helper packages on each launch
     * (quicksearchbox, *.systemui.plugin, personalassistant, ...), and every one
     * we failed to list made the burst detector mistake a GENUINE launch for a
     * phantom replay and skip the pause screen. That is exactly the
     * "it doesn't intercept any more" regression in v0.5.11 - v0.5.13.
     *
     * So instead of matching names, ask the system: anything shipped in the
     * system image (FLAG_SYSTEM) is a preinstalled component and counts as
     * noise. A genuine launch then contributes exactly ONE real package — the
     * app the user tapped — no matter what OEM helpers tag along.
     *
     * Deliberately NOT used by the main event filter (step 3): the user must
     * still be able to block preinstalled apps such as the OEM browser. And
     * because suppression is evaluated relative to the candidate (see
     * BurstTracker.isSuppressed), a preinstalled app can never suppress its
     * own interception either.
     */
    private fun isBurstNoisePackage(packageName: String): Boolean {
        // Launcher + the few components we know for certain.
        if (isSystemPackage(packageName)) return true
        return systemImageCache.getOrPut(packageName) {
            try {
                val flags = packageManager.getApplicationInfo(packageName, 0).flags
                (flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
            } catch (e: Exception) {
                // Unknown package — treat as a real app so we stay conservative
                // about phantom bursts rather than silently ignoring one.
                false
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        _processState.value = AccessibilityProcessState.UNKNOWN
        PersistentLog.log(this, "Svc", "AccessibilityService.onCreate pid=${android.os.Process.myPid()}")
        logAccessibilityLifecycle(PersistentLog.AccessibilityLifecycleEvent.CREATED)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        PersistentLog.log(this, "Svc", "onServiceConnected ENTER")
        logAccessibilityLifecycle(PersistentLog.AccessibilityLifecycleEvent.CONNECTED)
        AppLogger.d(TAG, "AccessibilityService connected and running")

        try {
            // Keep a static reference so the Settings screen can toggle the
            // monitoring notification at runtime (start/stop foreground).
            instance = this
            _processState.value = AccessibilityProcessState.CONNECTED
            connectedAt = System.currentTimeMillis()
            eventCount = 0L

            // Resolve the device's launcher package(s) so isSystemPackage() can
            // skip the home screen correctly on every OEM ROM.
            refreshHomePackages()
            registerCloseSystemDialogsReceiver()

            // Start the foreground poller (catches opens the window-event stream
            // misses; see pollJob docs). Harmless if usage access isn't granted.
            startForegroundPoller()

            // Re-arm persisted Temporary Pass expiry wakes lost to a previous
            // destroy or process death (the wake jobs are instance state, the
            // persisted expiries are not — see restore docs).
            restoreTemporaryPassExpiryWakes()

            // AccessibilityService binding is managed by the system. This optional
            // notification is informational and does not control service lifetime.
            createNotificationChannel()
            if (biliStoryActivities.isNotEmpty()) {
                storyBlockJob?.cancel()
                val settings = (applicationContext as AppauseApp).settingsDataStore
                storyBlockJob = serviceScope.launch {
                    combine(settings.isEnabled, settings.biliStoryBlock) { enabled, blockStory ->
                        enabled && blockStory
                    }.collect { storyBlockEnabled = it }
                }
            }
            serviceScope.launch {
                try {
                    val show = (applicationContext as AppauseApp).settingsDataStore.showNotification.first()
                    PersistentLog.log(this@AppauseAccessibilityService, "Svc", "showNotification preference=$show")
                    if (show) applyMonitoringNotification(true)
                } catch (e: Exception) {
                    PersistentLog.log(this@AppauseAccessibilityService, "Svc", "notification preference/apply error: ${e.message}")
                }
            }
            PersistentLog.log(this, "Svc", "onServiceConnected SETUP OK")
        } catch (e: Exception) {
            PersistentLog.log(this, "Svc", "onServiceConnected ERROR: ${e.javaClass.simpleName}: ${e.message}")
            AppLogger.e(TAG, "onServiceConnected error", e)
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerCloseSystemDialogsReceiver() {
        if (closeSystemDialogsReceiver != null) return

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != Intent.ACTION_CLOSE_SYSTEM_DIALOGS) return
                val reason = intent.getStringExtra("reason")
                AppLogger.d(
                    TAG,
                    "CLOSE_SYSTEM_DIALOGS reason=$reason " +
                        "deliveryUptime=${SystemClock.uptimeMillis()}"
                )
                if (reason == "recentapps") {
                    recentAppsTransitionAtUptime = SystemClock.uptimeMillis()
                    systemHomeDismissedTarget = null
                    cancelPendingHomeTransition()
                    return
                }
                recentAppsTransitionAtUptime = 0L
                if (!HomeTransitionPolicy.shouldDismissForSystemDialog(
                        reason = reason,
                        pausePresentationActive = pausePresentationActive(includeTarget = true) { pauseShown }
                    )
                ) {
                    return
                }
                val homePackage = homePackages.firstOrNull() ?: return
                cancelPendingHomeTransition()
                val targetPackage = pauseTargetPackage
                if (dismissAttachedOverlayForConfirmedHome(
                        homePackage = homePackage,
                        currentForegroundPackage = homePackage
                    )
                ) {
                    systemHomeDismissedTarget = targetPackage
                    systemHomeDismissedAtUptime = SystemClock.uptimeMillis()
                    AppLogger.d(TAG, "Confirmed system Home via CLOSE_SYSTEM_DIALOGS")
                }
            }
        }
        try {
            val filter = IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                // Keep the legacy platform overload until system-broadcast
                // delivery is verified across supported OEMs.
                registerReceiver(receiver, filter)
            }
            closeSystemDialogsReceiver = receiver
            AppLogger.d(TAG, "CLOSE_SYSTEM_DIALOGS receiver registered")
        } catch (e: Exception) {
            AppLogger.w(TAG, "CLOSE_SYSTEM_DIALOGS receiver registration failed", e)
        }
    }

    @Suppress("DEPRECATION")
    private fun unregisterCloseSystemDialogsReceiver() {
        val receiver = closeSystemDialogsReceiver ?: return
        closeSystemDialogsReceiver = null
        try {
            unregisterReceiver(receiver)
        } catch (e: Exception) {
            AppLogger.w(TAG, "CLOSE_SYSTEM_DIALOGS receiver unregister failed", e)
        }
    }

    /**
     * Show or remove the optional informational monitoring notification.
     */
    private fun applyMonitoringNotification(show: Boolean) {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (show) {
            try {
                val notification = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
                    .setContentTitle(getString(R.string.app_name))
                    .setContentText(getString(R.string.notification_monitoring))
                    .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                    .setOngoing(true)
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .build()
                notificationManager.notify(NOTIFICATION_ID, notification)
                PersistentLog.log(this, "Svc", "monitoring notification posted")
            } catch (e: Exception) {
                PersistentLog.log(this, "Svc", "monitoring notification failed: ${e.javaClass.simpleName}: ${e.message}")
                AppLogger.e(TAG, "Monitoring notification failed", e)
            }
        } else {
            try {
                notificationManager.cancel(NOTIFICATION_ID)
            } catch (e: Exception) {
                PersistentLog.log(this, "Svc", "monitoring notification removal failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /**
     * Called by the Settings screen when the user flips the notification toggle.
     * Re-reads the preference and applies it immediately (no service restart).
     */
    fun applyNotificationSetting() {
        serviceScope.launch {
            val show = (applicationContext as AppauseApp).settingsDataStore.showNotification.first()
            applyMonitoringNotification(show)
        }
    }

    /**
     * Create the notification channel for the monitoring notification.
     * Required on Android 8.0 (API 26) and above.
     */
    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW // LOW = no sound, no vibration
        ).apply {
            description = getString(R.string.notification_channel_desc)
        }
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.createNotificationChannel(channel)
    }

    /**
     * Periodically check the genuine foreground app and re-evaluate
     * interception. Complements the window-event stream (see pollJob docs).
     */
    private fun startForegroundPoller() {
        pollJob?.cancel()
        val repository = (applicationContext as AppauseApp).repository
        pollJob = serviceScope.launch {
            while (true) {
                delay(POLL_INTERVAL_MS)
                // getForegroundPackage() returns null when usage access isn't
                // granted — in that case the poller is a no-op and the event
                // stream (with its own fallback) remains the sole detector.
                val fg = withContext(Dispatchers.IO) {
                    ForegroundChecker.getForegroundPackage(applicationContext)
                } ?: continue

                // Wake reconcile for the leave window (see LeaveWindowPolicy):
                // after deep sleep the pending leave timers may not have fired
                // even though their wall-clock deadlines passed. The poller is
                // what runs first on wake, so sweep expired windows whose app
                // is NOT on screen right now; the on-screen return is handled
                // by the event path's eager re-arm in handleForegroundChangeImpl.
                val deadlinesNow = _leaveCooldownDeadlines.value
                if (deadlinesNow.isNotEmpty()) {
                    val nowMillis = System.currentTimeMillis()
                    for ((pkg, deadline) in deadlinesNow) {
                        if (pkg == fg) continue
                        if (LeaveWindowPolicy.shouldReArmOnWallClock(
                                deadlineMillis = deadline,
                                nowMillis = nowMillis,
                                isBypassed = InterceptionManager.isBypassed(pkg),
                                isSessionActive = sessionState.isForegroundActive(pkg)
                            )
                        ) {
                            AppLogger.d(TAG, "Poller: leave window expired by wall clock → re-arm $pkg")
                            reArm(pkg)
                        }
                    }
                }

                // The watchdog is intentionally lazy, but the poller must
                // evaluate it before the grouped-target short circuit so an
                // attached surface cannot prevent expiry indefinitely.
                val guardActive = pauseShown
                // v0.5.25: getForegroundPackage() is UNRELIABLE for grouped
                // (target) apps on HyperOS / Android 16 — it can report a
                // backgrounded target app as foreground, or report Appause
                // instead of the real app. The window-event stream is the
                // trusted source for these (v0.5.24 "trust the event"), so the
                // poller must NOT re-assert a grouped app as foreground. Doing
                // so silently poisons lastForegroundPackage / lastEventForeground
                // and swallows the next genuine re-open ("first open isn't
                // intercepted"). The poller still resets state promptly when a
                // NON-grouped app (launcher / system / other) is genuinely on top.
                val isGrouped = repository.findGroupForPackage(fg) != null
                if (isGrouped) {
                    if (fg != lastPolledPackage) {
                        recordInterception(fg, "UsageStats observed target; poller leaves interception to window events", knownTarget = true)
                    }
                    lastPolledPackage = fg
                    continue
                }
                // HyperOS can update UsageStats to the launcher without
                // delivering a launcher accessibility event. If the watchdog
                // has already released the guard, the normal skip path below
                // would leave an attached 2032 window covering Home. The
                // resolved HOME package is sufficient confirmation here.
                // F-27: do NOT defer to the CLOSE_SYSTEM_DIALOGS receiver —
                // Android 12+ stopped delivering that broadcast to normal
                // apps (verified on AOSP-34 emulator and HyperOS 16: gesture
                // Home left the 2032 card over the launcher indefinitely).
                // Registration succeeding never proved delivery.
                if (homePackages.contains(fg) &&
                    dismissAttachedOverlayForConfirmedHome(
                        homePackage = fg,
                        currentForegroundPackage = fg,
                        allowStaleForegroundFallback = pauseGuardWatchdogExpired
                    )
                ) {
                    lastPolledPackage = fg
                    continue
                }
                // Skip redundant evaluation when the foreground hasn't changed
                // and no pause is on screen.
                if (fg == lastPolledPackage && !guardActive) continue
                lastPolledPackage = fg
                try {
                    handleForegroundChange(fg)
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Error in poller handleForegroundChange for $fg", e)
                }
            }
        }
    }

    /**
     * A callback from the framework is positive evidence that this service
     * instance is live, even when a previous lifecycle callback left the
     * process-local health marker stale. Keep system-setting checks in the
     * health policy; this only reconciles evidence from the real service.
     */
    private fun markFrameworkConnectionObserved() {
        instance = this
        _processState.value = AccessibilityProcessState.CONNECTED
    }

    private val biliStoryActivities = BuildConfig.BILI_STORY_ACTIVITIES
        .split(',')
        .mapNotNull { ComponentName.unflattenFromString(it.trim()) }
    private var storyBlockJob: Job? = null
    private var storyBlockEnabled = false
    private var lastStoryBackAt: Long? = null

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        markFrameworkConnectionObserved()
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return

        val packageName = event.packageName?.toString() ?: return
        val eventUptime = event.eventTime

        // The regular package-level logic skips navigation within the same app.
        val eventClassName = event.className?.toString()
        val blockedActivity = if (storyBlockEnabled) {
            biliStoryActivities.firstOrNull {
                it.packageName == packageName && it.className == eventClassName
            }
        } else null
        if (blockedActivity != null) {
            val now = SystemClock.uptimeMillis()
            val lastBackAt = lastStoryBackAt
            if (lastBackAt != null && now - lastBackAt < 500L) return
            if (performGlobalAction(GLOBAL_ACTION_BACK)) {
                lastStoryBackAt = now
                AppLogger.d(TAG, "Bilibili story blocked: ${blockedActivity.flattenToShortString()}")
                return
            }
        }


        // Diagnostics: proves the service is genuinely receiving events.
        eventCount++
        lastEventPackage = packageName
        lastEventAt = System.currentTimeMillis()

        // A launcher event is the system's navigation signal. Do not dismiss
        // immediately: Recents can emit launcher/system windows while its
        // animation is settling. Wait briefly, and only proceed if no real app
        // event replaces the launcher as the observed destination.
        // `pauseShown` has a watchdog for hidden/broken fallback windows. A
        // still-attached standalone overlay must remain an active presentation
        // signal here, otherwise the watchdog can make system Home fall through
        // the system-package early exit while the 2032 window still covers the
        // launcher.
        // Evaluate the lazy watchdog before the attached-window signals below.
        // Otherwise overlayAttached short-circuits the read and the max-hold
        // expiry is delayed until an unrelated decision happens to inspect it.
        val guardActive = pauseShown
        val pausePresentationActive = pausePresentationActive(includeTarget = true) { guardActive }
        val watchdogHomeConfirmationPending = pauseGuardWatchdogExpired &&
            pendingHomeTransition != null
        val deferImmediateHomeHandling = HomeTransitionPolicy.shouldDeferImmediateHandling(
            isHomePackage = homePackages.contains(packageName),
            pauseShown = pausePresentationActive
        )
        if (homePackages.contains(packageName)) {
            lastObservedNavigationPackage = packageName
            // A deferred launcher event still HAPPENED, so it must still be
            // recorded. handleForegroundChange() is skipped below while a
            // cooldown is up, and it is the only place that refreshes
            // lastEventForeground. Without this line both "what we saw last"
            // markers stay pinned to the target app, so the step 2.6 dedup
            // (`pkg == lastForegroundPackage && pkg == previousEventPackage`)
            // stays true forever and every later open of that app is swallowed
            // as a duplicate — the "it stops intercepting after I go Home"
            // deadlock. Recording the launcher breaks the comparison.
            lastEventForeground = packageName
            if (pauseGuardWatchdogExpired &&
                !isRecentAppsTransitionActive()
            ) {
                // After the logical guard expires, this resolved launcher event
                // is the bounded fail-open signal. Remove any still-attached
                // 2032 surface immediately instead of waiting on stale UsageStats.
                dismissAttachedOverlayForConfirmedHome(
                    homePackage = packageName,
                    currentForegroundPackage = packageName,
                    allowStaleForegroundFallback = true
                )
            }
            if (!isRecentAppsTransitionActive()) {
                scheduleHomeTransitionConfirmation(
                    homePackage = packageName,
                    homeEventTime = eventUptime,
                    allowStaleForegroundFallback = pauseGuardWatchdogExpired
                )
                // A launcher event plus a matching UsageStats foreground result is
                // definitive Home evidence. Dismiss immediately; keep the bounded
                // handler above as the Recents/lagging-UsageStats fallback.
                serviceScope.launch {
                    try {
                        val currentForegroundPackage = withContext(Dispatchers.IO) {
                            HomeTransitionPolicy.resolveForegroundEvidence(
                                ForegroundChecker.getForegroundPackage(applicationContext),
                                applicationContext.packageName
                            )
                        }
                        if (!isRecentAppsTransitionActive() &&
                            HomeTransitionPolicy.shouldConfirm(
                                homePackage = packageName,
                                lastObservedNavigationPackage = lastObservedNavigationPackage,
                                pauseShown = pausePresentationActive(includeTarget = true) { pauseShown },
                                homeEventTime = eventUptime,
                                latestRealForegroundEventTime = latestRealForegroundEventTime,
                                currentForegroundPackage = currentForegroundPackage
                            ) && dismissAttachedOverlayForConfirmedHome(
                                homePackage = packageName,
                                currentForegroundPackage = currentForegroundPackage
                            )
                        ) {
                            cancelPendingHomeTransition()
                        }
                    } catch (e: Exception) {
                        AppLogger.e(TAG, "Error checking immediate Home confirmation", e)
                    }
                }
            }
        } else if (pausePresentationActive && isSystemPackage(packageName)) {
            // On some platforms, HOME surfaces only a system navigation helper
            // (for example Android's quick-search box) to accessibility while
            // the 2032 window is attached. Confirm the actual destination via
            // UsageStats before removing the overlay; a system event alone is
            // never treated as proof of Home. Preserve a stronger Launcher
            // confirmation if it was already scheduled for this transition.
            if (pendingHomeTransition == null) {
                scheduleSystemUiHomeConfirmation()
            }
        } else if (packageName != applicationContext.packageName && !isSystemPackage(packageName)) {
            // A real app event means the pending launcher transition was not
            // the final destination. Its normal foreground handling below is
            // still responsible for dismissing an active cooldown if needed.
            lastObservedNavigationPackage = packageName
            if (eventUptime > latestRealForegroundEventTime) {
                latestRealForegroundEventTime = eventUptime
            }
            if (watchdogHomeConfirmationPending) {
                // Keep the bounded Home confirmation alive. A late target
                // event can be emitted while the launcher transition settles;
                // the confirmation will query the real foreground before it
                // dismisses anything.
                AppLogger.d(TAG, "Defer late target event while watchdog Home confirmation settles")
            } else {
                cancelPendingHomeTransition()
            }
        }

        AppLogger.d(
            TAG,
            "Event received: package=$packageName, class=${event.className}, " +
                "eventTime=${eventUptime}, deliveryUptime=${SystemClock.uptimeMillis()}"
        )

        // Record the burst fingerprint for Recents-replay detection (step 6.5
        // uses it as one of three signals confirming a genuine open). Must run
        // synchronously here (not inside the coroutine) so events are clustered
        // in arrival order within the burst window.
        burstTracker.record(System.currentTimeMillis(), packageName, applicationContext.packageName) {
            isBurstNoisePackage(it)
        }

        // Use a coroutine because we need to suspend for Repository queries.
        if (deferImmediateHomeHandling || watchdogHomeConfirmationPending) {
            AppLogger.d(TAG, "Defer Home handling while cooldown overlay is showing")
        } else {
            serviceScope.launch {
                try {
                    handleForegroundChange(packageName, eventUptime = eventUptime)
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Error in handleForegroundChange for $packageName", e)
                }
            }
        }
    }

    private fun scheduleHomeTransitionConfirmation(
        homePackage: String,
        homeEventTime: Long,
        allowStaleForegroundFallback: Boolean = false,
        retryForegroundCheck: Boolean = true
    ) {
        cancelPendingHomeTransition()
        val confirmation = Runnable {
            pendingHomeTransition = null
            if (!HomeTransitionPolicy.shouldConfirm(
                    homePackage = homePackage,
                    lastObservedNavigationPackage = lastObservedNavigationPackage,
                    pauseShown = pausePresentationActive(includeTarget = true) { pauseShown },
                    homeEventTime = homeEventTime,
                    latestRealForegroundEventTime = latestRealForegroundEventTime
                )
            ) {
                return@Runnable
            }
            serviceScope.launch {
                try {
                    val currentForegroundPackage = withContext(Dispatchers.IO) {
                        HomeTransitionPolicy.resolveForegroundEvidence(
                            ForegroundChecker.getForegroundPackage(applicationContext),
                            applicationContext.packageName
                        )
                    }
                    if (!HomeTransitionPolicy.shouldConfirm(
                            homePackage = homePackage,
                            lastObservedNavigationPackage = lastObservedNavigationPackage,
                            pauseShown = pausePresentationActive(includeTarget = true) { pauseShown },
                            homeEventTime = homeEventTime,
                            latestRealForegroundEventTime = latestRealForegroundEventTime,
                            currentForegroundPackage = currentForegroundPackage,
                            allowStaleForegroundFallback = allowStaleForegroundFallback
                        )
                    ) {
                        // UsageStats can lag a real Home transition. Recheck once,
                        // but keep the countdown if another app is still resumed.
                        if (retryForegroundCheck && !allowStaleForegroundFallback &&
                            pendingHomeTransition == null && !isRecentAppsTransitionActive() &&
                            currentForegroundPackage != null &&
                            currentForegroundPackage != homePackage &&
                            HomeTransitionPolicy.shouldConfirm(
                                homePackage = homePackage,
                                lastObservedNavigationPackage = lastObservedNavigationPackage,
                                pauseShown = pausePresentationActive(includeTarget = true) { pauseShown },
                                homeEventTime = homeEventTime,
                                latestRealForegroundEventTime = latestRealForegroundEventTime
                            )
                        ) {
                            scheduleHomeTransitionConfirmation(
                                homePackage = homePackage,
                                homeEventTime = homeEventTime,
                                retryForegroundCheck = false
                            )
                        }
                        return@launch
                    }
                    if (isRecentAppsTransitionActive()) return@launch
                    if (dismissAttachedOverlayForConfirmedHome(
                            homePackage = homePackage,
                            currentForegroundPackage = currentForegroundPackage,
                            allowStaleForegroundFallback = allowStaleForegroundFallback
                        )
                    ) {
                        return@launch
                    }
                    // The launcher remained the last observed user destination
                    // through the settle window. This event-based confirmation
                    // covers devices where UsageStats cannot identify the foreground.
                    handleForegroundChange(homePackage, homeEventConfirmed = true)
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Error confirming Home transition", e)
                }
            }
        }
        pendingHomeTransition = confirmation
        homeTransitionHandler.postDelayed(confirmation, HOME_TRANSITION_SETTLE_MS)
    }

    private fun dismissAttachedOverlayForConfirmedHome(
        homePackage: String,
        currentForegroundPackage: String?,
        allowStaleForegroundFallback: Boolean = false
    ): Boolean {
        val targetPackage = pauseTargetPackage
        val pausePresentationActive = pausePresentationActive(includeTarget = false) { pauseShown }
        if (!HomeTransitionPolicy.shouldDismissForConfirmedHome(
                homePackage = homePackage,
                currentForegroundPackage = currentForegroundPackage,
                pausePresentationActive = pausePresentationActive,
                allowStaleForegroundFallback = allowStaleForegroundFallback
            )
        ) {
            return false
        }
        if (targetPackage != null) {
            InterceptionManager.clearBypass(targetPackage)
            cancelReRemind(targetPackage)
            // Home can emit the same late target events as the Cancel button.
            noteCancelled(targetPackage)
        }
        AppLogger.d(TAG, "Confirmed system Home — dismissing standalone overlay")
        overlayManager.dismiss("confirmed Home")
        lastForegroundPackage = homePackage
        lastEventForeground = homePackage
        return true
    }

    private fun scheduleSystemUiHomeConfirmation() {
        cancelPendingHomeTransition()
        val confirmation = Runnable {
            pendingHomeTransition = null
            serviceScope.launch {
                try {
                    val pausePresentationActive = pausePresentationActive(includeTarget = true) { pauseShown }
                    val currentForegroundPackage = withContext(Dispatchers.IO) {
                        HomeTransitionPolicy.resolveForegroundEvidence(
                            ForegroundChecker.getForegroundPackage(applicationContext),
                            applicationContext.packageName
                        )
                    }
                    if (!HomeTransitionPolicy.shouldConfirmSystemUiHome(
                            pausePresentationActive = pausePresentationActive,
                            currentForegroundPackage = currentForegroundPackage,
                            homePackages = homePackages
                        )
                    ) {
                        return@launch
                    }
                    val targetPackage = pauseTargetPackage
                    if (targetPackage != null) {
                        InterceptionManager.clearBypass(targetPackage)
                        noteCancelled(targetPackage)
                    }
                    AppLogger.d(
                        TAG,
                        "Confirmed system UI Home — dismissing standalone overlay"
                    )
                    overlayManager.dismiss("confirmed Home via SystemUI")
                    lastForegroundPackage = currentForegroundPackage
                    lastEventForeground = currentForegroundPackage
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Error confirming SystemUI Home transition", e)
                }
            }
        }
        pendingHomeTransition = confirmation
        homeTransitionHandler.postDelayed(confirmation, HOME_TRANSITION_SETTLE_MS)
    }

    private fun cancelPendingHomeTransition() {
        pendingHomeTransition?.let(homeTransitionHandler::removeCallbacks)
        pendingHomeTransition = null
    }

    private fun isRecentAppsTransitionActive(): Boolean {
        val age = SystemClock.uptimeMillis() - recentAppsTransitionAtUptime
        if (HomeTransitionPolicy.shouldDeferHomeConfirmationDuringRecents(
                ageMs = age,
                graceMs = RECENTS_HOME_CONFIRMATION_GUARD_MS
            )
        ) {
            return true
        }
        if (age > RECENTS_HOME_CONFIRMATION_GUARD_MS) recentAppsTransitionAtUptime = 0L
        return false
    }

    private fun pausePresentationActive(
        includeTarget: Boolean,
        pauseShown: () -> Boolean
    ): Boolean = PausePresentationPolicy.isActive(
        includeTarget = includeTarget,
        targetPresent = { pauseTargetPackage != null },
        overlayShowing = { overlayManager.isShowing },
        overlayAttached = { OverlayManager.overlayAttached },
        activityVisible = { pauseActivityVisible },
        pauseShown = pauseShown
    )

    /**
     * Core interception logic. Called for every foreground app change.
     *
     * Since the interception testability refactor, this method is a thin
     * orchestrator: the WHAT (the filter chain, steps 1–6.6) lives in the pure
     * [InterceptionDecider], and this method executes the HOW (the side
     * effects the original inline code performed — timers, bypass changes,
     * overlay calls, diagnostics writes, and the lastForegroundPackage /
     * justCancelledPackage bookkeeping). The decision order, the exact reason
     * strings remain shared with the pure decision layer.
     *
     * Decision flow (unchanged):
     * 1. Is Appause disabled? → skip
     * 2. Is it Appause itself? → skip
     * 3. Is it a confirmed Home transition with a cooldown active? → abandon
     * 4. Is it a system package (launcher, system UI)? → skip
     * 5. Is it currently bypassed? → skip (user already completed cooldown)
     * 6. Is it the same as last foreground? → skip (Activity switch, not app switch)
     * 7. Does it belong to a configured group? → if yes, INTERCEPT
     * 8. Otherwise → skip (not a target app)
     */
    // internal (not private) so the orchestration tests can drive the exact
    // decision→side-effect boundary the poller and the event path both use.
    internal suspend fun handleForegroundChange(
        packageName: String,
        homeEventConfirmed: Boolean = false,
        eventUptime: Long = SystemClock.uptimeMillis()
    ) = foregroundChangeSingleFlight.run {
        handleForegroundChangeImpl(packageName, homeEventConfirmed, eventUptime)
    }

    private suspend fun handleForegroundChangeImpl(
        packageName: String,
        homeEventConfirmed: Boolean,
        eventUptime: Long
    ) {
        // Capture the package from the PREVIOUS call before overwriting, so the
        // dedup guards below can distinguish a genuine re-open from an in-app
        // Activity switch.
        val prevForeground = lastEventForeground
        lastEventForeground = packageName

        val app = applicationContext as AppauseApp
        val repository = app.repository

        // Capture the pause target once, like the original `val target = ...`
        // read inside the old step 4.5 (a volatile field must not be read twice
        // where the original read it once).
        val currentPauseTarget = pauseTargetPackage
        val suppressExitEvent = shouldSuppressPauseExitEvent(packageName, eventUptime)

        if (shouldSkipLateSystemHomeTarget(packageName)) {
            decide("SKIP: stale target event after system Home")
            recordInterception(packageName, "SKIP: stale target event after system Home")
            return
        }

        // Wall-clock reconcile for the leave window: deep sleep freezes the
        // uptime clock that leaveTimers' delay() runs on, while the recorded
        // deadline keeps counting wall time. Re-arm BEFORE deciding, so a
        // returning user takes the fresh-cooldown path instead of the Resume
        // branch — Resume would cancel the still-pending timer and the
        // cooldown would never happen, even though the Home card already
        // showed the window as expired (see LeaveWindowPolicy).
        if (LeaveWindowPolicy.shouldReArmOnWallClock(
                deadlineMillis = _leaveCooldownDeadlines.value[packageName],
                nowMillis = System.currentTimeMillis(),
                isBypassed = InterceptionManager.isBypassed(packageName),
                isSessionActive = sessionState.isForegroundActive(packageName)
            )
        ) {
            AppLogger.d(TAG, "Leave window expired by wall clock → eager re-arm for $packageName")
            reArm(packageName)
        }

        // Steps 1–5: pure decision (suspends only for the enabled check, as before).
        val decision = InterceptionDecider.decidePreGroup(
            InterceptionDecider.PreGroupInput(
                packageName = packageName,
                previousEventPackage = prevForeground,
                lastForegroundPackage = lastForegroundPackage,
                justCancelledPackage = justCancelledPackage,
                isEnabled = repository.isEnabled.first(),
                isOwnPackage = packageName == applicationContext.packageName,
                isSystemPackage = isSystemPackage(packageName),
                isHomePackage = homePackages.contains(packageName),
                isHomeForegroundConfirmed = homeEventConfirmed ||
                    (homePackages.contains(packageName) &&
                        ForegroundChecker.getForegroundPackage(applicationContext) == packageName),
                isBypassed = InterceptionManager.isBypassed(packageName),
                isSessionActive = sessionState.isForegroundActive(packageName),
                isTemporaryPassActive = repository.isTemporaryPassActive(
                    packageName,
                    System.currentTimeMillis()
                ),
                // Passed as a function so the guard's staleness watchdog runs
                // at exactly the same read points as the original inline code.
                pauseShown = { pauseShown },
                pauseTargetPackage = currentPauseTarget,
                isPauseTargetBypassed = currentPauseTarget != null &&
                    InterceptionManager.isBypassed(currentPauseTarget),
                redirectedFromPackage = redirectedFromPackage,
                suppressExitEvent = suppressExitEvent
            )
        )

        val skipReason = if (decision is PreGroupDecision.SkipDedup) "SKIP: duplicate foreground"
            else decision.diagnosticsReason
        if (skipReason != null && decision !is PreGroupDecision.SkipSelf) {
            recordInterception(packageName, skipReason)
        }
        when (decision) {
            is PreGroupDecision.SkipDisabled -> decide(decision.diagnosticsReason)

            is PreGroupDecision.SkipSelf -> {
                decide(decision.diagnosticsReason)
                lastForegroundPackage = packageName
            }

            is PreGroupDecision.SkipStaleCancelled -> {
                lastEventForeground = prevForeground
                decide(decision.diagnosticsReason)
            }

            is PreGroupDecision.SkipStaleRedirect -> {
                lastEventForeground = prevForeground
                decide(decision.diagnosticsReason)
            }

            is PreGroupDecision.SkipDedup ->
                // The original step 2.6 logged WITHOUT writing lastDecision.
                AppLogger.d(TAG, decision.logLine)

            is PreGroupDecision.SkipSystem -> {
                decide(decision.diagnosticsReason)
                // A confirmed launcher transition can reach this normal system
                // branch as well as the deferred Home path. Reuse the same
                // foreground-confirmed dismissal so Home cannot leave an
                // accessibility window over Launcher.
                if (homePackages.contains(packageName) &&
                    dismissAttachedOverlayForConfirmedHome(
                        homePackage = packageName,
                        currentForegroundPackage = withContext(Dispatchers.IO) {
                            ForegroundChecker.getForegroundPackage(applicationContext)
                        }
                    )
                ) {
                    return
                }
                // The user left the previous app (via Home, Recents, etc.).
                // Start its 3-min away cooldown instead of clearing the bypass
                // immediately. This is the core fix for the in-app transient-switch
                // bug: opening a gallery/chooser/player used to clear the bypass and
                // re-pop the cooldown. Now the session survives short detours.
                maybeStartLeaveTimerFor(lastForegroundPackage, packageName)
                lastForegroundPackage = packageName
            }

            is PreGroupDecision.Resume -> {
                // The user returned to this app within the leave window — cancel
                // its away cooldown and let them continue without re-interception.
                cancelLeaveTimer(packageName)
                decide(decision.diagnosticsReason)
                lastForegroundPackage = packageName
            }

            is PreGroupDecision.SkipTemporaryPass -> {
                decide(decision.diagnosticsReason)
                // Keep normal leave/re-arm behavior for any previous bypass;
                // the persisted pass itself remains independent.
                maybeStartLeaveTimerFor(lastForegroundPackage, packageName)
                lastForegroundPackage = packageName
            }

            is PreGroupDecision.AbandonCooldown -> {
                if (!homePackages.contains(packageName)) {
                    val pauseStartedAt = pauseGuardRaisedAt
                    val stillInTarget = withContext(Dispatchers.IO) {
                        // OEM panels can report a preinstalled app's window over a resumed target.
                        val flags = try {
                            packageManager.getApplicationInfo(packageName, 0).flags
                        } catch (_: PackageManager.NameNotFoundException) {
                            0
                        }
                        val systemApp = flags and (ApplicationInfo.FLAG_SYSTEM or
                            ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                        systemApp && ForegroundChecker.getForegroundPackage(applicationContext) ==
                            decision.targetPackage
                    }
                    if (pauseTargetPackage != decision.targetPackage || pauseGuardRaisedAt != pauseStartedAt) {
                        return
                    }
                    if (stillInTarget) {
                        if (lastEventForeground == packageName) lastEventForeground = prevForeground
                        if (lastObservedNavigationPackage == packageName &&
                            latestRealForegroundEventTime == eventUptime
                        ) {
                            lastObservedNavigationPackage = decision.targetPackage
                        }
                        decide("KEEP COOLDOWN: $packageName window over ${decision.targetPackage}")
                        return
                    }
                }
                // Mid-cooldown switch-away: a DIFFERENT real app just became
                // foreground while the pause screen was up and the user never
                // tapped Continue. On HyperOS the accessibility overlay can be
                // hidden-but-not-removed, leaving overlayAttached=true and the
                // guard stuck forever (the watchdog can't release an attached
                // window). Dismiss it now so the guard is released and the next
                // genuine open re-cools instead of being silently skipped forever.
                AppLogger.w(TAG, decision.warnLine)
                overlayManager.dismiss("foreground changed to ${decision.userWentTo}")
                InterceptionManager.clearBypass(decision.targetPackage)
                noteCancelled(decision.targetPackage)
                pauseTargetPackage = null
                lastForegroundPackage = packageName
            }

            is PreGroupDecision.SkipPauseShown -> {
                decide(decision.diagnosticsReason)
                // A previously bypassed app is now in the background — start its
                // away cooldown (e.g. user opened app B while the cooldown for app
                // A is on screen). If the user returns within 3 min it resumes.
                maybeStartLeaveTimerFor(lastForegroundPackage, packageName)
            }

            is PreGroupDecision.SkipDuplicate -> decide(decision.diagnosticsReason)

            is PreGroupDecision.ProceedToGroupLookup -> {
                // The foreground changed to a non-bypassed, non-system app.
                // If the previous app WAS bypassed, the user left it → start its
                // 3-min away cooldown (re-arm only if they stay away past the window).
                maybeStartLeaveTimerFor(lastForegroundPackage, packageName)
                lastForegroundPackage = packageName

                // 6. Check if this app belongs to any configured group
                //    (this suspension is why the decision runs in two stages —
                //    the guard/bypass state is re-read afterwards, as before).
                val group = repository.findGroupForPackage(packageName)

                // 6.5. v0.5.24: TRUST THE ACCESSIBILITY EVENT — intercept
                //      immediately. The only suppressor is the recents-replay
                //      burst guard (see BurstTracker for the full history).
                val burstSuppressed = burstTracker.isSuppressed(System.currentTimeMillis(), packageName)

                val postDecision = InterceptionDecider.decidePostGroup(
                    InterceptionDecider.PostGroupInput(
                        packageName = packageName,
                        group = group,
                        burstSuppressed = burstSuppressed,
                        burstRealPackages = burstTracker.realPackagesSnapshot(),
                        pauseShown = { pauseShown },
                        isBypassed = InterceptionManager.isBypassed(packageName),
                        isTemporaryPassActive = repository.isTemporaryPassActive(
                            packageName,
                            System.currentTimeMillis()
                        )
                    )
                )

                if (postDecision !is PostGroupDecision.SkipNoGroup) {
                    AppLogger.d(
                        TAG,
                        "6.5 event=$packageName burstSuppress=$burstSuppressed burstReal=${burstTracker.realPackagesSnapshot()}"
                    )
                }

                when (postDecision) {
                    is PostGroupDecision.SkipNoGroup -> decide(postDecision.diagnosticsReason)

                    is PostGroupDecision.SkipTemporaryPass ->
                        decideTarget(packageName, postDecision.diagnosticsReason)

                    is PostGroupDecision.SkipBurstReplay ->
                        decideTarget(packageName, postDecision.diagnosticsReason)

                    is PostGroupDecision.SkipStateChanged ->
                        decideTarget(packageName, postDecision.diagnosticsReason)

                    is PostGroupDecision.Intercept -> {
                        // Cancel/redirect can happen while the repository query is suspended.
                        if (shouldSuppressPauseExitEvent(packageName, eventUptime)) {
                            decide("SKIP: late target event after leaving pause ($packageName)")
                            recordInterception(packageName, "SKIP: late target event after leaving pause", knownTarget = true)
                            return
                        }
                        // 7. Intercept! Show the cooldown overlay.
                        decideTarget(packageName, postDecision.diagnosticsReason)
                        // The decider only returns Intercept when the group
                        // lookup succeeded, so this null check never fires.
                        val targetGroup = group ?: return
                        showCooldownOverlay(
                            packageName,
                            targetGroup.id,
                            targetGroup.cooldownSeconds,
                            targetGroup.reRemindMinutes,
                            targetGroup.reRemindCooldownSeconds,
                            reRemindRepeat = targetGroup.reRemindRepeat,
                            reRemindEscalate = targetGroup.reRemindEscalate
                        )
                    }
                }
            }
        }
    }

    // v0.5.15/v0.5.16/v0.5.17/v0.5.18 interception history:
    // - v0.5.11 removed the v0.5.1 usage-event confirmation and gated
    //   interception solely on the package-burst guard (isBurstSuppressed). A
    //   genuine launch and a Recents replay emit the SAME burst of window events
    //   (incl. OTHER real apps), so the count-based guard could not tell them
    //   apart and skipped real launches → "it doesn't intercept any more".
    // - v0.5.15+ restored ForegroundChecker (the system usage-event log via
    //   queryEvents — which HyperOS does NOT spoof for replays).
    // - v0.5.17 confirmed a genuine RESUMED in the recent window, but on
    //   HyperOS a very brief open (<~200 ms) may not leave a RESUMED record, so
    //   "opened then glanced back to Appause" was still skipped (diag 2026-08-11
    //   09:05 showed exactly this: xhs opened at :24.657, back in Appause at
    //   :24.814, wasResumedRecently=false).
    // - v0.5.18 fixes it with THREE independent confirming signals in an OR
    //   (step 6.5): (a) usage log still on top after 600 ms, (b) a genuine
    //   RESUMED in the window, (c) the window-event burst is a genuine-launch
    //   SHAPE (one real app, not a Recents replay). (c) is the one that survives
    //   the quick bounce-back because it reads the accessibility burst, not the
    //   usage log. The package-burst guard is re-enabled but NON-GATING (one
    //   branch of the OR), so it can only catch clear Recents replays and can no
    //   longer single-handedly suppress a real launch.
    // - v0.5.19: the 600 ms UsageStats re-check (RETRY_FOREGROUND_MS) made the
    //   pause screen appear LATE — only after the user switched back to Appause,
    //   never while the app was open. The burst shape is conclusive the instant
    //   the app opens, so we now wait only ~200 ms (BURST_CONFIRM_DELAY_MS, just
    //   long enough for a Recents replay's 2nd real app to appear) and then
    //   intercept on the burst shape. Interception is now instant AND still
    //   catches replays AND still survives a quick switch-back.
    // - v0.5.22 (final): direct comparison with the user's WORKING release APK
    //   (base.apk, v0.5.1, byte-identical code) showed the difference is runtime
    //   permissions, not code: the release has no Usage Access → its
    //   confirmation was skipped → interception fired instantly. The debug build
    //   had Usage Access granted → the confirmation ran against HyperOS's usage
    //   log, which never records xhs's RESUMED → "real=Appause" → skip/late.
    //   So the usage-log confirmation is removed entirely; the ONLY check is the
    //   burst shape after a 60 ms settle (a replay's 2nd real app arrives in
    //   ~3 ms, so 60 ms is ample). Interception is now as fast as the release.
    // - v0.5.23: restored the v0.5.1 usage-log confirmation (immediate check +
    //   600 ms re-check) plus a wasResumedRecently tie-breaker, with full step
    //   6.5 diagnostics. Diagnostics from the user's device then PROVED the
    //   usage-event log is unreliable for the target apps on this HyperOS build:
    //   opening xhs fired event=com.xingin.xhs, yet getForegroundPackage()
    //   returned "com.appause.android.debug" and wasResumedRecently(xhs)=false
    //   → xhs was SKIPped; bilibili only intercepted via wasResumedRecently at
    //   the 600 ms mark, by which time the user was back in Appause → the pause
    //   screen landed over Appause ("intercepts only after returning to
    //   Appause"). The 600 ms delay + unreliable usage log were the cause.
    // - v0.5.24 (current): TRUST THE ACCESSIBILITY EVENT. Intercept
    //   immediately on the event package — it is the genuine foreground in every
    //   real open. The ONLY suppressor left is the recents-replay burst guard
    //   (isBurstSuppressed), with its threshold RAISED from 2 to 3 distinct real
    //   apps (BURST_MIN_DISTINCT) so a genuine open — one target app, or at most
    //   two if switching directly from another grouped app — never trips it.
    //   No usage-log gate, no 600 ms delay. The pause screen now lands WHILE the
    //   target app is on screen.

    /**
     * Resolve the device's launcher package(s) via the HOME intent.
     *
     * Replaces a hard-coded OEM launcher list so we correctly skip the home
     * screen on every device (Xiaomi, Huawei, OPPO, vivo, realme, Meizu,
     * Honor, Nothing, etc.) without maintaining a fragile, always-incomplete list.
     */
    // internal (not private) so the production-input adapter tests can drive
    // the HOME-intent resolution and observe the resulting package set through
    // behavior (system-package filtering), not through a parallel implementation.
    internal fun refreshHomePackages() {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        homePackages = try {
            val queriedPackages = packageManager.queryIntentActivities(intent, 0)
                .mapNotNull { it.activityInfo?.packageName }
            val defaultPackage = packageManager.resolveActivity(
                intent,
                android.content.pm.PackageManager.MATCH_DEFAULT_ONLY
            )?.activityInfo?.packageName
            (queriedPackages + listOfNotNull(defaultPackage)).toSet()
        } catch (e: Exception) {
            emptySet()
        }
        AppLogger.d(TAG, "Resolved HOME packages: $homePackages")
    }

    /**
     * Check if a package is a system UI component we should always ignore.
     *
     * Instead of maintaining a hard-coded list of OEM launchers (which misses
     * devices like realme, Meizu, Honor, Nothing, etc.), we resolve the
     * launcher package(s) dynamically via the HOME intent in refreshHomePackages()
     * and treat any of them as the home screen.
     *
     * We still hard-code a few non-launcher system components that should always
     * be skipped (system UI, settings, permission controller, and the Google
     * search box that owns the recents gesture on Pixel devices).
     */
    private fun isSystemPackage(packageName: String): Boolean {
        // Any app that can handle the HOME intent is a launcher — skip it.
        if (homePackages.contains(packageName)) return true
        // Non-launcher system UI components we always ignore.
        return packageName.startsWith("com.android.systemui") ||
            packageName.endsWith(".systemui.plugin") ||   // e.g. miui.systemui.plugin / com.miui.systemui.plugin
            packageName == "com.android.settings" ||
            packageName == "com.android.quicksearchbox" ||          // AOSP quick-search box (fires on every home-screen change)
            packageName == "com.google.android.googlequicksearchbox" ||
            packageName == "com.miui.personalassistant" ||         // MIUI smart assistant/sidebar — fires on EVERY home interaction, including genuine launches
            packageName == "com.android.permissioncontroller" ||
            packageName == "com.google.android.permissioncontroller"
    }

    /**
     * Show the cooldown overlay using TYPE_ACCESSIBILITY_OVERLAY.
     *
     * Why an overlay instead of launching an Activity?
     * - On MIUI (Xiaomi) and other OEM ROMs, startActivity() from a Service
     *   is silently blocked — the Activity never appears on screen.
     * - TYPE_ACCESSIBILITY_OVERLAY draws above ALL apps without needing
     *   the SYSTEM_ALERT_WINDOW permission. It works on every OEM ROM.
     * - The overlay captures all touches, so the user can only interact
     *   with the Cancel or Continue buttons.
     */
    internal open fun showCooldownOverlay(
        packageName: String,
        groupId: Long,
        cooldownSeconds: Int,
        reRemindMinutes: Int = 0,
        reRemindCooldownSeconds: Int = 0,
        isReRemind: Boolean = false,
        reRemindRepeat: Boolean = true,
        reRemindEscalate: Boolean = false
    ) {
        overlayManager.show(this, packageName, groupId, cooldownSeconds, reRemindMinutes, reRemindCooldownSeconds, isReRemind, reRemindRepeat, reRemindEscalate)
    }

    private suspend fun shouldSuppressPauseExitEvent(packageName: String, eventUptime: Long): Boolean {
        if (packageName != justCancelledPackage && packageName != redirectedFromPackage) return false
        val exitedAt = pauseExitAtUptime
        val foreground = withContext(Dispatchers.IO) {
            ForegroundChecker.getForegroundPackage(applicationContext)
        }
        // A newer exit may have been recorded while the query was suspended.
        if (exitedAt != pauseExitAtUptime) {
            return packageName == justCancelledPackage || packageName == redirectedFromPackage
        }
        val suppress = PauseExitPolicy.shouldSuppress(
            exitedAtUptime = exitedAt,
            eventUptime = eventUptime,
            nowUptime = SystemClock.uptimeMillis(),
            targetPackage = packageName,
            currentForegroundPackage = foreground,
            ownPackage = applicationContext.packageName
        )
        if (!suppress) {
            if (justCancelledPackage == packageName) clearCancelledPackage()
            if (redirectedFromPackage == packageName) {
                redirectClearHandler.removeCallbacksAndMessages(null)
                redirectedFromPackage = null
            }
            // A confirmed reopen must not fall into the old duplicate guard.
            lastForegroundPackage = null
        }
        return suppress
    }

    private suspend fun shouldSkipLateSystemHomeTarget(packageName: String): Boolean {
        val dismissedTarget = systemHomeDismissedTarget ?: return false
        val age = SystemClock.uptimeMillis() - systemHomeDismissedAtUptime
        if (age !in 0..SYSTEM_HOME_LATE_EVENT_GRACE_MS || packageName != dismissedTarget) {
            if (age > SYSTEM_HOME_LATE_EVENT_GRACE_MS) systemHomeDismissedTarget = null
            return false
        }

        val currentForegroundPackage = withContext(Dispatchers.IO) {
            HomeTransitionPolicy.resolveForegroundEvidence(
                ForegroundChecker.getForegroundPackage(applicationContext),
                applicationContext.packageName
            )
        }
        if (HomeTransitionPolicy.shouldIgnoreLateSystemHomeTarget(
                packageName = packageName,
                dismissedTargetPackage = dismissedTarget,
                currentForegroundPackage = currentForegroundPackage,
                homePackages = homePackages,
                ageMs = age,
                graceMs = SYSTEM_HOME_LATE_EVENT_GRACE_MS
            )
        ) {
            AppLogger.d(
                TAG,
                "Ignoring stale target event after system Home: $packageName " +
                    "foreground=$currentForegroundPackage ageMs=$age"
            )
            return true
        }

        // A target foreground answer is evidence of a genuine immediate
        // reopen. Do not suppress it or leave the marker armed.
        systemHomeDismissedTarget = null
        return false
    }

    /**
     * Schedule a re-remind timer for the given package.
     *
     * Called by OverlayManager after the user taps "Continue" and the group
     * has reRemindMinutes > 0. When the timer fires:
     * - If the user is still in the target app → clear bypass, show overlay again.
     * - If the user already left → do nothing (bypass was already cleaned up).
     *
     * Only one timer per package is active at a time (previous is cancelled).
     */
    /**
     * Start the self-rescheduling re-remind loop for a package.
     *
     * Called once when the user enters the app (onSessionStart). The loop pops
     * the cooldown every [minutes] of wall-clock time while the user is still
     * in the app. It does not stop on its own while the session is active — it
     * only ends when the session is re-armed (bypass cleared) or the service is
     * destroyed. Re-arming also cancels this job.
     */
    internal fun scheduleReRemind(targetPackage: String, groupId: Long, cooldownSeconds: Int, minutes: Int, reRemindCooldownSeconds: Int, repeat: Boolean = true, escalate: Boolean = false) {
        if (minutes <= 0) return

        // Keep one initial-Continue signal for the whole session. Replacing a
        // loop reuses this signal (completed or pending); ending the session
        // removes it in cancelReRemind().
        val initialSignal = initialContinueSignal[targetPackage]
            ?: CompletableDeferred<Unit>().also { initialContinueSignal[targetPackage] = it }

        // Replacing a loop must not end the active foreground session; reArm()
        // is the path that deliberately clears that session marker.
        cancelReRemind(targetPackage, endSession = false)

        AppLogger.d(TAG, "Scheduling re-remind loop for $targetPackage every $minutes min (repeat=$repeat, escalate=$escalate)")
        PersistentLog.log(this, "Reminder", "$targetPackage: scheduled intervalMin=$minutes repeat=$repeat")

        val repository = (applicationContext as AppauseApp).repository
        val job = serviceScope.launch {
            // Counts how many re-reminds have actually popped, so escalation
            // (base × N) and the "fire once" mode know where they are.
            var remindCount = 0
            // Wait for the INITIAL cooldown's Continue so the FIRST re-pop is
            // anchored to it (user: "计时从点继续开始"). The initial cooldown is
            // shown by the intercept path, not this loop, so we await its signal
            // before computing the first interval. Every later cycle is anchored
            // to its own Continue tap below, so continue → next-continue == exactly
            // `minutes` (not minutes + cooldown, which the user reported as "等了
            // 不止 1 分钟").
            initialSignal.await()
            var lastContinueAt = System.currentTimeMillis()
            AppLogger.d(TAG, "Re-remind CLOCK START (initial continue) @ $lastContinueAt for $targetPackage")
            var previousDelayReason: String? = null
            PersistentLog.log(this@AppauseAccessibilityService, "Reminder", "$targetPackage: timer started")
            while (true) {
                // A temporary pass pauses the existing re-remind clock without
                // changing the saved group rule. Once it expires, the normal
                // schedule is evaluated again at this decision point.
                val temporaryPassExpiresAt = repository.temporaryPassExpiresAt(
                    targetPackage,
                    System.currentTimeMillis()
                )
                if (temporaryPassExpiresAt != null) {
                    val reason = "temporary pass active"
                    if (previousDelayReason != reason) {
                        PersistentLog.log(this@AppauseAccessibilityService, "Reminder", "$targetPackage: deferred ($reason)")
                        previousDelayReason = reason
                    }
                    val waitMs = (temporaryPassExpiresAt - System.currentTimeMillis())
                        .coerceAtLeast(100L)
                    delay(waitMs)
                    continue
                }
                // Cooldown the NEXT pop will use, so we can subtract it and land the
                // next "Continue" exactly `minutes` after the previous one.
                val base = reRemindCooldownSeconds.takeIf { it > 0 } ?: cooldownSeconds
                val rePopSeconds = if (escalate) base * (remindCount + 1) else base
                // Target appearance: previousContinue + minutes - rePopSeconds, so that
                // (appearance + rePopSeconds) == previousContinue + minutes.
                val targetAppearAt = lastContinueAt + minutes * 60_000L - rePopSeconds * 1000L
                val waitMs = (targetAppearAt - System.currentTimeMillis()).coerceAtLeast(0L)
                delay(waitMs)

                // Session was re-armed (left > cooldown window, or cancelled) → stop looping.
                if (!sessionState.isForegroundActive(targetPackage)) {
                    AppLogger.d(TAG, "Re-remind loop ends: $targetPackage session ended")
                    PersistentLog.log(this@AppauseAccessibilityService, "Reminder", "$targetPackage: stopped (session ended)")
                    break
                }

                // Decide whether the user is genuinely still in the target app.
                // Prefer the system usage-event log (ForegroundChecker) — it is the
                // authoritative "what is actually on screen" signal and is immune
                // to the Recents/task-switch event bursts. The naive
                // `lastForegroundPackage` only updates on window-state *changes*,
                // so if the user stays put (no new event) it goes stale and the
                // loop would wrongly think they left and never re-pop. Fall back
                // to the naive signal only when usage access hasn't been granted.
                val usageAccess = ForegroundChecker.isUsageAccessGranted(applicationContext)
                val foreground = if (usageAccess) {
                    ForegroundChecker.getForegroundPackage(applicationContext)
                } else {
                    lastForegroundPackage
                }
                val stillInApp = foreground == targetPackage
                if (stillInApp && !pauseShown) {
                    previousDelayReason = null
                    AppLogger.d(TAG, "Re-remind fired: user still in $targetPackage, showing overlay")
                    PersistentLog.log(this@AppauseAccessibilityService, "Reminder", "$targetPackage: requested cooldown")
                    // Clear bypass so the overlay shows; the loop keeps running and the
                    // user re-bypasses on Continue (countdown finish → startBypass).
                    InterceptionManager.clearBypass(targetPackage)
                    // Use the dedicated re-remind cooldown if set, otherwise fall back
                    // to the initial cooldown (keeps legacy behaviour for old groups).
                    showCooldownOverlay(targetPackage, groupId, rePopSeconds, minutes, reRemindCooldownSeconds, isReRemind = true)
                    remindCount++
                    // "Fire once" mode: after the first pop, stop the loop.
                    if (!ReRemindLifecyclePolicy.shouldContinueAfterPop(
                            sessionActive = sessionState.isForegroundActive(targetPackage),
                            repeat = repeat,
                            remindCount = remindCount
                        )
                    ) {
                        AppLogger.d(TAG, "Re-remind fired once (repeat off), stopping loop")
                        PersistentLog.log(this@AppauseAccessibilityService, "Reminder", "$targetPackage: stopped (one reminder configured)")
                        break
                    }
                    val signal = CompletableDeferred<Unit>()
                    reRemindContinue[targetPackage] = signal
                    signal.await()
                    // Record the Continue time so the next cycle lands exactly `minutes` later.
                    lastContinueAt = System.currentTimeMillis()
                    val nextTarget = lastContinueAt + minutes * 60_000L - rePopSeconds * 1000L
                    AppLogger.d(TAG, "Re-remind CONTINUE @ $lastContinueAt for $targetPackage -> next pop target @ $nextTarget")
                    // If the user cancelled (bypass cleared) or left, stop the loop.
                    if (!sessionState.isForegroundActive(targetPackage)) {
                        AppLogger.d(TAG, "Re-remind loop ends: user did not continue")
                        PersistentLog.log(this@AppauseAccessibilityService, "Reminder", "$targetPackage: stopped (session ended after reminder)")
                        break
                    }
                } else {
                    // User away (or a pop is mid-show) — re-check soon instead of waiting
                    // another full `minutes` (which would make the gap ~2× and feel "stuck").
                    AppLogger.d(TAG, "Re-remind tick but user away from $targetPackage, re-checking soon")
                    if (BuildConfig.DEBUG) {
                        val reason = when {
                            stillInApp -> "another cooldown is active"
                            foreground == null -> "foreground unknown (usageAccess=$usageAccess)"
                            else -> "different app in foreground (usageAccess=$usageAccess)"
                        }
                        if (previousDelayReason != reason) {
                            PersistentLog.log(this@AppauseAccessibilityService, "Reminder", "$targetPackage: deferred ($reason)")
                            previousDelayReason = reason
                        }
                    }
                    delay(2000L)
                }
            }
            reRemindJobs.remove(targetPackage)
        }

        reRemindJobs[targetPackage] = job
    }

    /**
     * Cancel a pending re-remind timer for the given package.
     * Called when the user leaves the app (bypass cleanup) or the service is destroyed.
     */
    internal fun cancelReRemind(packageName: String, endSession: Boolean = true) {
        reRemindJobs.remove(packageName)?.let { job ->
            PersistentLog.log(this, "Reminder", "$packageName: stopped (endSession=$endSession)")
            job.cancel()
        }
        // Cancel any pending "user continued" signal so the loop's await() ends.
        reRemindContinue.remove(packageName)?.cancel()
        if (endSession) {
            // Keep this signal across loop replacement so a replacement can
            // reuse the original (possibly already completed) Continue event.
            // Ending the session still releases it if the user never continued.
            initialContinueSignal.remove(packageName)?.cancel()
            // Session is over → allow a fresh one to start on next entry.
            sessionState.end(packageName)
            cancelTemporaryPassExpiry(packageName)
        }
    }

    /** Arm the single expiry wake for a newly granted Temporary Pass. */
    internal fun scheduleTemporaryPassExpiry(targetPackage: String, expiresAt: Long) {
        temporaryPassExpiryJobs.remove(targetPackage)?.cancel()
        temporaryPassExpiryJobs[targetPackage] = serviceScope.launch {
            delay(
                TemporaryPassWakePolicy.delayMs(
                    expiresAt = expiresAt,
                    now = System.currentTimeMillis()
                )
            )
            temporaryPassExpiryJobs.remove(targetPackage)

            // Evidence precedence: normal lookup → long-lookback fallback → the
            // pass's persisted trusted anchor (grant time, recorded on THIS
            // record — repeated passes never refresh UsageEvents) → cache only
            // without usage access → UNKNOWN fails safe. Known OTHER always wins.
            val foregroundEvidence = withContext(Dispatchers.IO) {
                val repository = (applicationContext as AppauseApp).repository
                val usageAccessGranted = ForegroundChecker.isUsageAccessGranted(applicationContext)
                val normalLookup = if (usageAccessGranted) {
                    ForegroundChecker.getForegroundPackage(applicationContext)
                } else {
                    null
                }
                val longLookup = if (usageAccessGranted && normalLookup == null) {
                    ForegroundChecker.getForegroundPackage(
                        applicationContext,
                        TemporaryPassWakePolicy.EXPIRY_EVIDENCE_HORIZON_MS
                    )
                } else {
                    null
                }
                val trustedAnchorAtGrant = repository.temporaryPassForegroundAnchor(targetPackage)
                TemporaryPassWakePolicy.classifyExpiryForeground(
                    usageAccessGranted = usageAccessGranted,
                    normalLookup = normalLookup,
                    longLookup = longLookup,
                    cacheLastForeground = lastForegroundPackage,
                    trustedAnchorAtGrant = trustedAnchorAtGrant,
                    expiresAt = expiresAt,
                    targetPackage = targetPackage
                ).also { classified ->
                    AppLogger.d(
                        TAG,
                        "TP expiry wake: target=$targetPackage normal=$normalLookup " +
                            "long=$longLookup anchor=$trustedAnchorAtGrant evidence=$classified"
                    )
                }
            }
            if (!TemporaryPassWakePolicy.shouldReevaluate(
                    expiresAt = expiresAt,
                    now = System.currentTimeMillis(),
                    foregroundEvidence = foregroundEvidence
                )
            ) {
                return@launch
            }

            // This is an explicit expiry re-check, not a new package transition.
            lastEventForeground = null
            lastForegroundPackage = null
            handleForegroundChange(targetPackage)
        }
    }

    private fun cancelTemporaryPassExpiry(targetPackage: String) {
        temporaryPassExpiryJobs.remove(targetPackage)?.cancel()
    }

    /**
     * Re-arm persisted Temporary Pass expiry wakes after (re)connect.
     *
     * The wake jobs live in this instance's [serviceScope], so a service
     * rebind or process death loses them while the persisted expiries survive
     * in DataStore. Without this restore a pass whose target stays foreground
     * would keep running past its expiry until the next package transition.
     *
     * Entries are read UNFILTERED (parseAll keeps expired records), and each
     * one goes through the SAME existing [scheduleTemporaryPassExpiry] wake:
     *  - unexpired pass → waits the REMAINING time on the original expiry;
     *  - already-expired pass → delay collapses to 0, so the re-evaluation
     *    happens immediately on reconnect, gated by the same foreground check
     *    (TemporaryPassWakePolicy.shouldReevaluate) — a stale pass therefore
     *    never pops an overlay over the launcher or another app.
     *
     * temporaryPassExpiryJobs replaces per package, so repeated reconnects
     * re-arm the same wake instead of duplicating it. Expired records are not
     * pruned here: they are inert (isActive == false everywhere) and existing
     * persistence semantics replace them on that package's next grant.
     */
    private fun restoreTemporaryPassExpiryWakes() {
        val repository = (applicationContext as AppauseApp).repository
        serviceScope.launch {
            try {
                repository.temporaryPasses.first().forEach { (targetPackage, expiresAt) ->
                    scheduleTemporaryPassExpiry(targetPackage, expiresAt)
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "Temporary pass wake restore failed", e)
            }
        }
    }

    /**
     * Called by OverlayManager when the user taps Continue or Cancel on a
     * re-remind pop. Completes the loop's wait so the next interval begins
     * from this moment.
     */
    internal fun completeReRemindContinue(packageName: String) {
        reRemindContinue.remove(packageName)?.complete(Unit)
    }

    /**
     * Called by OverlayManager when the user taps Continue on the INITIAL
     * cooldown (isReRemind == false). Unblocks the re-remind loop's first
     * interval so it starts counting from this moment.
     */
    internal fun completeInitialContinue(packageName: String) {
        // Create (if needed) and complete the SAME shared signal the loop awaits,
        // so order between the Continue tap and scheduleReRemind doesn't matter.
        val signal = initialContinueSignal[packageName]
            ?: CompletableDeferred<Unit>().also { initialContinueSignal[packageName] = it }
        signal.complete(Unit)
    }

    /**
     * Called when the user enters a restricted app (cooldown finished, they
     * tapped Continue). Sets up the session: cancel any pending away cooldown,
     * record start time, mark bypassed, and start the re-remind loop if enabled.
     */
    internal fun onSessionStart(
        targetPackage: String,
        groupId: Long,
        cooldownSeconds: Int,
        reRemindMinutes: Int,
        reRemindCooldownSeconds: Int = 0,
        reRemindRepeat: Boolean = true,
        reRemindEscalate: Boolean = false,
        preserveForegroundSession: Boolean = true
    ) {
        // Only the first trigger (Continue tap OR countdown-finish) starts the
        // session; the other must be ignored so the loop isn't re-scheduled and
        // its clock reset. Tapping Continue must be the one that wins, because
        // the user explicitly asked to proceed — that's the moment the re-remind
        // interval should be anchored to ("计时从点继续开始").
        if (!sessionState.begin(targetPackage, preserveForegroundSession)) {
            AppLogger.d(TAG, "Session start ignored (already active): $targetPackage")
            return
        }
        cancelLeaveTimer(targetPackage)
        InterceptionManager.startBypass(targetPackage)
        AppLogger.d(TAG, "Session start: $targetPackage")
        if (reRemindMinutes > 0 && preserveForegroundSession) {
            // Re-remind is a Pro feature. Even if a (legacy) free user has a
            // stored reRemindMinutes > 0, only fire it when Pro is unlocked.
            serviceScope.launch {
                val proStatus = runCatching {
                    (applicationContext as AppauseApp).proState.isPro.first()
                }.fold(
                    onSuccess = { isPro ->
                        if (isPro) ReRemindProStatus.UNLOCKED else ReRemindProStatus.LOCKED
                    },
                    onFailure = { ReRemindProStatus.UNKNOWN }
                )
                val request = ReRemindSchedulePolicy.request(
                    targetPackage = targetPackage,
                    groupId = groupId,
                    cooldownSeconds = cooldownSeconds,
                    minutes = reRemindMinutes,
                    reRemindCooldownSeconds = reRemindCooldownSeconds,
                    repeat = reRemindRepeat,
                    escalate = reRemindEscalate,
                    proStatus = proStatus
                )
                if (request == null) {
                    PersistentLog.log(this@AppauseAccessibilityService, "Reminder", "$targetPackage: not scheduled (Pro=$proStatus)")
                } else {
                    scheduleReRemind(
                        targetPackage = request.targetPackage,
                        groupId = request.groupId,
                        cooldownSeconds = request.cooldownSeconds,
                        minutes = request.minutes,
                        reRemindCooldownSeconds = request.reRemindCooldownSeconds,
                        repeat = request.repeat,
                        escalate = request.escalate
                    )
                }
            }
        } else {
            val reason = if (reRemindMinutes <= 0) "disabled for group" else "temporary pass session"
            PersistentLog.log(this, "Reminder", "$targetPackage: not scheduled ($reason)")
        }
    }

    /**
     * Start the 3-min away cooldown for a package the user just left.
     * Fires reArm() if the user hasn't returned within LEAVE_COOLDOWN_MS.
     */
    private fun startLeaveTimer(targetPackage: String) {
        // Idempotent: if a leave timer is already counting down for this
        // package, don't restart it. Without this, the foreground poller (and
        // repeated window events) would keep resetting the 3-min window while
        // the user sits in another app, so re-arm would never fire.
        if (leaveTimers.containsKey(targetPackage)) return
        AppLogger.d(TAG, "Leave cooldown started for $targetPackage (${LEAVE_COOLDOWN_MS / 1000}s)")
        _leaveCooldownDeadlines.value = _leaveCooldownDeadlines.value +
            (targetPackage to System.currentTimeMillis() + LEAVE_COOLDOWN_MS)
        val job = serviceScope.launch {
            delay(LEAVE_COOLDOWN_MS)
            // Still bypassed means the user never came back → re-arm.
            if (InterceptionManager.isBypassed(targetPackage) ||
                sessionState.isForegroundActive(targetPackage)
            ) {
                AppLogger.d(TAG, "Leave cooldown fired for $targetPackage → re-arm")
                reArm(targetPackage)
            }
            leaveTimers.remove(targetPackage)
            _leaveCooldownDeadlines.value = _leaveCooldownDeadlines.value - targetPackage
        }
        leaveTimers[targetPackage] = job
    }

    private fun cancelLeaveTimer(targetPackage: String) {
        leaveTimers.remove(targetPackage)?.cancel()
        _leaveCooldownDeadlines.value = _leaveCooldownDeadlines.value - targetPackage
    }

    /**
     * Re-arm a session: the limit is active again. Next time the user opens the
     * app, the full initial cooldown triggers. Clears bypass + timers + state.
     */
    private fun reArm(targetPackage: String) {
        InterceptionManager.clearBypass(targetPackage)
        cancelReRemind(targetPackage)
        cancelLeaveTimer(targetPackage)
        AppLogger.d(TAG, "Re-armed: $targetPackage")
    }

    /**
     * If [prev] is a different, currently-bypassed app than [current], start its
     * away cooldown. Centralises the "user left app X" handling so transient
     * in-app detours (gallery/chooser/player) and real exits behave the same.
     */
    private fun maybeStartLeaveTimerFor(prev: String?, current: String) {
        if (prev != null && prev != current &&
            (InterceptionManager.isBypassed(prev) || sessionState.isForegroundActive(prev))
        ) {
            startLeaveTimer(prev)
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // Rotation/font-scale changes never resize an attached pause overlay
        // window by themselves — recompute its geometry against the current
        // display metrics so the actions stay reachable in every orientation.
        overlayManager.onDeviceConfigurationChanged()
    }

    override fun onInterrupt() {
        PersistentLog.log(this, "Svc", "onInterrupt")
        logAccessibilityLifecycle(PersistentLog.AccessibilityLifecycleEvent.INTERRUPTED)
        AppLogger.d(TAG, "AccessibilityService interrupted")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        PersistentLog.log(this, "Svc", "onUnbind")
        logAccessibilityLifecycle(PersistentLog.AccessibilityLifecycleEvent.UNBOUND)
        markDisconnectedIfCurrentInstance()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        PersistentLog.log(this, "Svc", "onDestroy")
        logAccessibilityLifecycle(PersistentLog.AccessibilityLifecycleEvent.DESTROYED)
        unregisterCloseSystemDialogsReceiver()
        super.onDestroy()
        markDisconnectedIfCurrentInstance()

        // Stop the foreground poller
        pollJob?.cancel()
        pollJob = null

        cancelPendingHomeTransition()
        homeTransitionHandler.removeCallbacksAndMessages(null)

        // Cancel all pending re-remind timers
        reRemindJobs.values.forEach { it.cancel() }
        reRemindJobs.clear()
        initialContinueSignal.values.forEach { it.cancel() }
        initialContinueSignal.clear()
        reRemindContinue.values.forEach { it.cancel() }
        reRemindContinue.clear()

        temporaryPassExpiryJobs.values.forEach { it.cancel() }
        temporaryPassExpiryJobs.clear()

        // Cancel all pending away cooldown timers
        leaveTimers.values.forEach { it.cancel() }
        leaveTimers.clear()
        _leaveCooldownDeadlines.value = emptyMap()

        // Cancel the service coroutine scope so any in-flight work is stopped
        // (handleForegroundChange coroutines, etc.) instead of leaking.
        serviceScope.cancel()

        // Clean up the overlay if it's showing when the service is destroyed
        if (overlayManager.isShowing) {
            overlayManager.dismiss("service destroyed")
        }

        AppLogger.d(TAG, "AccessibilityService destroyed")
    }

    private fun logAccessibilityLifecycle(event: PersistentLog.AccessibilityLifecycleEvent) {
        PersistentLog.logAccessibilityLifecycle(
            this,
            event,
            AccessibilityServiceChecker.isEnabled(this)
        )
    }

    private fun markDisconnectedIfCurrentInstance() {
        if (instance != this) return
        instance = null
        connectedAt = 0L
        _processState.value = AccessibilityProcessState.DISCONNECTED
    }
}
