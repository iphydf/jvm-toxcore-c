@file:OptIn(ExperimentalMaterial3Api::class)

package chat.tox.ktox.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import chat.tox.ktox.Client
import chat.tox.ktox.ClientState
import chat.tox.ktox.Draft
import chat.tox.ktox.Friend
import chat.tox.ktox.FriendRequest
import chat.tox.ktox.Group
import chat.tox.ktox.GroupInvite
import chat.tox.ktox.GroupKind
import chat.tox.ktox.Mute
import chat.tox.ktox.Platform
import chat.tox.ktox.SHORT_KEY
import chat.tox.ktox.on
import chat.tox.ktox.preview
import chat.tox.ktox.previewText
import chat.tox.ktox.said
import chat.tox.ktox.unreadNotMuted

@Composable
fun ChatList(
    state: ClientState,
    client: Client,
    platform: Platform,
    navigator: Navigator,
    wide: Boolean,
    listState: LazyListState = rememberLazyListState(),
    openMenu: () -> Unit,
) {
    val selected =
        when (val page = navigator.current) {
            is Page.Chat -> page.friend
            is Page.Friend -> page.friend
            else -> null
        }
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = openMenu) { Icon(Icons.Default.Menu, "Profiles and settings") } },
                title = {
                    Row(
                        Modifier.clip(MaterialTheme.shapes.medium).clickable { navigator.show(Page.Profile) }.padding(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val profile = state.profile
                        Avatar(
                            profile.address,
                            profile.name.ifEmpty { "Me" },
                            size = 36.dp,
                            profile.connection,
                            profile.status,
                            profile.avatar,
                        )
                        Spacer(Modifier.width(12.dp))
                        Column {
                            if (profile.name.isEmpty()) {
                                Text(
                                    "Set your name",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            } else {
                                Text(profile.name, style = MaterialTheme.typography.titleMedium)
                            }
                            Text(
                                connectionLabel(profile.connection),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
            )
        },
        bottomBar = { Tabs(state, navigator) },
        floatingActionButton = {
            if (navigator.tab == ListTab.CHATS) {
                FloatingActionButton(onClick = { navigator.show(Page.Add) }) { Icon(Icons.Default.Add, "Add a friend or group") }
            }
        },
    ) { padding ->
        state.problem?.let {
            Box(Modifier.fillMaxSize().padding(padding).padding(32.dp), contentAlignment = Alignment.Center) {
                Text(it, color = MaterialTheme.colorScheme.error)
            }
            return@Scaffold
        }
        if (navigator.tab == ListTab.CALLS) {
            CallList(state, client, navigator, Modifier.padding(padding))
            return@Scaffold
        }
        if (state.friends.isEmpty() && state.requests.isEmpty() && state.groups.isEmpty() && state.invites.isEmpty()) {
            Welcome(state, platform, navigator, Modifier.padding(padding))
            return@Scaffold
        }
        val chats =
            (state.friends.map { it.last?.time to it } + state.groups.map { it.last?.time to it })
                .sortedByDescending { it.first ?: 0L }
                .map { it.second }
        val selectedGroup =
            when (val page = navigator.current) {
                is Page.Group -> page.group
                is Page.GroupInfo -> page.group
                else -> null
            }
        val rows = state.requests.map(::requestKey) + state.invites.map(::inviteKey) + chats.map(::chatKey)
        // `LazyColumn` keeps the first visible row in place when new rows come in above it. If we were at the top, we
        // stay there so the new rows show. This must read the position before the list lays out the new rows.
        val atTop =
            remember(rows) {
                Snapshot.withoutReadObservation { listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0 }
            }
        LaunchedEffect(rows) { if (atTop) listState.scrollToItem(0) }
        // Leave room under the last chat so the add button doesn't cover it.
        LazyColumn(Modifier.fillMaxSize().padding(padding), listState, contentPadding = PaddingValues(bottom = 88.dp)) {
            items(state.requests, key = ::requestKey) { RequestCard(it, client) }
            items(state.invites, key = ::inviteKey) { InviteCard(it, state, client) }
            items(chats, key = ::chatKey) { chat ->
                var menu by remember { mutableStateOf(false) }
                Box {
                    when (chat) {
                        is Friend -> {
                            FriendRow(chat, selected = wide && chat.key == selected, onLongClick = { menu = true }) {
                                navigator.show(Page.Chat(chat.key))
                            }
                            FriendMenu(chat, client, menu) { menu = false }
                        }

                        is Group -> {
                            GroupRow(chat, selected = wide && chat.id == selectedGroup, onLongClick = { menu = true }) {
                                navigator.show(Page.Group(chat.id))
                            }
                            GroupMenu(chat, client, menu) { menu = false }
                        }
                    }
                }
            }
        }
    }
}

private fun requestKey(request: FriendRequest) = "request ${request.key.hex}"

private fun inviteKey(invite: GroupInvite) = "invite ${invite.data}"

/** Get the list key of a [Friend] or a [Group]. */
private fun chatKey(chat: Any) = if (chat is Friend) chat.key.hex else (chat as Group).id.hex

@Composable
private fun FriendRow(
    friend: Friend,
    selected: Boolean,
    onLongClick: () -> Unit,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .clip(MaterialTheme.shapes.large)
            .background(if (selected) colors.secondaryContainer else colors.surface)
            .onSecondaryClick(onLongClick)
            .combinedClickable(onLongClick = onLongClick, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(friend.key.hex, friend.displayName, connection = friend.connection, status = friend.status, picture = friend.avatar)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    friend.displayName,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = if (friend.unread > 0) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Muted(friend.mute)
                friend.last?.let {
                    Text(shortTime(it.time), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                val last = friend.last
                val draft = draftPreview(friend.draft)
                Text(
                    when {
                        friend.typing -> {
                            AnnotatedString(TYPING)
                        }

                        draft != null -> {
                            draft
                        }

                        last == null -> {
                            AnnotatedString(friend.subtitle())
                        }

                        last.action -> {
                            AnnotatedString(
                                "* ${if (last.outgoing) "You" else friend.displayName} ${last.preview(friend.hideAfterZero)}",
                            )
                        }

                        last.outgoing -> {
                            AnnotatedString("You: ${last.preview(friend.hideAfterZero)}")
                        }

                        else -> {
                            AnnotatedString(last.preview(friend.hideAfterZero))
                        }
                    },
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (friend.typing) colors.primary else colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Unread(friend.unread, friend.mute)
            }
        }
    }
}

@Composable
private fun GroupRow(
    group: Group,
    selected: Boolean,
    onLongClick: () -> Unit,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .clip(MaterialTheme.shapes.large)
            .background(if (selected) colors.secondaryContainer else colors.surface)
            .onSecondaryClick(onLongClick)
            .combinedClickable(onLongClick = onLongClick, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GroupAvatar(group)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    group.displayName,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = if (group.unread > 0) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Muted(group.mute)
                group.last?.let {
                    Text(shortTime(it.time), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                }
            }
            if (group.kind.conference) Text("Conference", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            Row(verticalAlignment = Alignment.CenterVertically) {
                val last = group.last
                val draft = draftPreview(group.draft)
                Text(
                    when {
                        draft != null -> {
                            draft
                        }

                        last == null -> {
                            AnnotatedString(group.subtitle())
                        }

                        else -> {
                            val said = group.said(last)
                            val who = if (last.outgoing) "You" else said.name
                            val what = last.file?.let { "📎 ${it.name}" } ?: previewText(said.text, false)
                            AnnotatedString(if (last.action) "* $who $what" else "$who: $what")
                        }
                    },
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Unread(group.unread, group.mute)
            }
        }
    }
}

/**
 * Get the draft to show in the list instead of the last message, or `null` if there's no draft. A reply with no text
 * yet shows as "(reply)".
 */
@Composable
private fun draftPreview(draft: Draft): AnnotatedString? {
    if (draft.text.isBlank() && draft.reply == null) return null
    val color = MaterialTheme.colorScheme.error
    return buildAnnotatedString {
        withStyle(SpanStyle(color = color)) { append("Draft: ") }
        append(if (draft.text.isNotBlank()) draft.text.replace('\n', ' ') else "(reply)")
    }
}

/** Show the unread count. Muted chats get a quieter badge. */
@Composable
private fun Unread(
    unread: Int,
    mute: Mute?,
) {
    if (unread == 0) return
    val muted = mute.on(System.currentTimeMillis())
    val colors = MaterialTheme.colorScheme
    Badge(
        containerColor = if (muted) colors.outline else colors.primary,
        contentColor = if (muted) colors.surface else colors.onPrimary,
    ) { Text("$unread") }
}

@Composable
private fun Muted(mute: Mute?) {
    if (!mute.on(System.currentTimeMillis())) return
    Icon(
        ListIcons.NotificationsOff,
        "Muted",
        Modifier.padding(end = 4.dp).size(16.dp),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** The long-press menu of a friend chat. */
@Composable
private fun FriendMenu(
    friend: Friend,
    client: Client,
    expanded: Boolean,
    onDismiss: () -> Unit,
) {
    var muting by remember { mutableStateOf(false) }
    DropdownMenu(expanded, onDismiss) {
        MuteItem(friend.mute, { client.mute(friend.key, null) }, { muting = true }, onDismiss)
    }
    if (muting) {
        MuteDialog(friend.displayName, group = false, onMute = {
            muting = false
            client.mute(friend.key, it)
        }) { muting = false }
    }
}

/** The long-press menu of a group chat. */
@Composable
private fun GroupMenu(
    group: Group,
    client: Client,
    expanded: Boolean,
    onDismiss: () -> Unit,
) {
    var muting by remember { mutableStateOf(false) }
    DropdownMenu(expanded, onDismiss) {
        MuteItem(group.mute, { client.muteGroup(group.id, null) }, { muting = true }, onDismiss)
    }
    if (muting) {
        MuteDialog(group.displayName, group = true, onMute = {
            muting = false
            client.muteGroup(group.id, it)
        }) { muting = false }
    }
}

/** Unmute immediately or prompt for a mute duration. */
@Composable
private fun MuteItem(
    mute: Mute?,
    unmute: () -> Unit,
    ask: () -> Unit,
    onDismiss: () -> Unit,
) {
    val muted = mute.on(System.currentTimeMillis())
    DropdownMenuItem(
        text = { Text(if (muted) "Unmute" else "Mute…") },
        leadingIcon = { Icon(if (muted) Icons.Default.Notifications else ListIcons.NotificationsOff, null) },
        onClick = {
            onDismiss()
            if (muted) unmute() else ask()
        },
    )
}

/** Navigation bar to switch between chats and calls. */
@Composable
private fun Tabs(
    state: ClientState,
    navigator: Navigator,
) {
    val unread = state.unreadNotMuted(System.currentTimeMillis())
    NavigationBar {
        NavigationBarItem(
            selected = navigator.tab == ListTab.CHATS,
            onClick = { navigator.tab = ListTab.CHATS },
            icon = { BadgedBox(badge = { if (unread > 0) Badge { Text("$unread") } }) { Icon(ListIcons.Chat, null) } },
            label = { Text("Chats") },
        )
        NavigationBarItem(
            selected = navigator.tab == ListTab.CALLS,
            onClick = { navigator.tab = ListTab.CALLS },
            icon = { Icon(Icons.Default.Call, null) },
            label = { Text("Calls") },
        )
    }
}

@Composable
private fun InviteCard(
    invite: GroupInvite,
    state: ClientState,
    client: Client,
) {
    val from = state.friends.firstOrNull { it.key == invite.friend }?.displayName ?: invite.friend.short
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(
                "${if (invite.kind == GroupKind.GROUP) "Group" else "Conference"} invite from $from",
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                when (invite.kind) {
                    GroupKind.GROUP -> invite.name.ifEmpty { "A group" }
                    GroupKind.CONFERENCE -> "A conference, which older apps use instead of groups"
                    GroupKind.AUDIO_CONFERENCE -> "An audio conference: kTox can't join these yet"
                },
                Modifier.padding(top = 6.dp),
                style = MaterialTheme.typography.bodyLarge,
            )
            Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.End) {
                OutlinedButton(onClick = { client.declineInvite(invite) }) { Text("Decline") }
                if (invite.kind != GroupKind.AUDIO_CONFERENCE) {
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = { client.acceptInvite(invite) }) { Text("Join") }
                }
            }
        }
    }
}

@Composable
private fun RequestCard(
    request: FriendRequest,
    client: Client,
) {
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Avatar(request.key.hex, request.key.hex, size = 36.dp)
                Spacer(Modifier.width(12.dp))
                Column {
                    Text("Friend request", style = MaterialTheme.typography.titleSmall)
                    Text(
                        groupedId(request.key.hex),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
            if (request.message.isNotBlank()) {
                Text(request.message, Modifier.padding(top = 10.dp), style = MaterialTheme.typography.bodyMedium)
            }
            Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.End) {
                OutlinedButton(onClick = { client.decline(request) }) { Text("Decline") }
                Spacer(Modifier.width(8.dp))
                Button(onClick = { client.accept(request) }) { Text("Accept") }
            }
        }
    }
}

@Composable
private fun Welcome(
    state: ClientState,
    platform: Platform,
    navigator: Navigator,
    modifier: Modifier,
) {
    Column(
        modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("No chats yet", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(8.dp))
        Text(
            "Add a friend by Tox ID or share your own.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(24.dp))
        Button(onClick = { navigator.show(Page.Add) }) { Text("Add a friend") }
        Spacer(Modifier.height(8.dp))
        FilledTonalButton(onClick = { platform.copy(state.profile.address) }, enabled = state.profile.address.isNotEmpty()) {
            Text("Copy my Tox ID (${state.profile.address.take(SHORT_KEY)}…)")
        }
    }
}
