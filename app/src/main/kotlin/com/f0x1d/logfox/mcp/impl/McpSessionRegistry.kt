package com.f0x1d.logfox.mcp.impl

import java.util.UUID

/**
 * Single owner of Streamable HTTP sessions, with access-order LRU eviction.
 *
 * Replaces the old pair of session maps (legacy SSE sessions plus Streamable HTTP sessions)
 * so `logging/setLevel`, `resources/subscribe`, `DELETE /mcp` and resource-update fan-out all
 * read and write the same table. Closing an evicted/removed session happens outside the lock.
 */
internal class McpSessionRegistry(
    private val maxSessions: Int = com.f0x1d.logfox.mcp.api.McpProtocol.MAX_SESSIONS,
) {
    private val lock = Any()
    private val sessions = LinkedHashMap<String, McpSession>(16, 0.75f, true)

    val size: Int get() = synchronized(lock) { sessions.size }

    /** Looks up a live session and moves it to the most-recently-used end. */
    fun find(id: String?): McpSession? {
        if (id.isNullOrEmpty()) return null
        return synchronized(lock) {
            sessions[id]?.takeUnless { it.isClosed }
        }
    }

    fun list(): List<McpSession> = synchronized(lock) {
        sessions.values.filterNot { it.isClosed }
    }

    /** Creates a session and evicts (closing) least-recently-used sessions above the cap. */
    fun create(negotiatedProtocol: String): McpSession {
        val evicted = ArrayList<McpSession>()
        val session: McpSession

        synchronized(lock) {
            while (sessions.size >= maxSessions) {
                val eldest = sessions.keys.firstOrNull() ?: break
                sessions.remove(eldest)?.let(evicted::add)
            }

            session = McpSession(UUID.randomUUID().toString(), negotiatedProtocol)
            sessions[session.id] = session
        }

        evicted.forEach { it.close() }
        return session
    }

    /** Removes and closes [id]; returns false when [id] was already gone. */
    fun remove(id: String?): Boolean {
        if (id.isNullOrEmpty()) return false
        val removed = synchronized(lock) { sessions.remove(id) } ?: return false
        removed.close()
        return true
    }

    fun clear() {
        val removed = synchronized(lock) {
            val all = sessions.values.toList()
            sessions.clear()
            all
        }
        removed.forEach { it.close() }
    }
}
