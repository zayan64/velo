package com.example.data.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.Call
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class CallBag {
    private val calls = ConcurrentHashMap.newKeySet<Call>()
    @Volatile private var cancelled = false

    fun track(call: Call): Call {
        calls.add(call)
        if (cancelled) call.cancel()
        return call
    }

    fun cancelAll() {
        cancelled = true
        calls.forEach(Call::cancel)
    }
}

/** Runs onCancel immediately, even while block is stuck in a blocking call. */
suspend fun <T> cancelling(onCancel: () -> Unit, block: suspend CoroutineScope.() -> T): T =
    coroutineScope {
        val done = AtomicBoolean(false)
        val watcher = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!done.get()) onCancel()
            }
        }
        try {
            block().also { done.set(true) }
        } catch (t: Throwable) {
            ensureActive()
            throw t
        } finally {
            watcher.cancel()
        }
    }
