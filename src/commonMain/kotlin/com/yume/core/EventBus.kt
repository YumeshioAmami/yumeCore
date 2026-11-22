package com.yume.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

class EventBus {
    private val history = mutableListOf<CoreEvent>()
    private val live = MutableSharedFlow<CoreEvent>(extraBufferCapacity = 128)

    fun emit(event: CoreEvent) {
        history += event
        live.tryEmit(event)
    }

    fun events(after: String? = null): Flow<CoreEvent> = flow {
        val snapshot = history(after)
        snapshot.forEach { emit(it) }
        emitAll(live)
    }

    fun history(after: String? = null): List<CoreEvent> {
        val snapshot = history.toList()
        val start = when {
            after == null -> 0
            else -> snapshot.indexOfFirst { it.id == after }.let { if (it < 0) 0 else it + 1 }
        }
        return snapshot.drop(start)
    }
}
