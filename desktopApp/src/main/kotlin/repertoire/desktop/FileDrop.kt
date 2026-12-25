package repertoire.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.awtTransferable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import repertoire.ui.AppViewModel
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.dnd.DropTargetDragEvent
import java.awt.dnd.DropTargetDropEvent
import java.io.File
import java.io.InputStream
import java.io.Reader
import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.text.Normalizer

private const val MAX_DROP_BYTES = 50L * 1024 * 1024

internal data class ExtractedDrop(
    val items: List<Pair<String, String>>,
    val errors: List<String>,
)

internal fun supportsDropFlavors(flavors: Array<DataFlavor>): Boolean =
    flavors.any { flavor ->
        flavor == DataFlavor.javaFileListFlavor ||
            flavor == DataFlavor.stringFlavor ||
            flavor.primaryType.equals("text", ignoreCase = true) ||
            flavor.isMimeTypeEqual("x-special/gnome-copied-files") ||
            flavor.isMimeTypeEqual("application/vnd.portal.filetransfer") ||
            flavor.isMimeTypeEqual("application/x-java-url")
    }

@OptIn(ExperimentalComposeUiApi::class)
private fun supportsDropEvent(event: DragAndDropEvent): Boolean = when (val native = event.nativeEvent) {
    is DropTargetDragEvent -> supportsDropFlavors(native.currentDataFlavors)
    is DropTargetDropEvent -> supportsDropFlavors(native.currentDataFlavors)
    else -> false
}

private fun cleanDropText(text: String): String =
    text.replace("\u0000", "").removePrefix("\uFEFF")

internal fun decodeDropBytes(bytes: ByteArray, charsetName: String?): String {
    if (bytes.isEmpty()) return ""
    val charset: Charset = when {
        bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> Charsets.UTF_16LE
        bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> Charsets.UTF_16BE
        bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte() -> Charsets.UTF_8
        !charsetName.isNullOrBlank() -> {
            if (charsetName.equals("unicode", ignoreCase = true)) {
                Charsets.UTF_16
            } else {
                runCatching { Charset.forName(charsetName) }.getOrDefault(Charsets.UTF_8)
            }
        }
        bytes.size >= 4 -> {
            val pairs = (bytes.size / 2).coerceAtLeast(1)
            var oddNulls = 0
            var evenNulls = 0
            for (i in 0 until pairs * 2 step 2) {
                if (bytes[i] == 0.toByte()) evenNulls++
                if (bytes[i + 1] == 0.toByte()) oddNulls++
            }
            when {
                oddNulls * 10 > pairs * 4 && evenNulls * 10 < pairs -> Charsets.UTF_16LE
                evenNulls * 10 > pairs * 4 && oddNulls * 10 < pairs -> Charsets.UTF_16BE
                else -> Charsets.UTF_8
            }
        }
        else -> Charsets.UTF_8
    }
    return cleanDropText(String(bytes, charset))
}

internal fun readFlavorText(transferable: Transferable, flavor: DataFlavor): String? =
    runCatching {
        val data = transferable.getTransferData(flavor) ?: return@runCatching null
        val charset = flavor.getParameter("charset")
        val raw = when (data) {
            is String -> cleanDropText(data)
            is Reader -> data.use { cleanDropText(it.readText()) }
            is InputStream -> data.use { decodeDropBytes(it.readBytes(), charset) }
            is ByteBuffer -> {
                val dup = data.duplicate()
                val bytes = ByteArray(dup.remaining())
                dup.get(bytes)
                decodeDropBytes(bytes, charset)
            }
            is ByteArray -> decodeDropBytes(data, charset)
            is CharBuffer -> cleanDropText(data.duplicate().toString())
            is CharArray -> cleanDropText(String(data))
            else -> return@runCatching null
        }
        raw
    }.getOrNull()

private fun flavorPreference(flavor: DataFlavor): Int = when (flavor.representationClass) {
    String::class.java -> 0
    Reader::class.java -> 1
    InputStream::class.java -> 2
    ByteBuffer::class.java -> 3
    ByteArray::class.java -> 4
    else -> 5
}

internal fun parseUriList(raw: String): List<File> =
    cleanDropText(raw)
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") && it.startsWith("file:", ignoreCase = true) }
        .mapNotNull { line ->
            val fromUri = runCatching { URI(line) }
                .recoverCatching { URI(line.replace(" ", "%20")) }
                .getOrNull()
                ?.let { uri ->
                    runCatching { File(uri) }.getOrNull()
                        ?: uri.path?.takeIf { it.isNotBlank() }?.let(::File)
                }
            if (fromUri != null) return@mapNotNull fromUri

            val rawPath = if (line.startsWith("file://", ignoreCase = true)) {
                val after = line.substring(7)
                if (after.startsWith("/")) {
                    after
                } else {
                    val slash = after.indexOf('/')
                    if (slash >= 0) after.substring(slash) else ""
                }
            } else {
                line.substring(5)
            }
            if (rawPath.isBlank()) return@mapNotNull null
            val decoded = runCatching {
                URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8")
            }.getOrDefault(rawPath)
            decoded.takeIf { it.isNotBlank() }?.let(::File)
        }
        .toList()

internal fun resolveExistingFile(path: String): File? {
    val candidates = buildList {
        add(path)
        add(Normalizer.normalize(path, Normalizer.Form.NFC))
        add(Normalizer.normalize(path, Normalizer.Form.NFD))
        val unescaped = path.replace("\\ ", " ")
        if (unescaped != path) {
            add(unescaped)
            add(Normalizer.normalize(unescaped, Normalizer.Form.NFC))
            add(Normalizer.normalize(unescaped, Normalizer.Form.NFD))
        }
    }.distinct()
    return candidates.firstNotNullOfOrNull { candidate -> File(candidate).takeIf(File::exists) }
}

internal fun parseLocalPaths(raw: String): List<File> {
    val lines = cleanDropText(raw)
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toList()
    if (lines.isEmpty()) return emptyList()

    val body = if (lines.first().equals("copy", ignoreCase = true) || lines.first().equals("cut", ignoreCase = true)) {
        lines.drop(1)
    } else {
        lines
    }
    if (body.isEmpty()) return emptyList()

    val home = System.getProperty("user.home").orEmpty()
    val resolved = mutableListOf<File>()
    for (entry in body) {
        val unquoted = if (entry.length >= 2 &&
            ((entry.startsWith('\'') && entry.endsWith('\'')) || (entry.startsWith('"') && entry.endsWith('"')))
        ) {
            entry.substring(1, entry.length - 1)
        } else {
            entry
        }
        val expanded = if (unquoted.startsWith("~/") && home.isNotBlank()) {
            home + unquoted.substring(1)
        } else {
            unquoted
        }
        if (!expanded.startsWith("/")) return emptyList()
        val found = resolveExistingFile(expanded) ?: return emptyList()
        resolved += found
    }
    return resolved
}

internal fun readDroppedFiles(files: List<File>, maxBytes: Long = MAX_DROP_BYTES): ExtractedDrop {
    val items = mutableListOf<Pair<String, String>>()
    val errors = mutableListOf<String>()
    for (rawFile in files) {
        val file = resolveExistingFile(rawFile.path) ?: rawFile
        val label = file.name.ifBlank { file.path }
        when {
            !file.exists() -> errors += "$label: Datei nicht gefunden"
            file.isDirectory -> errors += "$label: Ordner können nicht importiert werden"
            !file.canRead() -> errors += "$label: Datei kann nicht gelesen werden"
            file.length() > maxBytes -> errors += "$label: Datei ist zu groß (max. ${maxBytes / (1024 * 1024)} MB)"
            else -> runCatching { file.readText(Charsets.UTF_8) }
                .onSuccess { items += label to it }
                .onFailure { errors += "$label: Lesen fehlgeschlagen (${it.message})" }
        }
    }
    return ExtractedDrop(items, errors)
}

internal fun extractDrop(transferable: Transferable): ExtractedDrop {
    // 1. javaFileListFlavor (if non-empty; OpenJDK returns empty when a file:// URI has an authority)
    if (transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
        val files = runCatching {
            (transferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<*>)
                ?.filterIsInstance<File>()
                .orEmpty()
        }.getOrDefault(emptyList())
        if (files.isNotEmpty()) return readDroppedFiles(files)
    }

    val allFlavors = transferable.transferDataFlavors.toList()

    // 2. All text/uri-list flavors, trying every representation (including bare local paths from Wayland/portal)
    val uriListFlavors = allFlavors
        .filter { it.isMimeTypeEqual("text/uri-list") }
        .sortedBy(::flavorPreference)
    for (flavor in uriListFlavors) {
        val text = readFlavorText(transferable, flavor) ?: continue
        val files = parseUriList(text)
        if (files.isNotEmpty()) return readDroppedFiles(files)
        val localFiles = parseLocalPaths(text)
        if (localFiles.isNotEmpty()) return readDroppedFiles(localFiles)
    }

    // 3. x-special/gnome-copied-files, text/x-moz-url and application/vnd.portal.filetransfer (Folio/GTK/portals/browsers)
    val specialFlavors = allFlavors
        .filter {
            it.isMimeTypeEqual("x-special/gnome-copied-files") ||
                it.isMimeTypeEqual("text/x-moz-url") ||
                it.isMimeTypeEqual("application/vnd.portal.filetransfer")
        }
        .sortedBy(::flavorPreference)
    for (flavor in specialFlavors) {
        val text = readFlavorText(transferable, flavor) ?: continue
        val uriFiles = parseUriList(text)
        if (uriFiles.isNotEmpty()) return readDroppedFiles(uriFiles)
        val localFiles = parseLocalPaths(text)
        if (localFiles.isNotEmpty()) return readDroppedFiles(localFiles)
    }

    // 4. stringFlavor and all text/plain flavors
    val plainFlavors = buildList {
        if (transferable.isDataFlavorSupported(DataFlavor.stringFlavor)) add(DataFlavor.stringFlavor)
        allFlavors
            .filter { it.isMimeTypeEqual("text/plain") && it != DataFlavor.stringFlavor }
            .sortedBy(::flavorPreference)
            .let(::addAll)
    }
    for (flavor in plainFlavors) {
        val text = readFlavorText(transferable, flavor) ?: continue
        val uriFiles = parseUriList(text)
        if (uriFiles.isNotEmpty()) return readDroppedFiles(uriFiles)
        val localFiles = parseLocalPaths(text)
        if (localFiles.isNotEmpty()) return readDroppedFiles(localFiles)
        if (text.trimStart().startsWith("{")) {
            return ExtractedDrop(listOf("JSON" to text), emptyList())
        }
    }

    // 5. Log concise diagnostics to stderr so unexpected Wayland/XWayland payloads are visible
    val diag = allFlavors.joinToString(" | ") { flavor ->
        val preview = runCatching {
            readFlavorText(transferable, flavor)
                ?.replace("\r", "\\r")
                ?.replace("\n", "\\n")
                ?.take(120)
                ?: "<null>"
        }.getOrElse { "<err:${it.javaClass.simpleName}:${it.message}>" }
        "${flavor.mimeType} [${flavor.representationClass.simpleName}]=$preview"
    }
    System.err.println("[FireHorse DragDrop] Unrecognized drop flavors (${allFlavors.size}): $diag")
    System.err.flush()

    return ExtractedDrop(emptyList(), listOf("Keine JSON-Datei erkannt."))
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun FileDropContainer(
    viewModel: AppViewModel,
    content: @Composable () -> Unit,
) {
    var draggingOver by remember { mutableStateOf(false) }

    val target = remember(viewModel) {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) {
                draggingOver = true
            }

            override fun onExited(event: DragAndDropEvent) {
                draggingOver = false
            }

            override fun onEnded(event: DragAndDropEvent) {
                draggingOver = false
            }

            override fun onDrop(event: DragAndDropEvent): Boolean {
                draggingOver = false
                val extracted = runCatching { extractDrop(event.awtTransferable) }
                    .getOrElse { ExtractedDrop(emptyList(), listOf(it.message ?: "Datei konnte nicht gelesen werden.")) }
                val itemsSummary = extracted.items.joinToString(", ") { (name, text) -> "$name (${text.length} chars)" }
                val errSummary = if (extracted.errors.isEmpty()) "" else " errors=${extracted.errors}"
                System.err.println("[FireHorse DragDrop] Drop received: items=[$itemsSummary]$errSummary")
                System.err.flush()
                viewModel.importDropped(extracted.items, extracted.errors)
                return true
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .dragAndDropTarget(
                shouldStartDragAndDrop = ::supportsDropEvent,
                target = target,
            ),
    ) {
        content()
        if (draggingOver) {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xCC121212)),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        modifier = Modifier
                            .border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(16.dp))
                            .background(Color(0xFF1E1E1E), RoundedCornerShape(16.dp))
                            .padding(horizontal = 40.dp, vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            "JSON-Datei hier ablegen",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Eröffnungen werden direkt eingefügt",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
