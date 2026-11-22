package chat.tox.ktox

import im.tox.tox4j.core.options.ToxOptions
import im.tox.tox4j.impl.jni.ToxCoreImpl
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs

class SaveTest {
    private val save = ToxCoreImpl(ToxOptions(udpEnabled = false, localDiscoveryEnabled = false)).use { it.savedata }

    private fun saveIn(imported: Imported) =
        assertIs<Imported.Profiles>(imported)
            .backup.saves.values
            .single()

    @Test
    fun plainFile_isTheSave() {
        assertContentEquals(save, saveIn(importFile(exportFile(save, ""), "")))
    }

    @Test
    fun encryptedFile_opensWithItsPasswordOnly() {
        val file = exportFile(save, "hunter2")
        assertEquals(Imported.Locked, importFile(file, ""))
        assertEquals(Imported.WrongPassword, importFile(file, "hunter3"))
        assertContentEquals(save, saveIn(importFile(file, "hunter2")))
    }

    @Test
    fun otherFiles_haveNoProfiles() {
        assertEquals(Imported.NoProfiles, importFile("a photo".encodeToByteArray(), ""))
    }
}
