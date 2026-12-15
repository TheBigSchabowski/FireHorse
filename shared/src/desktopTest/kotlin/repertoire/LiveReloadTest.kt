package repertoire

import repertoire.core.DirectoryStore
import repertoire.core.Library
import repertoire.core.Store
import repertoire.core.Variant
import repertoire.ui.AppViewModel
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LiveReloadTest {
    @Test
    fun externalLibraryWriteReloadsWithoutClobberingOpenEditor() {
        val dir = Files.createTempDirectory("fh-live-reload").toFile()
        try {
            val storeA = Store(DirectoryStore(dir))
            val storeB = Store(DirectoryStore(dir))
            val initial = Variant("v1", "Sizilianisch", "Najdorf", listOf("e2e4", "c7c5"), playWhite = false)
            storeA.saveLibrary(Library(variants = listOf(initial)))

            val vm = AppViewModel(storeA)
            assertEquals(1, vm.library.variants.size)
            assertFalse(vm.reloadExternalChanges())

            // Open the editor to ensure live reload preserves in-progress UI editing.
            vm.newVariant()
            assertNotNull(vm.editor)

            // Ensure filesystem mtime advances even on coarse-grained timestamps.
            val added = Variant("v2", "Elephant Gambit", "Variante 1", listOf("e2e4", "e7e5", "g1f3", "d7d5"), playWhite = false)
            Thread.sleep(20)
            storeB.saveLibrary(Library(variants = listOf(initial, added)))
            val libFile = dir.resolve("library.json")
            libFile.setLastModified(System.currentTimeMillis() + 2000)

            assertTrue(vm.reloadExternalChanges())
            assertEquals(2, vm.library.variants.size)
            assertNotNull(vm.editor)
            assertTrue(vm.flash?.contains("2 Varianten") == true)
            assertFalse(vm.reloadExternalChanges())
        } finally {
            dir.deleteRecursively()
        }
    }
}
