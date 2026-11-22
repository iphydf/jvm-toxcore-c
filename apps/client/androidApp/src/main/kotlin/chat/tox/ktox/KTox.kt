package chat.tox.ktox

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.ExifInterface
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.FileProvider
import androidx.sqlite.SQLiteConnection
import chat.tox.ktox.ui.Navigator
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlin.math.min

/** The application object. It holds the Tox profiles, as they must outlive the activity. */
class KTox :
    Application(),
    Platform {
    lateinit var profiles: Profiles
        private set

    /** This is here, not in the activity, because rotating the phone recreates the activity. */
    val navigator = Navigator()

    private val notifications get() = getSystemService(NotificationManager::class.java)

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannels(
            listOf(
                NotificationChannel(MESSAGES, "Messages", NotificationManager.IMPORTANCE_HIGH),
                NotificationChannel(REQUESTS, "Friend requests", NotificationManager.IMPORTANCE_DEFAULT),
                NotificationChannel(CONNECTED, "Staying connected", NotificationManager.IMPORTANCE_MIN),
                NotificationChannel(CALLS, "Calls", NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(
                        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build(),
                    )
                    enableVibration(true)
                },
                NotificationChannel(ONGOING_CALLS, "Ongoing calls", NotificationManager.IMPORTANCE_LOW),
            ),
        )
        profiles = Profiles(filesDir, this)
        profiles.start()
    }

    /**
     * The activity sets this when active, because opening a file picker requires an
     * activity.
     */
    var picker: ((images: Boolean, picked: (PickedFile) -> Unit) -> Unit)? = null

    override fun pickFile(
        images: Boolean,
        picked: (PickedFile) -> Unit,
    ) {
        picker?.invoke(images, picked)
    }

    // Callbacks for results from other apps. These can't be in the activity, because rotating the phone recreates the
    // activity.
    var onPicked: ((PickedFile) -> Unit)? = null

    /** Called with the name of the saved file (null if the user cancelled). */
    var onSaved: ((String?) -> Unit)? = null

    /** Called with true if the camera app took the picture. */
    var onTaken: ((Boolean) -> Unit)? = null

    override fun open(
        file: File,
        name: String,
    ) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.').lowercase()) ?: "*/*"
        val view =
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, type)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(Intent.createChooser(view, name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
            // No app can open this file. The user can still save it to Downloads.
        }
    }

    override fun saveToDownloads(
        file: File,
        name: String,
    ): String? {
        val values =
            ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } } ?: return null
            contentResolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            "Downloads"
        } catch (_: IOException) {
            contentResolver.delete(uri, null, null)
            null
        }
    }

    override fun decodeImage(
        file: File,
        size: Int,
    ): ImageBitmap? {
        qoi(file)?.let { pixels ->
            val bitmap = Bitmap.createBitmap(pixels.argb, pixels.width, pixels.height, Bitmap.Config.ARGB_8888)
            val scale = min(1f, size.toFloat() / maxOf(pixels.width, pixels.height))
            if (scale == 1f) return bitmap.asImageBitmap()
            val width = (pixels.width * scale).toInt().coerceAtLeast(1)
            val height = (pixels.height * scale).toInt().coerceAtLeast(1)
            return Bitmap.createScaledBitmap(bitmap, width, height, true).asImageBitmap()
        }
        return decode(size) { BitmapFactory.decodeFile(file.path, it) }?.let { rotate(it, file) }?.asImageBitmap()
    }

    override fun pixels(file: File): Pixels? {
        qoi(file)?.let { return it }
        val bitmap = BitmapFactory.decodeFile(file.path)?.let { rotate(it, file) } ?: return null
        val argb = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(argb, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return Pixels(bitmap.width, bitmap.height, argb)
    }

    /** Decode [file] if it's a QOI image. Android can't decode QOI itself. */
    private fun qoi(file: File): Pixels? =
        try {
            val start =
                file.inputStream().use { input ->
                    val header = ByteArray(Qoi.HEADER)
                    var n = 0
                    while (n < header.size) {
                        val read = input.read(header, n, header.size - n)
                        if (read < 0) break
                        n += read
                    }
                    header.copyOf(n)
                }
            if (Qoi.isQoi(start)) Qoi.decode(file.readBytes()) else null
        } catch (_: IOException) {
            null
        }

    override val build: AppBuild
        get() = AppBuild(BuildConfig.COMMIT, debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)

    private val storage by lazy { Storage(this) }

    override fun openDatabase(path: String): SQLiteConnection = storage.openDatabase(path)

    override fun seal(save: ByteArray): ByteArray = storage.seal(save)

    override fun unseal(kept: ByteArray): ByteArray = storage.unseal(kept)

    override fun forgetKey() = storage.forgetKey()

    /** The activity sets this, because a file save dialog requires an activity. */
    var fileSaver: ((name: String, bytes: ByteArray, saved: (String?) -> Unit) -> Unit)? = null

    override fun saveFile(
        name: String,
        bytes: ByteArray,
        saved: (String?) -> Unit,
    ) {
        fileSaver?.invoke(name, bytes, saved) ?: saved(null)
    }

    /** Set by the activity. Only an activity can ask for the camera and start the camera app. */
    var pictureTaker: ((taken: (PickedFile) -> Unit) -> Unit)? = null

    override val canTakePicture: Boolean get() = packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)

    // Use the configured device name or fall back to the phone model.
    override val deviceName: String
        get() = Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL

    override val osName: String get() = "Android ${Build.VERSION.RELEASE}"

    override fun takePicture(taken: (PickedFile) -> Unit) {
        pictureTaker?.invoke(taken)
    }

    /** Set by the activity. It calls `then` with true if the user allows us to get the location. */
    var locationAsker: ((then: (Boolean) -> Unit) -> Unit)? = null

    override val canLocate: Boolean get() = packageManager.hasSystemFeature(PackageManager.FEATURE_LOCATION)

    override fun locate(found: (Location?) -> Unit) {
        val asker = locationAsker ?: return found(null)
        asker { allowed ->
            if (!allowed) return@asker found(null)
            val manager = getSystemService(LocationManager::class.java)
            val provider =
                listOfNotNull(
                    LocationManager.FUSED_PROVIDER.takeIf { Build.VERSION.SDK_INT >= Build.VERSION_CODES.S },
                    LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER,
                ).firstOrNull { manager.isProviderEnabled(it) }
                    ?: return@asker found(null)
            // Fall back to the newest last known location of any provider.
            val give = { place: android.location.Location? ->
                val known =
                    place ?: manager
                        .getProviders(true)
                        .mapNotNull {
                            try {
                                manager.getLastKnownLocation(it)
                            } catch (_: SecurityException) {
                                // Some providers need the fine location permission.
                                null
                            }
                        }.maxByOrNull { it.time }
                found(known?.let { Location(it.latitude, it.longitude) })
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    manager.getCurrentLocation(provider, null, mainExecutor) { give(it) }
                } else {
                    give(null)
                }
            } catch (_: SecurityException) {
                found(null)
            }
        }
    }

    override fun showLocation(location: Location) {
        val (latitude, longitude) = location
        val geo = Intent(Intent.ACTION_VIEW, Uri.parse("${location.text}?q=$latitude,$longitude")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(geo)
        } catch (_: ActivityNotFoundException) {
            // No maps app. Show the location on OpenStreetMap in the browser instead.
            val web = Uri.parse("https://www.openstreetmap.org/?mlat=$latitude&mlon=$longitude#map=16/$latitude/$longitude")
            try {
                startActivity(Intent(Intent.ACTION_VIEW, web).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: ActivityNotFoundException) {
                // No browser either.
            }
        }
    }

    override fun avatarPng(
        image: ByteArray,
        size: Int,
    ): ByteArray? {
        val bitmap = decode(size) { BitmapFactory.decodeByteArray(image, 0, image.size, it) } ?: return null
        val side = min(bitmap.width, bitmap.height)
        val square = Bitmap.createBitmap(bitmap, (bitmap.width - side) / 2, (bitmap.height - side) / 2, side, side)
        val scaled = Bitmap.createScaledBitmap(square, min(side, size), min(side, size), true)
        return ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    /** Decode with the largest power-of-two sample size that keeps the longer side at least [size]. */
    private fun decode(
        size: Int,
        decode: (BitmapFactory.Options) -> Bitmap?,
    ): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        decode(bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= size) sample *= 2
        return decode(BitmapFactory.Options().apply { inSampleSize = sample })
    }

    /** Rotate a photo according to its EXIF orientation. */
    private fun rotate(
        bitmap: Bitmap,
        file: File,
    ): Bitmap {
        val orientation =
            try {
                ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0)
            } catch (_: IOException) {
                0
            }
        val degrees =
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> return bitmap
            }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(degrees) }, true)
    }

    override fun videoImages(): VideoImages = AndroidVideoImages()

    override fun log(message: String) {
        Log.i("kTox", message)
    }

    override fun audioOutputs(): List<AudioOutput> {
        val audio = getSystemService(AudioManager::class.java)
        // Before Android 12, we can only choose between the earpiece and the loudspeaker.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return if (hasEarpiece) listOf(AudioOutput.EARPIECE, AudioOutput.SPEAKER) else emptyList()
        }
        val there = outputsOf(audio.availableCommunicationDevices)
        return listOf(AudioOutput.BLUETOOTH, AudioOutput.WIRED, AudioOutput.EARPIECE, AudioOutput.SPEAKER).filter { it in there }
    }

    override fun openSound(
        recorded: (ShortArray) -> Unit,
        playout: Playout,
        outputsChanged: () -> Unit,
    ): CallSound = AndroidSound(this, recorded, playout, outputsChanged)

    override val cameras by lazy { AndroidCamera.facings(this).size }

    override fun openCamera(
        front: Boolean,
        frame: (VideoFrame) -> Unit,
    ): AutoCloseable? = AndroidCamera.open(this, front, frame)

    override val hasEarpiece by lazy {
        getSystemService(AudioManager::class.java)
            .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .any { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
    }

    /**
     * The activity sets this, because requesting microphone and camera permissions
     * requires an activity.
     */
    var callAsker: ((video: Boolean, then: () -> Unit) -> Unit)? = null

    override fun askForCall(
        video: Boolean,
        then: () -> Unit,
    ) {
        callAsker?.invoke(video, then) ?: then()
    }

    /** Current call for the service notification. The Tox thread updates this field. */
    @Volatile var call: Call? = null
        private set

    @Volatile var callFriend: Friend? = null
        private set

    private val proximity by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "ktox:call")
    }

    override fun callChanged(
        profile: ProfileId,
        call: Call?,
        friend: Friend?,
    ) {
        val was = this.call
        this.call = call
        callFriend = friend
        if (call != null && !call.outgoing && call.ringing) {
            if (was == null) notifyIncomingCall(call, friend)
        } else {
            notifications.cancel(CALL_ID)
            // The service shows the call and keeps the microphone and camera running in the background.
            if (call != null || was != null) updateService()
        }
        // Turn the screen off when the phone is held to the ear.
        val atEar = call != null && (call.outgoing || call.answered) && call.output == AudioOutput.EARPIECE && !call.video
        if (atEar && !proximity.isHeld) {
            proximity.acquire(MAX_CALL_MS)
        } else if (!atEar && proximity.isHeld) {
            proximity.release()
        }
    }

    private val main by lazy { Handler(mainLooper) }

    private fun updateService() =
        main.post {
            val service = ToxService.running
            if (service != null) {
                service.update()
            } else {
                try {
                    startForegroundService(Intent(this, ToxService::class.java))
                } catch (e: IllegalStateException) {
                    Log.w("kTox", "can't keep the call going in the background", e)
                }
            }
        }

    private fun notifyIncomingCall(
        call: Call,
        friend: Friend?,
    ) {
        val name = friend?.displayName ?: call.friend.short
        val show = callIntent(answer = null)
        val builder =
            Notification
                .Builder(this, CALLS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(name)
                .setContentText(if (call.videoCall) "Video call" else "Call")
                .setCategory(Notification.CATEGORY_CALL)
                .setFullScreenIntent(show, true)
                .setContentIntent(show)
                .setOngoing(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setStyle(
                Notification.CallStyle.forIncomingCall(
                    Person.Builder().setName(name).build(),
                    hangUpIntent(),
                    callIntent(answer = call.videoCall),
                ),
            )
        } else {
            builder
                .addAction(Notification.Action.Builder(null, "Decline", hangUpIntent()).build())
                .addAction(Notification.Action.Builder(null, "Answer", callIntent(answer = call.videoCall)).build())
        }
        notifications.notify(CALL_ID, builder.build().apply { flags = flags or Notification.FLAG_INSISTENT })
    }

    /** Make an intent to open the call page. If [answer] isn't null, it also answers the call, with video if true. */
    fun callIntent(answer: Boolean?): PendingIntent =
        PendingIntent.getActivity(
            this,
            if (answer == null) CALL_ID else CALL_ID + 1,
            Intent(this, MainActivity::class.java)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.CALL, true)
                .apply { if (answer != null) putExtra(MainActivity.ANSWER_VIDEO, answer) },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    fun hangUpIntent(): PendingIntent =
        PendingIntent.getBroadcast(this, 0, Intent(this, CallReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)

    override val canStayConnected get() = true

    override var stayConnected: Boolean
        get() = getSharedPreferences(PREFERENCES, MODE_PRIVATE).getBoolean(STAY_CONNECTED, true)
        set(on) {
            getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit().putBoolean(STAY_CONNECTED, on).apply()
            // Otherwise, the service stops when the call ends.
            if (!on && call == null) stopService(Intent(this, ToxService::class.java))
        }

    override fun copy(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Tox ID", text))
    }

    override fun notifyMessage(
        profile: ProfileId,
        friend: Friend,
        message: Message,
    ) {
        notifications.notify(
            tag(profile, friend.key.hex),
            MESSAGE_ID,
            Notification
                .Builder(this, MESSAGES)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(friend.displayName)
                .setContentText(message.preview(friend.hideAfterZero))
                .setStyle(Notification.BigTextStyle().bigText(message.preview(friend.hideAfterZero)))
                .setWhen(message.time)
                .setShowWhen(true)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .setContentIntent(openIntent(profile, friend.key))
                .build(),
        )
    }

    override fun notifyRequest(
        profile: ProfileId,
        request: FriendRequest,
    ) {
        notifications.notify(
            tag(profile, request.key.hex),
            REQUEST_ID,
            Notification
                .Builder(this, REQUESTS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Friend request")
                .setContentText(request.message.ifBlank { request.key.short })
                .setCategory(Notification.CATEGORY_SOCIAL)
                .setAutoCancel(true)
                .setContentIntent(openIntent(profile, null))
                .build(),
        )
    }

    override fun notifyInvite(
        profile: ProfileId,
        friend: Friend,
        invite: GroupInvite,
    ) {
        notifications.notify(
            tag(profile, invite.data),
            REQUEST_ID,
            Notification
                .Builder(this, REQUESTS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("${if (invite.kind == GroupKind.GROUP) "Group" else "Conference"} invite from ${friend.displayName}")
                .setContentText(invite.name)
                .setCategory(Notification.CATEGORY_SOCIAL)
                .setAutoCancel(true)
                .setContentIntent(openIntent(profile, null))
                .build(),
        )
    }

    override fun notifyGroupMessage(
        profile: ProfileId,
        group: Group,
        message: GroupMessage,
    ) {
        val said = group.said(message)
        val text = "${said.name}: ${previewText(said.text, hideAfterZero = false)}"
        notifications.notify(
            tag(profile, group.id.hex),
            MESSAGE_ID,
            Notification
                .Builder(this, MESSAGES)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(group.displayName)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setWhen(message.time)
                .setShowWhen(true)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .setContentIntent(openGroupIntent(profile, group.id))
                .build(),
        )
    }

    override fun clearGroupNotifications(
        profile: ProfileId,
        group: GroupId,
    ) {
        notifications.cancel(tag(profile, group.hex), MESSAGE_ID)
    }

    override fun clearNotifications(
        profile: ProfileId,
        friend: FriendKey,
    ) {
        notifications.cancel(tag(profile, friend.hex), MESSAGE_ID)
    }

    override fun clearProfile(profile: ProfileId) {
        notifications.activeNotifications
            .filter { it.tag?.startsWith(tag(profile, "")) == true }
            .forEach { notifications.cancel(it.tag, it.id) }
    }

    /** Get the notification tag for [about] in [profile]. */
    private fun tag(
        profile: ProfileId,
        about: String,
    ) = "${profile.name}:$about"

    /** Make an intent to open the app, in [profile] and at [friend]'s chat if given. */
    fun openIntent(
        profile: ProfileId?,
        friend: FriendKey?,
    ): PendingIntent =
        PendingIntent.getActivity(
            this,
            "${profile?.name}:${friend?.hex}".hashCode(),
            Intent(this, MainActivity::class.java)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.PROFILE, profile?.name)
                .putExtra(MainActivity.FRIEND, friend?.hex),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /** Make an intent to open [group]'s chat in [profile]. */
    fun openGroupIntent(
        profile: ProfileId,
        group: GroupId,
    ): PendingIntent =
        PendingIntent.getActivity(
            this,
            "${profile.name}:${group.hex}".hashCode(),
            Intent(this, MainActivity::class.java)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.PROFILE, profile.name)
                .putExtra(MainActivity.GROUP, group.hex),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    companion object {
        const val MESSAGES = "messages"
        const val REQUESTS = "requests"
        const val CONNECTED = "connected"
        const val CALLS = "calls"
        const val ONGOING_CALLS = "ongoing_calls"
        const val CALL_ID = 3

        /** Maximum proximity wake lock duration for unfinished calls. */
        const val MAX_CALL_MS = 4 * 60 * 60 * 1000L
        const val MESSAGE_ID = 1
        const val REQUEST_ID = 2
        const val PREFERENCES = "ktox"
        const val STAY_CONNECTED = "stay_connected"

        fun of(context: Context) = context.applicationContext as KTox
    }
}
