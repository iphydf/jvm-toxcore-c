package chat.tox.ktox

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import chat.tox.ktox.ui.App
import chat.tox.ktox.ui.BubbleActions
import chat.tox.ktox.ui.BubbleFrame
import chat.tox.ktox.ui.CallList
import chat.tox.ktox.ui.CallPage
import chat.tox.ktox.ui.ChatList
import chat.tox.ktox.ui.Conversation
import chat.tox.ktox.ui.Forward
import chat.tox.ktox.ui.ForwardDialog
import chat.tox.ktox.ui.GroupInfoPage
import chat.tox.ktox.ui.LocalPlatform
import chat.tox.ktox.ui.MessageField
import chat.tox.ktox.ui.MessageList
import chat.tox.ktox.ui.MessageText
import chat.tox.ktox.ui.MessageUse
import chat.tox.ktox.ui.Messages
import chat.tox.ktox.ui.Navigator
import chat.tox.ktox.ui.Page
import chat.tox.ktox.ui.Panes
import chat.tox.ktox.ui.PicturePreview
import chat.tox.ktox.ui.ProfilePage
import chat.tox.ktox.ui.Sought
import chat.tox.ktox.ui.actions
import chat.tox.ktox.ui.rememberImage
import chat.tox.ktox.ui.seek
import im.tox.tox4j.core.enums.ToxConnection
import im.tox.tox4j.core.enums.ToxGroupPrivacyState
import im.tox.tox4j.core.enums.ToxGroupRole
import im.tox.tox4j.core.enums.ToxUserStatus
import java.io.ByteArrayInputStream
import java.io.File
import java.lang.reflect.Proxy
import java.time.LocalDate
import kotlin.io.path.createTempDirectory
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import androidx.compose.ui.test.v2.runComposeUiTest as runAppTest

@OptIn(ExperimentalTestApi::class)
class PagesTest {
    @Test
    fun aPictureFollowsItsFile() =
        runComposeUiTest {
            val pictures = mapOf("a" to ImageBitmap(1, 1), "b" to ImageBitmap(1, 1))
            val platform =
                object : Platform by TestPlatform() {
                    override fun decodeImage(
                        file: File,
                        size: Int,
                    ) = pictures[file.name]
                }
            var file by mutableStateOf(File("a"))
            var shown: ImageBitmap? = null
            setContent { Page(platform) { shown = rememberImage(file, "1", 16) } }
            waitUntil { shown != null }
            assertSame(pictures["a"], shown, "the first picture")
            // Forwarding can render a picture from another chat on this page.
            file = File("b")
            waitInRealTime { shown === pictures["b"] }
        }

    @Test
    fun aVideoCallIsCalledBackWithVideo() =
        runComposeUiTest {
            val calls = mutableListOf<Boolean>()
            val note = CallNote(video = true, CallOutcome.ANSWERED, seconds = 60)
            val message = Message(MessageId(1), ECHO, outgoing = true, action = false, text = "", time = 0, delivered = true, call = note)
            val client = client(listOf(message)) { video -> calls += video }
            val state = ClientState(friends = listOf(friend(message)))
            setContent { Page(TestPlatform()) { CallList(state, client, Navigator(), Modifier) } }
            onNodeWithContentDescription("Echo", substring = true).performClick()
            assertEquals(listOf(true), calls)
        }

    @Test
    fun theSpeakerButtonSaysSpeaker() =
        runComposeUiTest {
            val platform =
                object : Platform by TestPlatform() {
                    override val hasEarpiece get() = true

                    override fun audioOutputs() = listOf(AudioOutput.EARPIECE, AudioOutput.SPEAKER)

                    override fun videoImages() =
                        object : VideoImages() {
                            override fun draw(
                                argb: IntArray,
                                width: Int,
                                height: Int,
                            ) = ImageBitmap(width, height)
                        }
                }
            val call = Call(ECHO, outgoing = true, videoCall = false, answered = true, started = 1)
            val state = ClientState(friends = listOf(friend(null)), call = call)
            setContent { Page(platform) { CallPage(state, client(emptyList()) {}, Navigator()) } }
            onNodeWithText("Speaker").assertIsDisplayed()
        }

    @Test
    fun ourMessagesAreSwipedRightForAReplyToo() =
        runComposeUiTest {
            var replied = 0
            val actions = BubbleActions(null, {}, { replied++ }, null, null, {}, menu = false, onMenu = {}, found = false, onFlashed = {})
            setContent {
                Page(
                    TestPlatform(),
                ) { BubbleFrame(outgoing = true, first = true, last = true, actions) { _, _ -> Text("Mine") } }
            }
            onNodeWithText("Mine").performTouchInput { swipeRight(centerLeft.x, centerLeft.x + SWIPE) }
            waitForIdle()
            assertEquals(1, replied)
        }

    @Test
    fun aReplyOpensTheKeyboardEveryTime() =
        runComposeUiTest {
            var opened = 0
            val keyboard =
                object : SoftwareKeyboardController {
                    override fun show() {
                        opened++
                    }

                    override fun hide() = Unit
                }
            val conversation = Conversation(Draft())
            setContent {
                Page(TestPlatform()) {
                    CompositionLocalProvider(LocalSoftwareKeyboardController provides keyboard) {
                        MessageField(conversation, { _, _ -> })
                    }
                }
            }
            for (times in 1..2) {
                runOnIdle { conversation.answer(Reply("Echo", "hi"), null) }
                waitForIdle()
                assertEquals(times, opened)
            }
        }

    @Test
    fun aChatsMenuOnlyMutesIt() =
        runComposeUiTest {
            val state = ClientState(friends = listOf(friend(null)))
            setContent {
                Page(
                    TestPlatform(),
                ) { ChatList(state, recording(mutableListOf()), TestPlatform(), Navigator(), wide = false) {} }
            }
            onNodeWithText("Echo").performTouchInput { longClick() }
            onNodeWithText("Mute…").assertIsDisplayed()
            onNodeWithText("Remove friend").assertDoesNotExist()
        }

    @Test
    fun aConferenceIsToldApartFromAGroupWithItsName() =
        runComposeUiTest {
            val state = ClientState(groups = listOf(group(1, GroupKind.GROUP), group(2, GroupKind.CONFERENCE)))
            setContent {
                Page(
                    TestPlatform(),
                ) { ChatList(state, recording(mutableListOf()), TestPlatform(), Navigator(), wide = false) {} }
            }
            onAllNodesWithText("Club").assertCountEquals(2)
            onAllNodesWithText("Conference").assertCountEquals(1)
        }

    @Test
    fun forwardedMessagesGoOnlyOnSend() =
        runComposeUiTest {
            val calls = mutableListOf<String>()
            val arguments = mutableListOf<List<Any?>>()
            val conversation = Conversation(Draft()).apply { forwarding = listOf(Forward.Text("hi")) }
            val bob = Friend(BOB, "Bob", "", ToxUserStatus.NONE, ToxConnection.UDP, false, 0, null, null)
            val alice = Friend(FriendKey.numbered(4), "Alice", "", ToxUserStatus.NONE, ToxConnection.UDP, false, 0, null, null)
            val state = ClientState(friends = listOf(friend(null), bob, alice), groups = listOf(group(2, GroupKind.CONFERENCE)))
            setContent { Page(TestPlatform()) { ForwardDialog(conversation, state, recording(calls, arguments)) } }
            onNodeWithText("Conference").assertIsDisplayed()
            onNodeWithText("Echo").performClick()
            onNodeWithText("Bob").performClick()
            assertEquals(emptyList(), calls.filter { it == "send" })
            onNodeWithText("Send").performClick()
            val sent = calls.zip(arguments).filter { it.first == "send" }.map { (_, args) -> args.take(2) }
            assertEquals(listOf(listOf(ECHO.bytes, "hi"), listOf(BOB.bytes, "hi")), sent)
            onNodeWithText("Forward to").assertDoesNotExist()
        }

    @Test
    fun aPictureShowsWholeBeforeItGoes() =
        runComposeUiTest {
            val sent = mutableListOf<PickedFile>()
            val platform =
                object : Platform by TestPlatform() {
                    override fun decodeImage(
                        file: File,
                        size: Int,
                    ) = ImageBitmap(4, 3)
                }
            val picked = PickedFile("cat.png") { ByteArrayInputStream(byteArrayOf(1)) }
            val conversation = Conversation(Draft()).apply { picture = picked }
            setContent { Page(platform) { PicturePreview(conversation, platform) { sent += it } } }
            waitInRealTime { onAllNodesWithContentDescription("cat.png").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(emptyList(), sent)
            onNodeWithContentDescription("Send").performClick()
            assertEquals(listOf(picked), sent)
        }

    @Test
    fun aGroupShowsAFewPeopleUntilAllAreAskedFor() =
        runComposeUiTest {
            val peers = (1..7).map { Peer(PeerKey.numbered(it), "Peer $it", ToxGroupRole.USER, ToxUserStatus.NONE, self = it == 1) }
            val group = group(1, GroupKind.GROUP).copy(peers = peers)
            setContent {
                Page(TestPlatform()) {
                    GroupInfoPage(group.id, ClientState(groups = listOf(group)), recording(mutableListOf()), TestPlatform(), Navigator())
                }
            }
            onNodeWithText("Peer 7").assertDoesNotExist()
            onNodeWithText("See all 7").performScrollTo().performClick()
            onNodeWithText("Peer 7").assertExists()
        }

    @Test
    fun aGroupsInfoGoesFromItsPeopleToItsChatIdAndInvitesFromAButton() =
        runComposeUiTest {
            val calls = mutableListOf<String>()
            val group = group(1, GroupKind.GROUP).copy(privacy = ToxGroupPrivacyState.PUBLIC)
            val state = ClientState(friends = listOf(friend(null)), groups = listOf(group))
            setContent { Page(TestPlatform()) { GroupInfoPage(group.id, state, recording(calls), TestPlatform(), Navigator()) } }
            val top =
                listOf("Topic", "People", "Notifications", "Chat ID", "Leave").map {
                    onAllNodesWithText(it)
                        .onFirst()
                        .fetchSemanticsNode()
                        .positionInRoot.y
                }
            assertEquals(top.sorted(), top)
            onNodeWithText("Echo").assertDoesNotExist()
            onNode(hasText("Invite friends") and hasClickAction()).performScrollTo().performClick()
            onNodeWithText("Invite").performClick()
            assertEquals(listOf("inviteFriend"), calls.filter { it == "inviteFriend" })
        }

    @Test
    fun aLinkedDeviceNamesTheDeviceItCantSyncWith() =
        runComposeUiTest {
            val devices =
                listOf(
                    Device(DeviceKey.numbered(0xaa), "toxxi", self = false, home = true, online = false),
                    Device(DeviceKey.numbered(0xbb), "Phone", self = true, home = false),
                )
            val state = ClientState(linked = Linked("AA", paired = true, connected = false), devices = devices)
            setContent { Page(TestPlatform()) { ProfilePage(state, recording(mutableListOf()), profiles(), TestPlatform(), Navigator()) } }
            onNodeWithText("Can't sync: toxxi is offline").assertIsDisplayed()
            onNodeWithText("This account runs on toxxi and syncs chats to this device.").assertExists()
        }

    @Test
    fun aDeviceGoesOnlyOnceTheUserConfirms() =
        runComposeUiTest {
            val calls = mutableListOf<String>()
            val devices =
                listOf(
                    Device(DeviceKey.numbered(0xaa), "kTox", self = true, home = true, online = true),
                    Device(DeviceKey.numbered(0xbb), "Phone", self = false, home = false, online = false),
                )
            setContent {
                Page(
                    TestPlatform(),
                ) { ProfilePage(ClientState(devices = devices), recording(calls), profiles(), TestPlatform(), Navigator()) }
            }
            onNodeWithText("Phone").performScrollTo().performClick()
            onNodeWithText("Added by kTox").assertIsDisplayed()
            onNodeWithText("Remove").performClick()
            onNodeWithText("This device will lose access to the account and chats.").assertIsDisplayed()
            assertEquals(emptyList(), calls.filter { it == "removeDevice" })
            onNodeWithText("Remove").performClick()
            assertEquals(listOf("removeDevice"), calls.filter { it == "removeDevice" })
        }

    /** Run the app on [phone]. Backups go in [saved], and the file picker opens the last one. */
    private class PhoneApp(
        val phone: TestPhone,
        private val saved: MutableList<Pair<String, ByteArray>>,
    ) : Platform by phone {
        val profiles = Profiles(phone.root, this, emptyList()).apply { start() }
        val navigator = Navigator()

        override fun saveFile(
            name: String,
            bytes: ByteArray,
            saved: (String?) -> Unit,
        ) {
            this.saved += name to bytes
            saved("Downloads")
        }

        override fun pickFile(
            images: Boolean,
            picked: (PickedFile) -> Unit,
        ) = saved.last().let { (name, bytes) -> picked(PickedFile(name) { bytes.inputStream() }) }
    }

    private fun ComposeUiTest.waitForText(text: String) = waitInRealTime { onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun aBackupReplacesDataFromAnotherPhone() =
        runAppTest {
            val saved = mutableListOf<Pair<String, ByteArray>>()
            val old = PhoneApp(TestPhone(tempDirectory(), "Old"), saved)
            old.profiles.shown.value
                .setName("Alice")
            old.navigator.show(Page.Settings)
            var app by mutableStateOf(old)
            setContent { key(app) { App(app.profiles, app, app.navigator) } }

            waitForText("Back up profiles")
            onNodeWithText("Back up profiles").performScrollTo().performClick()
            onNodeWithText("Back up").assertIsNotEnabled()
            onNodeWithText("Password").performTextInput("hunter2")
            onNodeWithText("Back up").performClick()
            waitForText("Saved as Downloads")
            assertEquals("ktox-${LocalDate.now()}.backup", saved.single().first)

            val new = TestPhone(tempDirectory(), "New")
            old.phone.root.copyRecursively(new.root, overwrite = true)
            app = PhoneApp(new, saved)
            waitForText("Restore a backup")
            onNodeWithText("Restore a backup").performClick()
            waitForText("Password")
            onNodeWithText("Password").performTextInput("hunter3")
            onNodeWithText("Import").performClick()
            waitForText("Wrong password.")
            onNodeWithText("Password").performTextReplacement("hunter2")
            onNodeWithText("Import").performClick()
            waitForText("Alice")
            onNodeWithText("Restore a backup").assertDoesNotExist()
            old.profiles.close()
            app.profiles.close()
        }

    @Test
    fun dataFromAnotherPhoneGoesOnlyOnceTheUserConfirms() =
        runAppTest {
            val old = PhoneApp(TestPhone(tempDirectory(), "Old"), mutableListOf())
            waitInRealTime { old.profiles.shown.value.state.value.loaded }
            old.profiles.close()
            val new = TestPhone(tempDirectory(), "New")
            old.phone.root.copyRecursively(new.root, overwrite = true)
            val app = PhoneApp(new, mutableListOf())
            setContent { App(app.profiles, app, app.navigator) }
            waitForText("Start fresh")
            onNodeWithText("Start fresh").performClick()
            onNodeWithText("Cancel").performClick()
            onNodeWithText("Start fresh").performClick()
            assertTrue(app.profiles.shown.value.state.value.locked)
            onNodeWithText("Delete").performClick()
            waitForText("Set your name")
            assertEquals(1, app.profiles.clients.value.size)
            app.profiles.close()
        }

    @Test
    fun aTappedQuoteWithoutItsMessageSaysSo() =
        runComposeUiTest {
            setContent { Page(TestPlatform()) { QuoteList(listOf("hello", "> gone\nanswer")) } }
            onNodeWithText("gone").performClick()
            onNodeWithText("Original not found").assertIsDisplayed()
        }

    @Test
    fun aTappedQuoteShowsItsMessage() =
        runComposeUiTest {
            val all = listOf("first") + (1..40).map { "message $it" } + "> first\nanswer"
            setContent { Page(TestPlatform()) { QuoteList(all) } }
            // The original is far up and not composed yet. Only the quote is.
            onNode(message("first")).assertDoesNotExist()
            onNode(quoted("first")).performClick()
            onNode(message("first")).assertIsDisplayed()
        }

    @Test
    fun aTappedQuoteFlashesTheBubbleOfItsMessage() =
        runComposeUiTest {
            setContent { Page(TestPlatform()) { Box(Modifier.size(400.dp, 600.dp)) { QuoteList(numbered("> message 78\nanswer")) } } }
            mainClock.autoAdvance = false
            onNode(quoted("message 78")).performClick()
            mainClock.advanceTimeBy(FLASHING_MILLIS)
            val flashing = onNode(isSelected())
            flashing.assert(hasText("message 78"))
            assertTrue(flashing.getBoundsInRoot().width < 200.dp, "${flashing.getBoundsInRoot()}")
            mainClock.autoAdvance = true
            onNode(isSelected()).assertDoesNotExist()
        }

    @Test
    fun aTappedQuoteLeavesItsMessageWhereItIsIfAllOfItShows() =
        runComposeUiTest {
            setContent { Page(TestPlatform()) { Box(Modifier.size(400.dp, 600.dp)) { QuoteList(numbered("> message 78\nanswer")) } } }
            val original = onNode(message("message 78"))
            val before = original.getBoundsInRoot()
            onNode(quoted("message 78")).performClick()
            waitForIdle()
            assertEquals(before, original.getBoundsInRoot())
        }

    @Test
    fun aTappedQuoteShowsItsMessageInTheMiddle() =
        runComposeUiTest {
            setContent { Page(TestPlatform()) { Box(Modifier.size(400.dp, 600.dp)) { QuoteList(numbered("> message 30\nanswer")) } } }
            onNode(quoted("message 30")).performClick()
            waitForIdle()
            val shown = onNode(message("message 30")).getBoundsInRoot()
            assertTrue(abs(((shown.top + shown.bottom) / 2 - 300.dp).value) < 30, "$shown")
        }

    private fun numbered(last: String) = (1..80).map { "message $it" } + last

    /** In a [QuoteList], the quote of [text] in another message. */
    private fun quoted(text: String) = hasText(text) and hasAnyAncestor(hasClickAction())

    /** In a [QuoteList], the message [text] itself. */
    private fun message(text: String) = hasText(text) and !hasAnyAncestor(hasClickAction())

    @Test
    fun aTappedQuoteLoadsOlderMessagesForItsMessage() =
        runComposeUiTest {
            // With this many messages, the list does not load older ones by itself.
            val newer = (1..40).map { "message $it" } + "> first\nanswer"
            var all by mutableStateOf(newer)
            setContent { Page(TestPlatform()) { QuoteList(all, hasOlder = all == newer) { all = listOf("first") + newer } } }
            assertEquals(newer, all)
            onNode(quoted("first")).performClick()
            onNode(message("first")).assertIsDisplayed()
        }

    @Test
    fun aProfileShowsNothingOfItsOwnBeforeItsRead() =
        runComposeUiTest {
            var state by mutableStateOf(ClientState())
            setContent {
                Page(
                    TestPlatform(),
                ) { Panes(state, recording(mutableListOf()), profiles(), TestPlatform(), Navigator(), Page.Chats) {} }
            }
            onNodeWithText("No chats yet").assertDoesNotExist()
            onNodeWithText("Set your name").assertDoesNotExist()
            state = ClientState(loaded = true)
            onNodeWithText("No chats yet").assertIsDisplayed()
        }

    @Test
    fun aChatMovingToTheTopShowsIfTheListWasAtTheTop() =
        runComposeUiTest {
            var state by mutableStateOf(ClientState(friends = (1..40).map { chatted(it, time = 100L - it) }, loaded = true))
            setContent { PhoneChatList(state) }
            onNodeWithText("Friend 1").assertIsDisplayed()
            state = state.copy(friends = state.friends.map { if (it.name == "Friend 5") chatted(5, time = 200) else it })
            onNodeWithText("Friend 5").assertIsDisplayed()
        }

    @Test
    fun aChatMovingToTheTopLeavesAScrolledListWhereItWas() =
        runComposeUiTest {
            var state by mutableStateOf(ClientState(friends = (1..40).map { chatted(it, time = 100L - it) }, loaded = true))
            setContent { PhoneChatList(state) }
            onNode(hasScrollAction()).performScrollToNode(hasText("Friend 30"))
            state = state.copy(friends = state.friends.map { if (it.name == "Friend 5") chatted(5, time = 200) else it })
            onNodeWithText("Friend 30").assertIsDisplayed()
        }

    /** The chat list of [state] on a phone-sized screen. */
    @Composable
    private fun PhoneChatList(state: ClientState) =
        Page(TestPlatform()) {
            Box(Modifier.size(400.dp, 600.dp)) { ChatList(state, recording(mutableListOf()), TestPlatform(), Navigator(), wide = false) {} }
        }

    /** Friend [n], with the last message at [time]. */
    private fun chatted(
        n: Int,
        time: Long,
    ): Friend {
        val key = FriendKey.numbered(n)
        val last = Message(MessageId(n.toLong()), key, outgoing = false, action = false, text = "hi", time = time, delivered = true)
        return Friend(key, "Friend $n", "", ToxUserStatus.NONE, ToxConnection.UDP, false, 0, last, null)
    }

    @Test
    fun theChatListKeepsItsPlaceAfterAChat() =
        runComposeUiTest {
            val friends =
                (1..40).map {
                    Friend(FriendKey.numbered(it), "Friend $it", "", ToxUserStatus.NONE, ToxConnection.UDP, false, 0, null, null)
                }
            val state = ClientState(friends = friends, loaded = true)
            val navigator = Navigator()
            val client = recording(mutableListOf())
            val profiles = profiles()
            setContent {
                Page(TestPlatform()) {
                    Box(Modifier.size(400.dp, 600.dp)) {
                        Panes(state, client, profiles, TestPlatform(), navigator, navigator.current) {}
                    }
                }
            }
            onNode(hasScrollAction()).performScrollToNode(hasText("Friend 30"))
            onNodeWithText("Friend 30").performClick()
            waitForIdle()
            navigator.back()
            onNodeWithText("Friend 30").assertIsDisplayed()
        }

    @Test
    fun aQuoteSaysWhoWroteItsMessageIfItFindsIt() =
        runComposeUiTest {
            setContent { Page(TestPlatform()) { QuoteList(listOf("hello there", "> hello there\nhi", "> nobody said this\nok")) } }
            onNodeWithText("Writer of hello there").assertIsDisplayed()
            onAllNodesWithText("Writer of", substring = true).assertCountEquals(1)
        }

    @Test
    fun aQuoteIsFromTheNearestMessageItQuotesWhole() {
        val all = listOf("a cat", "cat", "x", "> cat\nyes")
        val messages =
            Messages(all.indices.toList(), { "$it" }, { 0L }, { "us" }, { "us" }) { MessageUse(all[it], null, Reply("us", all[it])) }
        assertEquals(Sought.At("1"), messages.seek("3", "cat", limit = 100, hasOlder = false))
        assertEquals(Sought.At("0"), messages.seek("3", "a cat", limit = 100, hasOlder = false))
        assertEquals(Sought.Nowhere, messages.seek("3", "a cat", limit = 2, hasOlder = false))
        assertEquals(Sought.Older, messages.seek("3", "dog", limit = 100, hasOlder = true))
    }

    /**
     * A chat showing [all]. The author of a quote shows as "Writer of" and the original message. Tapping a quote
     * searches for the original.
     */
    @Composable
    private fun QuoteList(
        all: List<String>,
        hasOlder: Boolean = false,
        loadOlder: () -> Unit = {},
    ) {
        val conversation = remember { Conversation(Draft()) }
        MessageList(
            Messages(all, { it }, { 0L }, { "us" }, { "us" }) { MessageUse(it, null, Reply("us", unquoted(it))) },
            hasOlder = hasOlder,
            loadOlder = loadOlder,
            empty = "",
            seeking = conversation.seeking,
            sought = conversation::sought,
        ) { message, first, last, original ->
            val actions = conversation.actions(message, MessageUse(message, null, null), TestPlatform())
            BubbleFrame(outgoing = false, first, last, actions) { foreground, _ ->
                MessageText(message, foreground, null, { quote -> original(quote)?.let { "Writer of $it" } }, onQuote = actions.onQuote)
            }
        }
    }

    /** Wait for [done] in real time. The test clock doesn't wait for other threads, e.g. the ones that decode pictures. */
    private fun ComposeUiTest.waitInRealTime(done: () -> Boolean) {
        val end = System.currentTimeMillis() + WAIT_MILLIS
        while (!done()) {
            check(System.currentTimeMillis() < end) { "not done" }
            Thread.sleep(POLL_MILLIS)
            mainClock.advanceTimeByFrame()
        }
    }

    @Composable
    private fun Page(
        platform: Platform,
        content: @Composable () -> Unit,
    ) = CompositionLocalProvider(LocalPlatform provides platform) { MaterialTheme { content() } }

    private fun friend(last: Message?) = Friend(ECHO, "Echo", "", ToxUserStatus.NONE, ToxConnection.UDP, false, 0, last, null)

    /** A group named Club, of [kind]. */
    private fun group(
        n: Int,
        kind: GroupKind,
    ) = Group(
        GroupId.numbered(n),
        "Club",
        "",
        ToxGroupPrivacyState.PRIVATE,
        true,
        emptyList(),
        ToxGroupRole.USER,
        "",
        0,
        false,
        0,
        null,
        null,
        kind = kind,
    )

    private val directories = mutableListOf<File>()

    private fun tempDirectory() = createTempDirectory("ktox-pages").toFile().also(directories::add)

    @AfterTest
    fun cleanUp() {
        directories.forEach { it.deleteRecursively() }
    }

    private fun profiles() = Profiles(tempDirectory(), TestPlatform(), emptyList())

    /** A client that records the name and arguments of each call. */
    private fun recording(
        calls: MutableList<String>,
        arguments: MutableList<List<Any?>> = mutableListOf(),
    ) = Proxy.newProxyInstance(Client::class.java.classLoader, arrayOf(Client::class.java)) { _, method, args ->
        calls += method.name.substringBefore('-')
        arguments += args.orEmpty().toList()
        when {
            // The JVM return type is `Object` instead of `List`, because `groupHistory` is a suspend
            // function.
            method.name.startsWith("groupHistory") -> emptyList<GroupMessage>()

            method.returnType == CallLine::class.java -> CallLine()

            method.returnType == Boolean::class.javaPrimitiveType -> false

            method.returnType == List::class.java -> emptyList<Any>()

            else -> null
        }
    } as Client

    /** Build a fake client containing [calls]. We invoke [called] with the video flag on new calls. */
    private fun client(
        calls: List<Message>,
        called: (Boolean) -> Unit,
    ) = Proxy.newProxyInstance(Client::class.java.classLoader, arrayOf(Client::class.java)) { _, method, args ->
        when (method.name.substringBefore('-')) {
            "getLine" -> LINE
            "getId" -> 1
            "getCallVideo" -> VIDEO
            "calls" -> calls
            "call" -> called(args[1] as Boolean)
            else -> if (method.returnType == Boolean::class.javaPrimitiveType) false else null
        }
    } as Client

    private companion object {
        /** Swipe distance that starts a reply. */
        const val SWIPE = 300f
        const val WAIT_MILLIS = 30_000L
        const val POLL_MILLIS = 10L

        /** Some time into the flash after a tap on a quote. */
        const val FLASHING_MILLIS = 300L
        val ECHO = FriendKey.numbered(2)
        val BOB = FriendKey.numbered(3)
        val LINE = CallLine()
        val VIDEO = CallVideo()
    }
}
