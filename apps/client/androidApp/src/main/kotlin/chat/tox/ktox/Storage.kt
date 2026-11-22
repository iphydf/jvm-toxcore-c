package chat.tox.ktox

import android.content.Context
import android.database.SQLException
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteException
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.driver.SupportSQLiteDriver
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteNotADatabaseException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted storage for profiles. We encrypt `chats.db` with SQLCipher and the Tox save with AES-GCM, both with the
 * same random key. That key is stored in the files directory, encrypted with a key that never leaves the Android
 * keystore.
 */
internal class Storage(
    private val context: Context,
) {
    private var loaded: ByteArray? = null

    /** Get the storage key, created on first use. Throws [StorageLocked] if the keystore failed. */
    @Synchronized
    private fun key(): ByteArray =
        loaded ?: try {
            loadKey().also { loaded = it }
        } catch (_: GeneralSecurityException) {
            throw StorageLocked()
        } catch (_: ProviderException) {
            // Android's keystore throws this for hardware failures.
            throw StorageLocked()
        } catch (_: IOException) {
            throw StorageLocked()
        }

    @Synchronized
    fun forgetKey() {
        loaded = null
        File(context.filesDir, KEY_FILE).delete()
    }

    fun openDatabase(path: String): SQLiteConnection {
        val key = key()
        System.loadLibrary("sqlcipher")
        val file = File(path)
        val encrypted =
            !isPlain(file) ||
                try {
                    encrypt(file, key)
                    true
                } catch (e: SQLException) {
                    stayedPlain(path, e)
                } catch (e: IOException) {
                    stayedPlain(path, e)
                }
        val password = if (encrypted) rawKey(key) else ""
        val database =
            try {
                SQLiteDatabase.openDatabase(
                    path,
                    password,
                    null,
                    SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY,
                    null,
                    null,
                )
            } catch (e: SQLiteException) {
                // Only these mean that we can't read the data. A full disk doesn't, for example.
                if (e is SQLiteDatabaseCorruptException || e is SQLiteNotADatabaseException) throw StorageLocked()
                throw e
            }
        return SupportSQLiteDriver(Opened(database, path)).open(path)
    }

    fun seal(save: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key(), "AES"))
        return SEALED + cipher.iv + cipher.doFinal(save)
    }

    fun unseal(kept: ByteArray): ByteArray {
        if (isSave(kept)) return kept
        if (kept.size < SEALED.size + IV_BYTES || !kept.copyOf(SEALED.size).contentEquals(SEALED)) throw StorageLocked()
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key(), "AES"),
            GCMParameterSpec(TAG_BITS, kept, SEALED.size, IV_BYTES),
        )
        return try {
            cipher.doFinal(kept, SEALED.size + IV_BYTES, kept.size - SEALED.size - IV_BYTES)
        } catch (_: GeneralSecurityException) {
            throw StorageLocked()
        }
    }

    private fun stayedPlain(
        path: String,
        e: Exception,
    ): Boolean {
        Log.e(TAG, "Failed to encrypt $path; leaving unencrypted until next restart", e)
        return false
    }

    /** Return true if [file] is an unencrypted SQLite database. Older kTox versions wrote these. */
    private fun isPlain(file: File): Boolean {
        if (!file.exists() || file.length() < PLAIN_HEADER.size) return false
        val header = ByteArray(PLAIN_HEADER.size)
        val n =
            file.inputStream().use { input ->
                var total = 0
                while (total < header.size) {
                    val read = input.read(header, total, header.size - total)
                    if (read < 0) break
                    total += read
                }
                total
            }
        return n == PLAIN_HEADER.size && header.contentEquals(PLAIN_HEADER)
    }

    /** Encrypt a plain database into a new file, then replace the old file with it. */
    private fun encrypt(
        file: File,
        key: ByteArray,
    ) {
        val encrypted = File("${file.path}.encrypting").apply { delete() }
        // `ATTACH` will inherit these open flags to create the encrypted file.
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
        // Delete plain database journal files to avoid corrupting the encrypted
        // database.
        for (suffix in listOf("-wal", "-shm", "-journal")) File("${file.path}$suffix").delete()
        if (!encrypted.renameTo(file)) throw IOException("couldn't replace $file")
    }

    private fun loadKey(): ByteArray {
        val wrapping = KeyStore.getInstance(KEYSTORE).apply { load(null) }.getKey(ALIAS, null)
        val file = File(context.filesDir, KEY_FILE)
        if (file.exists()) {
            // We don't make a new wrapping key here. This would overwrite the old one, and the keystore may only have
            // failed for a moment.
            if (wrapping == null) throw StorageLocked()
            val kept = file.readBytes()
            val cipher = Cipher.getInstance(AES_GCM)
            cipher.init(Cipher.DECRYPT_MODE, wrapping, GCMParameterSpec(TAG_BITS, kept, 0, IV_BYTES))
            return cipher.doFinal(kept, IV_BYTES, kept.size - IV_BYTES)
        }
        val key = ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes)
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.ENCRYPT_MODE, wrapping ?: newWrappingKey())
        // Write the key whole or not at all. With a half-written key, we can't decrypt the data.
        val partial = File(context.filesDir, "$KEY_FILE.new")
        FileOutputStream(partial).use {
            it.write(cipher.iv)
            it.write(cipher.doFinal(key))
            it.fd.sync()
        }
        if (!partial.renameTo(file)) throw IOException("couldn't keep $file")
        return key
    }

    private fun newWrappingKey(): SecretKey =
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

    /** Wraps an already open SQLCipher database. The androidx driver only opens databases through a helper. */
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

        /** The key in SQLCipher's raw key format. We skip key derivation, as the key is already random. */
        fun rawKey(key: ByteArray) = "x'${key.joinToString("") { "%02X".format(it) }}'"
    }
}
