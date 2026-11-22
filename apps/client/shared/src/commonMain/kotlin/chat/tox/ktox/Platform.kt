package chat.tox.ktox

import androidx.compose.ui.graphics.ImageBitmap
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import im.tox.tox4j.core.ToxCoreEvent
import im.tox.tox4j.core.enums.ToxLogLevel
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.UnknownHostException

/** An exception thrown when the key for the profile data is missing or wrong, e.g. after a keystore reset. */
class StorageLocked : IOException("Keystore key missing for this profile; cannot open chats.")

/** A file that the user picked to send. */
class PickedFile(
    val name: String,
    val open: () -> InputStream,
)

/** The commit of a kTox build (with `-dirty` for uncommitted changes), and whether the build is debuggable. */
data class AppBuild(
    val commit: String,
    val debuggable: Boolean,
)

/**
 * Things that Android and desktops do differently. The notification functions are called on the Tox thread of their
 * profile.
 */
interface Platform {
    val build: AppBuild get() = AppBuild("unknown", debuggable = true)

    fun copy(text: String)

    /** Open the SQLite database at [path]. Phones encrypt it with a key from the system keystore. */
    fun openDatabase(path: String): SQLiteConnection = BundledSQLiteDriver().open(path)

    /** Seal a Tox [save] for disk. Phones encrypt it with the database key. */
    fun seal(save: ByteArray): ByteArray = save

    /**
     * Unseal a save that [seal] wrote. This also reads unencrypted saves from older kTox versions. Throws
     * [StorageLocked] if the key is missing.
     */
    fun unseal(kept: ByteArray): ByteArray = kept

    /** Forget the key for the profile data. This makes the old data unreadable. We make a new key when we need one. */
    fun forgetKey() {}

    fun notifyMessage(
        profile: ProfileId,
        friend: Friend,
        message: Message,
    ) {}

    fun notifyRequest(
        profile: ProfileId,
        request: FriendRequest,
    ) {}

    fun notifyInvite(
        profile: ProfileId,
        friend: Friend,
        invite: GroupInvite,
    ) {}

    fun notifyGroupMessage(
        profile: ProfileId,
        group: Group,
        message: GroupMessage,
    ) {}

    fun clearNotifications(
        profile: ProfileId,
        friend: FriendKey,
    ) {}

    fun clearGroupNotifications(
        profile: ProfileId,
        group: GroupId,
    ) {}

    /** Called when [profile] is deleted. Remove its notifications. */
    fun clearProfile(profile: ProfileId) {}

    /** Ask the user for a file (or a picture if [images]), and pass it to [picked] unless the user cancels. */
    fun pickFile(
        images: Boolean,
        picked: (PickedFile) -> Unit,
    )

    /** Open [file] in the app for its type. */
    fun open(
        file: File,
        name: String,
    )

    /** Ask where to save [bytes] as [name]. Pass where they went to [saved], or `null` if the user cancelled. */
    fun saveFile(
        name: String,
        bytes: ByteArray,
        saved: (String?) -> Unit,
    )

    /** Copy [file] into the downloads folder named [name]. Return a display location or `null` on failure. */
    fun saveToDownloads(
        file: File,
        name: String,
    ): String?

    /**
     * Decode [file] as an image at most [size] pixels wide and high. Return `null` if it isn't an image. This is slow,
     * so don't call it on the UI thread.
     */
    fun decodeImage(
        file: File,
        size: Int,
    ): ImageBitmap?

    /**
     * Decode [file] at full size and upright. Return `null` if it isn't an image. This is slow, so don't call it on
     * the UI thread.
     */
    fun pixels(file: File): Pixels?

    /** True if there's a camera app to take a picture with. */
    val canTakePicture: Boolean get() = false

    /** Take a picture with the camera app. If the user cancels, we don't call [taken]. */
    fun takePicture(taken: (PickedFile) -> Unit) {}

    /** True if the device has location services. */
    val canLocate: Boolean get() = false

    /** Find where the device is, asking the user first. Pass `null` to [found] if that fails. */
    fun locate(found: (Location?) -> Unit) = found(null)

    /** Show [location] on a map. */
    fun showLocation(location: Location)

    /** Cut [image] to a square of at most [size] pixels, as a PNG. Return `null` if it isn't an image. */
    fun avatarPng(
        image: ByteArray,
        size: Int,
    ): ByteArray?

    /** Make a [VideoImages] for one video view on screen. */
    fun videoImages(): VideoImages

    /** The name of this device, for the device list of a linked account. Empty if we don't know it. */
    val deviceName: String
        get() =
            try {
                InetAddress
                    .getLocalHost()
                    .hostName
                    .takeIf { it != "localhost" }
                    .orEmpty()
            } catch (_: UnknownHostException) {
                // Some machines can't look up their own name.
                ""
            }

    /** The name of the operating system, like "Debian GNU/Linux 13", for the other devices of the account. */
    val osName: String
        get() =
            File("/etc/os-release")
                .takeIf { it.canRead() }
                ?.readLines()
                ?.firstNotNullOfOrNull { it.removePrefix("PRETTY_NAME=").takeIf { name -> name != it } }
                ?.trim('"')
                ?: System.getProperty("os.name").orEmpty()

    fun log(message: String) = println("kTox: $message")

    /** The least severe toxcore messages to [log], or `null` for none. Each message costs Tox time. */
    val toxLogLevel: ToxLogLevel? get() = null

    /** Log [event] if it is at least [toxLogLevel]. */
    fun log(event: ToxCoreEvent.Log) {
        val least = toxLogLevel ?: return
        if (event.level >= least) log("tox ${event.level} ${event.file}:${event.line} ${event.func}: ${event.message}")
    }

    /**
     * Start microphone and speaker audio. Capture runs on a separate thread and passes [AUDIO_FRAME] samples to
     * [recorded]. Input is mono at [AUDIO_RATE]. Playback reads frames from [playout]. Call [outputsChanged] when a
     * headset connects or disconnects. Return `null` if audio hardware is unavailable.
     */
    fun openSound(
        recorded: (ShortArray) -> Unit,
        playout: Playout,
        outputsChanged: () -> Unit,
    ): CallSound? = null

    /** The number of cameras. Phones have a front and a back one. */
    val cameras: Int get() = 0

    /**
     * Start the front or back camera. It gives [frame] upright pictures on its own thread. Return `null` if the camera
     * can't start.
     */
    fun openCamera(
        front: Boolean,
        frame: (VideoFrame) -> Unit,
    ): AutoCloseable? = null

    /**
     * Return available call audio outputs on phones in preference order. We list headsets before built-in phone
     * outputs.
     */
    fun audioOutputs(): List<AudioOutput> = emptyList()

    /** True if there's an earpiece as well as a loudspeaker. */
    val hasEarpiece: Boolean get() = false

    /**
     * Ask for the microphone (and the camera if [video]), then call [then]. If the user refuses a permission, the call
     * goes on without it.
     */
    fun askForCall(
        video: Boolean,
        then: () -> Unit,
    ) = then()

    /**
     * Notify the platform when a [profile] call changes or ends (`null`). A phone displays the call externally to
     * sustain background calls. Only a single profile can call at a time.
     */
    fun callChanged(
        profile: ProfileId,
        call: Call?,
        friend: Friend?,
    ) {}

    /** True if Tox can stay connected while the app is closed. If false, the UI doesn't show the setting. */
    val canStayConnected: Boolean get() = false

    /** True if every profile stays connected while the app is closed. The platform stores this setting. */
    var stayConnected: Boolean
        get() = false
        set(_) {}
}
