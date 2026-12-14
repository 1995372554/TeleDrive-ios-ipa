package com.drdisagree.teledrive.core.telegram

/**
 * Held by the app, not TDLib: an auth reset wipes TDLib's database and would lose the only working
 * route.
 */
data class TelegramProxy(
    val type: TelegramProxyType,
    val host: String,
    val port: Int,
    val username: String? = null,
    val password: String? = null,
    val secret: String? = null
)

/**
 * What one proxy test produced: a latency, or the reason the route failed.
 *
 * Both halves are needed by the screen this feeds. A bare "failed" cannot tell a wrong port from a
 * server that refuses the protocol, and a bare latency hides the case where TDLib answered with an
 * error object rather than a ping.
 */
data class ProxyTestOutcome(
    val latencyMillis: Long? = null,
    val code: Int = 0,
    val error: String? = null,
    val retryAfterSeconds: Int? = null
) {
    val isSuccess: Boolean get() = latencyMillis != null
}
