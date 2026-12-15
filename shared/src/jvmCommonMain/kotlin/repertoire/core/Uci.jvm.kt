package repertoire.core

import kotlinx.coroutines.channels.Channel
import java.io.File
import java.io.IOException
import kotlin.concurrent.thread

/**
 * Splits a command string into argv tokens, handling single quotes, double quotes, and backslash
 * escapes outside single quotes.
 */
internal fun splitCommandLine(command: String): List<String> {
    val tokens = mutableListOf<String>()
    val current = StringBuilder()
    var inToken = false
    var inSingle = false
    var inDouble = false
    var escaped = false
    for (c in command) {
        when {
            escaped -> {
                current.append(c)
                escaped = false
                inToken = true
            }
            c == '\\' && !inSingle -> {
                escaped = true
                inToken = true
            }
            c == '\'' && !inDouble -> {
                inSingle = !inSingle
                inToken = true
            }
            c == '"' && !inSingle -> {
                inDouble = !inDouble
                inToken = true
            }
            c.isWhitespace() && !inSingle && !inDouble -> {
                if (inToken) {
                    tokens += current.toString()
                    current.setLength(0)
                    inToken = false
                }
            }
            else -> {
                current.append(c)
                inToken = true
            }
        }
    }
    require(!inSingle && !inDouble && !escaped) { "Der Engine-Befehl hat ein nicht geschlossenes Anführungszeichen." }
    if (inToken) tokens += current.toString()
    return tokens
}

private fun userHome(): String = System.getProperty("user.home") ?: "."

private fun expandHome(token: String): String {
    if (token == "~") return userHome()
    if (token.startsWith("~/")) return userHome().trimEnd('/', '\\') + "/" + token.removePrefix("~/")
    return token
}

private fun findOnPath(cmd: String): File? {
    val pathEnv = System.getenv("PATH").orEmpty()
    for (dir in pathEnv.split(File.pathSeparatorChar)) {
        if (dir.isBlank()) continue
        val candidate = File(dir, cmd)
        if (candidate.isFile && candidate.canExecute()) return candidate
    }
    return null
}

/**
 * The engine as a process of its own: either a direct path to an executable file (even with spaces
 * in the path), or a command line with arguments (e.g. a Colab/SSH wrapper script or `lc0 --weights=…`).
 * Everything it writes goes through one reader thread into a channel.
 */
actual fun launchEngine(path: String): UciIo {
    val trimmed = path.trim()
    check(trimmed.isNotEmpty()) { "Erst den Pfad oder Befehl zur Engine eintragen." }

    val directExpanded = expandHome(trimmed)
    val directFile = File(directExpanded)
    val (argv, workDir) = if (directFile.isFile) {
        check(directFile.canExecute()) { "„${directFile.name}“ ist nicht ausführbar (im Terminal: chmod +x \"${directFile.absolutePath}\")." }
        listOf(directFile.absolutePath) to (directFile.parentFile ?: File(userHome()))
    } else {
        val parts = try {
            splitCommandLine(trimmed)
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException(e.message ?: "Ungültiger Engine-Befehl.")
        }
        check(parts.isNotEmpty()) { "Erst den Pfad oder Befehl zur Engine eintragen." }
        val cmd0 = expandHome(parts[0])
        if ('/' in cmd0 || File.separatorChar in cmd0) {
            val file = File(cmd0)
            check(file.isFile) { "Unter „$cmd0“ liegt keine Datei." }
            check(file.canExecute()) { "„${file.name}“ ist nicht ausführbar (im Terminal: chmod +x \"${file.absolutePath}\")." }
            val resolved = listOf(file.absolutePath) + parts.drop(1)
            resolved to (file.parentFile ?: File(userHome()))
        } else {
            val found = findOnPath(cmd0) ?: throw IllegalStateException("Befehl „$cmd0“ wurde nicht gefunden.")
            val resolved = listOf(found.absolutePath) + parts.drop(1)
            resolved to File(userHome())
        }
    }

    val label = File(argv.first()).name
    val process = try {
        ProcessBuilder(argv).directory(workDir).redirectErrorStream(true).start()
    } catch (e: IOException) {
        throw IllegalStateException("„$label“ lässt sich nicht starten: ${e.message}")
    }
    val lines = Channel<String>(Channel.UNLIMITED)
    thread(isDaemon = true, name = "engine $label") {
        try {
            process.inputStream.bufferedReader().forEachLine { lines.trySend(it) }
        } catch (_: IOException) {
            // Closed from our side.
        } finally {
            lines.close()
        }
    }
    val writer = process.outputStream.bufferedWriter()
    return object : UciIo {
        override fun send(line: String) {
            try {
                writer.write(line)
                writer.newLine()
                writer.flush()
            } catch (_: IOException) {
                // The engine is gone; the reader says so with null.
            }
        }

        override suspend fun readLine(): String? = lines.receiveCatching().getOrNull()

        override fun close() {
            thread(isDaemon = true) {
                // A moment to quit by itself after "quit", then it goes anyway.
                if (!process.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly()
            }
        }
    }
}

/** Data files that lie next to engines but are none themselves. */
private val NOT_ENGINES = setOf("txt", "md", "json", "nnue", "pb", "gz", "bin", "dll", "dylib", "so", "cff", "sh", "py", "html", "pdf")

actual fun engineFilesIn(dir: String): List<String> {
    val root = File(dir)
    // The folder is there from the first look on, so it can be found to put engines in.
    root.mkdirs()
    if (!root.isDirectory) return emptyList()
    fun inside(f: File) = if (f.isDirectory) f.listFiles().orEmpty().toList() else listOf(f)
    val near = root.listFiles().orEmpty().flatMap(::inside)
    // A downloaded engine often unpacks into a folder of its own (Engines/Stockfish/stockfish/…):
    // one more level down, but only compiled programs there, not the build scripts of its sources.
    val deeper = near.filter { it.isDirectory }.flatMap { it.listFiles().orEmpty().toList() }.filter(::isBinary)
    return (near + deeper).filter { f ->
        f.isFile && !f.isHidden && f.canExecute() && f.extension.lowercase() !in NOT_ENGINES
    }.map { it.absolutePath }.sorted()
}

/** ELF (Linux), Mach-O (Mac) or PE (Windows) – a compiled program or library, by its first bytes. */
private fun isBinary(f: File): Boolean {
    if (!f.isFile) return false
    val head = runCatching { f.inputStream().use { it.readNBytes(4) } }.getOrNull() ?: return false
    if (head.size < 2) return false
    val hex = head.joinToString("") { "%02x".format(it) }
    return hex == "7f454c46" || hex in setOf("cffaedfe", "cefaedfe", "feedfacf", "feedface", "cafebabe") || hex.startsWith("4d5a")
}

actual fun processorCount(): Int = Runtime.getRuntime().availableProcessors()
