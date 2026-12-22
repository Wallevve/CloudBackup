package com.drdisagree.teledrive.core.rootbackup

import com.drdisagree.teledrive.feature.rootbackup.RootBackupCategory
import com.drdisagree.teledrive.feature.rootbackup.RootBackupSelection
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * Durable safety-snapshot journal for a future destructive restore executor.
 *
 * A transaction cannot enter APPLYING unless its pre-restore snapshot has been written,
 * fsynced, reopened, and passed the same archive verifier used for incoming restore files.
 * This class deliberately does not mutate target app data; the privileged restore executor
 * must consume these states and implement rollback before destructive operations are enabled.
 */
class RootBackupRestoreTransactionManager(
    private val snapshotDirectory: File,
    private val engine: RootBackupEngine,
    private val verifier: RootBackupArchiveVerifier = RootBackupArchiveVerifier(),
) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = false
        encodeDefaults = true
    }

    suspend fun createSafetySnapshot(
        packageName: String,
        userId: Int,
        selection: RootBackupSelection,
    ): RestoreTransactionRecord {
        require(selection.categories.none { it == RootBackupCategory.RUNTIME_STATE }) {
            "Runtime state cannot currently be included in a safety snapshot."
        }
        require(selection.categories.isNotEmpty()) { "Safety snapshot selection is empty." }
        check(engine.checkRootAccess() == RootAccessState.Available) {
            "Root access is required to create a safety snapshot."
        }
        check(snapshotDirectory.exists() || snapshotDirectory.mkdirs()) {
            "Unable to create safety snapshot directory."
        }
        check(snapshotDirectory.isDirectory) { "Safety snapshot path is not a directory." }

        val id = UUID.randomUUID().toString()
        val archiveName = "$id.snapshot.zip"
        val archive = File(snapshotDirectory, archiveName)
        val temporaryArchive = File(snapshotDirectory, "$id.snapshot.tmp")
        val temporaryJournal = File(snapshotDirectory, "$id.journal.tmp")
        val journal = File(snapshotDirectory, "$id.journal.json")

        try {
            val manifest = FileOutputStream(temporaryArchive).use { output ->
                val result = engine.backupApp(
                    packageName = packageName,
                    userId = userId,
                    selection = selection,
                    destination = output,
                    onProgress = {},
                )
                output.fd.sync()
                result
            }

            check(manifest.app.packageName == packageName && manifest.app.userId == userId) {
                "Safety snapshot identity does not match the target package/user."
            }
            check(manifest.unavailable.isEmpty()) {
                "Safety snapshot is incomplete: " + manifest.unavailable.entries.joinToString { "${it.key}: ${it.value}" }
            }

            val verified = verifier.verify(
                archiveFile = temporaryArchive,
                expectedPackageName = packageName,
                requestedCategories = selection.categories,
            )
            check(verified.manifest.app.userId == userId) {
                "Verified safety snapshot belongs to a different Android user."
            }

            val archiveDigest = sha256(temporaryArchive)
            val archiveSize = temporaryArchive.length()
            check(archiveSize > 0) { "Safety snapshot archive is empty." }
            check(temporaryArchive.renameTo(archive)) {
                "Unable to finalize safety snapshot archive."
            }

            val now = System.currentTimeMillis()
            val record = RestoreTransactionRecord(
                id = id,
                packageName = packageName,
                userId = userId,
                categories = selection.categories.map { it.name }.sorted(),
                snapshotFileName = archiveName,
                snapshotSizeBytes = archiveSize,
                snapshotSha256 = archiveDigest,
                state = RestoreTransactionState.SNAPSHOT_READY,
                createdAtEpochMillis = now,
                updatedAtEpochMillis = now,
            )
            writeJournalAtomically(journal, temporaryJournal, record)
            return record
        } catch (error: Throwable) {
            temporaryArchive.delete()
            temporaryJournal.delete()
            archive.delete()
            journal.delete()
            throw error
        }
    }

    fun markApplying(transactionId: String): RestoreTransactionRecord =
        transition(transactionId, setOf(RestoreTransactionState.SNAPSHOT_READY), RestoreTransactionState.APPLYING)

    fun markRollbackRequired(transactionId: String, reason: String): RestoreTransactionRecord {
        require(reason.isNotBlank()) { "Rollback reason must not be blank." }
        return transition(
            transactionId,
            setOf(RestoreTransactionState.APPLYING),
            RestoreTransactionState.ROLLBACK_REQUIRED,
            reason,
        )
    }

    fun markCommitted(transactionId: String): RestoreTransactionRecord =
        transition(transactionId, setOf(RestoreTransactionState.APPLYING), RestoreTransactionState.COMMITTED)

    fun markRolledBack(transactionId: String): RestoreTransactionRecord =
        transition(
            transactionId,
            setOf(RestoreTransactionState.ROLLBACK_REQUIRED),
            RestoreTransactionState.ROLLED_BACK,
        )

    fun getTransaction(transactionId: String): RestoreTransactionRecord? {
        validateId(transactionId)
        val journal = journalFile(transactionId)
        if (!journal.isFile) return null
        return json.decodeFromString<RestoreTransactionRecord>(journal.readText(Charsets.UTF_8))
            .also { validateRecord(it, transactionId) }
    }

    fun pendingRecoveryTransactions(): List<RestoreTransactionRecord> {
        if (!snapshotDirectory.isDirectory) return emptyList()
        return snapshotDirectory.listFiles()
            .orEmpty()
            .filter { it.isFile && it.name.endsWith(JOURNAL_SUFFIX) }
            .mapNotNull { file ->
                runCatching {
                    json.decodeFromString<RestoreTransactionRecord>(file.readText(Charsets.UTF_8))
                        .also { validateRecord(it, it.id) }
                }.getOrNull()
            }
            .filter {
                it.state == RestoreTransactionState.APPLYING ||
                    it.state == RestoreTransactionState.ROLLBACK_REQUIRED
            }
            .sortedBy { it.createdAtEpochMillis }
    }

    fun verifySafetySnapshot(transactionId: String): Boolean {
        val record = getTransaction(transactionId) ?: return false
        val archive = snapshotFile(record)
        if (!archive.isFile || archive.length() != record.snapshotSizeBytes) return false
        if (sha256(archive) != record.snapshotSha256) return false
        val categories = record.categories.map { RootBackupCategory.valueOf(it) }.toSet()
        return runCatching {
            verifier.verify(archive, record.packageName, categories).manifest.app.userId == record.userId
        }.getOrDefault(false)
    }

    private fun transition(
        id: String,
        allowed: Set<RestoreTransactionState>,
        next: RestoreTransactionState,
        reason: String? = null,
    ): RestoreTransactionRecord {
        val current = getTransaction(id) ?: error("Restore transaction does not exist.")
        check(current.state in allowed) {
            "Invalid restore transaction transition: ${current.state} -> $next."
        }
        if (next == RestoreTransactionState.APPLYING) {
            check(verifySafetySnapshot(id)) { "Safety snapshot is missing or failed integrity verification." }
        }
        val updated = current.copy(
            state = next,
            updatedAtEpochMillis = System.currentTimeMillis(),
            failureReason = reason,
        )
        val journal = journalFile(id)
        val temporary = File(snapshotDirectory, "$id.journal.tmp")
        writeJournalAtomically(journal, temporary, updated)
        return updated
    }

    private fun writeJournalAtomically(
        destination: File,
        temporary: File,
        record: RestoreTransactionRecord,
    ) {
        FileOutputStream(temporary).use { output ->
            output.write(json.encodeToString(record).toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        check(temporary.renameTo(destination)) { "Unable to atomically update restore transaction journal." }
    }

    private fun snapshotFile(record: RestoreTransactionRecord): File {
        require(SNAPSHOT_NAME.matches(record.snapshotFileName)) { "Unsafe safety snapshot filename." }
        return File(snapshotDirectory, record.snapshotFileName)
    }

    private fun journalFile(id: String): File {
        validateId(id)
        return File(snapshotDirectory, "$id$JOURNAL_SUFFIX")
    }

    private fun validateRecord(record: RestoreTransactionRecord, expectedId: String) {
        require(record.id == expectedId && ID.matches(record.id)) { "Invalid restore transaction ID." }
        require(record.packageName.isNotBlank() && record.userId >= 0) { "Invalid restore transaction identity." }
        require(SNAPSHOT_NAME.matches(record.snapshotFileName)) { "Unsafe safety snapshot filename." }
        require(record.snapshotSizeBytes > 0 && SHA256.matches(record.snapshotSha256)) {
            "Invalid safety snapshot integrity metadata."
        }
        require(record.categories.isNotEmpty()) { "Restore transaction has no categories." }
    }

    private fun validateId(id: String) {
        require(ID.matches(id)) { "Invalid restore transaction ID." }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val JOURNAL_SUFFIX = ".journal.json"
        private val ID = Regex("^[0-9a-fA-F-]{36}$")
        private val SNAPSHOT_NAME = Regex("^[0-9a-fA-F-]{36}\\.snapshot\\.zip$")
        private val SHA256 = Regex("^[0-9a-f]{64}$")
    }
}

@Serializable
data class RestoreTransactionRecord(
    val id: String,
    val packageName: String,
    val userId: Int,
    val categories: List<String>,
    val snapshotFileName: String,
    val snapshotSizeBytes: Long,
    val snapshotSha256: String,
    val state: RestoreTransactionState,
    val createdAtEpochMillis: Long,
    val updatedAtEpochMillis: Long,
    val failureReason: String? = null,
)

@Serializable
enum class RestoreTransactionState {
    SNAPSHOT_READY,
    APPLYING,
    ROLLBACK_REQUIRED,
    COMMITTED,
    ROLLED_BACK,
}
