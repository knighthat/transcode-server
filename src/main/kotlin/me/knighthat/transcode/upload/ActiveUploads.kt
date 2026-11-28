package me.knighthat.transcode.upload

import org.springframework.stereotype.Component
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Jobs with a PATCH request in progress. Only one may write a file at a time, and such a job must not be
 * expired: a request that started before the deadline may finish.
 */
@Component
class ActiveUploads {
    private val ids = ConcurrentHashMap.newKeySet<UUID>()

    fun tryStart(id: UUID): Boolean = ids.add(id)

    fun finish(id: UUID) {
        ids.remove(id)
    }

    operator fun contains(id: UUID): Boolean = id in ids
}
