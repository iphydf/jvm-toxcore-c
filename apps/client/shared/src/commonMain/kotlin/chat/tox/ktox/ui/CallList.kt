package chat.tox.ktox.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.tox.ktox.CallOutcome
import chat.tox.ktox.Client
import chat.tox.ktox.ClientState
import chat.tox.ktox.Message
import chat.tox.ktox.callText
import im.tox.tox4j.core.enums.ToxUserStatus

private const val CALLS_SHOWN = 200

/** The latest calls with any friend. A tap opens the chat, and the button calls back. */
@Composable
internal fun CallList(
    state: ClientState,
    client: Client,
    navigator: Navigator,
    modifier: Modifier,
) {
    // Each new call becomes the last message of a friend. We reload the list when a friend's last call changes.
    val lastCalls = state.friends.mapNotNull { friend -> friend.last?.takeIf { it.call != null }?.id }
    val calls by produceState(emptyList<Message>(), client, lastCalls) { value = client.calls(CALLS_SHOWN) }
    if (calls.isEmpty()) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("No calls yet", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    val platform = LocalPlatform.current
    LazyColumn(modifier.fillMaxSize()) {
        items(calls, key = { it.id.value }) { message ->
            val friend = state.friends.firstOrNull { it.key == message.friend }
            val name = friend?.displayName ?: message.friend.short
            val call = message.call ?: return@items
            val missed = !message.outgoing && call.outcome == CallOutcome.MISSED
            val colors = MaterialTheme.colorScheme
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { navigator.show(Page.Chat(message.friend)) }
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Avatar(
                    message.friend.hex,
                    name,
                    connection = friend?.connection,
                    status = friend?.status ?: ToxUserStatus.NONE,
                    picture = friend?.avatar,
                )
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            name,
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium,
                            color = if (missed) colors.error else colors.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            shortTime(message.time),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            when {
                                missed -> ListIcons.CallMissed
                                message.outgoing -> ListIcons.CallMade
                                else -> ListIcons.CallReceived
                            },
                            null,
                            Modifier.size(16.dp),
                            tint = if (missed) colors.error else colors.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            message.callText(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                val video = call.video && platform.cameras > 0
                IconButton(
                    onClick = { platform.askForCall(video) { client.call(message.friend, video) } },
                    enabled = canCall(friend, state, client),
                ) {
                    if (video) Icon(CallIcons.Videocam, "Video call $name back") else Icon(Icons.Default.Call, "Call $name back")
                }
            }
        }
    }
}
