@file:OptIn(ExperimentalMaterial3Api::class)

package chat.tox.ktox.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.sqlite.SQLiteException
import chat.tox.ktox.Backup
import chat.tox.ktox.Imported
import chat.tox.ktox.NewerStore
import chat.tox.ktox.Profiles
import chat.tox.ktox.importFile
import im.tox.tox4j.core.exceptions.ToxNewException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.time.LocalDate

/** The settings section to back up and restore all profiles. */
@Composable
internal fun BackupSection(
    profiles: Profiles,
    navigator: Navigator,
) {
    var asking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    val restore = rememberImport(profiles::restore) { navigator.show(Page.Chats) }
    Section("Backup") {
        Text(
            "Save the chats, contacts and keys of all profiles to a file. It doesn't include the files in your chats.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(onClick = { asking = true }) { Text("Back up profiles") }
        result?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        OutlinedButton(onClick = restore) { Text("Restore profiles") }
    }
    if (asking) {
        BackupDialog(profiles) {
            asking = false
            result = it
        }
    }
}

/**
 * Ask for a password, make a backup and let the user save it. We call [onDone] with a message about the result, or with
 * `null` if the user cancelled.
 */
@Composable
private fun BackupDialog(
    profiles: Profiles,
    onDone: (String?) -> Unit,
) {
    val platform = LocalPlatform.current
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    PasswordDialog(
        title = "Back up profiles",
        password = password,
        onPassword = { password = it },
        // Show the password, because a typo would make the backup useless.
        hidden = false,
        hint = "You need it to restore the backup.",
        busy = busy,
        action = "Back up",
        onDismiss = { onDone(null) },
    ) {
        if (busy) return@PasswordDialog
        busy = true
        scope.launch {
            try {
                val backup = profiles.backUp(password)
                platform.saveFile("ktox-${LocalDate.now()}.backup", backup) { onDone(if (it == null) "Not saved." else "Saved as $it") }
            } catch (e: IOException) {
                platform.log("Failed to back up: $e")
                onDone("Couldn't make the backup.")
            } catch (e: SQLiteException) {
                platform.log("Failed to back up: $e")
                onDone("Couldn't make the backup.")
            }
        }
    }
}

/**
 * Get a function that asks for a `.tox` file or a backup and passes the profiles to [add]. This returns the number of
 * new profiles. We call [onAdded] if there were any.
 */
@Composable
internal fun rememberImport(
    add: suspend (Backup) -> Int,
    onAdded: () -> Unit,
): () -> Unit {
    val platform = LocalPlatform.current
    val scope = rememberCoroutineScope()
    var file by remember { mutableStateOf<ByteArray?>(null) }
    file?.let {
        ImportDialog(it, add) { added ->
            file = null
            if (added) onAdded()
        }
    }
    return {
        platform.pickFile(images = false) { picked ->
            scope.launch {
                file =
                    withContext(Dispatchers.IO) {
                        try {
                            picked.open().use { it.readBytes() }
                        } catch (_: IOException) {
                            // We can't read an empty file either, and the dialog says so.
                            ByteArray(0)
                        }
                    }
            }
        }
    }
}

/** Pass the profiles in [file] to [add]. The dialog only shows if we need a password or if something goes wrong. */
@Composable
internal fun ImportDialog(
    file: ByteArray,
    add: suspend (Backup) -> Int,
    onDone: (added: Boolean) -> Unit,
) {
    val platform = LocalPlatform.current
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<Imported?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    suspend fun open() {
        if (busy) return
        busy = true
        val opened = withContext(Dispatchers.IO) { importFile(file, password) }
        if (opened is Imported.Profiles) {
            problem =
                try {
                    if (add(opened.backup) > 0) return onDone(true)
                    "You already have the profiles in this file."
                } catch (_: NewerStore) {
                    "This backup is from a newer version of kTox."
                } catch (e: IOException) {
                    platform.log("Failed to import: $e")
                    "Couldn't add the profiles in this file."
                } catch (e: SQLiteException) {
                    platform.log("Failed to import: $e")
                    "Couldn't add the profiles in this file."
                } catch (e: ToxNewException) {
                    platform.log("Failed to import: $e")
                    "Couldn't add the profiles in this file."
                }
        }
        result = opened
        busy = false
    }
    LaunchedEffect(file) { open() }
    when (result) {
        null -> {}

        Imported.Locked, Imported.WrongPassword -> {
            PasswordDialog(
                title = "Import profiles",
                password = password,
                onPassword = { password = it },
                hidden = true,
                hint = if (result == Imported.WrongPassword) "Wrong password." else "This file is encrypted.",
                wrong = result == Imported.WrongPassword,
                busy = busy,
                action = "Import",
                onDismiss = { onDone(false) },
            ) { scope.launch { open() } }
        }

        Imported.NoProfiles, is Imported.Profiles -> {
            AlertDialog(
                onDismissRequest = { onDone(false) },
                title = { Text("Import profiles") },
                text = { Text(problem ?: "This isn't a .tox file or a kTox backup.") },
                confirmButton = { TextButton(onClick = { onDone(false) }) { Text("Close") } },
            )
        }
    }
}

/** Ask for a password. While [busy], the dialog shows progress and the user can't close it. */
@Composable
private fun PasswordDialog(
    title: String,
    password: String,
    onPassword: (String) -> Unit,
    hidden: Boolean,
    hint: String,
    busy: Boolean,
    action: String,
    onDismiss: () -> Unit,
    wrong: Boolean = false,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    password,
                    onPassword,
                    Modifier.fillMaxWidth(),
                    enabled = !busy,
                    label = { Text("Password") },
                    supportingText = { Text(hint) },
                    isError = wrong,
                    singleLine = true,
                    visualTransformation = if (hidden) PasswordVisualTransformation() else VisualTransformation.None,
                    // Disable word suggestions for the password.
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton(onClick = onConfirm, enabled = password.isNotEmpty() && !busy) { Text(action) } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") } },
    )
}

/** The page of a profile that we can't read. The user can restore a backup or start with a new profile. */
@Composable
internal fun LockedPage(
    profiles: Profiles,
    navigator: Navigator,
    openMenu: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    val clients by profiles.clients.collectAsState()
    val others = clients.map { it.state.collectAsState().value }.any { !it.locked }
    val restore = rememberImport(profiles::replaceLocked) { navigator.show(Page.Chats) }
    Scaffold(
        topBar = {
            // Without another profile, nothing in the menu works.
            if (others) {
                TopAppBar(
                    title = {},
                    navigationIcon = { IconButton(onClick = openMenu) { Icon(Icons.Default.Menu, "Profiles and settings") } },
                )
            }
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("kTox can't open its data", textAlign = TextAlign.Center, style = MaterialTheme.typography.headlineSmall)
            Text(
                "If you copied it from another phone, its key is still on that phone. Back up your profiles there, then restore them here.",
                Modifier.widthIn(max = 480.dp),
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = restore) { Text("Restore a backup") }
            TextButton(onClick = { confirm = true }) { Text("Start fresh") }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Start fresh?") },
            text = { Text("This deletes the profiles and chats that kTox can't open.") },
            confirmButton = {
                TextButton(onClick = {
                    if (confirm) scope.launch { profiles.replaceLocked() }
                    confirm = false
                    navigator.show(Page.Chats)
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}
