package com.drdisagree.teledrive.core.telegram.tdjson

/**
 * Blocking access to TDLib's C JSON interface.
 *
 * The only implementation lives in the iOS source set and forwards straight to
 * `td_create_client_id` / `td_send` / `td_receive`. Keeping the whole engine on top of this tiny
 * surface means the request/response protocol can be type checked and unit tested on any platform.
 *
 * Threading contract, mirrored from TDLib's own header:
 * - [send] may be called from any thread.
 * - [receive] must never be called concurrently from two threads.
 * - A string returned by [receive] is only valid until the next [receive]/[execute] call, so any
 *   implementation must copy it before returning.
 */
interface TdJsonTransport {

    /** Allocates a TDLib client id. */
    fun createClientId(): Int

    /** Sends a JSON request. Must not throw; failures are reported through [receive]. */
    fun send(clientId: Int, request: String)

    /** Waits up to [timeoutSeconds] for one update or response; null on timeout. */
    fun receive(timeoutSeconds: Double): String?

    /** Executes a synchronous request without touching any client's state. */
    fun execute(request: String): String?
}
