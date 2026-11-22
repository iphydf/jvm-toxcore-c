@file:OptIn(ExperimentalMaterial3Api::class)

package chat.tox.ktox.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.tox.ktox.Client
import chat.tox.ktox.ClientState
import chat.tox.ktox.FileState
import chat.tox.ktox.Friend
import chat.tox.ktox.Group
import chat.tox.ktox.GroupId
import chat.tox.ktox.GroupKind
import chat.tox.ktox.GroupMessage
import chat.tox.ktox.Peer
import chat.tox.ktox.Platform
import chat.tox.ktox.Recipient
import chat.tox.ktox.Relayed
import chat.tox.ktox.Reply
import chat.tox.ktox.SHORT_KEY
import chat.tox.ktox.emojiOnly
import chat.tox.ktox.isImage
import chat.tox.ktox.location
import chat.tox.ktox.relayed
import chat.tox.ktox.said
import chat.tox.ktox.shownText
import chat.tox.ktox.unquoted
import im.tox.tox4j.core.ToxCoreConstants
import im.tox.tox4j.core.enums.ToxGroupPrivacyState
import im.tox.tox4j.core.enums.ToxGroupRole
import kotlin.math.absoluteValue

@Composable
fun GroupPage(
    id: GroupId,
    to: Recipient?,
    state: ClientState,
    client: Client,
    navigator: Navigator,
    wide: Boolean,
) {
    val group = state.groups.firstOrNull { it.id == id }
    val chat = state.groupChat?.takeIf { it.group == id }
    val platform = LocalPlatform.current
    val conversation = rememberConversation("group ${id.hex}", group?.draft)
    KeepDraft(conversation, navigator) { client.setGroupDraft(id, it) }
    // Opened for a private message: set the recipient, then drop it from the page route.
    LaunchedEffect(to) {
        if (to != null) {
            conversation.to = to
            conversation.field.requestFocus()
            navigator.show(Page.Group(id))
        }
    }
    val self = state.profile.name.ifEmpty { "You" }
    val said = { m: GroupMessage -> if (m.outgoing) Relayed(self, m.text) else group?.said(m) ?: Relayed(m.peerName, m.text) }
    val messages =
        chat?.let {
            Messages(
                it.messages,
                { m -> "${m.id.value}" },
                GroupMessage::time,
                // Runs of relayed messages split by the relayed name.
                { m -> if (m.outgoing) "" else "${m.peerKey} ${group?.relayed(m)?.name.orEmpty()}" },
                { m -> said(m).name },
                { m -> m.use(said(m)) },
            )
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
                            Modifier.clip(MaterialTheme.shapes.medium).clickable { navigator.push(Page.GroupInfo(id)) }.padding(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (group != null) GroupAvatar(group, size = 38.dp)
                            Spacer(Modifier.width(12.dp))
                            Column {
                                Text(
                                    group?.displayName ?: id.hex.take(SHORT_KEY),
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (group != null) {
                                    Text(
                                        group.subtitle(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    },
                    actions = {
                        IconButton(onClick = { navigator.push(Page.GroupInfo(id)) }) { Icon(Icons.Default.Info, "About the group") }
                    },
                )
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
            MessageList(
                messages,
                hasOlder = chat?.hasOlder == true,
                loadOlder = client::loadOlderGroupMessages,
                empty = "No messages yet.",
                modifier = Modifier.weight(1f).fillMaxWidth(),
                seeking = conversation.seeking,
                sought = { conversation.seeking = null },
            ) { message, first, last ->
                val via = group?.relayed(message)?.let { message.peerName.ifEmpty { message.peerKey.take(SHORT_KEY) } }
                GroupBubble(
                    message,
                    said(message),
                    via,
                    first,
                    last,
                    conversation.actions(messages!!.key(message), messages.use(message), platform),
                    state.groupProgress[message.id],
                    client,
                )
            }
            if (group != null && !group.connected) {
                Text(
                    group.problem
                        ?: if (group.kind.conference) {
                            "Nobody else is here: messages can't go out yet."
                        } else {
                            "Connecting to the group: messages can't go out yet."
                        },
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (group.problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!conversation.selecting) {
                MessageField(
                    conversation,
                    onSend = { text, action -> client.sendGroupMessage(id, text, action, conversation.to) },
                    // Conferences have no files, and files go to everyone.
                    attachments =
                        if (group?.kind == GroupKind.GROUP && conversation.to == null) {
                            attachments(
                                platform,
                                conversation,
                                onFile = { client.sendGroupFile(id, it) },
                            ) { client.sendGroupMessage(id, it.text) }
                        } else {
                            emptyList()
                        },
                )
            }
        }
    }
    ForwardDialog(conversation, state, client)
    PicturePreview(conversation, platform) { client.sendGroupFile(id, it) }
    conversation.info?.let { info ->
        chat?.messages?.firstOrNull { "${it.id.value}" == info }?.let { message ->
            MessageInfoDialog(message.info()) { conversation.info = null }
        }
    }
}

/**
 * The uses of [this], which [said] says who wrote and what. A reply to a private message goes to that one
 * person too, as it quotes it.
 */
private fun GroupMessage.use(said: Relayed): MessageUse {
    file?.let { return MessageUse(null, if (it.state == FileState.DONE) Forward.File(it) else null, Reply(said.name, "📎 ${it.name}")) }
    val shown = if (action) "* ${said.name} ${said.text}" else said.text
    val replyTo = if (!private) null else to ?: Recipient(peerKey, said.name).takeUnless { outgoing }
    return MessageUse(shown, Forward.Text(shown), Reply(said.name, unquoted(shown)), replyTo, named = action)
}

/** The rows of message info for [this]. */
private fun GroupMessage.info(): List<Pair<String, String>> =
    buildList {
        if (outgoing) {
            add("Sent" to if (sent) dayAndTime(time) else "Not sent")
            if (private) add("Private" to "Only to ${to?.name ?: "them"}")
        } else {
            add("Received" to dayAndTime(time))
            add("From" to "${peerName.ifEmpty { peerKey.take(SHORT_KEY) }}\n$peerKey")
            if (private) add("Private" to "Only to you")
        }
    }

/** A colour of its own for each peer's name, readable on the incoming bubble. */
@Composable
private fun peerColor(key: String): Color {
    // Names a relay bot carries aren't keys.
    val hue = (key.take(6).toIntOrNull(16) ?: key.hashCode().absoluteValue) % 360
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    return Color.hsl(hue.toFloat(), 0.6f, if (dark) 0.7f else 0.4f)
}

private fun Color.luminance() = 0.2126f * red + 0.7152f * green + 0.0722f * blue

@Composable
private fun GroupBubble(
    message: GroupMessage,
    said: Relayed,
    via: String?,
    first: Boolean,
    last: Boolean,
    actions: BubbleActions,
    progress: Long?,
    client: Client,
) {
    val text = shownText(said.text, hideAfterZero = false)
    val file = message.file
    val picture = file?.state == FileState.DONE && file.isImage
    val place = if (message.action) null else location(said.text)
    val big = !message.action && emojiOnly(text)
    BubbleFrame(message.outgoing, first, last, actions, tight = picture, bare = big && file == null) { foreground, saysWhen ->
        if (first && !message.outgoing) {
            Text(
                if (via != null) "${said.name} via $via" else said.name,
                color = peerColor(if (via != null) said.name else message.peerKey),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
        }
        if (message.private) {
            Text(
                if (message.outgoing) "Only to ${message.to?.name ?: "them"}" else "Only to you",
                color = foreground.copy(alpha = 0.7f),
                style = MaterialTheme.typography.labelSmall,
            )
        }
        if (file != null) {
            if (picture) {
                Picture(file)
            } else {
                val controls = FileControls(accept = { client.acceptGroupFile(message) }, cancel = { client.cancelGroupFile(message) })
                FileCard(message.id, message.outgoing, file, progress ?: file.done, foreground, controls)
            }
            StampUnder(stamp(message.time, foreground, saysWhen))
            message.refused?.let { Refusal(it, foreground) }
            return@BubbleFrame
        }
        val failed = message.outgoing && !message.sent
        if (place != null) {
            LocationCard(place, foreground)
            StampUnder(if (failed) null else stamp(message.time, foreground, saysWhen, Delivery.SENT.takeIf { message.outgoing }))
            if (failed) Refusal(message.refused ?: "Not sent", foreground)
            return@BubbleFrame
        }
        MessageText(
            if (message.action) "* ${if (message.outgoing) "You" else said.name} $text" else text,
            foreground,
            if (failed) null else stamp(message.time, foreground, saysWhen, Delivery.SENT.takeIf { message.outgoing }),
            fontStyle = if (message.action) FontStyle.Italic else FontStyle.Normal,
            big = big,
            onQuote = actions.onQuote,
        )
        if (failed) Refusal(message.refused ?: "Not sent", foreground)
    }
}

@Composable
fun GroupInfoPage(
    id: GroupId,
    state: ClientState,
    client: Client,
    platform: Platform,
    navigator: Navigator,
) {
    val group = state.groups.firstOrNull { it.id == id }
    var leaving by remember { mutableStateOf(false) }
    PageScaffold(group?.displayName ?: "Group", navigator) {
        if (group == null) return@PageScaffold
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            GroupAvatar(group, size = 96.dp)
            Spacer(Modifier.height(8.dp))
            Text(group.displayName, style = MaterialTheme.typography.headlineSmall)
            Text(
                // Show the topic only in the Topic section below.
                when {
                    group.kind.conference -> "Conference · ${group.subtitle(withTopic = false)}"
                    group.privacy == ToxGroupPrivacyState.PRIVATE -> "Private group · ${group.subtitle(withTopic = false)}"
                    else -> "Public group · ${group.subtitle(withTopic = false)}"
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (group.kind == GroupKind.AUDIO_CONFERENCE) {
                Text(
                    "Its audio isn't played: you take part by text.",
                    Modifier.padding(top = 8.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        // Conferences only have a title.
        if (!group.kind.conference) Topic(group, client)
        People(group, state, client, navigator)
        NotificationsSection(group.displayName, group.mute, group = true) { client.muteGroup(id, it) }
        RelayBot(group, client)
        if (!group.kind.conference && group.selfRole == ToxGroupRole.FOUNDER) GroupSettings(group, client)
        if (!group.kind.conference && group.privacy == ToxGroupPrivacyState.PUBLIC) {
            Section("Chat ID") {
                Text(
                    "Anyone can join with this.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Key(group.id.hex, platform)
            }
        }
        Section("Leave") {
            OutlinedButton(
                onClick = { leaving = true },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text("Leave the ${group.kind.noun}") }
        }
    }
    if (leaving && group != null) {
        LeaveGroupDialog(group.displayName, onDismiss = { leaving = false }) {
            leaving = false
            client.leaveGroup(id)
            navigator.show(Page.Chats)
        }
    }
}

@Composable
internal fun LeaveGroupDialog(
    name: String,
    onDismiss: () -> Unit,
    onLeave: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Leave $name?") },
        text = { Text("The chat goes from this device too.") },
        confirmButton = { TextButton(onClick = onLeave) { Text("Leave") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun Topic(
    group: Group,
    client: Client,
) {
    Section("Topic") {
        if (!group.canSetTopic) {
            Text(group.topic.ifBlank { "No topic." })
            return@Section
        }
        var topic by rememberSaveable(group.topic) { mutableStateOf(group.topic) }
        OutlinedTextField(
            topic,
            { if (it.encodeToByteArray().size <= ToxCoreConstants.GROUP_MAX_TOPIC_LENGTH) topic = it },
            Modifier.fillMaxWidth(),
            label = { Text("Topic") },
        )
        Button(onClick = { client.setTopic(group.id, topic) }, enabled = topic != group.topic && group.connected) { Text("Set the topic") }
    }
}

@Composable
private fun InviteDialog(
    group: Group,
    state: ClientState,
    client: Client,
    onDismiss: () -> Unit,
) {
    // Only online friends can get an invite; friends who are in already don't need one.
    // A friend in a conference is there under their own key.
    val online = state.friends.filter { it.online && group.peers.none { peer -> peer.key == it.key.hex } }
    var invited by remember(group.id) { mutableStateOf(setOf<String>()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Invite friends") },
        text = { InviteList(group, online, invited, client) { invited = invited + it } },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

@Composable
private fun InviteList(
    group: Group,
    online: List<Friend>,
    invited: Set<String>,
    client: Client,
    onInvited: (String) -> Unit,
) {
    Column(Modifier.verticalScroll(rememberScrollState())) {
        if (online.isEmpty()) {
            Text("Friends who are online show up here.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        for (friend in online) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Avatar(friend.key.hex, friend.displayName, size = 36.dp, picture = friend.avatar)
                Spacer(Modifier.width(12.dp))
                Text(friend.displayName, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                val sent = friend.key.hex in invited
                FilledTonalButton(
                    onClick = {
                        client.inviteFriend(group.id, friend.key)
                        onInvited(friend.key.hex)
                    },
                    // A conference has no connection of its own: inviting is how others come.
                    enabled = !sent && (group.connected || group.kind.conference),
                ) { Text(if (sent) "Invited" else "Invite") }
            }
        }
    }
}

/** Shows the first few people in [group], and all of them on request. */
@Composable
private fun People(
    group: Group,
    state: ClientState,
    client: Client,
    navigator: Navigator,
) {
    var all by remember(group.id) { mutableStateOf(false) }
    var inviting by remember(group.id) { mutableStateOf(false) }
    Section("People") {
        val shown = if (all) group.peers else group.peers.take(PEOPLE_SHOWN)
        shown.forEachIndexed { i, peer ->
            if (i > 0) HorizontalDivider()
            PeerRow(group, peer, client, navigator)
        }
        if (shown.size < group.peers.size) TextButton(onClick = { all = true }) { Text("See all ${group.peers.size}") }
        FilledTonalButton(onClick = { inviting = true }) { Text("Invite friends") }
    }
    if (inviting) InviteDialog(group, state, client) { inviting = false }
}

/** The word for this kind of group in labels: "group" or "conference". */
internal val GroupKind.noun: String
    get() =
        when (this) {
            GroupKind.GROUP -> "group"
            GroupKind.CONFERENCE -> "conference"
            GroupKind.AUDIO_CONFERENCE -> "audio conference"
        }

private fun ToxGroupRole.label() =
    when (this) {
        ToxGroupRole.FOUNDER -> "Founder"
        ToxGroupRole.MODERATOR -> "Moderator"
        ToxGroupRole.USER -> ""
        ToxGroupRole.OBSERVER -> "Can only read"
    }

@Composable
private fun PeerRow(
    group: Group,
    peer: Peer,
    client: Client,
    navigator: Navigator,
) {
    var menu by remember { mutableStateOf(false) }
    val ignored = peer.key in group.ignored
    // Founders manage everyone else; moderators manage users and observers.
    val manageable =
        !peer.self &&
            when (group.selfRole) {
                ToxGroupRole.FOUNDER -> peer.role != ToxGroupRole.FOUNDER
                ToxGroupRole.MODERATOR -> peer.role == ToxGroupRole.USER || peer.role == ToxGroupRole.OBSERVER
                else -> false
            }
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Avatar(peer.key, peer.displayName, size = 36.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(if (peer.self) "${peer.displayName} (you)" else peer.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis)
            listOfNotNull(peer.role.label().takeIf { it.isNotEmpty() }, "Ignored".takeIf { ignored }).forEach {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
        }
        if (!peer.self) {
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More for ${peer.displayName}") }
                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    // Conferences have no private messages.
                    if (!group.kind.conference) {
                        DropdownMenuItem(text = { Text("Message privately") }, onClick = {
                            menu = false
                            navigator.show(Page.Group(group.id, Recipient(peer.key, peer.displayName)))
                        })
                    }
                    DropdownMenuItem(text = { Text(if (ignored) "Show their messages" else "Ignore") }, onClick = {
                        menu = false
                        client.setIgnored(group.id, peer.key, !ignored)
                    })
                    if (manageable) ManageItems(group, peer, client) { menu = false }
                }
            }
        }
    }
}

/** The menu items for changing [peer]'s role, or removing them. */
@Composable
private fun ManageItems(
    group: Group,
    peer: Peer,
    client: Client,
    close: () -> Unit,
) {
    val roles =
        if (group.selfRole == ToxGroupRole.FOUNDER) {
            listOf(
                ToxGroupRole.MODERATOR to "Make moderator",
                ToxGroupRole.USER to "Make user",
                ToxGroupRole.OBSERVER to "Only let them read",
            )
        } else {
            listOf(ToxGroupRole.USER to "Let them write", ToxGroupRole.OBSERVER to "Only let them read")
        }
    for ((role, label) in roles.filter { it.first != peer.role }) {
        DropdownMenuItem(text = { Text(label) }, onClick = {
            close()
            client.setRole(group.id, peer.key, role)
        })
    }
    DropdownMenuItem(text = { Text("Remove from the group", color = MaterialTheme.colorScheme.error) }, onClick = {
        close()
        client.kick(group.id, peer.key)
    })
}

/**
 * Shows names from a relay bot: a member who carries another network's chat as "<name> text". Offered once
 * some messages look like that; the user picks which member is the bot.
 */
@Composable
private fun RelayBot(
    group: Group,
    client: Client,
) {
    val history by produceState(emptyList<GroupMessage>(), group.id, group.last?.id) {
        value = client.groupHistory(group.id, RELAY_HISTORY)
    }
    // Each speaker with a count of relayed-looking messages and a total, most relayed first.
    val speakers =
        history
            .filter { !it.outgoing }
            .groupBy { it.peerKey }
            .map { (key, said) -> Triple(key, said.last().peerName, said.count { relayed(emptyList(), it.text) != null } to said.size) }
            .sortedByDescending { it.third.first }
    var choosing by remember { mutableStateOf(false) }
    val bot = group.relayBot
    if (bot == null && speakers.none { it.third.first > 0 }) return
    Section("Relay bot") {
        if (bot == null) {
            Text(
                "For a bot that carries messages from elsewhere as \"<name> text\".",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = { choosing = true }) { Text("Show names from a relay bot") }
            return@Section
        }
        val botName =
            group.peers.firstOrNull { it.key == bot }?.displayName ?: speakers.firstOrNull { it.first == bot }?.second ?: "the bot"
        Text("Relayed by $botName", color = MaterialTheme.colorScheme.primary)
        // Each relayed name with the time of the latest message under it.
        val seen =
            history
                .filter { it.peerKey == bot }
                .mapNotNull { m -> group.relayed(m)?.let { it.name to m.time } }
                .groupBy({ it.first }, { it.second })
                .map { (name, times) -> name to times.max() }
                .sortedByDescending { it.second }
        for ((name, time) in seen) {
            Row(Modifier.fillMaxWidth()) {
                Text(name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(shortTime(time), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        TextButton(onClick = { client.setRelayBot(group.id, null) }) { Text("Stop showing names from the relay bot") }
    }
    if (choosing) {
        AlertDialog(
            onDismissRequest = { choosing = false },
            title = { Text("Which member is the relay bot?") },
            text = {
                Column {
                    for ((key, name, counts) in speakers) {
                        Text(
                            "${name.ifEmpty { key.take(SHORT_KEY) }}: ${counts.first} of ${counts.second} messages relayed",
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    choosing = false
                                    client.setRelayBot(group.id, key)
                                }.padding(vertical = 12.dp),
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { choosing = false }) { Text("Cancel") } },
        )
    }
}

/** The number of latest messages for the relay bot section to read. */
private const val RELAY_HISTORY = 500

/** The number of people shown before "See all". */
private const val PEOPLE_SHOWN = 5

@Composable
private fun GroupSettings(
    group: Group,
    client: Client,
) {
    Section("Settings") {
        Toggle("Private", "Only invited friends can join.", group.privacy == ToxGroupPrivacyState.PRIVATE) {
            client.setGroupPrivacy(group.id, it)
        }
        HorizontalDivider()
        Toggle("Lock the topic", "Only moderators can change it.", group.topicLocked) { client.setTopicLock(group.id, it) }
        HorizontalDivider()
        var password by rememberSaveable(group.password) { mutableStateOf(group.password) }
        OutlinedTextField(
            password,
            { if (it.encodeToByteArray().size <= ToxCoreConstants.GROUP_MAX_PASSWORD_SIZE) password = it },
            Modifier.fillMaxWidth(),
            label = { Text("Password: empty for none") },
            singleLine = true,
        )
        var limit by rememberSaveable(group.peerLimit) { mutableStateOf(group.peerLimit.toString()) }
        OutlinedTextField(
            limit,
            { if (it.all(Char::isDigit) && it.length <= PEER_LIMIT_DIGITS) limit = it },
            Modifier.fillMaxWidth(),
            label = { Text("Most people at once") },
            singleLine = true,
        )
        Button(
            onClick = {
                if (password != group.password) client.setGroupPassword(group.id, password)
                limit.toIntOrNull()?.takeIf { it > 0 && it != group.peerLimit }?.let { client.setPeerLimit(group.id, it) }
            },
            enabled = group.connected && (password != group.password || limit != group.peerLimit.toString()),
        ) { Text("Save") }
    }
}

/** The peer limit is 16 bits. */
private const val PEER_LIMIT_DIGITS = 5
