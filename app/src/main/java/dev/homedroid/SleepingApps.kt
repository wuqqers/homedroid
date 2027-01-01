package dev.homedroid

import java.util.concurrent.ConcurrentHashMap

/**
 * Apps currently put to sleep by the on-demand guard. They remain installed/enabled by the user;
 * the supervisor skips them until the guard wakes them.
 */
object SleepingApps {
    private val ids: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val sinceMs = ConcurrentHashMap<String, Long>()

    fun snapshot(): Set<String> = ids.toSet()

    fun contains(id: String) = id in ids

    fun markSleeping(id: String, nowMs: Long = System.currentTimeMillis()) {
        ids.add(id)
        sinceMs.putIfAbsent(id, nowMs)
    }

    fun markAwake(id: String) {
        ids.remove(id)
        sinceMs.remove(id)
    }

    fun sleepingSince(id: String): Long? = sinceMs[id]

    fun clear() {
        ids.clear()
        sinceMs.clear()
    }
}
