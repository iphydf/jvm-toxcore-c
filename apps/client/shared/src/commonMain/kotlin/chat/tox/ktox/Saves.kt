package chat.tox.ktox

import chat.tox.sync.Bytes
import im.tox.tox4j.core.options.SavedataOptions
import im.tox.tox4j.core.options.ToxOptions
import im.tox.tox4j.crypto.exceptions.ToxDecryptionException
import im.tox.tox4j.crypto.exceptions.ToxKeyDerivationException
import im.tox.tox4j.impl.jni.ToxCoreImpl
import im.tox.tox4j.impl.jni.ToxCryptoImpl
import java.io.IOException

/** The start of every Tox save: 4 zero bytes and toxcore's magic number. */
private val SAVE_START = byteArrayOf(0, 0, 0, 0, 0x1f, 0x1b, 0xed.toByte(), 0x15)

/** Return true if [bytes] look like a Tox save. */
fun isSave(bytes: ByteArray): Boolean = bytes.size >= SAVE_START.size && bytes.copyOf(SAVE_START.size).contentEquals(SAVE_START)

/** Make a `.tox` file or a backup from [content], encrypted with [password] unless it's empty. */
fun exportFile(
    content: ByteArray,
    password: String,
): ByteArray =
    if (password.isEmpty()) content else ToxCryptoImpl.encrypt(ToxCryptoImpl.passKeyDerive(password.encodeToByteArray()), content)

/** The result of opening a `.tox` file or a backup. */
sealed interface Imported {
    class Profiles(
        val backup: Backup,
    ) : Imported

    /** The file is encrypted and needs a password. */
    data object Locked : Imported

    data object WrongPassword : Imported

    data object NoProfiles : Imported
}

/** Open a `.tox` [file] or a backup, with [password] if it's encrypted. */
fun importFile(
    file: ByteArray,
    password: String,
): Imported {
    if (!ToxCryptoImpl.isDataEncrypted(file)) return profilesIn(file)
    if (password.isEmpty()) return Imported.Locked
    val content =
        try {
            val key = ToxCryptoImpl.passKeyDeriveWithSalt(password.encodeToByteArray(), ToxCryptoImpl.getSalt(file))
            ToxCryptoImpl.decrypt(key, file)
        } catch (_: ToxDecryptionException) {
            return Imported.WrongPassword
        } catch (_: ToxKeyDerivationException) {
            return Imported.WrongPassword
        }
    return profilesIn(content)
}

private fun profilesIn(content: ByteArray): Imported =
    try {
        Backup.of(content)?.let(Imported::Profiles) ?: Imported.NoProfiles
    } catch (_: IOException) {
        // A damaged zip file.
        Imported.NoProfiles
    }

/** Get the public key in a Tox [save]. We load the save for this, but never go online. */
internal fun publicKeyOf(save: ByteArray): Bytes =
    ToxCoreImpl(ToxOptions(udpEnabled = false, localDiscoveryEnabled = false, savedata = SavedataOptions.ToxSave(save)))
        .use { Bytes.of(it.publicKey.toByteArray()) }
