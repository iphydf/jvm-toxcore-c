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
                        runCatching {
                            contentResolver.openOutputStream(it)!!.use { out ->
                                out.write(bytes)
                            }
                        }.map { _ -> displayName(uri) }.getOrNull()
                    },
                )
            }
            saveDocument.launch(name)
        }
        app.pictureTaker = { taken ->
            withPermissions(listOf(Manifest.permission.CAMERA)) {
                if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return@withPermissions
                // The camera app writes where kTox lets it; the last picture there is gone once sent.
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
            // A call shows over the lock screen, and keeps the screen on.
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
            // Android 12 and later have colours from the wallpaper.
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

    /** The pending save, given the chosen location or null. */
    private var onSaving: ((Uri?) -> Unit)? = null

    private val saveDocument =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            onSaving?.invoke(uri)
            onSaving = null
        }

    /** Whether the camera app took the picture. */
    private var onTaken: ((Boolean) -> Unit)? = null

    private val takePicture =
        registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
            onTaken?.invoke(ok)
            onTaken = null
        }

    /** Requests the permissions in [wanted] that the app lacks, then runs [then] whatever the answer. */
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

    /** The call goes on whatever the user says: without what they refused. */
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
        if (uri != null && then != null) then(PickedFile(displayName(uri)) { contentResolver.openInputStream(uri)!! })
    }

    private fun displayName(uri: Uri): String =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: uri.lastPathSegment ?: "file"

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openFrom(intent)
    }

    /** A notification opens its profile at its chat, or the call, which its Answer button answers. */
    private fun openFrom(intent: Intent) {
        val profiles = KTox.of(this).profiles
        intent.getStringExtra(PROFILE)?.let {
            profiles.show(ProfileId(it))
            navigator.show(Page.Chats)
        }
        intent.getStringExtra(FRIEND)?.let { navigator.show(Page.Chat(FriendKey(it))) }
        intent.getStringExtra(GROUP)?.let { navigator.show(Page.Group(GroupId(it))) }
        if (intent.getBooleanExtra(CALL, false)) {
            profiles.caller?.let { profiles.show(it.id) }
            navigator.push(Page.Call)
        }
        if (intent.hasExtra(ANSWER_VIDEO)) {
            val video = intent.getBooleanExtra(ANSWER_VIDEO, false)
            // Only once: the activity gets the same intent again after turning.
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
