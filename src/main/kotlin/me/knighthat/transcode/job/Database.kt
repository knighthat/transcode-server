package me.knighthat.transcode.job

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** SQLite allows one writer at a time, so writers queue here instead of spinning on `busy_timeout`. */
@Component
class Database(val jdbc: JdbcClient, transactionManager: PlatformTransactionManager) {
    private val writeLock = ReentrantLock()
    private val transaction = TransactionTemplate(transactionManager)

    fun <T> write(block: (JdbcClient) -> T): T = writeLock.withLock {
        @Suppress("UNCHECKED_CAST")
        (transaction.execute { block(jdbc) } as T)
    }
}
