package chat.tox.ktox

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import im.tox.tox4j.core.options.ToxOptions
import im.tox.tox4j.impl.jni.ToxCoreImpl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Tests for moving profiles between phones. The clients stay offline. */
class BackupTest {
    private val roots = mutableListOf<File>()
    private val closing = mutableListOf<Profiles>()

    @AfterTest
    fun cleanUp() {
        closing.forEach(Profiles::close)
        // We write the timings in the background. Wait for that before deleting the files.
        runBlocking { closing.forEach { it.timings.summaries() } }
        roots.forEach { it.deleteRecursively() }
    }

    private fun test(body: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(TIMEOUT_MS, body) }

    private fun phone(name: String) = TestPhone(createTempDirectory("ktox-backup").toFile().also(roots::add), name)

    private fun TestPhone.profiles() = Profiles(root, this, emptyList()).also(closing::add).apply { start() }

    private suspend fun Client.loaded() = state.first { it.loaded || it.locked }

    private suspend fun Profiles.loaded() = apply { clients.value.forEach { it.loaded() } }

    /** Make an own and a linked profile. The own profile is a home with a name, a picture, a group and a chat. */
    private suspend fun Profiles.fill() {
        val (bob, home) = List(2) { ToxCoreImpl(ToxOptions(udpEnabled = false)).use { it.address.toByteArray().hex() } }
        val own = shown.value
        own.setName("Alice")
        own.setAvatar(byteArrayOf(1, 2, 3))
        assertNotNull(own.pairDevice())
        assertNull(own.createGroup("Club", private = true))
        assertNull(own.addFriend(bob, "Hi Bob"))
        val friend =
            own.state
                .first { it.friends.isNotEmpty() }
                .friends
                .single()
        own.sendFile(friend.key, PickedFile("cat.png") { byteArrayOf(4).inputStream() })
        own.state.first { it.friends.single().last != null }
        own.send(friend.key, "It's Alice")
        own.state.first {
            it.friends
                .single()
                .last
                ?.text == "It's Alice" && it.profile.name == "Alice"
        }
        assertNull(link("tox:$home?pair=${randomHex(16).lowercase()}"))
        loaded()
    }

    /** Get the public keys of the profiles on [phone]. */
    private fun Profiles.keys(phone: TestPhone) =
        clients.value.map { publicKeyOf(phone.unseal(File(phone.root, "profiles/${it.id.name}/profile.tox").readBytes())) }

    private fun open(
        file: ByteArray,
        password: String = PASSWORD,
    ) = assertIs<Imported.Profiles>(importFile(file, password)).backup

    @Test
    fun allProfiles_moveToAnotherPhone() =
        test {
            val old = phone("Old")
            val before = old.profiles().loaded().apply { fill() }
            val file = before.backUp(PASSWORD)
            assertEquals(Imported.WrongPassword, importFile(file, "typo"))

            val new = phone("New")
            val after = new.profiles().loaded()
            assertEquals(2, after.restore(open(file)))
            after.loaded()
            assertEquals(before.keys(old), after.keys(new).drop(1))
            val (_, own, linked) = after.clients.value
            assertEquals(own, after.shown.value)
            own.open(
                own.state.value.friends
                    .single()
                    .key,
            )
            val state = own.state.first { it.chat != null && it.devices.single().info != null }
            assertEquals("Alice", state.profile.name)
            assertEquals("Club", state.groups.single().name)
            assertContentEquals(
                byteArrayOf(1, 2, 3),
                state.profile.avatar
                    ?.file
                    ?.readBytes(),
            )
            val (cat, text) = state.chat!!.messages
            assertEquals("It's Alice", text.text)
            // The file stayed on the old phone.
            assertEquals("cat.png" to FileState.CANCELLED, cat.file?.let { it.name to it.state })
            // The name of the old phone didn't come along.
            val device = state.devices.single()
            assertEquals("New (kTox)" to "New", device.name to device.info?.host)
            assertEquals(
                before.clients.value[1]
                    .state.value.linked,
                linked.state.value.linked,
            )

            // The second time, we have both profiles already.
            assertEquals(0, after.restore(open(file)))
            assertEquals(3, after.clients.value.size)
        }

    @Test
    fun dataFromAnotherPhone_makesRoomForABackup() =
        test {
            val old = phone("Old")
            val before = old.profiles().loaded().apply { fill() }
            before.setTextSize(1.5f)
            val file = before.backUp(PASSWORD)
            before.close()
            closing.remove(before)
            val new = phone("New")
            old.root.copyRecursively(new.root, overwrite = true)

            val after = new.profiles().loaded()
            assertEquals(listOf(true, true), after.clients.value.map { it.state.value.locked })
            assertEquals(2, after.replaceLocked(open(file)))
            after.loaded()
            assertEquals(listOf(false, false), after.clients.value.map { it.state.value.locked })
            assertEquals(before.keys(old), after.keys(new))
            assertEquals(1.5f, after.textSize.value)
        }

    @Test
    fun dataFromAnotherPhone_makesRoomForANewProfile() =
        test {
            val old = phone("Old")
            old.profiles().loaded()
            closing.removeLast().close()
            val new = phone("New")
            old.root.copyRecursively(new.root, overwrite = true)

            val after = new.profiles().loaded()
            assertEquals(0, after.replaceLocked())
            after.loaded()
            val client = after.clients.value.single()
            assertFalse(client.state.value.locked)
            assertEquals(client, after.shown.value)
            assertNotEquals(publicKeyOf(old.unseal(File(old.root, "profiles/1/profile.tox").readBytes())), after.keys(new).single())
        }

    @Test
    fun dataWeCanReadAgain_isKept() =
        test {
            val phone = phone("Phone")
            val before =
                phone
                    .profiles()
                    .loaded()
                    .apply { add() }
                    .loaded()
            before.show(ProfileId("1"))
            val keys = before.keys(phone)
            before.close()
            closing.remove(before)

            phone.broken = true
            val after = phone.profiles().loaded()
            assertEquals(listOf(true, true), after.clients.value.map { it.state.value.locked })
            phone.broken = false
            val replacing = launch { after.replaceLocked() }
            // The page that started this goes away as soon as the first profile opens.
            after.shown.first { !it.state.value.locked }
            replacing.cancelAndJoin()
            assertEquals(listOf(false, false), after.clients.value.map { it.state.value.locked })
            assertEquals(keys, after.keys(phone))
        }

    @Test
    fun onlyTheProfileWeCantReadIsReplaced() =
        test {
            val phone = phone("Phone")
            val before =
                phone
                    .profiles()
                    .loaded()
                    .apply { add() }
                    .loaded()
            val file = before.backUp(PASSWORD)
            val keys = before.keys(phone)
            before.close()
            closing.remove(before)
            File(phone.root, "profiles/2/chats.db.key").writeText("another phone's key")

            val after = phone.profiles().loaded()
            assertEquals(listOf(false, true), after.clients.value.map { it.state.value.locked })
            // The first profile is still here.
            assertEquals(1, after.replaceLocked(open(file)))
            assertEquals(keys, after.loaded().keys(phone))
        }

    @Test
    fun toxFile_isImportedOnce() =
        test {
            val phone = phone("Phone")
            val profiles = phone.profiles().loaded()
            val save = ToxCoreImpl(ToxOptions(udpEnabled = false)).use { it.savedata }
            assertEquals(1, profiles.restore(open(exportFile(save, ""), "")))
            assertEquals(publicKeyOf(save), profiles.loaded().keys(phone).last())
            assertEquals(0, profiles.restore(open(exportFile(save, PASSWORD))))
            assertEquals(2, profiles.clients.value.size)
        }

    @Test
    fun aNewerBackup_isRefusedAndLeavesNothingBehind() =
        test {
            val old = phone("Old")
            old.profiles().loaded()
            closing.removeLast().close()
            val chats = File(old.root, "profiles/1/chats.db")
            BundledSQLiteDriver().open(chats.path).use { it.execSQL("PRAGMA user_version = 1000") }
            val backup = BackupWriter()
            backup.add(ProfileId("1"), "profile.tox", old.unseal(File(old.root, "profiles/1/profile.tox").readBytes()).inputStream())
            backup.add(ProfileId("1"), "chats.db", chats.inputStream())
            // This name leads out of the profile directory.
            backup.add(ProfileId("1"), "../../../stray", "stray".byteInputStream())

            val new = phone("New")
            val profiles = new.profiles().loaded()
            assertFailsWith<NewerStore> { profiles.restore(open(backup.finish(), "")) }
            assertEquals(1, profiles.clients.value.size)
            assertEquals(listOf("1"), File(new.root, "profiles").list().orEmpty().toList())
            assertFalse(File(new.root, "stray").exists())
        }

    private companion object {
        const val TIMEOUT_MS = 60_000L
        const val PASSWORD = "hunter2"
    }
}
