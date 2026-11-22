package chat.tox.ktox

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Write a backup. This is a zip file with one directory per profile. */
class BackupWriter {
    private val bytes = ByteArrayOutputStream()
    private val zip = ZipOutputStream(bytes)

    /** Add the file [name] of [profile]. */
    fun add(
        profile: ProfileId,
        name: String,
        content: InputStream,
    ) {
        zip.putNextEntry(ZipEntry("${profile.name}/$name"))
        content.use { it.copyTo(zip) }
        zip.closeEntry()
    }

    fun finish(): ByteArray {
        zip.close()
        return bytes.toByteArray()
    }
}

/** The profiles from a backup or a `.tox` file. */
class Backup private constructor(
    private val zip: ByteArray,
) {
    /** The Tox save of each profile. */
    internal val saves: Map<ProfileId, ByteArray> =
        buildMap {
            forEach { profile, name, content -> if (name == ProfileFiles.SAVE) put(profile, content.readBytes()) }
        }

    /** Pass each file of [profile] to [use]. */
    internal fun read(
        profile: ProfileId,
        use: (name: String, content: InputStream) -> Unit,
    ) = forEach { owner, name, content -> if (owner == profile) use(name, content) }

    private fun forEach(use: (ProfileId, name: String, content: InputStream) -> Unit) =
        ZipInputStream(zip.inputStream()).use { input ->
            for (entry in generateSequence(input::getNextEntry)) {
                val name = entry.name.substringAfter('/')
                // Skip unknown files. A name with `..` could lead out of the directory.
                if (name in FILES || AVATARS.matches(name)) use(ProfileId(entry.name.substringBefore('/')), name, input)
            }
        }

    companion object {
        /** The files of a profile in a backup. We don't add the files from chats, as they can be very large. */
        private val FILES = setOf(ProfileFiles.SAVE, Link.FILE, ProfileFiles.CHATS, ProfileFiles.AVATAR)
        private val AVATARS = Regex("${ProfileFiles.AVATARS}/[0-9A-F]{${2 * PUBLIC_KEY_SIZE}}\\.png")

        /** Read a backup or a Tox save. Return `null` if [bytes] has no profiles. */
        fun of(bytes: ByteArray): Backup? {
            val zip =
                if (isSave(bytes)) {
                    BackupWriter().apply { add(ProfileId("1"), ProfileFiles.SAVE, bytes.inputStream()) }.finish()
                } else {
                    bytes
                }
            return Backup(zip).takeIf { it.saves.isNotEmpty() }
        }
    }
}
