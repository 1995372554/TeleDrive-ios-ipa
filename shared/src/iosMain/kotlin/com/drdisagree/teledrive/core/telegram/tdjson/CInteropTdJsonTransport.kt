package com.drdisagree.teledrive.core.telegram.tdjson

import com.drdisagree.teledrive.core.telegram.tdjson.cinterop.td_create_client_id
import com.drdisagree.teledrive.core.telegram.tdjson.cinterop.td_execute
import com.drdisagree.teledrive.core.telegram.tdjson.cinterop.td_receive
import com.drdisagree.teledrive.core.telegram.tdjson.cinterop.td_set_log_fatal_error_callback
import com.drdisagree.teledrive.core.telegram.tdjson.cinterop.td_set_log_message_callback
import com.drdisagree.teledrive.core.telegram.tdjson.cinterop.td_send
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString

/**
 * The only Apple-specific part of the TDLib integration.
 *
 * Everything above this class ([TdJsonEngine], [TdJsonTelegramClient]) is plain Kotlin and is
 * compiled and unit tested on any machine. This file is the boundary where those strings become C
 * calls, so it stays deliberately small: four functions, no parsing, no state beyond the client id.
 */
/**
 * Current log sink, shared with the staticCFunction callbacks below. The new memory model lets
 * static functions read top-level state; what they must not do is capture locals.
 */
private var activeLogSink: ((String) -> Unit)? = null

@OptIn(ExperimentalForeignApi::class)
class CInteropTdJsonTransport : TdJsonTransport {

    private var localClientId: Int = -1

    override fun createClientId(): Int {
        val id = td_create_client_id()
        check(id >= 0) { "TDLib refused to create a client (td_create_client_id returned $id)" }
        localClientId = id
        return id
    }

    override fun send(clientId: Int, request: String) {
        // td_send copies what it needs for the duration of the call, so the Kotlin string can be
        // reclaimed as soon as it returns.
        td_send(clientId, request)
    }

    override fun receive(timeoutSeconds: Double): String? {
        val pointer: CPointer<ByteVar>? = td_receive(timeoutSeconds)
        // The pointer is owned by TDLib and invalidated by the next receive, so copy the bytes now.
        return pointer?.toKString()
    }

    override fun execute(request: String): String? = td_execute(request)?.toKString()

    /**
     * Routes TDLib's log and fatal errors to [sink].
     *
     * TDLib's default handlers print to stdout and then abort on a fatal error. On a device both
     * are invisible, so an unwritable database directory would look like the app simply vanishing
     * on tap. Installing these leaves a trail before the abort happens.
     */
    fun installLogHandler(level: Int = LOG_LEVEL_ERROR, sink: (String) -> Unit) {
        // staticCFunction cannot capture `sink`, so the callbacks reach it through the top-level
        // holder above. Kotlin lambdas never convert to C function pointers implicitly; that was
        // the compile failure this file used to produce.
        activeLogSink = sink
        td_set_log_message_callback(
            level,
            staticCFunction<Int, CPointer<ByteVar>?, Unit> { _, message ->
                val text = message?.toKString()
                if (text != null) activeLogSink?.invoke(text)
            },
        )
        td_set_log_fatal_error_callback(
            staticCFunction<CPointer<ByteVar>?, Unit> { message ->
                val text = message?.toKString()
                if (text != null) activeLogSink?.invoke(text)
            },
        )
    }

    companion object {
        // td_log.h verbosity levels: 0 fatal, 1 errors, 2 warnings, 3 informational. The facade
        // installs INFO: warnings and info lines are what diagnose a silent TDLib, and the extra
        // noise only exists while sign-in is being tracked down.
        const val LOG_LEVEL_ERROR: Int = 1

        const val LOG_LEVEL_INFO: Int = 3
    }
}
