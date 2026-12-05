package loop.core.audit

/**
 * The agent's session of an attempt, as its audit sees it (m5-27). A runner that keeps one process per session, as Claude
 * Code and Codex do, reports the sandbox denials of that process only at the session's stop (m5-19), so an audit reads
 * them only once the session stopped.
 */
interface AuditedSession {
    /** True while a session is open, so denials of its process may still come. */
    val open: Boolean

    /** Stops the session; the denials it reports at its stop are recorded before it returns. */
    suspend fun stop()

    companion object {
        /** No session: a runner that runs one process per turn, whose denials come at the end of each turn. */
        val NONE: AuditedSession =
            object : AuditedSession {
                override val open: Boolean = false

                override suspend fun stop() = Unit
            }
    }
}
