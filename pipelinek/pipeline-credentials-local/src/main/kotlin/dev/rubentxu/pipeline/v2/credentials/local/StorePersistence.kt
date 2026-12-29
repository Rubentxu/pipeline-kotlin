package dev.rubentxu.pipeline.v2.credentials.local

import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * The adapter that reads, locks and replaces the store file.
 *
 * Everything in here is about HOW the file is handled: which bytes are read,
 * who may write while a mutation runs, and how the replacement is published.
 * What a mutation decides to write is not decided here, and no key is derived
 * or unwrapped here: the adapter moves bytes and waits its turn, and the
 * store keeps the passphrase, the keys and the session.
 *
 * The one place where the store file is replaced is [commit], as it was
 * before this adapter existed: a mutation that calls it either sees the new
 * store or sees the failure, and never sees a success it did not achieve.
 *
 * @param file the store file this adapter serves
 * @param committer the authority that replaces the store file with a temporary
 * @param permissions the guard that makes the file and its directory safe
 * @param onRead called on every read of the store file, so the store's read
 *   counter keeps counting every read in one place
 */
internal class StorePersistence(
    private val file: Path,
    private val committer: StoreCommit,
    private val permissions: CredentialStorePermissionGuard,
    private val onRead: () -> Unit,
) {
    private val secureRandom = SecureRandom()

    /**
     * Makes this store's file and directory safe to hold secrets, or refuses.
     *
     * The refusal itself is the guard's; how the store answers for it is the
     * store's own.
     */
    fun enforcePermissions() {
        permissions.enforce(file, file.parent)
    }

    /** Whether the store file is there. */
    fun exists(): Boolean = Files.exists(file)

    /** Whether the store file is there and holds a header. */
    fun hasContent(): Boolean = exists() && Files.size(file) > 0L

    /**
     * Reads the store file.
     *
     * Every read goes through here and is counted, so the count covers the
     * reads that answer a question and the reads that write one back.
     */
    fun read(): ByteArray {
        onRead()
        return Files.readAllBytes(file)
    }

    /**
     * The header the store carries now, or a fresh one when it carries none.
     *
     * A fresh header is created with a new salt and no wrapped key yet: the
     * caller wraps the key it generates under the header it publishes.
     */
    fun loadOrCreateHeader(): LocalSecretStore.StoreHeader {
        if (hasContent()) {
            return StoreCodec.readHeader(read())
        }
        // Create new header with fresh salt - use format for new stores
        val salt = ByteArray(StoreCodec.SALT_SIZE)
        secureRandom.nextBytes(salt)
        return StoreCodec.newHeader(salt, ByteArray(CredentialCrypto.WRAPPED_DEK_SIZE))
    }

    /**
     * Returns the path to the lock file for this store.
     */
    private fun lockFile(): Path = file.resolveSibling(file.fileName.toString() + ".lock")

    /**
     * The monitor every writer of this store file shares inside one JVM.
     *
     * The monitor belongs to the FILE and not to the instance: two stores over
     * the same path are two views of one store, and the operating system's
     * lock is not reentrant, so the second view would be told that the lock is
     * already held instead of being made to wait for its turn.
     */
    private fun jvmMonitor(): ReentrantLock =
        jvmMonitors.computeIfAbsent(lockFile().toAbsolutePath().normalize()) { ReentrantLock() }

    /**
     * Executes a mutation operation with an exclusive file lock.
     *
     * The monitor of the JVM serializes the writers that share this file
     * inside this JVM, and the file lock serializes the writers of other
     * processes. Both are needed: the file lock alone refuses a second
     * writer of the same JVM instead of making it wait, and the monitor alone
     * says nothing to a process.
     */
    inline fun <T> withExclusiveLock(block: () -> T): T {
        val monitor = jvmMonitor()
        monitor.lock()
        try {
            val lock = lockFile()
            val channel = FileChannel.open(lock,
                StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)
            try {
                // Acquire exclusive OS-level lock (blocks until available)
                channel.lock().use {
                    return block()
                }
            } finally {
                channel.close()
            }
        } finally {
            monitor.unlock()
        }
    }

    /**
     * Puts what a mutation wrote in the store's place.
     *
     * This is the ONE place where the store file is replaced. A mutation that
     * calls it either sees the new store or sees the failure, and never sees
     * a success it did not achieve: the question of whether the replacement
     * happened is asked here and nowhere else, so every mutation of the store
     * gets the same answer.
     */
    fun commit(bytes: ByteArray) {
        val temporary = writeTemporary(bytes)
        try {
            committer.commit(temporary, file)
        } catch (e: Throwable) {
            // A temporary that will never be committed must not stay in the
            // store's directory: it holds the secret in clear, and the next
            // writer would find it there. The cleanup must not replace the
            // failure that made it necessary, so its own failure rides with
            // the primary one instead of hiding it.
            deleteTemporary(temporary, e)
            throw e
        }
    }

    /**
     * Removes a temporary that will not be committed, without letting the
     * removal hide the failure that made the removal necessary.
     *
     * The primary failure is what the caller has to answer for, so a cleanup
     * that also fails is carried as suppressed on it: both failures reach
     * the operator, and neither holds a secret value.
     */
    private fun deleteTemporary(temporary: Path, primary: Throwable) {
        try {
            Files.deleteIfExists(temporary)
        } catch (cleanup: Throwable) {
            if (cleanup !== primary) {
                primary.addSuppressed(cleanup)
            }
        }
    }

    /**
     * The temporary file a mutation writes before it replaces the store.
     *
     * The name is PRIVATE to the write: two writers of the same store never
     * meet on the same file, and a reader that lists the directory sees a
     * name that says nothing about the store it belongs to. The permissions
     * are the ones the store demands, so the secret is not readable by
     * another user while it waits to be put in place, and the content is
     * forced to the device before the replacement, so what the replacement
     * publishes is already on the disk.
     */
    private fun writeTemporary(bytes: ByteArray): Path {
        val directory = file.toAbsolutePath().parent ?: Path.of(".")
        val temporary = Files.createTempFile(directory, "${file.fileName}.tmp-", ".tmp")
        try {
            // Restrictive permissions first: the secret bytes are never the
            // first thing the temporary holds.
            CredentialsStorePosix.setFilePermissions(temporary)
            Files.write(temporary, bytes)
            FileChannel.open(temporary, StandardOpenOption.WRITE).use { it.force(true) }
            return temporary
        } catch (e: Throwable) {
            deleteTemporary(temporary, e)
            throw e
        }
    }

    companion object {
        /**
         * The monitor each store file's writers share inside one JVM.
         *
         * It lives in the companion because it belongs to the FILE: two
         * instances of the store over the same path have to wait for each
         * other exactly like two processes do.
         */
        private val jvmMonitors = ConcurrentHashMap<Path, ReentrantLock>()
    }
}
