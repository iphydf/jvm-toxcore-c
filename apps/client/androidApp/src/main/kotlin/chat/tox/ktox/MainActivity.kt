package chat.tox.ktox

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.core.content.FileProvider
import chat.tox.ktox.ui.App
import chat.tox.ktox.ui.Page
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

class MainActivity : ComponentActivity() {
    private val navigator get() = KTox.of(this).navigator

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val app = KTox.of(this)
        if (app.stayConnected) startForegroundService(Intent(this, ToxService::class.java))
        app.picker = { images, picked ->
            onPicked = picked
            if (images) pickPicture.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) else pick.launch(arrayOf("*/*"))
        }
        app.fileSaver = { name, bytes, saved ->
            onSaving = { uri ->
                saved(
                    uri?.let {
                        try {
                            val out = contentResolver.openOutputStream(it) ?: throw FileNotFoundException("no stream for $it")
                            out.use { stream -> stream.write(bytes) }
                            displayName(uri)
                        } catch (_: IOException) {
                            null
                        }
                    },
                )
            }
            saveDocument.launch(name)
        }
        app.pictureTaker = { taken ->
            withPermissions(listOf(Manifest.permission.CAMERA)) {
                if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return@withPermissions
                // The camera app can only write to the `camera` directory we share. Delete the last picture first, as
                // we've already sent it.
                val dir = File(cacheDir, "camera").apply { deleteRecursively() }
                dir.mkdirs()
                val file = File(dir, "IMG_${System.currentTimeMillis()}.jpg")
                onTaken = { ok -> if (ok) taken(PickedFile(file.name) { file.inputStream() }) }
                try {
                    takePicture.launch(FileProvider.getUriForFile(this, "$packageName.files", file))
                } catch (_: ActivityNotFoundException) {
                    // No camera app.
                    onTaken = null
                }
            }
        }
        app.locationAsker = { then ->
            withPermissions(listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)) {
                then(checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED)
            }
        }
        app.callAsker = { video, then ->
            withPermissions(listOf(Manifest.permission.RECORD_AUDIO) + if (video) listOf(Manifest.permission.CAMERA) else emptyList(), then)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }
        openFrom(intent)
        setContent {
            BackHandler(navigator.canGoBack) { navigator.back() }
            // During a call, show over the lock screen and keep the screen on.
            val inCall =
                app.profiles.line.profile
                    .collectAsState()
                    .value != null
            LaunchedEffect(inCall) {
                setShowWhenLocked(inCall)
                setTurnScreenOn(inCall)
                if (inCall) {
                    window.addFlags(
                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                    )
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
            // On Android 12 and later, use colours from the wallpaper.
            val colors =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    { dark: Boolean -> if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this) }
                } else {
                    null
                }
            App(app.profiles, app, navigator, colors)
        }
    }

    private var onPicked: ((PickedFile) -> Unit)? = null

    /** We invoke this with the chosen URI or null if cancelled. */
    private var onSaving: ((Uri?) -> Unit)? = null

    private val saveDocument =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            onSaving?.invoke(uri)
            onSaving = null
        }

    /** Called with true if the camera app took the picture. */
    private var onTaken: ((Boolean) -> Unit)? = null

    private val takePicture =
        registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
            onTaken?.invoke(ok)
            onTaken = null
        }

    /** Ask for any permissions in [wanted] we don't have yet, then run [then] whatever the user answers. */
    private fun withPermissions(
        wanted: List<String>,
        then: () -> Unit,
    ) {
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            then()
        } else {
            onAsked = then
            ask.launch(missing.toTypedArray())
        }
    }

    /** Called once the user has answered a permission request. */
    private var onAsked: (() -> Unit)? = null

    private val ask =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            onAsked?.invoke()
            onAsked = null
        }

    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocument(), ::picked)

    private val pickPicture = registerForActivityResult(PickVisualMedia(), ::picked)

    private fun picked(uri: Uri?) {
        val then = onPicked
        onPicked = null
        if (uri != null && then != null) {
            then(PickedFile(displayName(uri)) { contentResolver.openInputStream(uri) ?: throw FileNotFoundException("no stream for $uri") })
        }
    }

    private fun displayName(uri: Uri): String =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: uri.lastPathSegment ?: "file"

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openFrom(intent)
    }

    /** Open the profile and chat from a notification, or the call. If the user tapped Answer, answer the call. */
    private fun openFrom(intent: Intent) {
        val profiles = KTox.of(this).profiles
        intent.getStringExtra(PROFILE)?.let {
            profiles.show(ProfileId(it))
            navigator.show(Page.Chats)
        }
        intent.getStringExtra(FRIEND)?.let(FriendKey::parse)?.let { navigator.show(Page.Chat(it)) }
        intent.getStringExtra(GROUP)?.let(GroupId::parse)?.let { navigator.show(Page.Group(it)) }
        if (intent.getBooleanExtra(CALL, false)) {
            profiles.caller?.let { profiles.show(it.id) }
            navigator.push(Page.Call)
        }
        if (intent.hasExtra(ANSWER_VIDEO)) {
            val video = intent.getBooleanExtra(ANSWER_VIDEO, false)
            // Remove this extra, because screen rotation will redeliver the intent.
            intent.removeExtra(ANSWER_VIDEO)
            val app = KTox.of(this)
            app.askForCall(video) { profiles.caller?.answer(video) }
        }
    }

    companion object {
        const val PROFILE = "profile"
        const val FRIEND = "friend"
        const val GROUP = "group"
        const val CALL = "call"
        const val ANSWER_VIDEO = "answer_video"
    }
}
