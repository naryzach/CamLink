package com.naryzach.camlink.link

import com.naryzach.camlink.canon.CameraPower
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformLatest

/**
 * When to connect to a camera we are not connected to. Connecting wakes a sleeping camera, so the answer is: only when it says it is awake.
 *
 * Right after the camera has hung up (usually because it fell asleep) its advertisement can still say "awake" for a moment. So [settleMs] is
 * how long "awake" has to stand uncontradicted before it is believed, until the camera has said something else at least once; after that,
 * "awake" is a real wake and is acted on at once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
fun Flow<CameraPower>.whenAwake(settleMs: Long): Flow<Unit> {
    val states = this
    return flow {
        var wasNotAwake = false
        states.distinctUntilChanged().transformLatest { power ->
            if (power != CameraPower.On) {
                wasNotAwake = true
            } else {
                if (!wasNotAwake && settleMs > 0) delay(settleMs)
                emit(Unit)
            }
        }.collect { emit(it) }
    }
}
