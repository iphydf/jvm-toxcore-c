@file:OptIn(ExperimentalMaterial3Api::class)

package chat.tox.ktox.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.key
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.tox.ktox.Client
import chat.tox.ktox.ClientState
import chat.tox.ktox.FileState
import chat.tox.ktox.FileTransfer
import chat.tox.ktox.FriendKey
import chat.tox.ktox.Message
import chat.tox.ktox.Reply
import chat.tox.ktox.callText
import chat.tox.ktox.emojiOnly
import chat.tox.ktox.isImage
import chat.tox.ktox.location
import chat.tox.ktox.preview
import chat.tox.ktox.shownText
import chat.tox.ktox.unquoted
import im.tox.tox4j.core.enums.ToxUserStatus

@Composable
fun ChatPage(
    key: FriendKey,
    state: ClientState,
    client: Client,
    navigator: Navigator,
    wide: Boolean,
) {
    val friend = state.friends.firstOrNull { it.key == key }
    val chat = state.chat?.takeIf { it.friend == key }
    TimedOpening(key, loaded = chat != null)
    val name = friend?.displayName ?: key.short
    val platform = LocalPlatform.current
    val conversation = rememberConversation("friend ${key.hex}", friend?.draft)
    KeepDraft(conversation, navigator) { client.setDraft(key, it) }
    val self = state.profile.name.ifEmpty { "You" }
    val author = { m: Message -> if (m.outgoing) self else name }
    val messages =
        chat?.let {
            Messages(it.messages, { m -> "${m.id.value}" }, Message::time, { m -> "${m.outgoing}" }, author, { m ->
                m.use(
                    author(m),
                    friend?.hideAfterZero == true,
                )
            })
        }
    Scaffold(
        topBar = {
            if (conversation.selecting) {
                SelectionBar(conversation, messages, platform)
            } else {
                TopAppBar(
                    navigationIcon = {
                        if (!wide) IconButton(onClick = { navigator.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                    },
                    title = {
                        Row(
                            Modifier.clip(MaterialTheme.shapes.medium).clickable { navigator.push(Page.Friend(key)) }.padding(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Avatar(key.hex, name, size = 38.dp, friend?.connection, friend?.status ?: ToxUserStatus.NONE, friend?.avatar)
                            Spacer(Modifier.width(12.dp))
                            Column {
                                Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (friend != null) {
                                    val colors = MaterialTheme.colorScheme
                                    Text(
                                        friend.subtitle(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (friend.typing) colors.primary else colors.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    },
                    actions = {
                        val canCall = canCall(friend, state, client)
                        IconButton(
                            onClick = { platform.askForCall(video = false) { client.call(key, video = false) } },
                            enabled = canCall,
                        ) {
                            Icon(Icons.Default.Call, "Call $name")
                        }
                        if (platform.cameras > 0) {
                            IconButton(
                                onClick = { platform.askForCall(video = true) { client.call(key, video = true) } },
                                enabled = canCall,
                            ) {
                                Icon(CallIcons.Videocam, "Video call $name")
                            }
                        }
                        IconButton(onClick = { navigator.push(Page.Friend(key)) }) { Icon(Icons.Default.Info, "About $name") }
                    },
                )
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
            MessageList(
                messages,
                hasOlder = chat?.hasOlder == true,
                loadOlder = client::loadOlder,
                empty = "Say hello to $name.",
                modifier = Modifier.weight(1f).fillMaxWidth(),
                seeking = conversation.seeking,
                sought = conversation::sought,
                menu = conversation.menu,
            ) { message, first, last, original ->
                val actions = conversation.actions(messages!!.key(message), messages.use(message), platform)
                MessageBubble(
                    message,
                    first,
                    last,
                    name,
                    state.progress[message.id],
                    client,
                    actions,
                    { quote -> original(quote)?.let { if (it.outgoing) "You" else name } },
                    friend?.hideAfterZero == true,
                )
            }
            if (!conversation.selecting) {
                MessageField(
                    conversation,
                    onSend = { text, action -> client.send(key, text, action) },
                    onTyping = { client.setTyping(key, it) },
                    attachments =
                        attachments(
                            platform,
                            conversation,
                            onFile = { client.sendFile(key, it) },
                        ) {
                            client.send(key, it.text)
                        },
                )
            }
        }
    }
    ForwardDialog(conversation, state, client)
    PicturePreview(conversation, platform) { client.sendFile(key, it, picture = true) }
    conversation.info?.let { info ->
        chat?.messages?.firstOrNull { "${it.id.value}" == info }?.let { message ->
            MessageInfoDialog(message.info(name, key)) { conversation.info = null }
        }
    }
}

/** Get the text to copy, forward and reply with for [this]. If [hideAfterZero], we drop the text after a zero byte. */
private fun Message.use(
    author: String,
    hideAfterZero: Boolean,
): MessageUse {
    val file = file
    val text = shownText(text, hideAfterZero)
    val shown = if (action) "* $author $text" else text
    return when {
        call != null -> {
            MessageUse(copy = null, forward = null, reply = null)
        }

        file != null -> {
            MessageUse(
                null,
                if (file.state ==
                    FileState.DONE
                ) {
                    Forward.File(file)
                } else {
                    null
                },
                Reply(author, preview(hideAfterZero = false)),
            )
        }

        else -> {
            MessageUse(shown, Forward.Text(shown), Reply(author, unquoted(shown)), named = action)
        }
    }
}

/** Get the rows of message info for [this], in the chat with [name] and [key]. */
private fun Message.info(
    name: String,
    key: FriendKey,
): List<Pair<String, String>> =
    buildList {
        val file = file
        if (call != null) add("Call" to callText())
        if (file != null) add("File" to "${file.name}, ${fileSize(file.size)}")
        if (outgoing) {
            add("Sent" to dayAndTime(time))
            if (call == null && file == null) add("Delivered" to if (delivered) "Yes" else "Not yet")
        } else {
            add("Received" to dayAndTime(time))
            add("From" to "$name\n${key.hex}")
        }
    }

@Composable
private fun MessageBubble(
    message: Message,
    first: Boolean,
    last: Boolean,
    name: String,
    progress: Long?,
    client: Client,
    actions: BubbleActions,
    quoteAuthor: (String) -> String?,
    hideAfterZero: Boolean,
) {
    val file = message.file
    val picture = file?.state == FileState.DONE && file.isImage
    val text = shownText(message.text, hideAfterZero)
    val place = if (message.call == null && file == null && !message.action) location(message.text) else null
    val big = message.call == null && file == null && !message.action && emojiOnly(text)
    BubbleFrame(message.outgoing, first, last, actions, tight = picture, bare = big) { foreground, saysWhen ->
        when {
            message.call != null -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (message.call.video) CallIcons.Videocam else Icons.Default.Call, null, Modifier.size(18.dp), tint = foreground)
                    Spacer(Modifier.width(8.dp))
                    Text(message.callText(), color = foreground, style = MaterialTheme.typography.bodyLarge)
                }
                StampUnder(stamp(message.time, foreground, saysWhen))
            }

            file == null -> {
                val delivery =
                    when {
                        !message.outgoing || message.refused != null -> null
                        message.delivered -> Delivery.DELIVERED
                        message.sent -> Delivery.SENT
                        else -> Delivery.PENDING
                    }
                if (place != null) {
                    LocationCard(place, foreground)
                    StampUnder(stamp(message.time, foreground, saysWhen, delivery))
                    message.refused?.let { Refusal(it, foreground) }
                    return@BubbleFrame
                }
                MessageText(
                    if (message.action) "* ${if (message.outgoing) "You" else name} $text" else text,
                    foreground,
                    stamp(message.time, foreground, saysWhen, delivery),
                    quoteAuthor,
                    fontStyle = if (message.action) FontStyle.Italic else FontStyle.Normal,
                    big = big,
                    onQuote = actions.onQuote,
                )
                message.refused?.let { Refusal(it, foreground) }
            }

            picture -> {
                Picture(file)
                StampUnder(stamp(message.time, foreground, saysWhen), Modifier.padding(end = 4.dp))
            }

            else -> {
                val controls =
                    FileControls(
                        accept = { client.acceptFile(message) },
                        cancel = { client.cancelFile(message) },
                        pause = { client.pauseFile(message) },
                        resume = { client.resumeFile(message) },
                    )
                FileCard(message.id, message.outgoing, file, progress ?: file.done, foreground, controls)
                StampUnder(stamp(message.time, foreground, saysWhen))
                message.refused?.let { Refusal(it, foreground) }
            }
        }
    }
}

/** A picture in the chat. Clicking it opens the file. */
@Composable
internal fun Picture(file: FileTransfer) {
    val platform = LocalPlatform.current
    val image = rememberImage(file.file, file.file.path, PICTURE_PIXELS)
    if (image == null) {
        Box(Modifier.size(PICTURE_WIDTH, PICTURE_WIDTH * 3 / 4))
        return
    }
    Image(
        image,
        file.name,
        Modifier
            .padding(bottom = 4.dp)
            .widthIn(max = PICTURE_WIDTH)
            .heightIn(max = PICTURE_WIDTH)
            .clip(RoundedCornerShape(10.dp))
            .clickable { platform.open(file.file, file.name) },
        contentScale = ContentScale.Fit,
    )
}

/** Actions on a file in a chat. Files without [pause] can't be paused. */
internal class FileControls(
    val accept: () -> Unit,
    val cancel: () -> Unit,
    val pause: (() -> Unit)? = null,
    val resume: (() -> Unit)? = null,
)

/** Display a file card with name, size, progress and buttons. */
@Composable
internal fun FileCard(
    key: Any,
    outgoing: Boolean,
    file: FileTransfer,
    done: Long,
    foreground: Color,
    controls: FileControls,
) {
    val platform = LocalPlatform.current
    var saved by remember(key) { mutableStateOf<String?>(null) }
    val buttons = ButtonDefaults.textButtonColors(contentColor = foreground)
    Column(Modifier.widthIn(min = 220.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(40.dp).background(foreground.copy(alpha = 0.15f), RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    file.name
                        .substringAfterLast('.', "")
                        .take(4)
                        .uppercase()
                        .ifEmpty { "FILE" },
                    color = foreground,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            Spacer(Modifier.width(10.dp))
            Column {
                Text(
                    file.name,
                    color = foreground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    when (file.state) {
                        FileState.OFFERED -> if (outgoing) "${fileSize(file.size)}, waiting" else fileSize(file.size)
                        FileState.ACTIVE -> "${fileSize(done)} of ${fileSize(file.size)}"
                        FileState.DONE -> saved?.let { "Saved in $it" } ?: fileSize(file.size)
                        FileState.CANCELLED -> "${fileSize(file.size)}, cancelled"
                        FileState.PAUSED -> "${fileSize(done)} of ${fileSize(file.size)}, paused"
                    },
                    color = foreground.copy(alpha = 0.75f),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        if (file.state == FileState.ACTIVE || file.state == FileState.PAUSED) {
            LinearProgressIndicator(
                progress = { if (file.size > 0) done.toFloat() / file.size else 0f },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                color = foreground,
                trackColor = foreground.copy(alpha = 0.2f),
            )
        }
        Row(Modifier.align(Alignment.End)) {
            when (file.state) {
                FileState.OFFERED if !outgoing -> {
                    TextButton(onClick = controls.cancel, colors = buttons) { Text("Decline") }
                    TextButton(onClick = controls.accept, colors = buttons) { Text("Accept") }
                }

                FileState.OFFERED -> {
                    TextButton(onClick = controls.cancel, colors = buttons) { Text("Cancel") }
                }

                FileState.ACTIVE -> {
                    controls.pause?.let { TextButton(onClick = it, colors = buttons) { Text("Pause") } }
                    TextButton(onClick = controls.cancel, colors = buttons) { Text("Cancel") }
                }

                FileState.PAUSED -> {
                    controls.resume?.let { TextButton(onClick = it, colors = buttons) { Text("Resume") } }
                    TextButton(onClick = controls.cancel, colors = buttons) { Text("Cancel") }
                }

                FileState.DONE -> {
                    if (!outgoing) {
                        TextButton(onClick = { saved = platform.saveToDownloads(file.file, file.name) }, colors = buttons) { Text("Save") }
                    }
                    TextButton(onClick = { platform.open(file.file, file.name) }, colors = buttons) { Text("Open") }
                }

                FileState.CANCELLED -> {}
            }
        }
    }
}

/** Pictures in a chat are at most `PICTURE_WIDTH` wide. We decode them `PICTURE_PIXELS` pixels wide. */
private val PICTURE_WIDTH = 280.dp
private const val PICTURE_PIXELS = 720
