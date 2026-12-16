package li.gkd.app.learning

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class CandidateLoad(val candidate: CandidateRecord?, val recoveredFromBackup: Boolean)

/**
 * Independent single-process store. File locks exclude competing instances; overlapping requests
 * fail explicitly. Atomic move is required, not silently weakened to a non-atomic replacement.
 * Recovery covers process interruption/file corruption only. Directory entries are not fsynced;
 * this release does not promise power-loss durability or cross-filesystem/platform crash safety.
 * No subscriptions, global repository, platform lifecycle or execution gates are touched.
 */
class CandidateStore(private val directory: File, private val validation: CandidateValidation) {
    private val json = Json { ignoreUnknownKeys = false }

    init { require(directory.isDirectory || directory.mkdirs()) }

    fun load(id: String): CandidateLoad = locked { read(id) }

    fun list(): List<CandidateLoad> = locked {
        (directory.listFiles() ?: throw CandidateException("PERSISTENCE_FAILED"))
            .mapNotNull {
                when {
                    it.name.endsWith(".json") -> it.name.removeSuffix(".json")
                    it.name.endsWith(".backup") -> it.name.removeSuffix(".backup")
                    else -> null
                }
            }.distinct().sorted().map(::read)
    }

    fun save(next: CandidateRecord, expectedRevision: Long?) = locked {
        verify(next)
        val current = read(next.id)
        // Recovery must be acknowledged by an explicit repair operation in a future slice.
        if (current.recoveredFromBackup) throw CandidateException("RECOVERY_REQUIRED")
        if (current.candidate?.revision != expectedRevision ||
            next.revision != (expectedRevision?.let { Math.addExact(it, 1) } ?: 1L))
            throw CandidateException("REVIEW_CONFLICT")
        val target = file(next.id)
        val staging = directory.resolve("${next.id}.staging")
        val backup = directory.resolve("${next.id}.backup")
        val bytes = json.encodeToString(next).toByteArray(Charsets.UTF_8)
        FileOutputStream(staging).use { it.write(bytes); it.fd.sync() }
        // Verify bytes before changing any committed artifact.
        decode(staging)
        if (target.exists()) {
            val backupStage = directory.resolve("${next.id}.backup-staging")
            FileOutputStream(backupStage).use { it.write(target.readBytes()); it.fd.sync() }
            Files.move(backupStage.toPath(), backup.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
        Files.move(staging.toPath(), target.toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun file(id: String): File {
        if (!id.matches(Regex("[A-Za-z0-9_-]{1,80}"))) throw CandidateException("SCHEMA_INVALID", "$.id")
        return directory.resolve("$id.json")
    }

    private fun read(id: String): CandidateLoad {
        val target = file(id)
        val backup = directory.resolve("$id.backup")
        if (!target.exists()) {
            if (backup.exists()) {
                val previous = decode(backup)
                if (previous.id != id) throw CandidateException("CORRUPT_STORE")
                return CandidateLoad(previous, true)
            }
            return CandidateLoad(null, false)
        }
        return try {
            CandidateLoad(decode(target).also {
                if (it.id != id) throw CandidateException("CORRUPT_STORE")
            }, false)
        } catch (error: Exception) {
            if (!backup.isFile) throw CandidateException("CORRUPT_STORE", cause = error)
            val previous = decode(backup)
            if (previous.id != id) throw CandidateException("CORRUPT_STORE")
            // Damaged target is preserved. No silent reset or repair on read.
            CandidateLoad(previous, true)
        }
    }

    private fun decode(file: File): CandidateRecord =
        json.decodeFromString<CandidateRecord>(file.readText()).also(::verify)

    private fun verify(record: CandidateRecord) {
        file(record.id)
        if (record.revision < 1 || validation.validate(record.proposal, record.target) != record.ruleHash ||
            (record.staticValidatedHash != null && record.staticValidatedHash != record.ruleHash) ||
            record.reviewBinding != null)
            throw CandidateException("CORRUPT_STORE")
        record.history.forEach {
            if (it.revision !in 1 until record.revision ||
                validation.validate(it.proposal, record.target) != it.ruleHash)
                throw CandidateException("CORRUPT_STORE")
        }
    }

    private fun <T> locked(block: () -> T): T =
        RandomAccessFile(directory.resolve("store.lock"), "rw").use { lockFile ->
            lockFile.channel.use { channel -> channel.lock().use { block() } }
        }
}
