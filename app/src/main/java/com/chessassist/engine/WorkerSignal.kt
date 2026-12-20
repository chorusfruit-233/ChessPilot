package com.chessassist.engine

/**
 * A single worker consumes snapshots, so bursts of notifications can coalesce.
 * Remember the revision observed BEFORE reading the snapshot. A change between
 * the read and wait must not leave the newest position asleep indefinitely.
 */
internal class WorkerSignal {
    private val monitor = Object()
    @Volatile var revision = 0L
        private set

    fun signal() = synchronized(monitor) {
        revision++
        monitor.notifyAll()
    }

    fun awaitChange(observed: Long, timeoutMs: Long = 0) = synchronized(monitor) {
        if (revision == observed) monitor.wait(timeoutMs)
    }
}
