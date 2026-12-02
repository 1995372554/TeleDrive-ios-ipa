package com.drdisagree.teledrive.core.telegram.tdjson

import com.drdisagree.teledrive.core.telegram.tdjson.cinterop.td_create_client_id
import com.drdisagree.teledrive.core.telegram.tdjson.cinterop.td_execute
import com.drdisagree.teledrive.core.telegram.tdjson.cinterop.td_receive
import com.drdisagree.teledrive.core.telegram.tdjson.cinterop.td_send
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString

/**
 * The only Apple-specific part of the TDLib integration.
 *
 * Everything above this class ([TdJsonEngine], [TdJsonTelegramClient]) is plain Kotlin and is
 * compiled and unit tested on any machine. This file is the boundary where those strings become C
 * calls, so it stays deliberately small: four functions, no parsing, no state beyond the client id.
 */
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
}
