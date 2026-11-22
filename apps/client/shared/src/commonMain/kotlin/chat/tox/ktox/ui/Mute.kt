package chat.tox.ktox.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import chat.tox.ktox.Mute
import java.util.concurrent.TimeUnit

/** Mute durations in milliseconds. `null` mutes until the user unmutes. */
private val MUTE_CHOICES =
    listOf(
        "For 1 hour" to TimeUnit.HOURS.toMillis(1),
        "For 8 hours" to TimeUnit.HOURS.toMillis(8),
        "For 1 week" to TimeUnit.DAYS.toMillis(7),
        "Always" to null,
    )

/**
 * Ask how long to mute [name] for. With [group], the dialog also offers to let mentions through, on by default.
 */
@Composable
internal fun MuteDialog(
    name: String,
    group: Boolean,
    onMute: (Mute) -> Unit,
    onDismiss: () -> Unit,
) {
    var mentions by remember { mutableStateOf(true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Mute $name") },
        text = {
            Column {
                for ((label, millis) in MUTE_CHOICES) {
                    Text(
                        label,
                        Modifier
                            .fillMaxWidth()
                            .clickable { onMute(Mute(millis?.let { System.currentTimeMillis() + it }, group && mentions)) }
                            .padding(vertical = 12.dp),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
                if (group) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .toggleable(mentions, role = Role.Checkbox) { mentions = it }
                            .padding(top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(mentions, onCheckedChange = null)
                        Text("Still notify me when mentioned", Modifier.padding(start = 12.dp))
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** A short text for an active mute, e.g. "Muted until 18:30". */
internal fun mutedText(mute: Mute): String =
    when (val until = mute.until) {
        null -> "Muted"
        else -> "Muted until ${if (day(until) == day(System.currentTimeMillis())) clock(until) else "${shortTime(until)}, ${clock(until)}"}"
    }

/** The notification settings of a chat page. */
@Composable
internal fun NotificationsSection(
    name: String,
    mute: Mute?,
    group: Boolean,
    onChange: (Mute?) -> Unit,
) {
    var asking by remember { mutableStateOf(false) }
    val active = mute?.takeIf { it.active(System.currentTimeMillis()) }
    Section("Notifications") {
        Toggle("Mute", active?.let(::mutedText) ?: "Every message notifies", active != null) {
            if (it) asking = true else onChange(null)
        }
        if (group && active != null) {
            Toggle("Still notify me when mentioned", "Includes private messages in this group", active.mentions) {
                onChange(active.copy(mentions = it))
            }
        }
    }
    if (asking) {
        MuteDialog(name, group, onMute = {
            asking = false
            onChange(it)
        }) { asking = false }
    }
}
