package repertoire.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

class DirectoryStore(private val dir: File) : FileStore {
    override val location: String get() = dir.absolutePath

    override fun read(name: String): String? = File(dir, name).takeIf { it.exists() }?.readText()

    override fun lastModified(name: String): Long = File(dir, name).takeIf { it.exists() }?.lastModified() ?: 0L

    override fun write(name: String, text: String) {
        dir.mkdirs()
        val file = File(dir, name)
        val tmpPath = Files.createTempFile(dir.toPath(), "$name.", ".tmp")
        val tmp = tmpPath.toFile()
        try {
            tmp.writeText(text)
            // Restrict credential files to owner read/write (0600) on POSIX filesystems before and after atomic rename.
            if (name == "ssh.json") {
                restrictOwnerOnly(tmp)
            }
            try {
                Files.move(tmpPath, file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmpPath, file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            if (name == "ssh.json") {
                restrictOwnerOnly(file)
            }
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tmpPath) }
            throw t
        }
    }

    private fun restrictOwnerOnly(file: File) {
        runCatching {
            Files.setPosixFilePermissions(
                file.toPath(),
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
        }
    }
}

actual fun currentTimeMillis(): Long = System.currentTimeMillis()

actual fun dayStart(now: Long, daysAhead: Long, hour: Int): Long {
    val zone = ZoneId.systemDefault()
    val local = LocalDateTime.ofInstant(Instant.ofEpochMilli(now), zone).minusHours(hour.toLong())
    return local.toLocalDate().plusDays(daysAhead).atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()
}

actual fun isoDate(epochMillis: Long): String =
    Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).toLocalDate().toString()

private val SHORT_DATE = DateTimeFormatter.ofPattern("dd.MM.")

actual fun shortDate(epochMillis: Long): String =
    SHORT_DATE.format(Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()))

actual fun newId(): String = UUID.randomUUID().toString().take(8)

actual fun zlibDeflate(data: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    DeflaterOutputStream(out).use { it.write(data) }
    return out.toByteArray()
}

actual fun zlibInflate(data: ByteArray): ByteArray = InflaterInputStream(data.inputStream()).use { it.readBytes() }
