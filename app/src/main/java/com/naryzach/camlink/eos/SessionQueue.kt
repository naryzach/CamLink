package com.naryzach.camlink.eos

import kotlinx.coroutines.CompletableDeferred
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * What the camera's one session has to do, in order. Most of it is handed over with [add] and forgotten. Whoever needs the outcome uses [run], and
 * hears about it when the session ends before its turn.
 */
class SessionQueue<C> {
    private class Waiting(val answer: CompletableDeferred<*>) {
        @Volatile
        var error: Exception? = null
    }

    private val commands = ConcurrentLinkedQueue<(C) -> Unit>()
    private val lock = Any()
    private val waiting = ArrayList<Waiting>()
    private var session = 0
    private var open = false

    fun add(command: (C) -> Unit) {
        commands.add(command)
    }

    fun poll(): ((C) -> Unit)? = commands.poll()

    val isEmpty: Boolean get() = commands.isEmpty()

    /**
     * Has the session run [block] and gives its result. Throws an IOException when there is no session or it ends first.
     *
     * What [block] throws ends the session, as it mostly means that the connection is broken, and comes out here once [end] has been called. By then
     * it is known whether the session is going to come back.
     */
    suspend fun <T> run(block: (C) -> T): T {
        val answer = CompletableDeferred<T>()
        val entry = Waiting(answer)
        synchronized(lock) {
            if (!open) throw IOException("There is no connection to the camera.")
            waiting += entry
            commands.add { camera ->
                if (answer.isActive) { // otherwise nobody waits for it anymore
                    try {
                        answer.complete(block(camera))
                    } catch (e: Exception) {
                        entry.error = e
                        throw e
                    }
                }
            }
        }
        try {
            return answer.await()
        } finally {
            synchronized(lock) { waiting -= entry }
            answer.cancel()
        }
    }

    /** A session has started. Gives its number, for [end]. */
    fun begin(): Int {
        failWaiting()
        return synchronized(lock) {
            open = true
            ++session
        }
    }

    /** The session with this number has ended. Has no effect when there is a newer one already. */
    fun end(number: Int) {
        synchronized(lock) {
            if (number != session) return
            open = false
        }
        failWaiting()
    }

    /** Nobody needs the camera anymore: everything still to be done is dropped. */
    fun clear() {
        synchronized(lock) { open = false }
        commands.clear()
        failWaiting()
    }

    private fun failWaiting() {
        val all = synchronized(lock) { waiting.toList().also { waiting.clear() } }
        all.forEach { it.answer.completeExceptionally(it.error ?: IOException("The connection to the camera was lost.")) }
    }
}
