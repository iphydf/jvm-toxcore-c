package chat.tox.ktox

import chat.tox.sync.PairingLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A profile as the home of a linked device, with a friend, all on a network of their own. */
class HomeTest {
    private val dirs = mutableListOf<File>()
    private val clients = mutableListOf<Client>()

    @AfterTest
    fun cleanUp() {
        clients.asReversed().forEach(Client::close)
        dirs.forEach { it.deleteRecursively() }
    }

    private fun test(body: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(TIMEOUT_MS, body) }

    private fun newDir() = createTempDirectory("ktox-home").toFile().also(dirs::add)

    private fun client(nodes: List<Node>) =
        ToxClient(newDir(), ProfileId("1"), TestPlatform(), CallLine(), nodes).also(clients::add).apply {
            start()
        }

    private suspend fun Client.address() = state.first { it.profile.address.isNotEmpty() }.profile.address

    /** Start a home with friend Bob and a linked device. */
    private suspend fun linked(devicePlatform: Platform = TestPlatform()): Triple<ToxClient, ToxClient, LinkedClient> {
        val home = client(emptyList())
        home.setName("Alice")
        val bob = client(listOf(home.localNode()))
        bob.setName("Bob")
        assertNull(bob.addFriend(home.address(), "Hi, it's Bob"))
        home.accept(
            home.state
                .first { it.requests.isNotEmpty() }
                .requests
                .single(),
        )
        home.state.first { it.friends.singleOrNull()?.let { f -> f.online && f.name == "Bob" } == true }
        bob.state.first { it.friends.singleOrNull()?.online == true }

        val device = paired(home, devicePlatform)
        device.state.first { it.linked?.connected == true && it.friends.singleOrNull()?.name == "Bob" }
        return Triple(home, bob, device)
    }

    /** Pair a new device with [home] and start it. */
    private suspend fun paired(
        home: ToxClient,
        platform: Platform = TestPlatform(),
    ): LinkedClient {
        val link = assertNotNull(home.pairDevice())
        val dir = newDir()
        Link.of(assertNotNull(PairingLink.parse(link))).write(dir, TestPlatform())
        return LinkedClient(dir, ProfileId("2"), platform, CallLine(), listOf(home.localNode())).also(clients::add).apply { start() }
    }

    @Test
    fun device_seesTheAccountAndChats() =
        test {
            val (home, bob, device) = linked()
            assertEquals(
                "Alice",
                device.state
                    .first { it.profile.name == "Alice" }
                    .profile.name,
            )
            // The device is not in the friend list at the home.
            home.state.first { it.devices.size == 2 }
            assertEquals(
                listOf("Bob"),
                home.state.value.friends
                    .map { it.name },
            )

            bob.send(
                bob.state.value.friends
                    .single()
                    .key,
                "hi from Bob",
            )
            device.state.first {
                it.friends
                    .single()
                    .last
                    ?.text == "hi from Bob"
            }

            val bobOnDevice =
                device.state.value.friends
                    .single()
            device.send(bobOnDevice.key, "hi Bob, from the phone")
            bob.state.first {
                it.friends
                    .single()
                    .last
                    ?.text == "hi Bob, from the phone"
            }
            device.state.first {
                it.friends
                    .single()
                    .last
                    ?.let { m -> m.outgoing && m.delivered } == true
            }
            // The home shows the message as outgoing too.
            home.state.first {
                it.friends
                    .single()
                    .last
                    ?.text == "hi Bob, from the phone"
            }
        }

    @Test
    fun devices_seeEachOtherOnline() =
        test {
            val (home, _, phone) = linked()
            val laptop = paired(home)

            fun ClientState.otherOnline() = devices.singleOrNull { !it.self && !it.home }?.online
            laptop.state.first { it.otherOnline() == true }
            phone.state.first { it.otherOnline() == true }
            laptop.close()
            clients.remove(laptop)
            phone.state.first { it.otherOnline() == false }
        }

    @Test
    fun device_changesTheAccount() =
        test {
            val (home, _, device) = linked()
            device.setName("Alice B")
            home.state.first { it.profile.name == "Alice B" }
            device.state.first { it.profile.name == "Alice B" }

            assertNull(device.createGroup("Club", private = true))
            home.state.first { it.groups.singleOrNull()?.name == "Club" }
            device.state.first { it.groups.singleOrNull()?.name == "Club" }
            device.sendGroupMessage(
                device.state.value.groups
                    .single()
                    .id,
                "hello club",
            )
            home.state.first {
                it.groups
                    .single()
                    .last
                    ?.text == "hello club"
            }
            assertTrue(
                device.state
                    .first {
                        it.groups
                            .single()
                            .last
                            ?.text == "hello club"
                    }.groups
                    .single()
                    .last!!
                    .outgoing,
            )
        }

    @Test
    fun files_goThroughTheHome() =
        test {
            val (_, bob, device) = linked()
            val fromBob = Random.nextBytes(30_000)
            bob.sendFile(
                bob.state.value.friends
                    .single()
                    .key,
                PickedFile("from-bob.bin") { fromBob.inputStream() },
            )
            val shown =
                device.state
                    .first {
                        it.friends
                            .single()
                            .last
                            ?.file
                            ?.state == FileState.DONE
                    }.friends
                    .single()
            assertContentEquals(
                fromBob,
                shown.last!!
                    .file!!
                    .file
                    .readBytes(),
            )

            val fromPhone = Random.nextBytes(40_000)
            device.sendFile(shown.key, PickedFile("from-phone.bin") { fromPhone.inputStream() })
            val got =
                bob.state.first {
                    it.friends
                        .single()
                        .last
                        ?.file
                        ?.let { f -> f.name == "from-phone.bin" && f.state == FileState.DONE } ==
                        true
                }
            assertContentEquals(
                fromPhone,
                got.friends
                    .single()
                    .last!!
                    .file!!
                    .file
                    .readBytes(),
            )
            // The device learns from the home that the file went.
            device.state.first {
                it.friends
                    .single()
                    .last
                    ?.file
                    ?.let { f -> f.name == "from-phone.bin" && f.state == FileState.DONE } ==
                    true
            }
        }

    @Test
    fun avatar_fromTheDevice() =
        test {
            val (home, _, device) = linked()
            val picture = Random.nextBytes(2_000)
            assertTrue(device.setAvatar(picture))
            val avatar =
                home.state
                    .first { it.profile.avatar != null }
                    .profile.avatar!!
            assertContentEquals(picture, avatar.file.readBytes())
            device.state.first { it.profile.avatar != null }
        }

    @Test
    fun requestsReadsAndInvites_goThroughTheHome() =
        test {
            val (home, bob, device) = linked()

            // A friend request that the device accepts.
            val carol = client(listOf(home.localNode()))
            carol.setName("Carol")
            assertNull(carol.addFriend(home.address(), "Hi, it's Carol"))
            val request =
                device.state
                    .first { it.requests.isNotEmpty() }
                    .requests
                    .single()
            assertEquals("Hi, it's Carol", request.message)
            device.accept(request)
            home.state.first { it.friends.size == 2 }
            carol.state.first { it.friends.singleOrNull()?.online == true }
            device.state.first { s -> s.friends.any { it.name == "Carol" } && s.requests.isEmpty() }

            // A read on the device also counts at the home.
            bob.send(
                bob.state.value.friends
                    .single()
                    .key,
                "read me",
            )
            home.state.first { s -> s.friends.first { it.name == "Bob" }.unread == 1 }
            val bobOnDevice =
                device.state
                    .first { s ->
                        s.friends
                            .first { it.name == "Bob" }
                            .last
                            ?.text == "read me"
                    }.friends
                    .first {
                        it.name ==
                            "Bob"
                    }
            device.open(bobOnDevice.key)
            device.setVisible(true)
            home.state.first { s -> s.friends.first { it.name == "Bob" }.unread == 0 }

            // An invite that the device takes.
            assertNull(bob.createGroup("Bob's club", private = true))
            val club =
                bob.state
                    .first { it.groups.singleOrNull()?.connected == true }
                    .groups
                    .single()
            bob.inviteFriend(club.id, FriendKey(home.address().take(PUBLIC_KEY_HEX)))
            val invite =
                device.state
                    .first { it.invites.isNotEmpty() }
                    .invites
                    .single()
            device.acceptInvite(invite)
            home.state.first { it.groups.singleOrNull()?.id == club.id }
            device.state.first { it.groups.singleOrNull()?.id == club.id && it.invites.isEmpty() }
        }

    @Test
    fun groupFiles_goThroughTheHome() =
        test {
            val (home, bob, device) = linked()
            assertNull(bob.createGroup("Files", private = true))
            val club =
                bob.state
                    .first { it.groups.singleOrNull()?.connected == true }
                    .groups
                    .single()
            bob.inviteFriend(club.id, FriendKey(home.address().take(PUBLIC_KEY_HEX)))
            home.acceptInvite(
                home.state
                    .first { it.invites.isNotEmpty() }
                    .invites
                    .single(),
            )
            bob.state.first { s ->
                s.groups
                    .single()
                    .peers.size == 2
            }
            device.state.first { it.groups.singleOrNull()?.id == club.id }

            val fromBob = Random.nextBytes(50_000)
            bob.sendGroupFile(club.id, PickedFile("bob.bin") { fromBob.inputStream() })
            val shown =
                device.state.first { s ->
                    s.groups
                        .single()
                        .last
                        ?.file
                        ?.let { it.name == "bob.bin" && it.state == FileState.DONE } ==
                        true
                }
            assertContentEquals(
                fromBob,
                shown.groups
                    .single()
                    .last!!
                    .file!!
                    .file
                    .readBytes(),
            )

            val fromPhone = Random.nextBytes(60_000)
            device.sendGroupFile(club.id, PickedFile("phone.bin") { fromPhone.inputStream() })
            val got =
                bob.state.first { s ->
                    s.groups
                        .single()
                        .last
                        ?.file
                        ?.let { it.name == "phone.bin" && it.state == FileState.DONE } ==
                        true
                }
            assertContentEquals(
                fromPhone,
                got.groups
                    .single()
                    .last!!
                    .file!!
                    .file
                    .readBytes(),
            )
        }

    @Test
    fun calls_goThroughTheHome() =
        test {
            val devicePlatform = TestPlatform()
            val (home, bob, device) = linked(devicePlatform)
            bob.call(
                bob.state.value.friends
                    .single()
                    .key,
                video = false,
            )
            device.state.first { it.call?.ringing == true }
            device.answer(video = false)
            device.state.first { it.call?.answered == true }
            bob.state.first { it.call?.answered == true }
            assertTrue(
                home.state
                    .first { it.call?.onDevice == true }
                    .call!!
                    .answered,
            )
            // Bob's hum plays on the device.
            devicePlatform.heard.first { heard -> heard.count { it in HUM } >= HEARD }

            device.hangUp()
            bob.state.first { it.call == null }
            home.state.first { it.call == null }
        }

    private companion object {
        const val TIMEOUT_MS = 180_000L
        const val PUBLIC_KEY_HEX = 64

        /** The hum's 440 Hz, give or take what Opus does to it. */
        val HUM = 400..480

        /** Frames of the hum that make it more than a glitch. */
        const val HEARD = 10
    }
}
