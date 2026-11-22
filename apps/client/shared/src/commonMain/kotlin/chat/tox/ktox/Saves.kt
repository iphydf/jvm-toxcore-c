package chat.tox.ktox

import im.tox.tox4j.crypto.exceptions.ToxDecryptionException
import im.tox.tox4j.crypto.exceptions.ToxKeyDerivationException
import im.tox.tox4j.impl.jni.ToxCryptoImpl

/** The start of every Tox save: 4 zero bytes and toxcore's magic number. */
private val SAVE_START = byteArrayOf(0, 0, 0, 0, 0x1f, 0x1b, 0xed.toByte(), 0x15)

/** Whether [bytes] look like a Tox save. */
fun isSave(bytes: ByteArray): Boolean = bytes.size >= SAVE_START.size && bytes.copyOf(SAVE_START.size).contentEquals(SAVE_START)

/** [save] as a .tox file. A non-empty [password] encrypts it in the format other Tox clients read. */
fun toxFile(
    save: ByteArray,
    password: String,
): ByteArray = if (password.isEmpty()) save else ToxCryptoImpl.encrypt(ToxCryptoImpl.passKeyDerive(password.encodeToByteArray()), save)

/** The result of opening a .tox file. */
sealed interface Imported {
    class Save(
        val save: ByteArray,
    ) : Imported

    /** The file is encrypted and needs a password. */
    data object Locked : Imported

    data object WrongPassword : Imported

    data object NotASave : Imported
}

/** Opens a .tox [file], with [password] if it's encrypted. */
fun importSave(
    file: ByteArray,
    password: String,
): Imported {
    if (isSave(file)) return Imported.Save(file)
    if (!ToxCryptoImpl.isDataEncrypted(file)) return Imported.NotASave
    if (password.isEmpty()) return Imported.Locked
    val save =
        try {
            val key = ToxCryptoImpl.passKeyDeriveWithSalt(password.encodeToByteArray(), ToxCryptoImpl.getSalt(file))
            ToxCryptoImpl.decrypt(key, file)
        } catch (_: ToxDecryptionException) {
            return Imported.WrongPassword
        } catch (_: ToxKeyDerivationException) {
            return Imported.WrongPassword
        }
    return if (isSave(save)) Imported.Save(save) else Imported.NotASave
}
