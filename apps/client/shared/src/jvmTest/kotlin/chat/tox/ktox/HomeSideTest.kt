package chat.tox.ktox

import chat.tox.sync.Bytes
import chat.tox.sync.ChatId
import chat.tox.sync.Content
import chat.tox.sync.DeviceInfo
import chat.tox.sync.GraphId
import chat.tox.sync.PublicKey
import im.tox.tox4j.core.enums.ToxGroupPrivacyState
import im.tox.tox4j.core.enums.ToxGroupRole
import java.io.File
import java.lang.reflect.Proxy
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class HomeSideTest {
    private val dir = createTempDirectory("ktox-home-side").toFile()

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun aGroupFileFromBeforeTheFirstDeviceIsAFileForTheDevices() {
        val group =
            Group(
                GroupId.numbered(9),
                "Club",
                "",
                ToxGroupPrivacyState.PRIVATE,
                true,
                emptyList(),
                ToxGroupRole.FOUNDER,
                "",
                0,
                false,
                0,
                null,
                null,
            )
        val picture = File(dir, "cat.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val client =
            Proxy.newProxyInstance(
                HomeClient::class.java.classLoader,
                arrayOf(HomeClient::class.java),
            ) { _, _, _ -> null } as HomeClient
        Store(File(dir, "chats.db").path, TestPlatform()::openDatabase).use { store ->
            store.addGroupMessage(
                GroupMessage(
                    GroupMessageId(0),
                    group.id,
                    null,
                    "Me",
                    true,
                    false,
                    false,
                    "",
                    0,
                    true,
                    file = FileTransfer(picture.name, 3, FileState.DONE, 3, picture),
                ),
            )
            val me = PublicKey(Bytes.of(ByteArray(32) { 1 }))
            HomeSide(client, store, Home(me, store) { _, _ -> }) {
                DeviceInfo("kTox", "", "", emptyList())
            }.backfill(ClientState(groups = listOf(group)))

            val written = store.eventsByRank(GraphId.chat(ChatId.Group(group.id.bytes))).map { it.event.content }
            assertEquals(listOf(Content.File::class, Content.FileEnded::class), written.map { it::class })
            assertEquals("cat.png", (written[0] as Content.File).name)
        }
    }
}
