package chat.tox.ktox

import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Takes pictures as they are, so tests can check what arrives. Its microphone hums, its camera films grey,
 * and its speaker keeps the pitch of the sound it played.
 */
internal class TestPlatform : Platform {
    /** The pitch of each frame played, in Hz, or 0 if it was quiet. */
    val heard = MutableStateFlow(listOf<Int>())

    /** The texts of the messages notified of. */
    val notified = MutableStateFlow(listOf<String>())

    override fun notifyMessage(
        profile: ProfileId,
        friend: Friend,
        message: Message,
    ) = notified.update { it + message.text }

    override fun notifyGroupMessage(
        profile: ProfileId,
        group: Group,
        message: GroupMessage,
    ) = notified.update { it + message.text }

    override fun copy(text: String) {}

    override fun videoImages(): VideoImages = error("tests don't show pictures")

    override fun openSound(
        recorded: (ShortArray) -> Unit,
        playout: Playout,
    ): CallSound {
        val thread =
            thread(name = "test sound") {
                var n = 0L
                while (!Thread.interrupted()) {
                    recorded(ShortArray(AUDIO_FRAME) { (sin(2 * PI * 440 * (n + it) / AUDIO_RATE) * 8000).toInt().toShort() })
                    n += AUDIO_FRAME
                    val played = playout.next()
                    heard.update { it + pitch(played) }
                    try {
                        Thread.sleep(20)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        return object : CallSound {
            override fun close() {
                thread.interrupt()
                thread.join()
            }
        }
    }

    override val cameras get() = 1

    override fun openCamera(
        front: Boolean,
        frame: (VideoFrame) -> Unit,
    ): AutoCloseable {
        val thread =
            thread(name = "test camera") {
                while (!Thread.interrupted()) {
                    frame(VideoFrame(64, 48, ByteArray(64 * 48) { 100 }, ByteArray(32 * 24) { -128 }, ByteArray(32 * 24) { -128 }))
                    try {
                        Thread.sleep(50)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        return AutoCloseable {
            thread.interrupt()
            thread.join()
        }
    }

    override fun pickFile(
        images: Boolean,
        picked: (PickedFile) -> Unit,
    ) {}

    override fun open(
        file: File,
        name: String,
    ) {}

    override fun saveToDownloads(
        file: File,
        name: String,
    ): String? = null

    override fun decodeImage(
        file: File,
        size: Int,
    ): ImageBitmap? = null

    override fun pixels(file: File): Pixels? = null

    override fun showLocation(location: Location) {}

    override fun saveFile(
        name: String,
        bytes: ByteArray,
        saved: (String?) -> Unit,
    ) = saved(null)

    override fun avatarPng(
        image: ByteArray,
        size: Int,
    ) = image
}

/** Louder than silence: the hum is 8000. */
private const val LOUD = 2000

/** The pitch of a loud frame, from how often it crosses zero, or 0 for a quiet one. */
private fun pitch(frame: SoundFrame): Int {
    val samples = frame.pcm.filterIndexed { i, _ -> i % frame.channels == 0 }
    if (samples.maxOf { abs(it.toInt()) } < LOUD) return 0
    val crossings = samples.zipWithNext().count { (x, y) -> (x < 0) != (y < 0) }
    return crossings * frame.rate / samples.size / 2
}
