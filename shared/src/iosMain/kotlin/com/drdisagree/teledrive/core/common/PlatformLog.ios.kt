package com.drdisagree.teledrive.core.common

import platform.Foundation.NSLog

/**
 * iOS logging. NSLog writes to the unified log, which is what Console.app and `log stream` read,
 * so a TestFlight or Xcode device build stays inspectable without extra plumbing.
 *
 * Each line is fully formatted here and passed as NSLog's only argument, with '%' escaped first:
 * NSLog's format parameters are a C varargs tail, and Kotlin strings cannot be carried through
 * it on this toolchain. The first call after verbose logging was enabled crashed with SIGTRAP
 * inside Foundation's `_NSDescriptionWithStringProxyFunc` (boot log frame #12), which is how
 * that limitation surfaced. A stray '%' in the message would otherwise be read as a format
 * specifier with no matching argument, so it is doubled here to print literally.
 */
private fun nslog(line: String) {
    NSLog(line.replace("%", "%%"))
}

internal actual fun logDebug(tag: String, message: String) {
    nslog("D/$tag: $message")
}

internal actual fun logWarn(tag: String, message: String, throwable: Throwable?) {
    val suffix = throwable?.let { " | ${it::class.simpleName}: ${it.message}" }.orEmpty()
    nslog("W/$tag: $message$suffix")
}

internal actual fun logError(tag: String, message: String, throwable: Throwable?) {
    val suffix = throwable?.let { " | ${it::class.simpleName}: ${it.message}" }.orEmpty()
    nslog("E/$tag: $message$suffix")
}