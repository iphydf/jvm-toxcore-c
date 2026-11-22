package chat.tox.ktox

import im.tox.tox4j.core.options.ToxOptions
import im.tox.tox4j.impl.jni.ToxCoreImpl
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs

class SaveTest {
    private val save = ToxCoreImpl(ToxOptions(udpEnabled = false, localDiscoveryEnabled = false)).use { it.savedata }

    @Test
    fun plainFile_isTheSave() {
        assertContentEquals(save, assertIs<Imported.Save>(importSave(toxFile(save, ""), "")).save)
    }

    @Test
    fun encryptedFile_opensWithItsPasswordOnly() {
        val file = toxFile(save, "hunter2")
        assertEquals(Imported.Locked, importSave(file, ""))
        assertEquals(Imported.WrongPassword, importSave(file, "hunter3"))
        assertContentEquals(save, assertIs<Imported.Save>(importSave(file, "hunter2")).save)
    }

    @Test
    fun otherFiles_arentSaves() {
        assertEquals(Imported.NotASave, importSave("a photo".encodeToByteArray(), ""))
    }
}
