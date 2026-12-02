package com.drdisagree.teledrive.core.dispatchers

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
// Dispatchers.IO is an extension property on Kotlin/Native and Kotlin/JS, not a member,
// so common code has to import it explicitly or it resolves only on the JVM.
import kotlinx.coroutines.IO

class DefaultDispatcherProvider : DispatcherProvider {
    override val main: CoroutineDispatcher = Dispatchers.Main
    override val io: CoroutineDispatcher = Dispatchers.IO
    override val default: CoroutineDispatcher = Dispatchers.Default
}
