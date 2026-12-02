package com.drdisagree.teledrive.core.common

import platform.Foundation.NSLog

/**
 * iOS logging. NSLog writes to the unified log, which is what Console.app and `log stream` read,
 * so a TestFlight or Xcode device build stays inspectable without extra plumbing.
 */
internal actual fun logDebug(tag: String, message: String) {
    NSLog("D/%@: %@", tag, message)
}

internal actual fun logWarn(tag: String, message: String, throwable: Throwable?) {
    val suffix = throwable?.let { " | ${it::class.simpleName}: ${it.message}" }.orEmpty()
    NSLog("W/%@: %@%@", tag, message, suffix)
}

internal actual fun logError(tag: String, message: String, throwable: Throwable?) {
    val suffix = throwable?.let { " | ${it::class.simpleName}: ${it.message}" }.orEmpty()
    NSLog("E/%@: %@%@", tag, message, suffix)
}
