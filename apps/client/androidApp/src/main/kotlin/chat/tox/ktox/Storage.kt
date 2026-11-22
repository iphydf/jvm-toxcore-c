package chat.tox.ktox

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.driver.SupportSQLiteDriver
import net.zetetic.database.sqlcipher.SQLiteDatabase
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Profiles' data encrypted on the phone: chats.db with SQLCipher and the Tox save with AES-GCM, both with one
 * random key. The key is kept in the files directory, encrypted with a key that never leaves the Android
 * keystore.
 */
internal class Storage(
    private val context: Context,
) {
    /** The key, made the first time; null if the keystore failed. */
    private val key: ByteArray? by lazy { runCatching { loadKey() }.getOrNull() }

    fun openDatabase(path: String): SQLiteConnection {
        val key = key ?: throw StorageLocked()
        System.loadLibrary("sqlcipher")
        val file = File(path)
        val encrypted =
            !isPlain(file) ||
                runCatching { encrypt(file, key) }
                    .onFailure { Log.e(TAG, "couldn't encrypt $path: it stays plain until the next start", it) }
                    .isSuccess
        val password = if (encrypted) rawKey(key) else ""
        val database =
            SQLiteDatabase.openDatabase(
                path,
                password,
                null,
                SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY,
                null,
                null,
            )
        return SupportSQLiteDriver(Opened(database, path)).open(path)
    }

    fun seal(save: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key ?: throw StorageLocked(), "AES"))
        return SEALED + cipher.iv + cipher.doFinal(save)
    }

    fun unseal(kept: ByteArray): ByteArray {
        if (isSave(kept)) return kept
        if (kept.size < SEALED.size + IV_BYTES || !kept.copyOf(SEALED.size).contentEquals(SEALED)) throw StorageLocked()
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key ?: throw StorageLocked(), "AES"),
            GCMParameterSpec(TAG_BITS, kept, SEALED.size, IV_BYTES),
        )
        return runCatching { cipher.doFinal(kept, SEALED.size + IV_BYTES, kept.size - SEALED.size - IV_BYTES) }
            .getOrElse { throw StorageLocked() }
    }

    /** Whether [file] is a database as SQLite writes it, which older kTox did. */
    private fun isPlain(file: File): Boolean =
        file.exists() && file.length() >= PLAIN_HEADER.size &&
            file.inputStream().use { it.readNBytes(PLAIN_HEADER.size) }.contentEquals(PLAIN_HEADER)

    /** Encrypts a plain database into a new file and puts that in its place. */
    private fun encrypt(
        file: File,
        key: ByteArray,
    ) {
        val encrypted = File("${file.path}.encrypting").apply { delete() }
        // ATTACH opens with these flags too, and it makes the new file.
        val plain =
            SQLiteDatabase.openDatabase(
                file.path,
                "",
                null,
                SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY,
                null,
                null,
            )
        plain.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
        val version =
            plain.query("PRAGMA user_version").use {
                it.moveToFirst()
                it.getInt(0)
            }
        plain.execSQL("ATTACH DATABASE ? AS encrypted KEY ?", arrayOf(encrypted.path, rawKey(key)))
        plain.query("SELECT sqlcipher_export('encrypted')").use { it.moveToFirst() }
        plain.execSQL("PRAGMA encrypted.user_version = $version")
        plain.execSQL("DETACH DATABASE encrypted")
        plain.close()
        // Old journal files from the plain database would corrupt the new one.
        for (suffix in listOf("-wal", "-shm", "-journal")) File("${file.path}$suffix").delete()
        check(encrypted.renameTo(file)) { "couldn't replace $file" }
    }

    private fun loadKey(): ByteArray {
        val wrapping = wrappingKey()
        val file = File(context.filesDir, KEY_FILE)
        if (file.exists()) {
            val kept = file.readBytes()
            val cipher = Cipher.getInstance(AES_GCM)
            cipher.init(Cipher.DECRYPT_MODE, wrapping, GCMParameterSpec(TAG_BITS, kept, 0, IV_BYTES))
            return cipher.doFinal(kept, IV_BYTES, kept.size - IV_BYTES)
        }
        val key = ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes)
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.ENCRYPT_MODE, wrapping)
        // Written whole or not at all: a key half written loses the data.
        val partial = File(context.filesDir, "$KEY_FILE.new")
        FileOutputStream(partial).use {
            it.write(cipher.iv)
            it.write(cipher.doFinal(key))
            it.fd.sync()
        }
        check(partial.renameTo(file)) { "couldn't keep $file" }
        return key
    }

    private fun wrappingKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        if (!keyStore.containsAlias(ALIAS)) {
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
                init(
                    KeyGenParameterSpec
                        .Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(KEY_BYTES * Byte.SIZE_BITS)
                        .build(),
                )
                generateKey()
            }
        }
        return keyStore.getKey(ALIAS, null) as SecretKey
    }

    /** A database SQLCipher opened already, for the androidx driver, which opens it through a helper. */
    private class Opened(
        private val database: SupportSQLiteDatabase,
        override val databaseName: String,
    ) : SupportSQLiteOpenHelper {
        override val writableDatabase get() = database
        override val readableDatabase get() = database

        override fun setWriteAheadLoggingEnabled(enabled: Boolean) {}

        override fun close() = database.close()
    }

    private companion object {
        const val TAG = "kTox"
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "ktox_storage_key"
        const val KEY_FILE = "storage.key"
        const val KEY_BYTES = 32
        const val IV_BYTES = 12
        const val TAG_BITS = 128
        const val AES_GCM = "AES/GCM/NoPadding"

        /** The first bytes of a sealed save. */
        val SEALED = "kTox".encodeToByteArray()

        /** The first bytes of a plain SQLite database. */
        val PLAIN_HEADER = "SQLite format 3\u0000".encodeToByteArray()

        /** The key as SQLCipher takes a raw key: it's random already, so no key derivation. */
        fun rawKey(key: ByteArray) = "x'${key.joinToString("") { "%02X".format(it) }}'"
    }
}
