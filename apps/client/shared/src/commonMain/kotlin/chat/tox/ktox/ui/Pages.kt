@file:OptIn(ExperimentalMaterial3Api::class)

package chat.tox.ktox.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import chat.tox.ktox.Client
import chat.tox.ktox.ClientState
import chat.tox.ktox.Device
import chat.tox.ktox.Friend
import chat.tox.ktox.FriendKey
import chat.tox.ktox.Imported
import chat.tox.ktox.MAX_PORT
import chat.tox.ktox.Platform
import chat.tox.ktox.Profiles
import chat.tox.ktox.Proxy
import chat.tox.ktox.ProxyKind
import chat.tox.ktox.SHORT_KEY
import chat.tox.ktox.Settings
import chat.tox.ktox.importSave
import chat.tox.ktox.safeName
import im.tox.tox4j.core.ToxCoreConstants
import im.tox.tox4j.core.enums.ToxConnection
import im.tox.tox4j.core.enums.ToxUserStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** A page with a title and a back arrow, its content in a readable column. */
@Composable
internal fun PageScaffold(
    title: String,
    navigator: Navigator,
    content: @Composable ColumnScope.() -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = { navigator.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).imePadding(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier
                    .widthIn(max = 640.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                content = content,
            )
        }
    }
}

@Composable
internal fun Section(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            content()
        }
    }
}

/** A key or Tox ID people can select, copy and read out. */
@Composable
internal fun Key(
    value: String,
    platform: Platform,
) {
    SelectionContainer {
        Text(groupedId(value), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
    }
    FilledTonalButton(onClick = { platform.copy(value) }) { Text("Copy") }
}

@Composable
fun ProfilePage(
    state: ClientState,
    client: Client,
    profiles: Profiles,
    platform: Platform,
    navigator: Navigator,
) {
    val profile = state.profile
    val scope = rememberCoroutineScope()
    var problem by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf(false) }
    val clients by profiles.clients.collectAsState()
    val calling by profiles.line.profile.collectAsState()

    fun pickPicture() =
        platform.pickFile(images = true) { picked ->
            scope.launch {
                val bytes = withContext(Dispatchers.IO) { picked.open().use { it.readBytes() } }
                problem = if (client.setAvatar(bytes)) null else "That isn't a picture kTox can read."
            }
        }

    PageScaffold("Me", navigator) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.clickable(onClick = ::pickPicture)) {
                Avatar(profile.address, profile.name.ifEmpty { "Me" }, size = 96.dp, profile.connection, profile.status, profile.avatar)
            }
            Row {
                TextButton(onClick = ::pickPicture) { Text(if (profile.avatar == null) "Add a picture" else "Change picture") }
                if (profile.avatar != null) {
                    TextButton(onClick = { scope.launch { client.setAvatar(null) } }) { Text("Remove") }
                }
            }
            problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            val linked = state.linked
            Text(
                when {
                    linked?.paired == false -> "Waiting for ${homeName(state)}…"
                    linked?.connected == false -> "Can't sync: ${homeName(state)} is offline"
                    profile.connection == ToxConnection.NONE -> "Connecting to the Tox network…"
                    profile.connection == ToxConnection.TCP -> "Online through a TCP relay"
                    else -> "Online"
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Section("Name and status") {
            var name by rememberSaveable(profile.name) { mutableStateOf(profile.name) }
            var message by rememberSaveable(profile.statusMessage) { mutableStateOf(profile.statusMessage) }
            OutlinedTextField(
                name,
                { if (it.encodeToByteArray().size <= ToxCoreConstants.MAX_NAME_LENGTH) name = it },
                Modifier.fillMaxWidth(),
                label = { Text("Name") },
                singleLine = true,
            )
            OutlinedTextField(
                message,
                { if (it.encodeToByteArray().size <= ToxCoreConstants.MAX_STATUS_MESSAGE_LENGTH) message = it },
                Modifier.fillMaxWidth(),
                label = { Text("Status message") },
            )
            Button(
                onClick = {
                    if (name != profile.name) client.setName(name)
                    if (message != profile.statusMessage) client.setStatusMessage(message)
                },
                enabled = name != profile.name || message != profile.statusMessage,
            ) { Text("Save") }
            val statuses = listOf(ToxUserStatus.NONE to "Online", ToxUserStatus.AWAY to "Away", ToxUserStatus.BUSY to "Busy")
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                statuses.forEachIndexed { i, (status, label) ->
                    SegmentedButton(
                        selected = profile.status == status,
                        onClick = { client.setStatus(status) },
                        shape = SegmentedButtonDefaults.itemShape(i, statuses.size),
                    ) { Text(label) }
                }
            }
        }
        Section("My Tox ID") {
            Text(
                "Friends add you with this. It's safe to share.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (profile.address.isNotEmpty()) {
                QrCode("tox:${profile.address}", Modifier.align(Alignment.CenterHorizontally).size(220.dp))
            }
            Key(profile.address, platform)
        }
        val linked = state.linked
        if (linked == null) Export(client, platform, profile.name)
        Devices(state, client, platform)
        if (clients.size > 1 && calling != client.id) {
            Section("Delete") {
                Text(
                    "Deletes this profile, its Tox ID and its chats from this device. Your other profiles stay.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = { confirm = true },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("Delete this profile") }
            }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Delete ${profile.name.ifEmpty { "this profile" }}?") },
            text = { Text("Its friends can't reach this Tox ID again. Its chats go too.") },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    profiles.delete(client.id)
                    navigator.show(Page.Chats)
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}

@Composable
fun AddPage(
    state: ClientState,
    client: Client,
    platform: Platform,
    navigator: Navigator,
) {
    var id by rememberSaveable { mutableStateOf("") }
    var message by rememberSaveable { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    PageScaffold("Add", navigator) {
        Section("Their Tox ID") {
            OutlinedTextField(
                id,
                {
                    id = it.filterNot(Char::isWhitespace)
                    problem = null
                },
                Modifier.fillMaxWidth(),
                label = { Text("Tox ID") },
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                isError = problem != null,
                supportingText = { problem?.let { Text(it) } },
            )
            OutlinedTextField(
                message,
                { if (it.encodeToByteArray().size <= ToxCoreConstants.MAX_FRIEND_REQUEST_LENGTH) message = it },
                Modifier.fillMaxWidth(),
                label = { Text("Message (optional)") },
            )
            Button(
                onClick = {
                    scope.launch {
                        problem = client.addFriend(id, message)
                        if (problem == null) navigator.show(Page.Chats)
                    }
                },
                enabled = id.isNotEmpty(),
            ) { Text("Send friend request") }
        }
        Section("Or give them yours") {
            Key(state.profile.address, platform)
        }
        NewGroup(client, navigator)
        JoinGroup(client, navigator)
    }
}

@Composable
private fun NewGroup(
    client: Client,
    navigator: Navigator,
) {
    var name by rememberSaveable { mutableStateOf("") }
    var kind by rememberSaveable { mutableStateOf(Founding.PRIVATE) }
    var problem by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Section("Start a group") {
        OutlinedTextField(
            name,
            { if (it.encodeToByteArray().size <= kind.maxName) name = it },
            Modifier.fillMaxWidth(),
            label = { Text("Name") },
            singleLine = true,
            isError = problem != null,
            supportingText = { problem?.let { Text(it) } },
        )
        for (choice in Founding.entries) {
            Row(
                Modifier.fillMaxWidth().selectable(choice == kind, role = Role.RadioButton) {
                    kind = choice
                    // Names longer than the new limit are cleared.
                    if (name.encodeToByteArray().size > choice.maxName) name = ""
                },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(choice == kind, onClick = null)
                Column(Modifier.padding(start = 12.dp, top = 6.dp, bottom = 6.dp)) {
                    Text(choice.title)
                    Text(choice.about, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Button(
            onClick = {
                scope.launch {
                    problem =
                        when (kind) {
                            Founding.CONFERENCE -> client.createConference(name.trim())
                            else -> client.createGroup(name.trim(), private = kind == Founding.PRIVATE)
                        }
                    if (problem == null) navigator.show(Page.Chats)
                }
            },
            enabled = name.isNotBlank(),
        ) { Text("Start") }
    }
}

/** A kind of new group for "Start a group", with its name limit in bytes. */
private enum class Founding(
    val title: String,
    val about: String,
    val maxName: Int,
) {
    PRIVATE("Private group", "Friends join when you invite them.", ToxCoreConstants.GROUP_MAX_GROUP_NAME_LENGTH),
    PUBLIC("Public group", "Anyone with its chat ID can join.", ToxCoreConstants.GROUP_MAX_GROUP_NAME_LENGTH),
    CONFERENCE("Conference", "For friends whose apps have no groups.", ToxCoreConstants.MAX_NAME_LENGTH),
}

@Composable
private fun JoinGroup(
    client: Client,
    navigator: Navigator,
) {
    var id by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Section("Join a public group") {
        OutlinedTextField(
            id,
            {
                id = it.filterNot(Char::isWhitespace)
                problem = null
            },
            Modifier.fillMaxWidth(),
            label = { Text("Chat ID") },
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            isError = problem != null,
            supportingText = { problem?.let { Text(it) } },
        )
        OutlinedTextField(
            password,
            { if (it.encodeToByteArray().size <= ToxCoreConstants.GROUP_MAX_PASSWORD_SIZE) password = it },
            Modifier.fillMaxWidth(),
            label = { Text("Password, if it has one") },
            singleLine = true,
        )
        Button(
            onClick = {
                scope.launch {
                    problem = client.joinGroup(id, password)
                    if (problem == null) navigator.show(Page.Chats)
                }
            },
            enabled = id.isNotEmpty(),
        ) { Text("Join") }
    }
}

@Composable
fun SettingsPage(
    state: ClientState,
    client: Client,
    profiles: Profiles,
    navigator: Navigator,
) {
    val settings = state.settings
    val stayConnected by profiles.stayConnected.collectAsState()
    PageScaffold("Settings", navigator) {
        TextSize(profiles)
        if (LocalPlatform.current.canStayConnected) {
            Section("Notifications") {
                Toggle(
                    "Stay connected",
                    "Messages keep arriving for every profile while kTox is closed. It shows a notification while it does.",
                    stayConnected,
                    profiles::setStayConnected,
                )
            }
        }
        AutoAccept(state.autoAccept, client)
        Section("Advanced") {
            QuoteSearch(profiles)
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Text("Network for ${state.profile.name.ifEmpty { "this profile" }}", style = MaterialTheme.typography.titleMedium)
            Text(
                "Only this profile uses these. Changes reconnect it to the Tox network.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Toggle("UDP", "Faster. Off: all traffic goes through TCP relays.", settings.udp) {
                client.updateSettings(settings.copy(udp = it))
            }
            HorizontalDivider()
            Toggle("IPv6", "Also connect over IPv6.", settings.ipv6) {
                client.updateSettings(settings.copy(ipv6 = it))
            }
            HorizontalDivider()
            Toggle("Local discovery", "Find Tox users on the same network directly.", settings.localDiscovery) {
                client.updateSettings(settings.copy(localDiscovery = it))
            }
            HorizontalDivider()
            ProxyRow(settings, client)
            HorizontalDivider()
            OwnNodes(settings, client)
        }
    }
}

@Composable
internal fun Toggle(
    title: String,
    description: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.clip(MaterialTheme.shapes.small).toggleable(checked, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked, onCheckedChange = null)
    }
}

@Composable
fun FriendPage(
    key: FriendKey,
    state: ClientState,
    client: Client,
    platform: Platform,
    navigator: Navigator,
) {
    val friend = state.friends.firstOrNull { it.key == key }
    val name = friend?.displayName ?: key.hex.take(SHORT_KEY)
    var confirm by remember { mutableStateOf(false) }
    PageScaffold(name, navigator) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Avatar(key.hex, name, size = 96.dp, friend?.connection, friend?.status ?: ToxUserStatus.NONE, friend?.avatar)
            Spacer(Modifier.height(8.dp))
            Text(name, style = MaterialTheme.typography.headlineSmall)
            if (friend != null) {
                if (friend.nickname.isNotEmpty() && friend.name.isNotEmpty()) {
                    Text("Calls themselves ${friend.name}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(presence(friend.connection, friend.status), color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (friend.statusMessage.isNotBlank()) {
                    Text(friend.statusMessage, Modifier.padding(top = 8.dp))
                }
            }
        }
        if (friend != null) {
            Nickname(friend, client)
            NotificationsSection(name, friend.mute, group = false) { client.mute(key, it) }
            Section("Messages") {
                Toggle("Hide after a zero byte", "Shows the rest of a message as \"\\0[12 bytes]\"", friend.hideAfterZero) {
                    client.setHideAfterZero(key, it)
                }
                HorizontalDivider()
                Toggle("Send pictures as QOI", "Lossless, but larger, and not every app shows QOI", friend.picturesAsQoi) {
                    client.setPicturesAsQoi(key, it)
                }
            }
        }
        Section("Public key") {
            Key(key.hex, platform)
        }
        Section("Remove") {
            Text(
                "Removes $name and your chat with them from this device.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = { confirm = true },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text("Remove friend") }
        }
    }
    if (confirm) {
        RemoveFriendDialog(name, onDismiss = { confirm = false }) {
            confirm = false
            client.delete(key)
            navigator.show(Page.Chats)
        }
    }
}

/** The nickname field of [friend], shown over their own name. */
@Composable
private fun Nickname(
    friend: Friend,
    client: Client,
) {
    Section("Nickname") {
        var nickname by rememberSaveable(friend.nickname) { mutableStateOf(friend.nickname) }
        OutlinedTextField(
            nickname,
            { nickname = it },
            Modifier.fillMaxWidth(),
            label = { Text("Only you see it") },
            placeholder = { Text(friend.name) },
            singleLine = true,
        )
        Button(onClick = { client.setNickname(friend.key, nickname.trim()) }, enabled = nickname.trim() != friend.nickname) {
            Text(if (nickname.isBlank() && friend.nickname.isNotEmpty()) "Use their name" else "Save")
        }
    }
}

/**
 * The account's devices, the home first. The list is only shown when there is more than one device. A home links new ones and takes them off.
 * On a linked device, the list is for telling them apart.
 */
@Composable
private fun Devices(
    state: ClientState,
    client: Client,
    platform: Platform,
) {
    val scope = rememberCoroutineScope()
    val home = state.linked == null
    var pairing by remember { mutableStateOf<String?>(null) }
    var devicesBefore by remember { mutableStateOf(0) }
    var shown by remember { mutableStateOf<Device?>(null) }
    // A link works once: it goes when a device used it.
    if (pairing != null && state.devices.size > devicesBefore) pairing = null
    val devices = state.devices.sortedByDescending { it.home }
    val linked = devices.any { !it.self }
    Section(if (linked) "Your devices" else "Devices") {
        Text(
            if (home) {
                "Your other devices can show this profile's chats. Its Tox runs here, and they keep in step with it."
            } else {
                "This account runs on ${homeName(state)}, which shares its chats with this one."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (linked) {
            for (device in devices) {
                Column(Modifier.fillMaxWidth().clickable { shown = device }.padding(vertical = 8.dp)) {
                    Text(device.label)
                    Text(
                        listOfNotNull(
                            "This device".takeIf { device.self },
                            "Can add and remove devices".takeIf { device.home },
                            device.online?.let { if (it) "Online" else "Offline" },
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (home) {
            pairing?.let { link ->
                Text(
                    "On the other device, choose Add a profile, then Join an account, and scan or paste this. It works once, for 10 minutes.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                QrCode(link, Modifier.align(Alignment.CenterHorizontally).size(220.dp))
                // Whole, as the other device takes it.
                SelectionContainer { Text(link, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
                FilledTonalButton(onClick = { platform.copy(link) }) { Text("Copy") }
            }
            Button(onClick = {
                scope.launch {
                    pairing = client.pairDevice()
                    devicesBefore = client.state.value.devices.size
                }
            }) { Text("Add a device") }
            Text(
                "Use this account on another phone or computer too",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    shown?.let { device ->
        DeviceDialog(device, homeName(state), removable = home && !device.home, onRemove = { client.removeDevice(device.key) }) {
            shown = null
        }
    }
}

/** Shows the details of a device. On the home, it can remove the device after asking the user. */
@Composable
private fun DeviceDialog(
    device: Device,
    home: String,
    removable: Boolean,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
) {
    var removing by remember { mutableStateOf(false) }
    if (removing) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Remove ${device.label}?") },
            text = { Text("It loses access to this account and its chats.") },
            confirmButton = {
                TextButton(onClick = {
                    onRemove()
                    onDismiss()
                }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        )
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(device.label) },
        text = {
            Column {
                Text(if (device.home) "Can add and remove devices" else "Added by $home")
                device.online?.let { Text(if (it) "Online" else "Offline") }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        dismissButton = {
            if (removable) TextButton(onClick = { removing = true }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
        },
    )
}

/** Device name, or the first characters of the key when the name is empty. */
private val Device.label: String get() = name.ifEmpty { "Device ${key.take(SHORT_KEY)}" }

/** Gets the name of the home device. */
private fun homeName(state: ClientState): String = state.devices.firstOrNull { it.home }?.label ?: "the other device"

/** The export section: saves the profile as a .tox file for other Tox apps, with an optional password. */
@Composable
private fun Export(
    client: Client,
    platform: Platform,
    name: String,
) {
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf<String?>(null) }
    Section("Export") {
        Text(
            "A .tox file has this Tox ID and its friends, for another Tox app or device. Chats stay here. " +
                "Anyone with the file can be you: a password encrypts it.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            password,
            { password = it },
            Modifier.fillMaxWidth(),
            label = { Text("Password (optional)") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
        )
        Button(onClick = {
            scope.launch {
                val file = client.exportSave(password)
                platform.saveFile("${safeName(name.ifEmpty { "profile" })}.tox", file) { saved = it?.let { "Saved as $it" } }
            }
        }) { Text("Export as .tox") }
        saved?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

/** Makes a profile for an account that runs on another device, from the link that device shows to pair with. */
@Composable
internal fun LinkDialog(
    profiles: Profiles,
    onDone: () -> Unit,
) {
    var link by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Join an account") },
        text = {
            Column {
                Text(
                    "On the device the account runs on, choose Add a device, and paste the link it shows here. This device then shows the chats of the account.",
                )
                OutlinedTextField(
                    link,
                    {
                        link = it
                        problem = null
                    },
                    Modifier.fillMaxWidth().padding(top = 8.dp).focusRequester(focus),
                    label = { Text("Link") },
                    placeholder = { Text("tox:…?pair=…") },
                    isError = problem != null,
                    supportingText = problem?.let { { Text(it) } },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                problem = profiles.link(link)
                if (problem == null) onDone()
            }, enabled = link.isNotBlank()) { Text("Join") }
        },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } },
    )
}

/**
 * Makes a profile from a .tox file the user picks, asking for its password if it's encrypted. [onDone] goes on
 * once there's a new profile, or the user gives up.
 */
@Composable
internal fun ImportDialog(
    profiles: Profiles,
    file: ByteArray,
    onDone: () -> Unit,
) {
    var password by remember { mutableStateOf("") }
    var result by remember { mutableStateOf(importSave(file, "")) }
    LaunchedEffect(result) {
        (result as? Imported.Save)?.let {
            profiles.import(it.save)
            onDone()
        }
    }
    if (result is Imported.Save) return
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Import a .tox file") },
        text = {
            Column {
                when (result) {
                    Imported.NotASave -> Text("That isn't a Tox profile.")
                    Imported.WrongPassword -> Text("The password is wrong.", color = MaterialTheme.colorScheme.error)
                    else -> Text("The file is encrypted: it opens with its password.")
                }
                if (result != Imported.NotASave) {
                    OutlinedTextField(
                        password,
                        { password = it },
                        Modifier.fillMaxWidth().padding(top = 8.dp),
                        label = { Text("Password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                    )
                }
            }
        },
        confirmButton = {
            if (result != Imported.NotASave) {
                TextButton(onClick = { result = importSave(file, password) }, enabled = password.isNotEmpty()) { Text("Open") }
            }
        },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } },
    )
}

/** The proxy Tox's traffic goes through, which a tap changes. */
@Composable
private fun ProxyRow(
    settings: Settings,
    client: Client,
) {
    var editing by remember { mutableStateOf(false) }
    val proxy = settings.proxy
    Row(Modifier.fillMaxWidth().clickable { editing = true }.padding(vertical = 4.dp)) {
        Column {
            Text("Proxy")
            Text(
                proxy?.let { "${it.kind.name} ${it.host}:${it.port}. UDP is off while it's on." } ?: "None",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (!editing) return
    var kind by remember { mutableStateOf(proxy?.kind) }
    var host by remember { mutableStateOf(proxy?.host.orEmpty()) }
    var port by remember { mutableStateOf(proxy?.port?.toString().orEmpty()) }
    val number = port.toIntOrNull()?.takeIf { it in 1..MAX_PORT }
    AlertDialog(
        onDismissRequest = { editing = false },
        title = { Text("Proxy") },
        text = {
            Column {
                for (choice in listOf(null) + ProxyKind.entries) {
                    Row(
                        Modifier.fillMaxWidth().selectable(choice == kind, role = Role.RadioButton) { kind = choice },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(choice == kind, onClick = null)
                        Text(choice?.name ?: "None", Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp))
                    }
                }
                if (kind != null) {
                    OutlinedTextField(host, { host = it.trim() }, Modifier.fillMaxWidth(), label = { Text("Host") }, singleLine = true)
                    OutlinedTextField(
                        port,
                        { if (it.all(Char::isDigit) && it.length <= PORT_DIGITS) port = it },
                        Modifier.fillMaxWidth(),
                        label = { Text("Port") },
                        singleLine = true,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    editing = false
                    client.updateSettings(settings.copy(proxy = kind?.let { k -> number?.let { Proxy(k, host, it) } }))
                },
                enabled = kind == null || (host.isNotEmpty() && number != null),
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = { editing = false }) { Text("Cancel") } },
    )
}

/** Bootstrap nodes of the user's own, tried each time besides a few built-in ones. */
@Composable
private fun OwnNodes(
    settings: Settings,
    client: Client,
) {
    var nodes by rememberSaveable(settings.nodes) { mutableStateOf(settings.nodes) }
    val valid = Settings(nodes = nodes).ownNodes.size
    val lines = nodes.lines().count { it.isNotBlank() }
    Text("Own bootstrap nodes")
    OutlinedTextField(
        nodes,
        { nodes = it },
        Modifier.fillMaxWidth(),
        placeholder = { Text("host port DHT-key, one a line") },
        supportingText = { if (lines > valid) Text("${lines - valid} of $lines lines aren't host, port and key.") },
        isError = lines > valid,
        minLines = 2,
    )
    Button(onClick = { client.updateSettings(settings.copy(nodes = nodes.trim())) }, enabled = nodes.trim() != settings.nodes) {
        Text("Save")
    }
}

/** The text size setting, on top of the system text size. */
@Composable
private fun TextSize(profiles: Profiles) {
    val size by profiles.textSize.collectAsState()
    Section("Appearance") {
        Text("Text size")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            for (choice in TEXT_SIZES) {
                FilterChip(
                    selected = choice == size,
                    onClick = { profiles.setTextSize(choice) },
                    label = { Text("${(choice * PERCENT).roundToInt()}%") },
                )
            }
        }
    }
}

/** The setting for how far back to search for the original of a quote. */
@Composable
private fun QuoteSearch(profiles: Profiles) {
    val messages by profiles.quoteSearch.collectAsState()
    Text("Find the message of a quote")
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        for (choice in QUOTE_SEARCH_CHOICES) {
            FilterChip(selected = choice == messages, onClick = { profiles.setQuoteSearch(choice) }, label = { Text("$choice") })
        }
    }
    Text(
        "Messages back from the reply.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** The numbers of messages that the user can choose to search back. */
private val QUOTE_SEARCH_CHOICES = listOf(50, 100, 200, 500, 1000)

/** The text size choices, as factors of the system size. */
private val TEXT_SIZES = listOf(0.85f, 1f, 1.15f, 1.3f, 1.5f)
private const val PERCENT = 100

/** How big friends' files may be to start without asking. */
@Composable
private fun AutoAccept(
    bytes: Long,
    client: Client,
) {
    var choosing by remember { mutableStateOf(false) }
    Section("Files") {
        Row(Modifier.fillMaxWidth().clickable { choosing = true }.padding(vertical = 4.dp)) {
            Column {
                Text("Accept files without asking")
                Text(autoAcceptText(bytes), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (choosing) {
        AlertDialog(
            onDismissRequest = { choosing = false },
            title = { Text("Accept files without asking") },
            text = {
                Column {
                    for (megabytes in AUTO_ACCEPT_CHOICES) {
                        val choice = megabytes * MEBIBYTE
                        Text(
                            autoAcceptText(choice),
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    choosing = false
                                    client.setAutoAccept(choice)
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

private fun autoAcceptText(bytes: Long) = if (bytes == 0L) "Never" else "Up to ${fileSize(bytes)}"

/** The size choices in MiB for accepting files without asking. */
private val AUTO_ACCEPT_CHOICES = listOf(0L, 1, 4, 16, 64, 256)
private const val MEBIBYTE = 1024L * 1024

@Composable
internal fun RemoveFriendDialog(
    name: String,
    onDismiss: () -> Unit,
    onRemove: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Remove $name?") },
        text = { Text("Your chat with them goes too. They can send you a friend request again.") },
        confirmButton = { TextButton(onClick = onRemove) { Text("Remove") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Ports have at most 5 digits. */
private const val PORT_DIGITS = 5
