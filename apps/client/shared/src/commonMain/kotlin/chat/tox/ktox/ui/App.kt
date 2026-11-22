package chat.tox.ktox.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import chat.tox.ktox.Client
import chat.tox.ktox.ClientState
import chat.tox.ktox.Platform
import chat.tox.ktox.Profiles
import chat.tox.ktox.SHORT_KEY
import chat.tox.ktox.unreadNotMuted
import kotlinx.coroutines.launch
import java.io.IOException

/** If the window is at least this wide, we show the chat list next to the page. */
private val TWO_PANES = 720.dp
private val LIST_WIDTH = 360.dp

@Composable
fun App(
    profiles: Profiles,
    platform: Platform,
    navigator: Navigator,
    platformColors: ((dark: Boolean) -> ColorScheme)? = null,
) {
    val clients by profiles.clients.collectAsState()
    val client by profiles.shown.collectAsState()
    val state by client.state.collectAsState()
    val focused = LocalWindowInfo.current.isWindowFocused
    // The open chat counts as read in the shown profile while the window has focus.
    LaunchedEffect(focused, client, clients) { clients.forEach { it.setVisible(focused && it == client) } }
    val page = navigator.current
    LaunchedEffect(page, client) { client.open((page as? Page.Conversation)?.chat) }
    val calling by profiles.line.profile.collectAsState()
    val caller = clients.firstOrNull { it.id == calling }
    val callState = caller?.let { it.state.collectAsState().value }
    val call = callState?.call
    LaunchedEffect(call?.friend, call?.outgoing) {
        if (call == null) {
            navigator.drop(Page.Call)
        } else {
            profiles.show(caller.id)
            navigator.push(Page.Call)
        }
    }

    KToxTheme(platformColors) {
        val textSize by profiles.textSize.collectAsState()
        val quoteSearch by profiles.quoteSearch.collectAsState()
        val density = LocalDensity.current
        CompositionLocalProvider(
            LocalPlatform provides platform,
            LocalTimings provides profiles.timings,
            LocalDensity provides Density(density.density, density.fontScale * textSize),
            LocalQuoteSearch provides quoteSearch,
        ) {
            Menu(profiles, clients, client, navigator, page) { openMenu ->
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                    Column {
                        val bar = callState?.takeIf { call != null && page != Page.Call }
                        if (bar != null) {
                            CallBar(bar) {
                                profiles.show(caller.id)
                                navigator.push(Page.Call)
                            }
                        }
                        // The call bar already leaves room for the status bar.
                        val taken = if (bar != null) WindowInsets.safeDrawing.only(WindowInsetsSides.Top) else WindowInsets(0)
                        Box(Modifier.consumeWindowInsets(taken)) {
                            Panes(state, client, profiles, platform, navigator, page, openMenu)
                        }
                    }
                }
            }
        }
    }
}

/** The side menu. It lists the profiles with their unread counts, and opens the profile and settings pages. */
@Composable
private fun Menu(
    profiles: Profiles,
    clients: List<Client>,
    shown: Client,
    navigator: Navigator,
    page: Page,
    content: @Composable (openMenu: () -> Unit) -> Unit,
) {
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val platform = LocalPlatform.current
    // The `.tox` file the user picked to import.
    var importing by remember { mutableStateOf<ByteArray?>(null) }
    var linking by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    if (adding) {
        AddProfileDialog(
            onCreate = {
                profiles.add()
                navigator.show(Page.Chats)
            },
            onImport = {
                platform.pickFile(images = false) { picked ->
                    importing =
                        try {
                            picked.open().use { it.readBytes() }
                        } catch (_: IOException) {
                            null
                        }
                }
            },
            onJoin = { linking = true },
        ) { adding = false }
    }
    if (linking) {
        LinkDialog(profiles) {
            linking = false
            navigator.show(Page.Chats)
        }
    }
    importing?.let { file ->
        ImportDialog(profiles, file) {
            importing = null
            navigator.show(Page.Chats)
        }
    }

    fun go(action: () -> Unit) {
        action()
        scope.launch { drawer.close() }
    }

    ModalNavigationDrawer(
        drawerContent = {
            ModalDrawerSheet {
                Text("Profiles", Modifier.padding(16.dp), style = MaterialTheme.typography.titleSmall)
                for (client in clients) {
                    ProfileItem(client, selected = client == shown) {
                        go {
                            profiles.show(client.id)
                            navigator.show(Page.Chats)
                        }
                    }
                }
                MenuItem("Add a profile", { Icon(Icons.Default.Add, null) }) { go { adding = true } }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                MenuItem("Profile", { Icon(Icons.Default.Person, null) }) { go { navigator.show(Page.Profile) } }
                MenuItem("Settings", { Icon(Icons.Default.Settings, null) }) { go { navigator.show(Page.Settings) } }
            }
        },
        drawerState = drawer,
        // A swipe from the edge opens the drawer from the chat list. On other pages, the swipe goes back.
        gesturesEnabled = drawer.isOpen || page == Page.Chats,
    ) { content { scope.launch { drawer.open() } } }
}

@Composable
private fun ProfileItem(
    client: Client,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val state by client.state.collectAsState()
    val profile = state.profile
    val unread = state.unreadNotMuted(System.currentTimeMillis())
    NavigationDrawerItem(
        label = {
            Column {
                Text(
                    profile.name.ifEmpty { profile.address.take(SHORT_KEY).ifEmpty { if (state.loaded) "New profile" else "" } },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    connectionLabel(profile.connection),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        selected = selected,
        onClick = onClick,
        modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding),
        icon = {
            Avatar(profile.address, profile.name.ifEmpty { "Me" }, size = 36.dp, profile.connection, profile.status, profile.avatar)
        },
        badge = { if (unread > 0) Text("$unread") },
    )
}

@Composable
private fun AddProfileDialog(
    onCreate: () -> Unit,
    onImport: () -> Unit,
    onJoin: () -> Unit,
    onDismiss: () -> Unit,
) {
    @Composable
    fun Choice(
        title: String,
        line: String?,
        onClick: () -> Unit,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .clickable {
                    onDismiss()
                    onClick()
                }.padding(vertical = 12.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            line?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add a profile") },
        text = {
            Column {
                Choice("Create a new profile", null, onCreate)
                Choice("Import a .tox file", null, onImport)
                Choice("Join an account", "Sync chats from another device", onJoin)
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun MenuItem(
    label: String,
    icon: @Composable () -> Unit,
    onClick: () -> Unit,
) {
    NavigationDrawerItem(
        label = { Text(label) },
        selected = false,
        onClick = onClick,
        modifier = Modifier.padding(NavigationDrawerItemDefaults.ItemPadding),
        icon = icon,
    )
}

@Composable
internal fun Panes(
    state: ClientState,
    client: Client,
    profiles: Profiles,
    platform: Platform,
    navigator: Navigator,
    page: Page,
    openMenu: () -> Unit,
) {
    if (!state.loaded && state.problem == null) {
        Box(Modifier.fillMaxSize()) { CircularProgressIndicator(Modifier.align(Alignment.Center)) }
        return
    }
    // Remember the scroll position here. On a phone, the chat list goes away while a chat is open.
    val chats = rememberSaveable(client, saver = LazyListState.Saver) { LazyListState() }
    BoxWithConstraints {
        if (maxWidth >= TWO_PANES) {
            Row {
                Box(Modifier.width(LIST_WIDTH).fillMaxHeight()) {
                    ChatList(state, client, platform, navigator, wide = true, chats, openMenu)
                }
                VerticalDivider()
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    if (page == Page.Chats) {
                        Placeholder()
                    } else {
                        PageContent(page, state, client, profiles, platform, navigator, wide = true, openMenu, chats)
                    }
                }
            }
        } else {
            PageContent(page, state, client, profiles, platform, navigator, wide = false, openMenu, chats)
        }
    }
}

@Composable
private fun PageContent(
    page: Page,
    state: ClientState,
    client: Client,
    profiles: Profiles,
    platform: Platform,
    navigator: Navigator,
    wide: Boolean,
    openMenu: () -> Unit,
    chats: LazyListState,
) {
    when (page) {
        Page.Chats -> ChatList(state, client, platform, navigator, wide, chats, openMenu)
        is Page.Chat -> ChatPage(page.friend, state, client, navigator, wide)
        is Page.Friend -> FriendPage(page.friend, state, client, platform, navigator)
        is Page.Group -> GroupPage(page.group, page.to, state, client, navigator, wide)
        is Page.GroupInfo -> GroupInfoPage(page.group, state, client, platform, navigator)
        Page.Add -> AddPage(state, client, platform, navigator)
        Page.Profile -> ProfilePage(state, client, profiles, platform, navigator)
        Page.Settings -> SettingsPage(state, client, profiles, navigator)
        Page.Call -> CallPage(state, client, navigator)
    }
}

@Composable
private fun Placeholder() {
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("kTox", style = MaterialTheme.typography.displaySmall, color = MaterialTheme.colorScheme.primary)
        Text("Pick a chat on the left.", color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
