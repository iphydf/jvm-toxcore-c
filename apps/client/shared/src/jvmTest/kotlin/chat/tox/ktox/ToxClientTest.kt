package chat.tox.ktox

import androidx.compose.ui.graphics.ImageBitmap
import im.tox.tox4j.core.enums.ToxGroupRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Clients on a network of their own: the others join through the first. */
class ToxClientTest {
    private val dirs = mutableListOf<File>()
    private val clients = mutableListOf<ToxClient>()

    private fun newDir() = createTempDirectory("ktox-client").toFile().also(dirs::add)

    private fun client(
        nodes: List<Node>,
        dir: File = newDir(),
        platform: Platform = TestPlatform(),
        line: CallLine = CallLine(),
    ) = ToxClient(dir, ProfileId("1"), platform, line, nodes).also(clients::add).apply { start() }

    @AfterTest
    fun cleanUp() {
        clients.forEach(ToxClient::close)
        dirs.forEach { it.deleteRecursively() }
    }

    private fun test(body: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(TIMEOUT_MS, body) }

    private suspend fun ToxClient.address() = state.first { it.profile.address.isNotEmpty() }.profile.address

    private suspend fun ToxClient.friend() = state.first { it.friends.singleOrNull()?.online == true }.friends.single()

    @Test
    fun close_stopsTheLoopBeforeTox() =
        test {
            val failures = mutableListOf<Throwable>()
            val handler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { _, e -> synchronized(failures) { failures += e } }
            try {
                val a = client(emptyList())
                a.address()
                a.close()
                clients.remove(a)
                // Longer than the loop waits between turns.
                delay(500)
                assertEquals(emptyList(), synchronized(failures) { failures.toList() })
            } finally {
                Thread.setDefaultUncaughtExceptionHandler(handler)
            }
        }

    /** a and b, friends and online. */
    private suspend fun friends(
        aPlatform: Platform = TestPlatform(),
        bPlatform: Platform = TestPlatform(),
        aLine: CallLine = CallLine(),
    ): Pair<ToxClient, ToxClient> {
        val a = client(emptyList(), platform = aPlatform, line = aLine)
        val b = client(listOf(a.localNode()), platform = bPlatform)
        assertNull(b.addFriend(a.address(), "Hi, it's b"))
        a.accept(
            a.state
                .first { it.requests.isNotEmpty() }
                .requests
                .single(),
        )
        a.friend()
        b.friend()
        return a to b
    }

    @Test
    fun friends_chatAndGetReceipts() =
        test {
            val a = client(emptyList())
            val aAddress = a.address()
            val b = client(listOf(a.localNode()))

            assertNull(b.addFriend(aAddress, "Hi, it's b"))
            val request =
                a.state
                    .first { it.requests.isNotEmpty() }
                    .requests
                    .single()
            assertEquals("Hi, it's b", request.message)
            a.accept(request)

            val aKey = FriendKey(aAddress.take(PUBLIC_KEY_HEX))
            b.send(aKey, "hello a")
            // Sent before a's friend connection came up: it goes once it does.
            b.state.first {
                it.friends
                    .single()
                    .last
                    ?.delivered == true
            }
            val friendOfA =
                a.state
                    .first {
                        it.friends
                            .singleOrNull()
                            ?.last
                            ?.text == "hello a"
                    }.friends
                    .single()
            assertEquals(1, friendOfA.unread)
            assertEquals(request.key, friendOfA.key)
        }

    @Test
    fun file_arrivesWhenAccepted() =
        test {
            val (a, b) = friends()
            a.setAutoAccept(0)
            val data = Random.nextBytes(100_000)
            b.sendFile(b.friend().key, PickedFile("notes.txt") { data.inputStream() })

            val offered =
                a.state
                    .first {
                        it.friends
                            .single()
                            .last
                            ?.file
                            ?.state == FileState.OFFERED
                    }.friends
                    .single()
                    .last!!
            assertEquals("notes.txt", offered.file!!.name)
            a.acceptFile(offered)

            val done =
                a.state
                    .first {
                        it.friends
                            .single()
                            .last
                            ?.file
                            ?.state == FileState.DONE
                    }.friends
                    .single()
                    .last!!
            assertContentEquals(data, done.file!!.file.readBytes())
            b.state.first {
                it.friends
                    .single()
                    .last
                    ?.file
                    ?.state == FileState.DONE
            }
        }

    @Test
    fun file_upToTheSizeStartsWithoutAsking() =
        test {
            val (a, b) = friends()
            a.setAutoAccept(200_000)
            val data = Random.nextBytes(100_000)
            b.sendFile(b.friend().key, PickedFile("small.bin") { data.inputStream() })
            val done =
                a.state.first {
                    it.friends
                        .single()
                        .last
                        ?.file
                        ?.state == FileState.DONE
                }
            assertContentEquals(
                data,
                done.friends
                    .single()
                    .last!!
                    .file!!
                    .file
                    .readBytes(),
            )
        }

    @Test
    fun file_pausedWaitsUntilResumed() =
        test {
            val (a, b) = friends()
            a.setAutoAccept(0)
            val data = Random.nextBytes(3_000_000)
            b.sendFile(b.friend().key, PickedFile("big.bin") { data.inputStream() })
            val offered =
                a.state.first {
                    it.friends
                        .single()
                        .last
                        ?.file
                        ?.state == FileState.OFFERED
                }
            a.acceptFile(offered.friends.single().last!!)
            a.state.first { it.progress.values.any { done -> done > 100_000 } }

            a.pauseFile(
                a.state.value.friends
                    .single()
                    .last!!,
            )
            a.state.first {
                it.friends
                    .single()
                    .last
                    ?.file
                    ?.state == FileState.PAUSED
            }
            a.resumeFile(
                a.state.value.friends
                    .single()
                    .last!!,
            )
            val done =
                a.state.first {
                    it.friends
                        .single()
                        .last
                        ?.file
                        ?.state == FileState.DONE
                }
            assertContentEquals(
                data,
                done.friends
                    .single()
                    .last!!
                    .file!!
                    .file
                    .readBytes(),
            )
        }

    @Test
    fun file_goesOnAfterTheReceiverRestarts() =
        test {
            val (a, b) = friends()
            a.setAutoAccept(0)
            val aDir = dirs.first()
            val data = Random.nextBytes(3_000_000)
            b.sendFile(b.friend().key, PickedFile("big.bin") { data.inputStream() })
            val offered =
                a.state
                    .first {
                        it.friends
                            .single()
                            .last
                            ?.file
                            ?.state == FileState.OFFERED
                    }.friends
                    .single()
                    .last!!
            a.acceptFile(offered)
            a.state.first { it.progress.values.any { done -> done > 100_000 } }
            a.close()
            clients.remove(a)

            val again = client(listOf(b.localNode()), aDir)
            val stopped =
                again.state
                    .first { it.friends.isNotEmpty() }
                    .friends
                    .single()
                    .last!!
                    .file!!
            assertEquals(FileState.ACTIVE, stopped.state)
            assertTrue(stopped.done > 0, "the restart forgot how far it got")
            val done =
                again.state
                    .first {
                        it.friends
                            .single()
                            .last
                            ?.file
                            ?.state == FileState.DONE
                    }.friends
                    .single()
                    .last!!
            assertContentEquals(data, done.file!!.file.readBytes())
        }

    @Test
    fun avatar_arrivesAndGoes() =
        test {
            val (a, b) = friends()
            val picture = Random.nextBytes(5_000)
            assertTrue(b.setAvatar(picture))
            val arrived =
                a.state
                    .first { it.friends.single().avatar != null }
                    .friends
                    .single()
                    .avatar!!
            assertContentEquals(picture, arrived.file.readBytes())

            b.setAvatar(null)
            a.state.first { it.friends.single().avatar == null }
        }

    /** a starts a group and b joins it from an invite; both are in it after. */
    private suspend fun groupOfTwo(
        a: ToxClient,
        b: ToxClient,
        private: Boolean,
    ): GroupId {
        assertNull(a.createGroup("Team", private))
        val id =
            a.state
                .first { it.groups.singleOrNull()?.connected == true }
                .groups
                .single()
                .id
        a.inviteFriend(id, a.friend().key)
        val invite =
            b.state
                .first { it.invites.isNotEmpty() }
                .invites
                .single()
        assertEquals("Team", invite.name)
        b.acceptInvite(invite)
        a.state.first {
            it.groups
                .single()
                .peers.size == 2
        }
        b.state.first {
            it.groups
                .singleOrNull()
                ?.peers
                ?.size == 2
        }
        return id
    }

    /** Waits until one of [client]'s chats shows [text] last. */
    private suspend fun arrived(
        client: ToxClient,
        text: String,
    ) = client.state.first { state -> state.friends.any { it.last?.text == text } || state.groups.any { it.last?.text == text } }

    @Test
    fun mute_silencesAChatUntilUnmuted() =
        test {
            val platform = TestPlatform()
            val (a, b) = friends(aPlatform = platform)
            val bKey = a.friend().key
            val aKey = b.friend().key
            a.mute(bKey, Mute(null, mentions = false))
            b.send(aKey, "quiet")
            arrived(a, "quiet")
            a.mute(bKey, null)
            b.send(aKey, "loud")
            // Notifications follow the update of the chat, so wait for this one: any for "quiet" came first.
            platform.notified.first { "loud" in it }
            assertEquals(listOf("loud"), platform.notified.value)
        }

    @Test
    fun mute_letsAGroupsMentionsThrough() =
        test {
            val platform = TestPlatform()
            val (a, b) = friends(aPlatform = platform)
            a.setName("Alice")
            val id = groupOfTwo(a, b, private = true)
            b.sendGroupMessage(id, "for everyone")
            arrived(a, "for everyone")
            a.muteGroup(id, Mute(null, mentions = true))
            b.sendGroupMessage(id, "still for everyone")
            arrived(a, "still for everyone")
            b.sendGroupMessage(id, "hi alice")
            platform.notified.first { "hi alice" in it }
            assertEquals(listOf("for everyone", "hi alice"), platform.notified.value)
        }

    @Test
    fun group_invitedFriendChats() =
        test {
            val (a, b) = friends()
            val id = groupOfTwo(a, b, private = true)
            assertEquals(
                id,
                b.state.value.groups
                    .single()
                    .id,
            )
            assertEquals(
                ToxGroupRole.FOUNDER,
                a.state.value.groups
                    .single()
                    .selfRole,
            )

            b.sendGroupMessage(id, "hi team")
            val arrived =
                a.state
                    .first {
                        it.groups
                            .single()
                            .last
                            ?.text == "hi team"
                    }.groups
                    .single()
            assertEquals(1, arrived.unread)
            assertTrue(!arrived.last!!.outgoing)

            a.sendGroupMessage(id, "welcome")
            b.state.first {
                it.groups
                    .single()
                    .last
                    ?.text == "welcome"
            }
        }

    @Test
    fun group_sharesFiles() =
        test {
            val (a, b) = friends()
            val id = groupOfTwo(a, b, private = true)
            b.state.first { s ->
                s.groups
                    .single()
                    .peers.size == 2
            }
            val data = Random.nextBytes(100_000)
            a.sendGroupFile(id, PickedFile("shared.bin") { data.inputStream() })
            val got =
                b.state
                    .first { s ->
                        s.groups
                            .single()
                            .last
                            ?.file
                            ?.let { it.name == "shared.bin" && it.state == FileState.DONE } == true
                    }.groups
                    .single()
                    .last!!
            assertContentEquals(data, got.file!!.file.readBytes())
            assertTrue(
                a.state.value.groups
                    .single()
                    .last!!
                    .outgoing,
            )
        }

    @Test
    fun group_privateMessageAndIgnore() =
        test {
            val (a, b) = friends()
            val id = groupOfTwo(a, b, private = true)
            val bPeer =
                a.state.value.groups
                    .single()
                    .peers
                    .single { !it.self }
            b.state.first { s ->
                s.groups
                    .single()
                    .peers
                    .any { it.self }
            }
            val aPeer =
                b.state.value.groups
                    .single()
                    .peers
                    .single { !it.self }

            a.sendGroupMessage(id, "just you", to = Recipient(bPeer.key, bPeer.name))
            val private =
                b.state
                    .first {
                        it.groups
                            .single()
                            .last
                            ?.text == "just you"
                    }.groups
                    .single()
                    .last!!
            assertTrue(private.private)
            assertEquals(
                Recipient(bPeer.key, bPeer.name),
                a.state.value.groups
                    .single()
                    .last!!
                    .to,
            )

            // Messages from an ignored peer don't show until unignored.
            b.setIgnored(id, aPeer.key, true)
            b.state.first { s -> aPeer.key in s.groups.single().ignored }
            a.sendGroupMessage(id, "unheard")
            a.state.first {
                it.groups
                    .single()
                    .last
                    ?.text == "unheard"
            }
            // Nothing shows the drop on b's side: wait long enough for the message to arrive.
            delay(ARRIVAL_MS)
            b.setIgnored(id, aPeer.key, false)
            b.state.first { s ->
                s.groups
                    .single()
                    .ignored
                    .isEmpty()
            }
            a.sendGroupMessage(id, "heard")
            arrived(b, "heard")
            b.openGroup(id)
            val texts =
                b.state
                    .first {
                        it.groupChat
                            ?.messages
                            ?.lastOrNull()
                            ?.text == "heard"
                    }.groupChat!!
                    .messages
                    .map { it.text }
            assertTrue("unheard" !in texts)
        }

    /** Start a conference on a and invite b, then wait for both peers. */
    private suspend fun conferenceOfTwo(
        a: ToxClient,
        b: ToxClient,
    ): GroupId {
        assertNull(a.createConference("Picnic"))
        val id =
            a.state
                .first { it.groups.singleOrNull()?.name == "Picnic" }
                .groups
                .single()
                .id
        assertEquals(
            GroupKind.CONFERENCE,
            a.state.value.groups
                .single()
                .kind,
        )
        a.inviteFriend(id, a.friend().key)
        val invite =
            b.state
                .first { it.invites.isNotEmpty() }
                .invites
                .single()
        assertEquals(GroupKind.CONFERENCE, invite.kind)
        b.acceptInvite(invite)
        // The same conference on both sides, each seeing the other.
        b.state.first { s -> s.groups.singleOrNull()?.let { it.id == id && it.connected } == true }
        a.state.first { it.groups.single().connected }
        return id
    }

    @Test
    fun conference_invitedFriendChats() =
        test {
            val (a, b) = friends()
            val id = conferenceOfTwo(a, b)
            b.sendGroupMessage(id, "bring a blanket")
            arrived(a, "bring a blanket")
            assertEquals(
                "Picnic",
                b.state.value.groups
                    .single()
                    .name,
            )
        }

    @Test
    fun conference_comesBackWhenTheCreatorIsKilled() =
        test {
            val (a, b) = friends()
            val id = conferenceOfTwo(a, b)
            // A turn of a's loop after b joined, which saves the change.
            a.localNode()

            // Android kills apps without closing them: the next start has only the save on disk. It must list b for the rejoin.
            val copy = newDir()
            dirs.first().copyRecursively(copy, overwrite = true)
            a.close()
            clients.remove(a)
            val again = client(listOf(b.localNode()), copy)
            val conference =
                again.state
                    .first { it.groups.singleOrNull()?.connected == true }
                    .groups
                    .single()
            assertEquals(id, conference.id)
            assertEquals("Picnic", conference.name)
        }

    @Test
    fun group_staysAfterTheFounderRestarts() =
        test {
            val (a, b) = friends()
            val aDir = dirs.first()
            val id = groupOfTwo(a, b, private = true)
            a.close()
            clients.remove(a)

            val again = client(listOf(b.localNode()), aDir)
            val group =
                again.state
                    .first {
                        it.groups
                            .singleOrNull()
                            ?.peers
                            ?.size == 2
                    }.groups
                    .single()
            assertEquals(id, group.id)
            assertEquals(ToxGroupRole.FOUNDER, group.selfRole)
        }

    @Test
    fun group_joinerKeepsItWhenKilled() =
        test {
            val (a, b) = friends()
            val id = groupOfTwo(a, b, private = true)
            // A turn of b's loop after joining, which saves what changed.
            b.localNode()

            // Android kills apps without closing them: the next start has only what's on disk.
            val copy = newDir()
            dirs[1].copyRecursively(copy, overwrite = true)
            val again = client(emptyList(), copy)
            val state = again.state.first { it.profile.address.isNotEmpty() }
            assertEquals(listOf(id), state.groups.map { it.id })
        }

    @Test
    fun call_soundAndVideoGoBothWays() =
        test {
            val aPlatform = TestPlatform()
            val bPlatform = TestPlatform()
            val (a, b) = friends(aPlatform, bPlatform)
            b.call(b.friend().key, video = true)
            val ringing = a.state.first { it.call != null }.call!!
            assertTrue(ringing.ringing && ringing.videoCall && !ringing.outgoing)

            a.answer(video = true)
            b.state.first { it.call?.answered == true }
            // b heard its ringback tone until now.
            val rang = bPlatform.heard.value.size
            // The hum came through as a hum.
            aPlatform.heard.first { heard -> heard.count { it in HUM } >= 10 }
            bPlatform.heard.first { heard -> heard.drop(rang).count { it in HUM } >= 10 }
            assertEquals(
                64,
                a.callVideo.friend
                    .filterNotNull()
                    .first()
                    .width,
            )
            assertEquals(
                64,
                b.callVideo.friend
                    .filterNotNull()
                    .first()
                    .width,
            )

            b.hangUp()
            val note =
                a.state.first {
                    it.call == null &&
                        it.friends
                            .single()
                            .last
                            ?.call != null
                }
            assertEquals(
                CallOutcome.ANSWERED,
                note.friends
                    .single()
                    .last!!
                    .call!!
                    .outcome,
            )
        }

    @Test
    fun call_missedCountsAsUnread() =
        test {
            val (a, b) = friends()
            b.call(b.friend().key, video = false)
            a.state.first { it.call != null }
            b.hangUp()
            val friend =
                a.state
                    .first {
                        it.call == null &&
                            it.friends
                                .single()
                                .last
                                ?.call != null
                    }.friends
                    .single()
            assertEquals("Missed call", friend.last!!.callText())
            assertEquals(1, friend.unread)
        }

    @Test
    fun call_whileAnotherProfileHasOneIsMissed() =
        test {
            val line = CallLine()
            val (a, b) = friends(aLine = line)
            // Another of a's profiles is in a call.
            line.take(ProfileId("2"))
            b.call(b.friend().key, video = false)
            val friend =
                a.state
                    .first {
                        it.friends
                            .single()
                            .last
                            ?.call != null
                    }.friends
                    .single()
            assertEquals("Missed call", friend.last!!.callText())
            assertNull(a.state.value.call)
            b.state.first { it.call == null }
        }

    private companion object {
        const val TIMEOUT_MS = 120_000L

        /** Far longer than a message takes between two clients on one machine. */
        const val ARRIVAL_MS = 2000L
        const val PUBLIC_KEY_HEX = 64

        /** The hum's 440 Hz, give or take what Opus does to it. */
        val HUM = 400..480
    }
}
