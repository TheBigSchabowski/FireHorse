package repertoire

import repertoire.core.DirectoryStore
import repertoire.core.Exchange
import repertoire.core.FilePicker
import repertoire.core.Store
import repertoire.ui.AppViewModel
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImportDropTest {
    private val taimanovJson = """
        {
          "format": "eroeffnungs-puzzle",
          "version": 1,
          "exportedAt": "2026-12-17",
          "variants": [
            {
              "id": "207a8dcd",
              "opening": "Sizilianisch Taimanov",
              "name": "Variante 1",
              "playWhite": false,
              "moves": "1. e4 c5 2. Nf3 e6 3. d4 cxd4 4. Nxd4 Nc6 5. Nc3 Qc7",
              "theory": "ECO: B85",
              "drawings": [],
              "archived": false
            },
            {
              "id": "13f9dcc1",
              "opening": "Sizilianisch Taimanov",
              "name": "Variante 2",
              "playWhite": false,
              "moves": "1. e4 c5 2. Nf3 e6 3. d4 cxd4 4. Nxd4 Nc6 5. Nxc6 bxc6",
              "theory": "ECO: B44",
              "drawings": [],
              "archived": false
            }
          ]
        }
    """.trimIndent()

    private val frenchJson = """
        {
          "format": "eroeffnungs-puzzle",
          "version": 1,
          "variants": [
            {
              "id": "fr1",
              "opening": "Französisch",
              "name": "Vorstoß",
              "playWhite": true,
              "moves": "1. e4 e6 2. d4 d5 3. e5"
            }
          ]
        }
    """.trimIndent()

    private fun makeVm(picker: FilePicker? = null): Pair<AppViewModel, java.io.File> {
        val dir = Files.createTempDirectory("fh-import-drop").toFile()
        return AppViewModel(Store(DirectoryStore(dir)), picker) to dir
    }

    private fun pickerReturning(content: String?): FilePicker = object : FilePicker {
        override fun save(suggestedName: String, text: String, onDone: (String?) -> Unit) = onDone(null)
        override fun open(onDone: (String?) -> Unit) = onDone(content)
    }

    @Test
    fun inspectHandlesBomAndTaimanovFormat() {
        val summary = Exchange.inspect("\uFEFF$taimanovJson")
        assertEquals(2, summary.variants)
        assertEquals(listOf("Sizilianisch Taimanov"), summary.openings)
        assertEquals(2, Exchange.variantsIn("\uFEFF$taimanovJson"))
    }

    @Test
    fun importDroppedSingleReDropMultipleAndInvalid() {
        val (vm, dir) = makeVm()
        try {
            // Single valid drop
            assertTrue(vm.importDropped(listOf("taimanov.json" to taimanovJson)))
            assertEquals(2, vm.library.variants.size)
            assertEquals("Importiert: 2 neu, 0 aktualisiert (taimanov.json)", vm.message)
            assertEquals("Importiert: 2 neu, 0 aktualisiert (taimanov.json)", vm.flash)

            // Re-drop same file: idempotent update, no duplicates
            assertTrue(vm.importDropped(listOf("taimanov.json" to taimanovJson)))
            assertEquals(2, vm.library.variants.size)
            assertEquals("Importiert: 0 neu, 2 aktualisiert (taimanov.json)", vm.message)
            assertEquals("Importiert: 0 neu, 2 aktualisiert (taimanov.json)", vm.flash)

            // Multiple files drop (one valid, one invalid)
            assertTrue(vm.importDropped(listOf("french.json" to frenchJson, "bad.json" to "{not json")))
            assertEquals(3, vm.library.variants.size)
            assertTrue(vm.message?.contains("1 neu, 0 aktualisiert (2 Dateien)") == true)
            assertTrue(vm.message?.contains("bad.json:") == true)
            assertEquals("Importiert: 1 neu, 0 aktualisiert (2 Dateien), 1 Fehler", vm.flash)

            // Only invalid JSON & preErrors leaves existing library untouched
            assertFalse(vm.importDropped(listOf("broken.json" to """{"format":"other"}"""), preErrors = listOf("dir: Ordner")))
            assertEquals(3, vm.library.variants.size)
            assertTrue(vm.message?.startsWith("Import fehlgeschlagen:") == true)
            assertTrue(vm.flash?.startsWith("Import fehlgeschlagen:") == true)
            assertTrue(vm.message?.contains("dir: Ordner") == true)
            assertTrue(vm.message?.contains("broken.json:") == true)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun importFromButtonImportsDirectlyWhenEmptyAndPromptsWhenNonEmpty() {
        val (vmEmpty, dirEmpty) = makeVm(pickerReturning(taimanovJson))
        try {
            vmEmpty.import()
            assertNull(vmEmpty.importing)
            assertEquals(2, vmEmpty.library.variants.size)
            assertEquals("Importiert: 2 neu, 0 aktualisiert", vmEmpty.message)
            assertEquals("Importiert: 2 neu, 0 aktualisiert", vmEmpty.flash)
        } finally {
            dirEmpty.deleteRecursively()
        }

        val (vmNonEmpty, dirNonEmpty) = makeVm(pickerReturning(frenchJson))
        try {
            vmNonEmpty.importDropped(listOf("taimanov.json" to taimanovJson))
            assertEquals(2, vmNonEmpty.library.variants.size)

            vmNonEmpty.import()
            val pending = vmNonEmpty.importing
            assertNotNull(pending)
            assertEquals(1, pending.variants)
            assertEquals(listOf("Französisch"), pending.openings)

            vmNonEmpty.finishImport(replace = false)
            assertNull(vmNonEmpty.importing)
            assertEquals(3, vmNonEmpty.library.variants.size)
            assertEquals("Importiert: 1 neu, 0 aktualisiert", vmNonEmpty.message)
            assertEquals("Importiert: 1 neu, 0 aktualisiert", vmNonEmpty.flash)
        } finally {
            dirNonEmpty.deleteRecursively()
        }

        val (vmBad, dirBad) = makeVm(pickerReturning("not json"))
        try {
            vmBad.import()
            assertNull(vmBad.importing)
            assertTrue(vmBad.message?.startsWith("Import fehlgeschlagen:") == true)
            assertTrue(vmBad.flash?.startsWith("Import fehlgeschlagen:") == true)
        } finally {
            dirBad.deleteRecursively()
        }
    }

    @Test
    fun importDroppedTop10TaimanovAddsAllTenAlongsideExisting() {
        val top10Json = """
            {
              "format": "eroeffnungs-puzzle",
              "version": 1,
              "exportedAt": "2026-12-23",
              "variants": [
                {"id": "e9afef5a", "opening": "Sizilianisch Taimanov – Top 10 für Schwarz", "name": "01 5. Nc3 – 6. Be3 und 7. Be2", "playWhite": false, "moves": "1. e4 c5 2. Nf3 e6 3. d4 cxd4 4. Nxd4 Nc6 5. Nc3 Qc7 6. Be3 a6 7. Be2 b5 8. a3 Bb7 9. O-O Nf6 10. f4 Bc5 11. e5 Qb6 12. exf6 Nxd4 13. Kh1 gxf6 14. Bxd4 Bxd4 15. Bf3 Bxc3"},
                {"id": "a65daaf2", "opening": "Sizilianisch Taimanov – Top 10 für Schwarz", "name": "02 5. Nxc6 – 6. Nc3", "playWhite": false, "moves": "1. e4 c5 2. Nf3 e6 3. d4 cxd4 4. Nxd4 Nc6 5. Nxc6 bxc6 6. Nc3 d5 7. exd5 cxd5 8. Bb5+ Bd7 9. Bxd7+ Qxd7 10. O-O Nf6 11. Bg5 Be7 12. Re1 O-O 13. Qf3 Rac8 14. Rad1 Qb7 15. b3 Rc6"},
                {"id": "add5450a", "opening": "Sizilianisch Taimanov – Top 10 für Schwarz", "name": "03 5. Be3", "playWhite": false, "moves": "1. e4 c5 2. Nf3 e6 3. d4 cxd4 4. Nxd4 Nc6 5. Be3 Nf6 6. Nc3 Bb4 7. f3 d5 8. Nxc6 bxc6 9. e5 Nd7 10. f4 O-O 11. a3 Bxc3+ 12. bxc3 f6 13. exf6 Qxf6 14. Qd2 e5 15. fxe5 Nxe5"},
                {"id": "29e0796f", "opening": "Sizilianisch Taimanov – Top 10 für Schwarz", "name": "04 5. c4 – Maroczy-Aufbau", "playWhite": false, "moves": "1. e4 c5 2. Nf3 e6 3. d4 cxd4 4. Nxd4 Nc6 5. c4 Qb6 6. Nxc6 dxc6 7. Nc3 Bc5 8. Qc2 Nf6 9. e5 Ng4 10. Ne4 O-O 11. Nxc5 Qxc5 12. Bf4 Rd8 13. Bd3 Qxf2+ 14. Qxf2 Nxf2 15. Kxf2 Rxd3"},
                {"id": "056bc436", "opening": "Sizilianisch Taimanov – Top 10 für Schwarz", "name": "05 5. Nc3 – 6. Ndb5", "playWhite": false, "moves": "1. e4 c5 2. Nf3 e6 3. d4 cxd4 4. Nxd4 Nc6 5. Nc3 Qc7 6. Ndb5 Qb8 7. g3 a6 8. Nd4 Nf6 9. Bg2 Be7 10. O-O O-O 11. Be3 b5 12. f4 Nxd4 13. Bxd4 d6 14. e5 dxe5 15. fxe5 Nd7"},
                {"id": "4e36b32d", "opening": "Sizilianisch Taimanov – Top 10 für Schwarz", "name": "06 5. Nc3 – 6. Be2", "playWhite": false, "moves": "1. e4 c5 2. Nf3 e6 3. d4 cxd4 4. Nxd4 Nc6 5. Nc3 Qc7 6. Be2 Nf6 7. O-O a6 8. Be3 Be7 9. f4 d6 10. Bf3 Bd7 11. Qd2 Nxd4 12. Bxd4 e5 13. Be3 b5 14. a4 O-O 15. axb5 axb5"},
                {"id": "ef8c4afa", "opening": "Sizilianisch Taimanov – Top 10 für Schwarz", "name": "07 5. Nxc6 – 6. Bd3", "playWhite": false, "moves": "1. e4 c5 2. Nf3 e6 3. d4 cxd4 4. Nxd4 Nc6 5. Nxc6 bxc6 6. Bd3 d5 7. exd5 cxd5 8. O-O Nf6 9. Bg5 Be7 10. Nc3 O-O 11. Re1 h6 12. Bh4 Qb6 13. Rb1 Ba6 14. Bg3 Rfc8 15. h3 Rc6"},
                {"id": "c7967d40", "opening": "Sizilianisch Taimanov – Top 10 für Schwarz", "name": "08 5. Nc3 – Englischer Angriff 7. Qd2", "playWhite": false, "moves": "1. e4 c5 2. Nf3 e6 3. d4 cxd4 4. Nxd4 Nc6 5. Nc3 Qc7 6. Be3 a6 7. Qd2 Nf6 8. f3 b5 9. O-O-O Be7 10. g4 Nxd4 11. Bxd4 Bb7 12. g5 Nh5 13. Kb1 O-O 14. Ne2 f5 15. gxf6 Bxf6"},
                {"id": "43e39253", "opening": "Sizilianisch Taimanov – Top 10 für Schwarz", "name": "09 5. Nb5 – 6. Bf4", "playWhite": false, "moves": "1. e4 c5 2. Nf3 e6 3. d4 cxd4 4. Nxd4 Nc6 5. Nb5 d6 6. Bf4 e5 7. Be3 Nf6 8. N1c3 a6 9. Na3 Rb8 10. Nd5 Nxd5 11. exd5 Ne7 12. c4 Nf5 13. Bd2 Be7 14. Bd3 O-O 15. O-O Nh4"},
                {"id": "b9e136fc", "opening": "Sizilianisch Taimanov – Top 10 für Schwarz", "name": "10 5. Nc3 – 6. g3", "playWhite": false, "moves": "1. e4 c5 2. Nf3 e6 3. d4 cxd4 4. Nxd4 Nc6 5. Nc3 Qc7 6. g3 a6 7. Bg2 Nf6 8. O-O Nxd4 9. Qxd4 Bc5 10. Qd3 Ng4 11. h3 Ne5 12. Qe2 b5 13. Kh2 Bb7 14. f4 Nc6 15. Be3 Bxe3"}
              ]
            }
        """.trimIndent()
        val fileName = "eroeffnungen-sizilianisch-taimanov-top-10-f\u00FCr-schwarz.json"
        val (vm, dir) = makeVm()
        try {
            assertTrue(vm.importDropped(listOf("taimanov.json" to taimanovJson)))
            assertEquals(2, vm.library.variants.size)

            assertTrue(vm.importDropped(listOf(fileName to top10Json)))
            assertEquals(12, vm.library.variants.size)
            assertEquals("Importiert: 10 neu, 0 aktualisiert ($fileName)", vm.message)
            assertEquals("Importiert: 10 neu, 0 aktualisiert ($fileName)", vm.flash)
        } finally {
            dir.deleteRecursively()
        }
    }
}
