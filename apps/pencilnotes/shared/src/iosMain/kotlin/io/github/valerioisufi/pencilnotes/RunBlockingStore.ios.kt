package io.github.valerioisufi.pencilnotes

import kotlinx.coroutines.runBlocking

internal actual fun <T> runBlockingStore(block: suspend () -> T): T = runBlocking { block() }
