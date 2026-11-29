package com.zenoplayer.app.player

/**
 * StabilityCoordinator — the SINGLE arbitration owner for all 134
 * stability techniques (plan §34, user decision 2026-11-29).
 *
 * Every stability action — silent retry, re-prepare, engine switch,
 * back-to-live-edge, ABR change, buffer retune, recovery — goes
 * through this coordinator. NO stability feature acts on its own and
 * NO feature silently disables another: the PlayerController routes
 * every stability signal here and executes only the ONE action the
 * coordinator returns. The engines themselves only tune their own
 * knobs (ABR / buffers inside the running engine); they never
 * re-prepare, switch, or give up on their own.
 *
 * PRECEDENCE RULES (explicit — when two mechanisms disagree):
 *  1. A user action (seek / pause / manual engine switch) beats any
 *     automatic action: it cancels a pending automatic action.
 *  2. Give-up beats retry and switch: once both engines have failed
 *     this item, nothing retries again — one honest error.
 *  3. One recovery action in flight at a time. The same failure
 *     reaches the controller twice (engine event AND engine state);
 *     the second copy is coalesced into the in-flight action, never
 *     executed in parallel and never counted twice against the
 *     retry budget.
 *  4. A frozen / unresponsive engine (watchdog freeze, prepare
 *     timeout) is NEVER retried on the same engine — it goes
 *     straight to the switch-or-give-up path. Re-preparing a frozen
 *     engine cannot help.
 *  5. While OFFLINE, network retries are DEFERRED, not spent: the
 *     3-retry budget is not burned while there is no network. When
 *     the network returns, the deferred retry fires.
 *  6. A local file has no network retry: a decode error goes
 *     straight to the engine switch (there is no network to retry).
 *  7. LIVE retries resume at the LIVE EDGE, never at a stored
 *     position; VOD / LOCAL retries resume at the stored position.
 *  8. ABR downshift and buffer retune never trigger a re-prepare or
 *     an engine switch by themselves — they only tune the running
 *     engine. They are not signals to this coordinator at all.
 *  9. A user speed change suspends live catch-up while the custom
 *     speed holds; catch-up (1.02–1.04x) resumes at 1.0x. The user
 *     speed always wins.
 * 10. A recovery re-prepare / switch re-arms auto-skip: the intro /
 *     outro flags are reset so the skip is re-evaluated from the new
 *     position (the controller resets them when it executes the
 *     action).
 *
 * PER-MODE ACTIVATION (which mechanisms may act in each mode):
 *  LIVE : silent retry, re-prepare, engine switch, back-to-live-edge,
 *         catch-up, ABR, buffer retune, watchdog, prepare timeout.
 *         (No resume-from-position, no intro/outro skip, no
 *         auto-next-episode — a live channel has none of those.)
 *  VOD  : silent retry, re-prepare, engine switch, ABR, buffer
 *         retune, watchdog, prepare timeout, auto-skip, auto-next,
 *         resume-from-position. (No catch-up, no back-to-live-edge.)
 *  LOCAL: re-prepare (once, decode retry), engine switch, watchdog,
 *         prepare timeout, auto-skip, auto-next, resume-from-position.
 *         (No silent network retry, no ABR, no buffer retune, no
 *         catch-up — there is no network to adapt to.)
 *
 * CONFLICT MATRIX (what happens when two fire together):
 *  error + error (same failure, event + state) -> coalesce, one action
 *  freeze + retry pending                  -> coalesce into the retry
 *  prepare-timeout + switch in flight      -> ignored (switch wins)
 *  network error + OFFLINE                 -> deferred, budget kept
 *  error + user seek/pause/switch          -> user wins, action dropped
 *  ABR downshift + buffer retune           -> both apply (different knobs)
 *  auto-skip seek + recovery re-prepare    -> recovery wins for the
 *     position; auto-skip re-arms (rule 10)
 *  catch-up + user speed                   -> user speed wins (rule 9)
 *  stall + network error (same outage)     -> one retry, not two
 *
 * ACTION LIFECYCLE: onSignal() returns ONE action and marks it
 * in-flight (with a token). The controller executes it, then calls
 * resolveAction(token) when the execution is issued (re-prepare
 * sent / switch started / error shown). Until then, further signals
 * for the same failure are coalesced. A delayed retry re-checks
 * isCurrent(token) after its backoff — if the user acted meanwhile,
 * the token is dead and the retry is dropped.
 *
 * Pure Kotlin, no Context: the controller feeds it signals (engine
 * errors, watchdog, timeouts, network class, user actions) and the
 * current PlaySource. Fully unit-testable — see SelfTest check 14,
 * which drives combined fault-injection scenarios through it.
 */
class StabilityCoordinator {

    enum class PlaybackMode { VOD, LIVE, LOCAL }

    enum class Mechanism {
        SILENT_RETRY, REPREPARE, ENGINE_SWITCH, BACK_TO_LIVE_EDGE,
        CATCH_UP, ABR_DOWNSHIFT, BUFFER_RETUNE, WATCHDOG, PREPARE_TIMEOUT,
        AUTO_SKIP, AUTO_NEXT_EPISODE, RESUME_POSITION
    }

    companion object {
        /** Per-mode activation table (plan §34). */
        val ACTIVE_IN_MODE: Map<PlaybackMode, Set<Mechanism>> = mapOf(
            PlaybackMode.LIVE to setOf(
                Mechanism.SILENT_RETRY, Mechanism.REPREPARE,
                Mechanism.ENGINE_SWITCH, Mechanism.BACK_TO_LIVE_EDGE,
                Mechanism.CATCH_UP, Mechanism.ABR_DOWNSHIFT,
                Mechanism.BUFFER_RETUNE, Mechanism.WATCHDOG,
                Mechanism.PREPARE_TIMEOUT
            ),
            PlaybackMode.VOD to setOf(
                Mechanism.SILENT_RETRY, Mechanism.REPREPARE,
                Mechanism.ENGINE_SWITCH, Mechanism.ABR_DOWNSHIFT,
                Mechanism.BUFFER_RETUNE, Mechanism.WATCHDOG,
                Mechanism.PREPARE_TIMEOUT, Mechanism.AUTO_SKIP,
                Mechanism.AUTO_NEXT_EPISODE, Mechanism.RESUME_POSITION
            ),
            PlaybackMode.LOCAL to setOf(
                Mechanism.REPREPARE, Mechanism.ENGINE_SWITCH,
                Mechanism.WATCHDOG, Mechanism.PREPARE_TIMEOUT,
                Mechanism.AUTO_SKIP, Mechanism.AUTO_NEXT_EPISODE,
                Mechanism.RESUME_POSITION
            )
        )

        fun isActive(mode: PlaybackMode, mechanism: Mechanism): Boolean =
            ACTIVE_IN_MODE[mode]?.contains(mechanism) == true

        /** Mode of a source: live flag first, then local schemes. */
        fun modeFor(source: PlaySource): PlaybackMode = when {
            source.isLive -> PlaybackMode.LIVE
            source.uri.startsWith("file:") ||
                source.uri.startsWith("content:") ||
                !source.uri.contains("://") -> PlaybackMode.LOCAL
            else -> PlaybackMode.VOD
        }
    }

    sealed class Signal {
        data class EngineError(val error: PlaybackError, val message: String) : Signal()
        object Freeze : Signal()
        object PrepareTimeout : Signal()
        object Stalled : Signal()
        data class NetworkClassChanged(val networkClass: StabilityManager.NetworkClass) : Signal()
        object UserSeek : Signal()
        object UserSwitchEngine : Signal()
        object UserPause : Signal()
    }

    sealed class Action {
        /** Unique token: the controller re-checks it after any delay. */
        abstract val token: Long

        /** Layer 1: re-prepare the same engine after [backoffMs].
         *  [atLiveEdge] = true for LIVE (resume at the live edge).
         *  The position is read live by the controller when it
         *  executes the action — never frozen into the decision. */
        data class RetrySameEngine(
            override val token: Long,
            val backoffMs: Long,
            val atLiveEdge: Boolean
        ) : Action()

        /** Layer 3: switch to [next] once per item. */
        data class SwitchEngine(
            override val token: Long,
            val next: EngineId,
            val atLiveEdge: Boolean
        ) : Action()

        /** Offline: wait for the network; retry fires on return. */
        data class DeferUntilNetwork(override val token: Long) : Action()

        /** Terminal: both engines failed — one honest error. */
        data class GiveUp(override val token: Long, val message: String) : Action()

        /** Nothing to do (coalesced, deferred duplicate, user won). */
        data class None(override val token: Long = 0L) : Action()

        fun describe(): String = when (this) {
            is RetrySameEngine -> "retry+${if (atLiveEdge) "live-edge" else "position"}"
            is SwitchEngine -> "switch->${next.name}"
            is DeferUntilNetwork -> "defer-network"
            is GiveUp -> "give-up"
            is None -> "none"
        }
    }

    private var mode: PlaybackMode = PlaybackMode.VOD
    private var currentItemId: String? = null
    private var currentEngine: EngineId = EngineId.EXO
    private var networkClass: StabilityManager.NetworkClass =
        StabilityManager.NetworkClass.FAST

    private var silentRetries = 0
    private var switchedOnce = false
    private val failedPairs = mutableSetOf<Pair<String, EngineId>>()

    /** The action decided but not yet resolved by the controller. */
    private var inFlight: Action? = null
    private var nextToken = 1L

    /** A retry deferred while OFFLINE, waiting for the network. */
    private var deferredRetryPending = false

    /** Start of a new item: mode, engine, budgets reset. */
    fun start(source: PlaySource, firstEngine: EngineId) {
        mode = modeFor(source)
        currentItemId = source.id
        currentEngine = firstEngine
        silentRetries = 0
        switchedOnce = false
        failedPairs.clear()
        inFlight = null
        deferredRetryPending = false
    }

    /** True while the coordinator has no item (idle / stopped). */
    fun isIdle(): Boolean = currentItemId == null

    /** Stop: forget the item (the controller also releases the engine). */
    fun stop() {
        currentItemId = null
        inFlight = null
        deferredRetryPending = false
    }

    /** The controller executed the action: it may now be superseded. */
    fun resolveAction(token: Long) {
        if (inFlight?.token == token) inFlight = null
    }

    /** Still the current action after a delay? (User action kills it.) */
    fun isCurrent(token: Long): Boolean = inFlight?.token == token

    fun silentRetryCount(): Int = silentRetries

    fun onSignal(signal: Signal): Action {
        val itemId = currentItemId ?: return Action.None()
        return when (signal) {
            // --- User wins (rule 1): cancel any pending automatic action.
            is Signal.UserSeek, is Signal.UserSwitchEngine, is Signal.UserPause -> {
                inFlight = null
                deferredRetryPending = false
                if (signal is Signal.UserSwitchEngine) {
                    // A manual switch resets the once-per-item budget.
                    switchedOnce = false
                }
                Action.None()
            }
            is Signal.NetworkClassChanged -> {
                networkClass = signal.networkClass
                if (signal.networkClass == StabilityManager.NetworkClass.OFFLINE) {
                    Action.None()
                } else if (deferredRetryPending) {
                    // Network is back: the deferred retry fires now —
                    // and it consumes retry budget like any retry.
                    deferredRetryPending = false
                    silentRetries++
                    val backoff = StabilityManager.RETRY_BACKOFF_BASE_MS *
                        (1L shl (silentRetries - 1).coerceAtLeast(0))
                    newAction(Action.RetrySameEngine(0L, backoff, mode == PlaybackMode.LIVE))
                } else {
                    Action.None()
                }
            }
            // --- One action at a time (rule 3): coalesce duplicates.
            else -> {
                if (inFlight != null) return Action.None()
                when (signal) {
                    is Signal.EngineError -> decideEngineError(itemId, signal.error, signal.message)
                    is Signal.Stalled -> decideEngineError(
                        itemId, PlaybackError.NETWORK, "Stalled"
                    )
                    // Frozen / unresponsive (rule 4): switch, never retry.
                    is Signal.Freeze -> decideUnresponsive(itemId, "Playback frozen (watchdog)")
                    is Signal.PrepareTimeout -> decideUnresponsive(itemId, "Prepare timeout")
                    else -> Action.None()
                }
            }
        }
    }

    private fun newAction(action: Action): Action {
        val withToken = when (action) {
            is Action.RetrySameEngine -> action.copy(token = nextToken++)
            is Action.SwitchEngine -> action.copy(token = nextToken++)
            is Action.DeferUntilNetwork -> action.copy(token = nextToken++)
            is Action.GiveUp -> action.copy(token = nextToken++)
            is Action.None -> action
        }
        if (withToken !is Action.None) inFlight = withToken
        return withToken
    }

    private fun decideEngineError(
        itemId: String,
        error: PlaybackError,
        message: String
    ): Action {
        // Terminal errors (rule 2): never retry, never switch.
        if (error == PlaybackError.SOURCE_NOT_FOUND || error == PlaybackError.DRM) {
            return newAction(Action.GiveUp(0L, message))
        }
        val isNetworkError = error == PlaybackError.NETWORK
        // Layer 1: silent retry — network errors only, network modes only.
        if (isNetworkError && mode != PlaybackMode.LOCAL &&
            isActive(mode, Mechanism.SILENT_RETRY)
        ) {
            // Rule 5: offline defers the retry without burning budget.
            if (networkClass == StabilityManager.NetworkClass.OFFLINE) {
                deferredRetryPending = true
                return newAction(Action.DeferUntilNetwork(0L))
            }
            if (silentRetries < StabilityManager.MAX_SILENT_RETRIES) {
                silentRetries++
                val backoff = StabilityManager.RETRY_BACKOFF_BASE_MS *
                    (1L shl (silentRetries - 1).coerceAtLeast(0))
                return newAction(
                    Action.RetrySameEngine(0L, backoff, mode == PlaybackMode.LIVE)
                )
            }
            // Budget spent: fall through to the switch.
        }
        // Layer 3: switch once per item (session blacklist).
        return switchOrGiveUp(itemId, message)
    }

    private fun decideUnresponsive(itemId: String, message: String): Action {
        // Rule 4: a frozen engine is never retried on itself.
        return switchOrGiveUp(itemId, message)
    }

    private fun switchOrGiveUp(itemId: String, message: String): Action {
        val pair = itemId to currentEngine
        if (!switchedOnce && pair !in failedPairs) {
            failedPairs += pair
            switchedOnce = true
            val next = EngineRouter.nextEngine(currentEngine)
            if (next != null) {
                currentEngine = next
                return newAction(
                    Action.SwitchEngine(0L, next, mode == PlaybackMode.LIVE)
                )
            }
        }
        return newAction(Action.GiveUp(0L, message))
    }

    /** The controller updates the engine after a manual switch. */
    fun setCurrentEngine(engine: EngineId) {
        currentEngine = engine
    }
}
