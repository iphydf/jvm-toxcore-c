package chat.tox.ktox

import chat.tox.sync.BlobId
import chat.tox.sync.Bytes
import chat.tox.sync.CallAction
import chat.tox.sync.CallState
import chat.tox.sync.ChatId
import chat.tox.sync.Connection
import chat.tox.sync.Content
import chat.tox.sync.GraphId
import chat.tox.sync.MessageKind
import chat.tox.sync.PublicKey
import chat.tox.sync.Role
import chat.tox.sync.Subject
import chat.tox.sync.Value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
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

/** Test suite for a linked profile and home on an isolated network. */
class LinkedClientTest {
    private val dirs = mutableListOf<File>()
    private val closing = mutableListOf<AutoCloseable>()

    @AfterTest
    fun cleanUp() {
        closing.asReversed().forEach(AutoCloseable::close)
        dirs.forEach { it.deleteRecursively() }
    }

    private fun test(body: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(TIMEOUT_MS, body) }

    private val network = TestNetwork().also(closing::add)

    private fun home() = TestHome(network).also(closing::add)

    /** Start a profile linked to [home], in [dir]. */
    private suspend fun linked(
        home: TestHome,
        dir: File = createTempDirectory("ktox-linked").toFile().also(dirs::add),
        platform: Platform = TestPlatform(),
        link: Boolean = true,
        nodes: List<Node>? = null,
    ): LinkedClient {
        val platformHere = platform
        if (link) {
            Link
                .of(
                    chat.tox.sync.PairingLink
                        .parse(home.pairingLink)!!,
                ).write(dir, platformHere)
        }
        network.prepare(dir, platformHere)
        val client =
            LinkedClient(dir, ProfileId("1"), platformHere, CallLine(), nodes ?: (listOf(home.localNode()) + network.nodes))
        client.start()
        closing.add(AutoCloseable(client::close))
        return client
    }

    private suspend fun LinkedClient.inSession() = state.first { it.linked?.connected == true }

    /** Add a friend of the account, named [name]. */
    private suspend fun TestHome.friend(name: String): PublicKey {
        val pk = PublicKey(Bytes.of(Random.nextBytes(32)))
        write(accountGraph, Content.WantFriend(pk, null, null))
        fact(Subject.Friend(pk), Value.Name(name))
        return pk
    }

    private fun TestHome.chatWith(pk: PublicKey) = GraphId.friend(account, pk)

    @Test
    fun link_showsTheAccountAndPairsOnce() =
        test {
            val home = home()
            home.fact(Subject.Account, Value.Name("Alice"))
            val bob = home.friend("Bob")
            val dir = createTempDirectory("ktox-linked").toFile().also(dirs::add)
            val device = linked(home, dir)

            val shown = device.state.first { it.friends.isNotEmpty() && it.linked?.paired == true }
            assertEquals("Alice", shown.profile.name)
            assertEquals(home.address, shown.profile.address)
            assertEquals(FriendKey.of(bob), shown.friends.single().key)
            assertEquals("Bob", shown.friends.single().name)
            // The home lists this device. Neither this device nor the home appears in the friend
            // list.
            device.state.first { s -> s.devices.any { it.self } }

            // Restart the device from storage skipping pairing.
            device.close()
            closing.removeLast()
            val again = linked(home, dir, link = false)
            assertEquals(
                "Bob",
                again.state
                    .first { it.friends.isNotEmpty() }
                    .friends
                    .single()
                    .name,
            )
            again.inSession()
        }

    @Test
    fun nodes_surviveAKill() =
        test {
            val home = home()
            val dir = createTempDirectory("ktox-linked").toFile().also(dirs::add)
            val device = linked(home, dir)
            device.inSession()

            // Keep the save from before the close, because Android kills the app without closing it.
            val file = File(dir, ProfileFiles.SAVE)
            val saved = file.readBytes()
            device.close()
            closing.removeLast()
            file.writeBytes(saved)
            linked(home, dir, link = false, nodes = emptyList()).inSession()
        }

    @Test
    fun messages_goBothWays() =
        test {
            val home = home()
            val bob = home.friend("Bob")
            val platform = TestPlatform()
            val dir = createTempDirectory("ktox-linked").toFile().also(dirs::add)
            val device = linked(home, dir, platform)
            // Wait until the chat appears, because unlisted chats never notify.
            device.state.first { it.friends.isNotEmpty() }
            home.write(home.chatWith(bob), Content.Received(null, "Bob", Bytes.ofUtf8("hi from Bob"), MessageKind.NORMAL))

            val friend =
                device.state
                    .first {
                        it.friends
                            .singleOrNull()
                            ?.last
                            ?.text == "hi from Bob"
                    }.friends
                    .single()
            assertEquals(1, friend.unread)
            platform.notified.first { "hi from Bob" in it }

            device.send(friend.key, "hi Bob")
            val send = home.taken.first { taken -> taken.any { it.content is Content.Send } }.first { it.content is Content.Send }
            assertEquals(home.chatWith(bob), send.graph)
            assertEquals("hi Bob", (send.content as Content.Send).message.toByteArray().decodeToString())
            val sent =
                chat.tox.sync.EventId
                    .of(send.encode())
            home.write(home.chatWith(bob), Content.Sent(sent))
            home.write(home.chatWith(bob), Content.Delivered(sent))
            device.state.first {
                it.friends
                    .single()
                    .last
                    ?.let { m -> m.text == "hi Bob" && m.delivered } == true
            }

            // We send the read marker to the home via SessionMessage.Read.
            device.open(friend.key)
            device.setVisible(true)
            home.reads.first { marks -> marks.any { it.graph == home.chatWith(bob) } }
            device.state.first { it.friends.single().unread == 0 }

            // The device remembers this after a restart.
            device.close()
            closing.removeLast()
            val again = linked(home, dir, platform, link = false)
            assertEquals(
                0,
                again.state
                    .first { it.friends.isNotEmpty() }
                    .friends
                    .single()
                    .unread,
            )
        }

    @Test
    fun wishes_goToTheHome() =
        test {
            val home = home()
            val device = linked(home)
            device.inSession()
            device.setName("Alice")
            assertNull(device.addFriend("tox:${"AB".repeat(38)}", "hello"))
            assertNull(device.createGroup("Club", private = true))

            // Skip the device info, which comes at any time.
            val taken =
                home.taken
                    .first { it.count { e -> e.content !is Content.DeviceInfo } >= 3 }
                    .map { it.content }
            assertTrue(Content.Wish(Subject.Account, Value.Name("Alice")) in taken)
            assertTrue(taken.any { it is Content.WantFriend && it.requestMessage == "hello" })
            assertTrue(taken.any { it is Content.NewChat && it.name == "Club" })
        }

    @Test
    fun groups_showFromFactsAndEvents() =
        test {
            val home = home()
            val chat = ChatId.Group(Bytes.of(Random.nextBytes(32)))
            val carol = PublicKey(Bytes.of(Random.nextBytes(32)))
            home.fact(Subject.Chat(chat), Value.Joined(true))
            home.fact(Subject.Chat(chat), Value.Name("Club"))
            home.write(GraphId.chat(chat), Content.Received(carol, "Carol", Bytes.ofUtf8("hello club"), MessageKind.NORMAL))
            val device = linked(home)
            device.inSession()
            home.setLive(listOf(Subject.Peer(chat, carol) to Value.Present(true), Subject.Peer(chat, carol) to Value.Name("Carol")))

            val group =
                device.state
                    .first {
                        it.groups
                            .singleOrNull()
                            ?.peers
                            ?.isNotEmpty() == true
                    }.groups
                    .single()
            assertEquals("Club", group.name)
            assertEquals("hello club", group.last?.text)
            assertEquals("Carol", group.peers.single().name)

            device.sendGroupMessage(group.id, "hi all")
            val send = home.taken.first { taken -> taken.any { it.content is Content.Send } }.first { it.content is Content.Send }
            assertEquals(GraphId.chat(chat), send.graph)
        }

    @Test
    fun groups_showUsFirstThenByRoleAndName() =
        test {
            val home = home()
            val chat = ChatId.Group(Bytes.of(Random.nextBytes(32)))
            val (us, carol, dave) = List(3) { PublicKey(Bytes.of(Random.nextBytes(32))) }
            home.fact(Subject.Account, Value.Name("Alice"))
            home.fact(Subject.Chat(chat), Value.Joined(true))
            home.fact(Subject.Chat(chat), Value.SelfKey(us))
            home.fact(Subject.Chat(chat), Value.RoleValue(Role.USER))
            val device = linked(home)
            device.inSession()
            home.setLive(
                listOf(
                    Subject.Peer(chat, dave) to Value.Present(true),
                    Subject.Peer(chat, dave) to Value.Name("Dave"),
                    Subject.Peer(chat, carol) to Value.Present(true),
                    Subject.Peer(chat, carol) to Value.Name("Carol"),
                    Subject.Peer(chat, carol) to Value.RoleValue(Role.FOUNDER),
                ),
            )

            val peers =
                device.state
                    .first {
                        (
                            it.groups
                                .singleOrNull()
                                ?.peers
                                ?.size ?: 0
                        ) >= 2
                    }.groups
                    .single()
                    .peers
            assertEquals(listOf("Alice" to true, "Carol" to false, "Dave" to false), peers.map { it.name to it.self })
        }

    @Test
    fun devices_areOnlineWhenTheHomeSaysSo() =
        test {
            val home = home()
            val laptop = PublicKey(Bytes.of(Random.nextBytes(32)))
            home.write(home.accountGraph, Content.Device(laptop, "Laptop"))
            val device = linked(home)
            device.inSession()

            home.setLive(listOf(Subject.Friend(laptop) to Value.ConnectionValue(Connection.UDP)))
            device.state.first { s -> s.devices.any { it.name == "Laptop" && it.online == true } }
            home.setLive(emptyList())
            device.state.first { s -> s.devices.any { it.name == "Laptop" && it.online == false } }
        }

    @Test
    fun refusals_sayWhy() =
        test {
            val home = home()
            val bob = home.friend("Bob")
            val club = ChatId.Group(Bytes.of(Random.nextBytes(32)))
            home.fact(Subject.Chat(club), Value.Joined(true))
            home.fact(Subject.Chat(club), Value.Name("Club"))
            val device = linked(home)
            val state = device.state.first { it.friends.isNotEmpty() && it.groups.isNotEmpty() }

            device.send(state.friends.single().key, "hi Bob")
            val send = home.taken.first { taken -> taken.any { it.content is Content.Send } }.first { it.content is Content.Send }
            home.write(
                home.chatWith(bob),
                Content.Refused(
                    chat.tox.sync.EventId
                        .of(send.encode()),
                    "The home isn't in that chat now",
                ),
            )
            val message =
                device.state
                    .first {
                        it.friends
                            .single()
                            .last
                            ?.refused != null
                    }.friends
                    .single()
                    .last!!
            assertEquals("The home isn't in that chat now", message.refused)

            device.sendGroupFile(state.groups.single().id, PickedFile("cat.png") { byteArrayOf(1, 2, 3).inputStream() })
            val file = home.taken.first { taken -> taken.any { it.content is Content.File } }.first { it.content is Content.File }
            home.write(
                GraphId.chat(club),
                Content.Refused(
                    chat.tox.sync.EventId
                        .of(file.encode()),
                    "This home can't send files to groups yet",
                ),
            )
            val shared =
                device.state
                    .first {
                        it.groups
                            .single()
                            .last
                            ?.refused != null
                    }.groups
                    .single()
                    .last!!
            assertEquals("This home can't send files to groups yet", shared.refused)
            assertEquals(FileState.CANCELLED, shared.file?.state)
        }

    @Test
    fun files_comeFromTheHomeAndGoToIt() =
        test {
            val home = home()
            val bob = home.friend("Bob")
            val device = linked(home)
            device.inSession()
            val data = Random.nextBytes(20_000)
            val blob = home.hold(data)
            val file = home.write(home.chatWith(bob), Content.File("Bob", null, "notes.txt", data.size.toULong(), true, null))
            home.write(home.chatWith(bob), Content.FileEnded(file, true, blob))

            // Small enough to take without asking.
            val friend =
                device.state
                    .first {
                        it.friends
                            .singleOrNull()
                            ?.last
                            ?.file
                            ?.state == FileState.DONE
                    }.friends
                    .single()
            assertContentEquals(
                data,
                friend.last!!
                    .file!!
                    .file
                    .readBytes(),
            )

            val ours = Random.nextBytes(30_000)
            device.sendFile(friend.key, PickedFile("photo.bin") { ours.inputStream() })
            val sent = home.taken.first { taken -> taken.any { it.content is Content.File } }.first { it.content is Content.File }
            val named = assertNotNull((sent.content as Content.File).blob)
            assertEquals(BlobId.of(Bytes.of(ours)), named)
            home.fetch(named)
            while (home.blob(named) == null) kotlinx.coroutines.delay(50)
            assertContentEquals(ours, home.blob(named))
        }

    @Test
    fun calls_goThroughTheHome() =
        test {
            val home = home()
            val bob = home.friend("Bob")
            val device = linked(home)
            device.state.first { it.friends.isNotEmpty() && it.linked?.connected == true }
            val ringing = listOf(Subject.Friend(bob) to Value.Call(CallState.Ringing(false)))

            // The device rings while the home rings.
            home.setLive(ringing)
            assertEquals(
                FriendKey.of(bob),
                device.state
                    .first { it.call != null }
                    .call!!
                    .friend,
            )
            home.setLive(emptyList())
            device.state.first { it.call == null }

            home.setLive(ringing)
            device.state.first { it.call?.ringing == true }
            device.answer(video = false)
            home.calls.first { calls -> calls.any { it.friend == bob && it.action == CallAction.Connect(false) } }
            home.callDevices()
            device.state.first { it.call?.answered == true }

            device.hangUp()
            home.calls.first { calls -> calls.any { it.friend == bob && it.action == CallAction.HangUp } }
            device.state.first { it.call == null }
        }

    @Test
    fun offers_upToTheAutoAcceptSizeAreAnswered() =
        test {
            val home = home()
            val bob = home.friend("Bob")
            val device = linked(home)
            device.inSession()
            val big = home.write(home.chatWith(bob), Content.File("Bob", null, "film.mkv", 5_000_000uL, true, null))
            val small = home.write(home.chatWith(bob), Content.File("Bob", null, "cat.jpg", 1_400_000uL, true, null))

            // Small files need no tap. The device accepts them on its own and sends the answer to the home.
            val answers =
                withTimeout(ANSWER_MS) {
                    home.taken
                        .map { taken -> taken.map { it.content }.filterIsInstance<Content.FileAnswered>() }
                        .first { it.isNotEmpty() }
                }
            assertEquals(listOf(Content.FileAnswered(small, true)), answers)
            assertTrue(home.taken.value.none { (it.content as? Content.FileAnswered)?.file == big })
        }

    @Test
    fun open_showsOneChatAtATime() =
        test {
            val home = home()
            home.friend("Bob")
            home.fact(Subject.Chat(ChatId.Group(Bytes.of(Random.nextBytes(32)))), Value.Joined(true))
            val device = linked(home)
            device.inSession()
            val listed = device.state.first { it.friends.isNotEmpty() && it.groups.isNotEmpty() }
            val friend = listed.friends.single().key
            val group = listed.groups.single().id

            device.open(friend)
            device.state.first { it.chat?.friend == friend }
            device.open(group)
            assertNull(device.state.first { it.groupChat?.group == group }.chat)
        }

    @Test
    fun blobs_goneBeforeTheirOfferIsHandledAreSkipped() =
        test {
            val home = home()
            val device = linked(home)
            device.inSession()

            home.offerGoneBlob()
            home.fact(Subject.Account, Value.Name("Alice"))
            device.state.first { it.profile.name == "Alice" }
        }

    @Test
    fun history_comesInPages() =
        test {
            val home = home()
            val bob = home.friend("Bob")
            repeat(MESSAGES) {
                home.write(
                    home.chatWith(bob),
                    Content.Received(null, "Bob", Bytes.ofUtf8("message $it"), MessageKind.NORMAL),
                    time = it.toLong(),
                )
            }
            val device = linked(home)
            device.inSession()
            val key = FriendKey.of(bob)
            device.open(key)
            device.state.first {
                it.chat
                    ?.messages
                    ?.lastOrNull()
                    ?.text == "message ${MESSAGES - 1}"
            }
            // The home sends only the newest page first. Scrolling back fetches older
            // pages.
            while (device.state.value.chat!!
                    .messages.size < MESSAGES
            ) {
                val before =
                    device.state.value.chat!!
                        .messages.size
                device.loadOlder()
                device.state.first { it.chat!!.messages.size > before || !it.chat!!.hasOlder }
            }
            assertEquals(
                "message 0",
                device.state.value.chat!!
                    .messages
                    .first()
                    .text,
            )
        }

    private companion object {
        const val TIMEOUT_MS = 120_000L

        /** A device may take this long to answer an offer. */
        const val ANSWER_MS = 20_000L

        /** Message count exceeding a single home history page. */
        const val MESSAGES = 130
    }
}
