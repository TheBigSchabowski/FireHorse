package repertoire.desktop

import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.text.Normalizer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FileDropTest {
    private fun transferableOf(vararg entries: Pair<DataFlavor, Any>): Transferable = object : Transferable {
        private val map = entries.toMap()
        override fun getTransferDataFlavors(): Array<DataFlavor> = map.keys.toTypedArray()
        override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = map.containsKey(flavor)
        override fun getTransferData(flavor: DataFlavor): Any =
            map[flavor] ?: throw UnsupportedFlavorException(flavor)
    }

    @Test
    fun parseUriListHandlesCommentsCrlfAuthorityBracketsAndNulls() {
        val raw = "# comment\r\n" +
            "file:///tmp/Er%C3%B6ffnung%20Taimanov.json\r\n" +
            "\r\n" +
            "file:///tmp/mit leerzeichen.json\r\n" +
            "file://localhost/tmp/local.json\r\n" +
            "file://myhost/tmp/host.json\r\n" +
            "file:/tmp/single-slash.json\r\n" +
            "file:///tmp/variante[1].json\u0000\r\n" +
            "https://example.com/ignore.json\r\n"
        val files = parseUriList(raw)
        assertEquals(
            listOf(
                File("/tmp/Eröffnung Taimanov.json"),
                File("/tmp/mit leerzeichen.json"),
                File("/tmp/local.json"),
                File("/tmp/host.json"),
                File("/tmp/single-slash.json"),
                File("/tmp/variante[1].json"),
            ),
            files,
        )
    }

    @Test
    fun extractDropSupportsFileListUriListGnomePlainUtf16AndQuotedPaths() {
        val dir = Files.createTempDirectory("fh-filedrop-test").toFile()
        try {
            val rawJson = """{"format":"eroeffnungs-puzzle","variants":[]}"""
            val jsonFile = File(dir, "eroeffnungen-test.json").apply { writeText(rawJson) }
            val subDir = File(dir, "ordner").apply { mkdir() }
            val uriLine = jsonFile.toURI().toString() + "\r\n"

            // javaFileListFlavor with file + directory
            val listDrop = extractDrop(transferableOf(DataFlavor.javaFileListFlavor to listOf(jsonFile, subDir)))
            assertEquals(1, listDrop.items.size)
            assertEquals("eroeffnungen-test.json", listDrop.items.single().first)
            assertEquals(1, listDrop.errors.size)
            assertTrue(listDrop.errors.single().contains("ordner"))

            // Empty javaFileListFlavor falls back to text/uri-list
            val uriStringFlavor = DataFlavor("text/uri-list;class=java.lang.String")
            val fallbackDrop = extractDrop(
                transferableOf(
                    DataFlavor.javaFileListFlavor to emptyList<File>(),
                    uriStringFlavor to uriLine,
                ),
            )
            assertEquals(1, fallbackDrop.items.size)
            assertEquals("eroeffnungen-test.json", fallbackDrop.items.single().first)
            assertTrue(fallbackDrop.errors.isEmpty())

            // text/uri-list as InputStream
            val uriStreamFlavor = DataFlavor("text/uri-list;class=java.io.InputStream")
            val uriStreamDrop = extractDrop(
                transferableOf(uriStreamFlavor to ByteArrayInputStream(uriLine.toByteArray(Charsets.UTF_8))),
            )
            assertEquals(1, uriStreamDrop.items.size)
            assertEquals("eroeffnungen-test.json", uriStreamDrop.items.single().first)
            assertTrue(uriStreamDrop.errors.isEmpty())

            // text/uri-list as ByteBuffer with UTF-16LE bytes + BOM
            val uriByteBufFlavor = DataFlavor("text/uri-list;class=java.nio.ByteBuffer")
            val bomAndUtf16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + uriLine.toByteArray(Charsets.UTF_16LE)
            val uriByteBufDrop = extractDrop(
                transferableOf(uriByteBufFlavor to ByteBuffer.wrap(bomAndUtf16)),
            )
            assertEquals(1, uriByteBufDrop.items.size)
            assertEquals("eroeffnungen-test.json", uriByteBufDrop.items.single().first)
            assertTrue(uriByteBufDrop.errors.isEmpty())

            // x-special/gnome-copied-files as InputStream and ByteArray
            val gnomeStreamFlavor = DataFlavor("x-special/gnome-copied-files;class=java.io.InputStream")
            val gnomePayload = "copy\n${jsonFile.toURI()}\n".toByteArray(Charsets.UTF_8)
            val gnomeStreamDrop = extractDrop(transferableOf(gnomeStreamFlavor to ByteArrayInputStream(gnomePayload)))
            assertEquals(1, gnomeStreamDrop.items.size)
            assertEquals("eroeffnungen-test.json", gnomeStreamDrop.items.single().first)
            assertTrue(gnomeStreamDrop.errors.isEmpty())

            val gnomeBytesFlavor = DataFlavor("x-special/gnome-copied-files;class=\"[B\"")
            val gnomeBytesDrop = extractDrop(transferableOf(gnomeBytesFlavor to gnomePayload))
            assertEquals(1, gnomeBytesDrop.items.size)
            assertEquals("eroeffnungen-test.json", gnomeBytesDrop.items.single().first)
            assertTrue(gnomeBytesDrop.errors.isEmpty())

            // text/plain; charset=utf-8; class=java.io.InputStream with file:// URI and quoted local path
            val plainStreamFlavor = DataFlavor("text/plain;charset=utf-8;class=java.io.InputStream")
            val plainUriDrop = extractDrop(
                transferableOf(plainStreamFlavor to ByteArrayInputStream(uriLine.toByteArray(Charsets.UTF_8))),
            )
            assertEquals(1, plainUriDrop.items.size)
            assertEquals("eroeffnungen-test.json", plainUriDrop.items.single().first)
            assertTrue(plainUriDrop.errors.isEmpty())

            val quotedPath = "'${jsonFile.absolutePath}'"
            val quotedDrop = extractDrop(transferableOf(DataFlavor.stringFlavor to quotedPath))
            assertEquals(1, quotedDrop.items.size)
            assertEquals("eroeffnungen-test.json", quotedDrop.items.single().first)
            assertTrue(quotedDrop.errors.isEmpty())

            // text/uri-list containing a bare local path (Folio / XWayland portal behavior)
            val bareUriListDrop = extractDrop(
                transferableOf(uriStringFlavor to jsonFile.absolutePath),
            )
            assertEquals(1, bareUriListDrop.items.size)
            assertEquals("eroeffnungen-test.json", bareUriListDrop.items.single().first)
            assertTrue(bareUriListDrop.errors.isEmpty())

            // application/vnd.portal.filetransfer containing a bare local path
            val portalFlavor = DataFlavor("application/vnd.portal.filetransfer;class=java.io.InputStream")
            val portalDrop = extractDrop(
                transferableOf(portalFlavor to ByteArrayInputStream(jsonFile.absolutePath.toByteArray(Charsets.UTF_8))),
            )
            assertEquals(1, portalDrop.items.size)
            assertEquals("eroeffnungen-test.json", portalDrop.items.single().first)
            assertTrue(portalDrop.errors.isEmpty())

            // stringFlavor with raw JSON
            val jsonDrop = extractDrop(transferableOf(DataFlavor.stringFlavor to rawJson))
            assertEquals(listOf("JSON" to rawJson), jsonDrop.items)
            assertTrue(jsonDrop.errors.isEmpty())

            // stringFlavor with non-JSON text
            val textDrop = extractDrop(transferableOf(DataFlavor.stringFlavor to "hallo welt"))
            assertTrue(textDrop.items.isEmpty())
            assertEquals(listOf("Keine JSON-Datei erkannt."), textDrop.errors)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun extractDropResolvesNfcAndNfdUnicodeFilenames() {
        val dir = Files.createTempDirectory("fh-unicode-drop").toFile()
        try {
            val rawJson = """{"format":"eroeffnungs-puzzle","variants":[]}"""
            val nfcName = "eroeffnungen-sizilianisch-taimanov-top-10-f\u00FCr-schwarz.json"
            val nfdName = Normalizer.normalize(nfcName, Normalizer.Form.NFD)
            val uriStringFlavor = DataFlavor("text/uri-list;class=java.lang.String")

            // File stored as NFD on disk, dropped as NFC (bare path and file:// URI)
            val nfdFile = File(dir, nfdName).apply { writeText(rawJson) }
            val nfcPath = File(dir, nfcName).absolutePath
            val bareDropNfc = extractDrop(transferableOf(uriStringFlavor to nfcPath))
            assertEquals(1, bareDropNfc.items.size)
            assertEquals(rawJson, bareDropNfc.items.single().second)
            assertTrue(bareDropNfc.errors.isEmpty())

            val uriDropNfc = extractDrop(transferableOf(uriStringFlavor to File(dir, nfcName).toURI().toString()))
            assertEquals(1, uriDropNfc.items.size)
            assertEquals(rawJson, uriDropNfc.items.single().second)
            assertTrue(uriDropNfc.errors.isEmpty())
            nfdFile.delete()

            // File stored as NFC on disk, dropped as NFD
            File(dir, nfcName).apply { writeText(rawJson) }
            val nfdPath = File(dir, nfdName).absolutePath
            val bareDropNfd = extractDrop(transferableOf(uriStringFlavor to nfdPath))
            assertEquals(1, bareDropNfd.items.size)
            assertEquals(rawJson, bareDropNfd.items.single().second)
            assertTrue(bareDropNfd.errors.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }
}
