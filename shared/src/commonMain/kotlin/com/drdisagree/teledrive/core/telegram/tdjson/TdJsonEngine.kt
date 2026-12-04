package com.drdisagree.teledrive.core.telegram.tdjson

import com.drdisagree.teledrive.core.common.SafeLog
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Correlates TDLib requests with their responses and demultiplexes updates.
 *
 * TDLib answers a request by echoing the caller supplied `@extra` field. That is the only
 * correlation mechanism available over the C interface, so every awaited request gets a unique
 * token. Updates (objects without `@extra`) are handed to the registered listener.
 */
class TdJsonEngine(
    private val transport: TdJsonTransport,
    private val scope: CoroutineScope,
    private val receiveTimeoutSeconds: Double = 1.0,
) {

    private var clientId: Int = transport.createClientId()

    private val startedAt = TimeSource.Monotonic.markNow()

    private val pending = LinkedHashMap<String, CompletableDeferred<TdJson>>()

    private val pendingLock = Mutex()

    private val sendLock = Mutex()

    private val listenerLock = Mutex()

    private val replayLock = Mutex()

    /** Last state updates seen before a listener existed; replayed when one attaches. */
    private var cachedAuthorizationState: TdJson.Obj? = null
    private var cachedConnectionState: TdJson.Obj? = null

    /**
     * Completed when TDLib reports `authorizationStateClosed`, which is the only signal that the
     * instance is really gone. A `close` request answers `ok` long before that: the teardown runs
     * on TDLib's own thread and keeps td.binlog locked the whole time, so a second instance
     * started too early fails with 400 "Can't lock file" - which is what the device log showed.
     */
    private var closedSignal = CompletableDeferred<Unit>()

    private var listener: (suspend (TdJson.Obj) -> Unit)? = null

    private var counter = 0L

    private var receiveJob: Job? = null

    private var updateJob: Job? = null

    @Volatile
    private var closed = false

    @Volatile
    private var lastSeenUpdateAt: Long = 0L

    private val fatalErrors = Channel<Throwable>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * Updates are handed to this queue and processed on a coroutine of their own. The listener
     * issues TDLib requests of its own (setTdlibParameters on the first authorization state),
     * and those wait for responses that only the receive loop can deliver. Running the listener
     * on the loop therefore deadlocked it against itself until the request timed out.
     */
    private var updateQueue = Channel<TdJson.Obj>(capacity = Channel.UNLIMITED)

    var extraPrefix: String = "td-${clientId}-"

    /**
     * The listener runs inside the receive loop, so it may suspend. A handler that blocks here
     * would stall every update, which is why long work belongs on another dispatcher.
     */
    fun setListener(block: (suspend (TdJson.Obj) -> Unit)?) {
        listener = block
        if (block == null) return
        // Replay whatever arrived before anyone was listening. TDLib emits
        // updateAuthorizationState(waitTdlibParameters) the moment the client is created and only
        // emits each state once, so attaching a listener even slightly late would otherwise stall
        // the whole sign-in flow with no way to recover.
        scope.launch {
            val replay = replayLock.withLock {
                val cached = listOfNotNull(cachedAuthorizationState, cachedConnectionState)
                cachedAuthorizationState = null
                cachedConnectionState = null
                cached
            }
            replay.forEach { update ->
                try {
                    block(update)
                } catch (t: Throwable) {
                    SafeLog.w(TAG, "Replaying " + update.typeName() + " failed", t)
                }
            }
        }
    }

    fun start() {
        if (receiveJob != null) return
        updateQueue = Channel(capacity = Channel.UNLIMITED)
        updateJob = scope.launch { processUpdates() }
        receiveJob = scope.launch {
            while (isActive && !closed) {
                val raw = try {
                    // Serialized process-wide. TDLib has a single receiver thread and aborts the
                    // whole process when td_receive is entered twice at once - which happens
                    // whenever a retired loop is still parked inside the call while a replacement
                    // instance starts. Serializing makes that overlap impossible rather than
                    // merely unlikely.
                    receiveLock.withLock { transport.receive(receiveTimeoutSeconds) }
                } catch (t: kotlinx.coroutines.CancellationException) {
                    break
                } catch (t: Throwable) {
                    SafeLog.e(TAG, "td_receive failed", t)
                    fatalErrors.trySend(t)
                    null
                }
                if (raw != null) dispatch(raw)
            }
        }
        SafeLog.d(TAG, "receive loop started for client $clientId")
    }

    /**
     * Drains [updateQueue] so the receive loop stays free to deliver the responses that
     * listener code is waiting for.
     */
    private suspend fun processUpdates() {
        for (update in updateQueue) {
            val type = update.typeName()
            val target = listenerLock.withLock { listener }
            if (target == null) {
                keepForReplay(update, type)
                continue
            }
            try {
                target(update)
            } catch (t: kotlinx.coroutines.CancellationException) {
                // A cancelled predecessor (engine restart) is not an error.
                throw t
            } catch (t: Throwable) {
                SafeLog.e(TAG, "Update listener threw for type=" + type, t)
            }
        }
    }

    private suspend fun dispatch(raw: String) {
        val parsed = TdJsonParser.parseOrNull(raw) ?: run {
            SafeLog.w(TAG, "Dropping malformed TDLib payload (${raw.length} chars)")
            return
        }
        val obj = parsed as? TdJson.Obj ?: return
        val extra = obj.stringOrNull("@extra")
        if (extra != null) {
            val deferred = pendingLock.withLock { pending.remove(extra) }
            if (deferred != null) {
                deferred.complete(obj)
                return
            }
            // A response whose waiter already timed out. Nothing to do, but it is not an update.
            SafeLog.d(TAG, "Late response for $extra")
            return
        }
        val type = obj.typeName()
        if (type == "updateAuthorizationState" || type == "updateConnectionState") {
            lastSeenUpdateAt = monotonicMillis()
        }
        if (type == "updateAuthorizationState" &&
            obj.objOrNull("authorization_state")?.typeName() == "authorizationStateClosed"
        ) {
            closedSignal.complete(Unit)
        }
        // Never run the listener here: see updateQueue.
        updateQueue.trySend(obj)
    }

    /**
     * Sends [request] and waits for the matching response.
     *
     * @throws TdJsonException on timeout or when TDLib answers with an `@type: "error"` object and
     * [allowError] is false. Callers that model errors themselves set [allowError].
     */
    suspend fun send(
        request: TdRequestBuilder,
        timeout: Duration = 30.seconds,
        allowError: Boolean = false,
    ): TdJson {
        val extra = nextExtra()
        val payload = withExtra(request, extra)
        val deferred = CompletableDeferred<TdJson>()
        pendingLock.withLock { pending[extra] = deferred }
        return try {
            sendLock.withLock { transport.send(clientId, payload) }
            val response = withTimeoutOrNull(timeout) { deferred.await() }
                ?: throw TdJsonException("Timed out after $timeout waiting for ${request.type}")
            if (!allowError && response.typeName() == "error") {
                throw response.toTelegramException()
            }
            response
        } finally {
            pendingLock.withLock { pending.remove(extra) }
        }
    }

    /** Fire-and-forget variant used for updates that need no reply. */
    suspend fun sendNoReply(request: TdRequestBuilder) {
        val payload = withExtra(request, nextExtra())
        sendLock.withLock { transport.send(clientId, payload) }
    }

    /** Executes a synchronous, client independent request (version, log configuration, ...). */
    fun execute(request: TdRequestBuilder): TdJson? {
        val raw = transport.execute(request.build()) ?: return null
        return TdJsonParser.parseOrNull(raw)
    }

    /**
     * Closes the TDLib instance that belongs to this engine.
     *
     * TDLib destroys an instance as soon as `close` is acknowledged, so this must run before the
     * process exits or the database may be left in a half-written state.
     */
    suspend fun close(timeout: Duration = 10.seconds, waitForClosed: Duration = 20.seconds) {
        if (closed) return
        // The close acknowledgement arrives through the receive loop, so the loop has to stay
        // alive until the request completes. Setting `closed` first would stop the loop before
        // the reply could ever be delivered, leaving TDLib with a half-written database.
        val job = receiveJob
        try {
            send(TdRequestBuilder("close"), timeout = timeout, allowError = true)
            // `ok` only means the request was accepted. Wait for authorizationStateClosed
            // before cancelling the loops, otherwise nothing ever observes the real teardown
            // and the file lock outlives this call.
            val shutdown = withTimeoutOrNull(waitForClosed) { closedSignal.await() }
            if (shutdown == null) {
                SafeLog.w(TAG, "TDLib did not report authorizationStateClosed within " + waitForClosed)
            }
        } catch (t: Throwable) {
            SafeLog.w(TAG, "close request failed", t)
        } finally {
            closed = true
        }
        receiveJob = null
        job?.cancel()
        // Cancelling a coroutine does not interrupt a blocking td_receive call: the loop stays
        // inside the C call until the receive timeout expires. Waiting here guarantees that no
        // thread is still in td_receive when a caller starts the next instance.
        withTimeoutOrNull(5.seconds) { job?.join() }
        updateJob?.cancel()
        updateJob = null
        updateQueue.close()
        pendingLock.withLock {
            pending.values.forEach { d -> d.cancel() }
            pending.clear()
        }
    }
    /**
     * Tears down the current TDLib instance and starts a fresh one on a new client id.
     *
     * A broken-database recovery cannot reuse the instance: after the wipe it refuses
     * setTdlibParameters ("encryption key is needed") while checkDatabaseEncryptionKey cannot
     * open the deleted binlog - a state only a fresh instance can leave. The listener is
     * re-attached by the caller through its normal start path.
     */
    suspend fun restart() {
        // No locking here: `synchronized` is JVM-only and Kotlin/Native commonMain cannot
        // resolve it, while Mutex.withLock needs a coroutine. Safety comes from ordering -
        // both loops are cancelled above, so no other thread touches these structures, and
        // restart itself only ever runs from the rebuild coroutine (single caller).
        closed = true
        val previousReceive = receiveJob
        val previousUpdates = updateJob
        receiveJob = null
        updateJob = null
        previousReceive?.cancel()
        previousUpdates?.cancel()
        // A cancelled coroutine still has to unwind out of the blocking td_receive call. Starting
        // the replacement loop before that happens puts two threads in td_receive at the same
        // time, which TDLib punishes with a fatal abort - the crash seen on device.
        withTimeoutOrNull(5.seconds) { previousReceive?.join() }
        updateQueue.close()
        pending.values.forEach { d -> d.cancel() }
        pending.clear()
        cachedAuthorizationState = null
        cachedConnectionState = null
        closedSignal = CompletableDeferred()
        clientId = transport.createClientId()
        counter = 0L
        extraPrefix = "td-${clientId}-"
        closed = false
        start()
    }

    fun millisSinceLastUpdate(): Long = monotonicMillis() - lastSeenUpdateAt

    /**
     * Holds state updates that arrive before a listener is attached. Only these two types are
     * cached: both are single-valued by nature, so the newest supersedes the rest, whereas file
     * and message updates would need a real queue and a delivery guarantee we cannot give.
     */
    private suspend fun keepForReplay(obj: TdJson.Obj, type: String?) {
        when (type) {
            "updateAuthorizationState" -> replayLock.withLock { cachedAuthorizationState = obj }
            "updateConnectionState" -> replayLock.withLock { cachedConnectionState = obj }
            else -> SafeLog.d(TAG, "Update before listener attached: " + type)
        }
    }

    private fun nextExtra(): String = extraPrefix + (++counter)

    private fun withExtra(request: TdRequestBuilder, extra: String): String {
        val base = TdJsonParser.parse(request.build()) as TdJson.Obj
        val merged = LinkedHashMap<String, TdJson>(base.fields.size + 1)
        merged.putAll(base.fields)
        merged["@extra"] = TdJson.Str(extra)
        return TdJsonWriter.write(TdJson.Obj(merged))
    }

    /**
     * Monotonic milliseconds since construction. A fresh `markNow()` on every call would always
     * measure zero and silently break every staleness check built on top of it.
     */
    private fun monotonicMillis(): Long = startedAt.elapsedNow().inWholeMilliseconds

    private companion object {
        const val TAG = "TdJsonEngine"

        /**
         * Guards every `td_receive` call in the process.
         *
         * Cancelling a coroutine cannot interrupt a blocking C call, so a retired loop can still
         * be inside td_receive when its replacement starts. Two concurrent callers make TDLib
         * fail its own consistency check inside ClientManager::receive, and that check ends in
         * abort() - the crash reported from the device.
         */
        val receiveLock = Mutex()
    }
}

/** Converts a TDLib `error` object into the shared [com.drdisagree.teledrive.core.telegram.TelegramException]. */
fun TdJson.toTelegramException(): com.drdisagree.teledrive.core.telegram.TelegramException {
    val code = intOrNull("code") ?: 0
    val message = stringOrNull("message") ?: "Unknown TDLib error"
    return com.drdisagree.teledrive.core.telegram.TelegramException.from(code, message)
}

/** Starts a supervised scope for a single TDLib engine. */
fun tdjsonScope(): CoroutineScope = CoroutineScope(SupervisorJob())

/** Cancels a scope created by [tdjsonScope]. */
fun CoroutineScope.dispose() {
    cancel()
}
