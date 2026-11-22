@file:OptIn(ExperimentalMaterial3Api::class)

package chat.tox.ktox.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import chat.tox.ktox.Client
import chat.tox.ktox.ClientState
import chat.tox.ktox.Draft
import chat.tox.ktox.FileTransfer
import chat.tox.ktox.GroupKind
import chat.tox.ktox.PickedFile
import chat.tox.ktox.Platform
import chat.tox.ktox.Recipient
import chat.tox.ktox.Reply
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/** A message forwarded to another chat: text or a file. */
internal sealed interface Forward {
    data class Text(
        val text: String,
    ) : Forward

    /** Only friends and groups take files: conferences have no file transfers. */
    data class File(
        val file: FileTransfer,
    ) : Forward
}

/** The actions a message allows besides selection and info. Null fields mark the ones it doesn't allow. */
internal class MessageUse(
    /** The text as it's shown, which a copy gets. */
    val copy: String?,
    val forward: Forward?,
    /** The quote for a reply to it. */
    val reply: Reply?,
    /** The recipient of a reply to a private message. */
    val replyTo: Recipient? = null,
    /** Whether [copy] names the author already, like an action. */
    val named: Boolean = false,
)

/** The state of a chat page besides the messages: the draft, and the selected messages. */
@Stable
internal class Conversation(
    draft: Draft,
) {
    var text by mutableStateOf(draft.text)
    var reply by mutableStateOf(draft.reply)
    var to by mutableStateOf(draft.to)

    /** The message field, which answering a message goes to. */
    val field = FocusRequester()

    /** The keys of the selected messages. */
    var selected by mutableStateOf(emptySet<String>())

    /** Messages to forward to a chat the user picks. */
    var forwarding by mutableStateOf<List<Forward>?>(null)

    /** A picked picture to preview before sending. */
    var picture by mutableStateOf<PickedFile?>(null)

    /** A tapped quote. The list clears this after searching for the original. */
    var seeking by mutableStateOf<Seek?>(null)

    /** The key of the message shown in the info dialog. */
    var info by mutableStateOf<String?>(null)

    /** Whether the device is finding where it is, to send that. */
    var locating by mutableStateOf(false)

    /** Whether it couldn't. */
    var lost by mutableStateOf(false)

    val draft: Draft get() = Draft(text, reply, to)

    val selecting: Boolean get() = selected.isNotEmpty()

    /** Answers [reply], to [to] alone after a private message. */
    fun answer(
        reply: Reply,
        to: Recipient?,
    ) {
        this.reply = reply
        if (to != null) this.to = to
        field.requestFocus()
    }

    fun toggle(key: String) {
        selected = if (key in selected) selected - key else selected + key
    }

    companion object {
        /** Keeps the draft while Android makes the page anew, as when the phone turns. */
        val saver =
            Saver<Conversation, List<String?>>(
                save = { listOf(it.text, it.reply?.name, it.reply?.text, it.to?.key, it.to?.name) },
                restore = { (text, name, reply, to, toName) ->
                    Conversation(
                        Draft(text.orEmpty(), reply?.let { Reply(name.orEmpty(), it) }, to?.let { Recipient(it, toName.orEmpty()) }),
                    )
                },
            )
    }
}

/** The state of the page for [chat], starting from the stored [draft]. */
@Composable
internal fun rememberConversation(
    chat: String,
    draft: Draft?,
): Conversation = rememberSaveable(chat, saver = Conversation.saver) { Conversation(draft ?: Draft()) }

/** Keeps the draft with [save] a moment after each change, and on leaving the chat. Back clears a selection first. */
@Composable
internal fun KeepDraft(
    conversation: Conversation,
    navigator: Navigator,
    save: (Draft) -> Unit,
) {
    val saving by rememberUpdatedState(save)
    LaunchedEffect(conversation) {
        snapshotFlow { conversation.draft }.collect {
            delay(DRAFT_SAVE_MILLIS)
            saving(it)
        }
    }
    DisposableEffect(conversation) { onDispose { saving(conversation.draft) } }
    val selecting = conversation.selecting
    DisposableEffect(conversation, selecting) {
        val close = { conversation.selected = emptySet() }
        if (selecting) navigator.closeFirst = close
        onDispose { if (navigator.closeFirst === close) navigator.closeFirst = null }
    }
}

/** Bubble actions for long presses, swipes, and taps during a selection. */
internal class BubbleActions(
    /** Null while none is selected; else whether this one is, which a tap changes. */
    val selected: Boolean?,
    val onSelect: () -> Unit,
    val onReply: (() -> Unit)?,
    val onForward: (() -> Unit)?,
    val onCopy: (() -> Unit)?,
    val onInfo: () -> Unit,
    /** Shows the original of a quote in this message. Null while selecting. */
    val onQuote: ((String) -> Unit)? = null,
)

/** A tap on [quote] in the message with key [from]. This is not a data class, so tapping the same quote again searches again. */
internal class Seek(
    val from: String,
    val quote: String,
)

/** The actions of the bubble of a message with [key], which can be used as [use] says. */
internal fun Conversation.actions(
    key: String,
    use: MessageUse,
    platform: Platform,
) = BubbleActions(
    selected = if (selecting) key in selected else null,
    onSelect = { toggle(key) },
    onReply = use.reply?.let { reply -> { answer(reply, use.replyTo) } },
    onForward = use.forward?.let { forward -> { forwarding = listOf(forward) } },
    onCopy = use.copy?.let { text -> { platform.copy(text) } },
    onInfo = { info = key },
    onQuote = if (selecting) null else { quote -> seeking = Seek(key, quote) },
)

/** The items of a bubble menu, one for each action the message allows. */
@Composable
internal fun MessageMenuItems(
    actions: BubbleActions,
    close: () -> Unit,
) {
    @Composable
    fun Item(
        label: String,
        icon: androidx.compose.ui.graphics.vector.ImageVector,
        action: (() -> Unit)?,
    ) {
        if (action == null) return
        DropdownMenuItem(
            text = { Text(label) },
            leadingIcon = { Icon(icon, null) },
            onClick = {
                close()
                action()
            },
        )
    }
    Item("Reply", MessageIcons.Reply, actions.onReply)
    Item("Forward", MessageIcons.Forward, actions.onForward)
    Item("Copy", MessageIcons.ContentCopy, actions.onCopy)
    Item("Select", MessageIcons.CheckCircleOutline, actions.onSelect)
    Item("Info", Icons.Default.Info, actions.onInfo)
}

/** The top bar during a selection: the count, and the actions for all the selected messages. */
@Composable
internal fun <M> SelectionBar(
    conversation: Conversation,
    messages: Messages<M>?,
    platform: Platform,
) {
    val chosen = messages?.all.orEmpty().filter { messages!!.key(it) in conversation.selected }
    val uses = chosen.map { messages!!.use(it) }
    TopAppBar(
        navigationIcon = {
            IconButton(
                onClick = { conversation.selected = emptySet() },
            ) { Icon(Icons.Default.Close, "Clear the selection") }
        },
        title = { Text("${chosen.size} selected") },
        actions = {
            IconButton(
                onClick = {
                    val copies = chosen.zip(uses).filter { it.second.copy != null }
                    platform.copy(
                        copies.joinToString("\n") { (message, use) ->
                            if (copies.size == 1 || use.named) use.copy!! else "${messages!!.author(message)}: ${use.copy}"
                        },
                    )
                    conversation.selected = emptySet()
                },
                enabled = uses.any { it.copy != null },
            ) { Icon(MessageIcons.ContentCopy, "Copy") }
            IconButton(
                onClick = {
                    conversation.forwarding = uses.mapNotNull { it.forward }
                    conversation.selected = emptySet()
                },
                enabled = uses.isNotEmpty() && uses.all { it.forward != null },
            ) { Icon(MessageIcons.Forward, "Forward") }
        },
    )
}

/** Lets the user choose chats to forward the messages to. Nothing is sent until the user presses Send. */
@Composable
internal fun ForwardDialog(
    conversation: Conversation,
    state: ClientState,
    client: Client,
) {
    val forwarding = conversation.forwarding ?: return
    var chosen by remember(forwarding) { mutableStateOf(emptySet<Page.Conversation>()) }
    val files = forwarding.any { it is Forward.File }
    val chats =
        (
            state.friends.map { Triple(it.last?.time, it.displayName, Page.Chat(it.key)) } +
                state.groups.filter { !files || it.kind == GroupKind.GROUP }.map {
                    Triple(
                        it.last?.time,
                        it.displayName,
                        Page.Group(it.id),
                    )
                }
        ).sortedByDescending { it.first ?: 0L }
    AlertDialog(
        onDismissRequest = { conversation.forwarding = null },
        title = { Text("Forward to") },
        text = {
            LazyColumn(Modifier.heightIn(max = FORWARD_LIST_HEIGHT)) {
                items(chats, key = { it.third.toString() }) { (_, name, page) ->
                    val on = page in chosen
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .toggleable(on) { chosen = if (it) chosen + page else chosen - page }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(on, null)
                        Spacer(Modifier.width(8.dp))
                        when (page) {
                            is Page.Chat -> {
                                val friend = state.friends.first { it.key == page.friend }
                                Avatar(friend.key.hex, name, size = 36.dp, picture = friend.avatar)
                            }

                            is Page.Group -> {
                                GroupAvatar(state.groups.first { it.id == page.group }, size = 36.dp)
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (page is Page.Group &&
                                state.groups
                                    .first { it.id == page.group }
                                    .kind.conference
                            ) {
                                Text(
                                    "Conference",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                conversation.forwarding = null
                for ((_, _, page) in chats) if (page in chosen) client.forward(forwarding, page)
            }, enabled = chosen.isNotEmpty()) { Text("Send") }
        },
        dismissButton = { TextButton(onClick = { conversation.forwarding = null }) { Text("Cancel") } },
    )
}

/** Shows a picked picture at full size with Send and Cancel buttons. */
@Composable
internal fun PicturePreview(
    conversation: Conversation,
    platform: Platform,
    onSend: (PickedFile) -> Unit,
) {
    val picked = conversation.picture ?: return
    // Null while decoding. A failed or null result means the file is not a picture.
    val image by produceState<Result<ImageBitmap?>?>(null, picked) {
        value =
            withContext(Dispatchers.IO) {
                runCatching {
                    val copy = File.createTempFile("picked", null)
                    try {
                        picked.open().use { input -> copy.outputStream().use { input.copyTo(it) } }
                        platform.decodeImage(copy, PREVIEW_SIZE)
                    } finally {
                        copy.delete()
                    }
                }
            }
    }
    // Read this outside the dialog. In desktop tests, the dialog did not update when only the dialog read it.
    val decoded = image
    Dialog({ conversation.picture = null }, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Color.Black, contentColor = Color.White) {
            Box {
                val shown = decoded?.getOrNull()
                when {
                    shown != null -> Image(shown, picked.name, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                    decoded == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                    else -> Text("This isn't a picture.", Modifier.align(Alignment.Center))
                }
                IconButton(onClick = { conversation.picture = null }, Modifier.align(Alignment.TopStart).padding(8.dp)) {
                    Icon(Icons.Default.Close, "Cancel")
                }
                FloatingActionButton(
                    onClick = {
                        conversation.picture = null
                        onSend(picked)
                    },
                    Modifier.align(Alignment.BottomEnd).padding(24.dp),
                ) { Icon(Icons.AutoMirrored.Filled.Send, "Send") }
            }
        }
    }
}

/** Sends [messages] to the chat of [to]. Files go to friends only. */
private fun Client.forward(
    messages: List<Forward>,
    to: Page.Conversation,
) {
    for (message in messages) {
        when (to) {
            is Page.Chat -> {
                when (message) {
                    is Forward.Text -> send(to.friend, message.text)
                    is Forward.File -> sendFile(to.friend, PickedFile(message.file.name) { message.file.file.inputStream() })
                }
            }

            is Page.Group -> {
                when (message) {
                    is Forward.Text -> sendGroupMessage(to.group, message.text)
                    is Forward.File -> sendGroupFile(to.group, PickedFile(message.file.name) { message.file.file.inputStream() })
                }
            }
        }
    }
}

/** The info of a message, as [rows] of a label and a value. Keys in it can be selected and copied. */
@Composable
internal fun MessageInfoDialog(
    rows: List<Pair<String, String>>,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Message info") },
        text = {
            SelectionContainer {
                Column {
                    for ((label, value) in rows) {
                        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        Text(value, Modifier.padding(bottom = 12.dp))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

/** The day and time of [time], for message info. */
internal fun dayAndTime(time: Long): String = "${dayHeading(day(time))}, ${clock(time)}"

/** Saves a draft this long after the last change. */
private const val DRAFT_SAVE_MILLIS = 500L

/** The maximum width and height of a picture preview, in pixels. */
private const val PREVIEW_SIZE = 2048

/** The forward dialog's list scrolls beyond this. */
private val FORWARD_LIST_HEIGHT = 400.dp
