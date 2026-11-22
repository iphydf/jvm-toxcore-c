package chat.tox.ktox

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File

/** A phone with our data in [root]. The data is sealed with a key from [root] that only this phone can read. */
internal class TestPhone(
    val root: File,
    override val deviceName: String,
) : Platform by TestPlatform(deviceName) {
    private val keyFile = File(root, "storage.key")

    /** True to make the keystore fail. */
    @Volatile
    var broken = false

    @Synchronized
    private fun key(): String {
        if (broken) throw StorageLocked()
        if (!keyFile.exists()) keyFile.writeText("$deviceName ${randomHex(KEY_SIZE)}")
        return keyFile.readText().takeIf { it.startsWith("$deviceName ") } ?: throw StorageLocked()
    }

    override fun forgetKey() {
        keyFile.delete()
    }

    override fun seal(save: ByteArray): ByteArray = key().encodeToByteArray() + save

    override fun unseal(kept: ByteArray): ByteArray {
        val key = key().encodeToByteArray()
        if (!kept.copyOf(key.size).contentEquals(key)) throw StorageLocked()
        return kept.copyOfRange(key.size, kept.size)
    }

    /** We don't encrypt databases in tests. We write the key to a file next to the database instead. */
    override fun openDatabase(path: String): SQLiteConnection {
        val needed = File("$path.key")
        if (!File(path).exists() || !needed.exists()) needed.writeText(key())
        if (needed.readText() != key()) throw StorageLocked()
        return BundledSQLiteDriver().open(path)
    }

    private companion object {
        const val KEY_SIZE = 8
    }
}
