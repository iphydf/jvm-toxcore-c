package chat.tox.ktox.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.tox.ktox.AudioOutput
import chat.tox.ktox.Call
import chat.tox.ktox.Client
import chat.tox.ktox.ClientState
import chat.tox.ktox.VideoFrame
import chat.tox.ktox.duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

@Composable
fun CallPage(
    state: ClientState,
    client: Client,
    navigator: Navigator,
) {
    val call = state.call
    Box(Modifier.fillMaxSize().background(CALL_BACKGROUND)) {
        if (call == null) {
            Text("The call ended.", Modifier.align(Alignment.Center), color = Color.White)
            return@Box
        }
        val friend = state.friends.firstOrNull { it.key == call.friend }
        val name = friend?.displayName ?: call.friend.short
        val friendVideo = video(client.callVideo.friend, 1).takeIf { call.answered && call.friendVideo }
        if (friendVideo != null) {
            Image(friendVideo, "$name's video", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            // Darken the top to keep the name and buttons readable on a light picture.
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(SCRIM_HEIGHT)
                    .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.6f), Color.Transparent))),
            )
        }
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = { navigator.back() },
                ) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to the chats", tint = Color.White) }
                if (friendVideo != null) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            name,
                            color = Color.White,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val status = callStatus(call)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(status.primary, color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.bodySmall)
                            status.detail?.let {
                                Text(it, color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (friendVideo == null) {
                    Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Avatar(call.friend.hex, name, size = 128.dp, picture = friend?.avatar)
                        Spacer(Modifier.height(24.dp))
                        Text(
                            name,
                            color = Color.White,
                            style = MaterialTheme.typography.headlineMedium,
                            maxLines = 2,
                            textAlign = TextAlign.Center,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(8.dp))
                        val status = callStatus(call)
                        Text(status.primary, color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.titleMedium)
                        status.detail?.let {
                            Spacer(Modifier.height(4.dp))
                            Text(it, color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                val self = video(client.callVideo.self, 2).takeIf { call.video }
                if (self != null) {
                    Image(
                        self,
                        "Your video",
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(16.dp)
                            .size(SELF_WIDTH, SELF_WIDTH * 4 / 3)
                            .clip(RoundedCornerShape(12.dp)),
                        contentScale = ContentScale.Crop,
                    )
                }
            }
            call.problem?.let {
                Text(
                    it,
                    Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                    color = Color(0xFFFFC53D),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Controls(call, client)
        }
    }
}

@Composable
private fun Controls(
    call: Call,
    client: Client,
) {
    val platform = LocalPlatform.current
    Box(
        Modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.5f))))
            .padding(top = 16.dp, bottom = 32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            if (!call.outgoing && call.ringing) {
                CallButton(CallIcons.CallEnd, "Decline", RED) { client.hangUp() }
                CallButton(Icons.Default.Call, "Answer", GREEN) { platform.askForCall(video = false) { client.answer(video = false) } }
                if (platform.cameras > 0) {
                    CallButton(
                        CallIcons.Videocam,
                        "With video",
                        GREEN,
                    ) { platform.askForCall(video = true) { client.answer(video = true) } }
                }
                return@Row
            }
            // If the call is on another device, we can only hang up from here.
            if (call.onDevice) {
                CallButton(CallIcons.CallEnd, if (call.ringing) "Cancel" else "Hang up", RED) { client.hangUp() }
                return@Row
            }
            Toggle(if (call.muted) CallIcons.MicOff else CallIcons.Mic, if (call.muted) "Unmute" else "Mute", call.muted) {
                client.setMuted(!call.muted)
            }
            if (platform.cameras > 0) {
                Toggle(if (call.video) CallIcons.Videocam else CallIcons.VideocamOff, "Video", call.video) {
                    if (call.video) client.setVideo(false) else platform.askForCall(video = true) { client.setVideo(true) }
                }
            }
            if (call.video && platform.cameras > 1) {
                Toggle(CallIcons.SwitchCamera, "Flip", false) { client.switchCamera() }
            }
            Output(call, client)
            CallButton(CallIcons.CallEnd, if (call.ringing) "Cancel" else "Hang up", RED) { client.hangUp() }
        }
    }
}

/**
 * The audio output button, only on devices with an earpiece. If the loudspeaker and the earpiece are the only outputs,
 * this toggles the loudspeaker. Otherwise, it opens a menu of outputs. The icon shows the output in use.
 */
@Composable
private fun Output(
    call: Call,
    client: Client,
) {
    val platform = LocalPlatform.current
    val speaker = call.output == AudioOutput.SPEAKER
    var choosing by remember { mutableStateOf<List<AudioOutput>?>(null) }
    if (!platform.hasEarpiece) return
    val outputs = platform.audioOutputs()
    val menu = outputs.size > 2
    Box {
        val icon = if (menu) OUTPUT_ICONS.getValue(call.output) else CallIcons.VolumeUp
        Toggle(icon, if (menu) "Audio" else "Speaker", speaker) {
            if (menu) {
                choosing = outputs
            } else {
                client.setOutput(if (speaker) AudioOutput.EARPIECE else AudioOutput.SPEAKER)
            }
        }
        DropdownMenu(choosing != null, onDismissRequest = { choosing = null }) {
            for (output in choosing.orEmpty()) {
                DropdownMenuItem(
                    text = { Text(OUTPUT_NAMES.getValue(output)) },
                    leadingIcon = { Icon(OUTPUT_ICONS.getValue(output), null) },
                    onClick = {
                        choosing = null
                        client.setOutput(output)
                    },
                )
            }
        }
    }
}

private val OUTPUT_NAMES =
    mapOf(
        AudioOutput.EARPIECE to "Phone",
        AudioOutput.SPEAKER to "Speaker",
        AudioOutput.WIRED to "Headset",
        AudioOutput.BLUETOOTH to "Bluetooth",
    )

private val OUTPUT_ICONS =
    mapOf(
        AudioOutput.EARPIECE to Icons.Default.Phone,
        AudioOutput.SPEAKER to CallIcons.VolumeUp,
        AudioOutput.WIRED to CallIcons.Headset,
        AudioOutput.BLUETOOTH to CallIcons.Bluetooth,
    )

/** A round button that's lit while [on]. */
@Composable
private fun Toggle(
    icon: ImageVector,
    label: String,
    on: Boolean,
    onClick: () -> Unit,
) = CallButton(icon, label, if (on) Color.White else Color.White.copy(alpha = 0.18f), if (on) CALL_BACKGROUND else Color.White, onClick)

@Composable
private fun CallButton(
    icon: ImageVector,
    label: String,
    color: Color,
    content: Color = Color.White,
    onClick: () -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(
            onClick = onClick,
            shape = CircleShape,
            color = color,
            modifier = Modifier.size(BUTTON_SIZE),
        ) {
            Box(contentAlignment = Alignment.Center) { Icon(icon, label, Modifier.size(28.dp), tint = content) }
        }
        Spacer(Modifier.height(6.dp))
        Text(label, color = Color.White, style = MaterialTheme.typography.labelMedium, maxLines = 1)
    }
}

/** This bar sits above the other pages during a call. Clicking it goes back to the call page. */
@Composable
fun CallBar(
    state: ClientState,
    onClick: () -> Unit,
) {
    val call = state.call ?: return
    val name = state.friends.firstOrNull { it.key == call.friend }?.displayName ?: call.friend.short
    Row(
        Modifier
            .fillMaxWidth()
            .background(GREEN)
            .clickable(onClick = onClick)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.Call, null, Modifier.size(18.dp), tint = Color.White)
        Spacer(Modifier.width(12.dp))
        val status = callStatus(call)
        Column(Modifier.weight(1f)) {
            Text(
                name,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(status.primary, color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.labelSmall)
                status.detail?.let {
                    Text(it, color = Color.White.copy(alpha = 0.75f), style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        Spacer(Modifier.width(8.dp))
        Text("Back to the call", color = Color.White, style = MaterialTheme.typography.labelLarge)
    }
}

private data class CallStatus(
    val primary: String,
    val detail: String? = null,
)

/** Get the status text for a call. Once the call is answered, this includes its length and updates every second. */
@Composable
private fun callStatus(call: Call): CallStatus {
    val now by produceState(System.currentTimeMillis(), call.started) {
        while (true) {
            value = System.currentTimeMillis()
            delay(1000 - value % 1000)
        }
    }
    val elapsed = duration((now - call.started).coerceAtLeast(0) / 1000)
    return when {
        call.onDevice && call.ringing -> CallStatus("Calling from another device…")
        call.onDevice -> CallStatus(elapsed, "On another device")
        call.outgoing && call.ringing -> CallStatus("Calling…")
        call.ringing -> CallStatus(if (call.videoCall) "Incoming video call" else "Incoming call")
        !call.friendAudio -> CallStatus(elapsed, "They're muted")
        else -> CallStatus(elapsed)
    }
}

/** Get the newest frame from [frames] as an image, made off the UI thread. The image takes every [step]th pixel. */
@Composable
private fun video(
    frames: StateFlow<VideoFrame?>,
    step: Int,
): ImageBitmap? {
    val platform = LocalPlatform.current
    val images = remember(platform) { platform.videoImages() }
    val image by produceState<ImageBitmap?>(null, frames) {
        // `StateFlow` drops frames that come in while we make an image.
        frames.collect { frame -> value = frame?.let { withContext(Dispatchers.Default) { images.image(it, step) } } }
    }
    return image
}

private val CALL_BACKGROUND = Color(0xFF111418)
private val RED = Color(0xFFE5484D)
private val GREEN = Color(0xFF2F9E62)
private val BUTTON_SIZE = 64.dp
private val SELF_WIDTH = 108.dp
private val SCRIM_HEIGHT = 120.dp
