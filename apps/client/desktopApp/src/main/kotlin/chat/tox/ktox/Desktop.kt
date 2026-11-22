package chat.tox.ktox

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.roundToInt

object Desktop : Platform {
    override fun copy(text: String) {
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
    }

    override fun pickFile(
        images: Boolean,
        picked: (PickedFile) -> Unit,
    ) {
        val dialog = FileDialog(null as Frame?, if (images) "Choose a picture" else "Choose a file", FileDialog.LOAD)
        if (images) dialog.setFilenameFilter { _, name -> name.substringAfterLast('.').lowercase() in PICTURES }
        dialog.isVisible = true
        val file = dialog.files.firstOrNull() ?: return
        picked(PickedFile(file.name) { file.inputStream() })
    }

    override fun open(
        file: File,
        name: String,
    ) {
        // On Linux, we use `xdg-open`, as `Desktop.open` can hang on some desktops.
        Thread {
            if (System.getProperty("os.name").startsWith("Linux")) {
                ProcessBuilder("xdg-open", file.path).start()
            } else {
                java.awt.Desktop
                    .getDesktop()
                    .open(file)
            }
        }.start()
    }

    override fun saveFile(
        name: String,
        bytes: ByteArray,
        saved: (String?) -> Unit,
    ) {
        val dialog = FileDialog(null as Frame?, "Save $name", FileDialog.SAVE)
        dialog.file = name
        dialog.isVisible = true
        val file = dialog.files.firstOrNull() ?: return saved(null)
        saved(
            try {
                file.writeBytes(bytes)
                file.path
            } catch (_: IOException) {
                null
            },
        )
    }

    override fun saveToDownloads(
        file: File,
        name: String,
    ): String? {
        val downloads = File(System.getProperty("user.home"), "Downloads").apply { mkdirs() }
        val target =
            generateSequence(0) { it + 1 }
                .map {
                    if (it ==
                        0
                    ) {
                        File(downloads, name)
                    } else {
                        File(downloads, "${name.substringBeforeLast('.')} ($it).${name.substringAfterLast('.')}")
                    }
                }.first { !it.exists() }
        return try {
            "Downloads as ${file.copyTo(target).name}"
        } catch (_: IOException) {
            null
        }
    }

    override fun decodeImage(
        file: File,
        size: Int,
    ): ImageBitmap? {
        val image = image(file) ?: return null
        val scale = min(1f, size.toFloat() / maxOf(image.width, image.height))
        if (scale == 1f) return image.toComposeImageBitmap()
        val width = (image.width * scale).roundToInt().coerceAtLeast(1)
        val height = (image.height * scale).roundToInt().coerceAtLeast(1)
        return draw(image, Rect.makeWH(image.width.toFloat(), image.height.toFloat()), width, height).toComposeImageBitmap()
    }

    override fun pixels(file: File): Pixels? {
        val image = image(file) ?: return null
        val bytes =
            Bitmap
                .makeFromImage(
                    image,
                ).readPixels(ImageInfo(image.width, image.height, ColorType.BGRA_8888, ColorAlphaType.UNPREMUL))
        val argb = IntArray(image.width * image.height)
        ByteBuffer
            .wrap(bytes ?: return null)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asIntBuffer()
            .get(argb)
        return Pixels(image.width, image.height, argb)
    }

    /** Decode an image file in QOI or any format Skia can read. */
    private fun image(file: File): Image? {
        val bytes =
            try {
                file.readBytes()
            } catch (_: IOException) {
                return null
            }
        val qoi = Qoi.decode(bytes) ?: return encoded(bytes)
        val raster = ByteArray(qoi.argb.size * 4)
        ByteBuffer
            .wrap(raster)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asIntBuffer()
            .put(qoi.argb)
        return Image.makeRaster(ImageInfo(qoi.width, qoi.height, ColorType.BGRA_8888, ColorAlphaType.UNPREMUL), raster, qoi.width * 4)
    }

    /** Decode an image in a format Skia can read. Return null if Skia can't decode it. */
    private fun encoded(bytes: ByteArray): Image? =
        try {
            Image.makeFromEncoded(bytes)
        } catch (_: IllegalArgumentException) {
            null
        }

    override fun showLocation(location: Location) {
        val (latitude, longitude) = location
        browse("https://www.openstreetmap.org/?mlat=$latitude&mlon=$longitude#map=16/$latitude/$longitude")
    }

    /** Open [url] in the default browser. */
    private fun browse(url: String) {
        Thread {
            if (System.getProperty("os.name").startsWith("Linux")) {
                ProcessBuilder("xdg-open", url).start()
            } else {
                java.awt.Desktop
                    .getDesktop()
                    .browse(java.net.URI(url))
            }
        }.start()
    }

    override fun avatarPng(
        image: ByteArray,
        size: Int,
    ): ByteArray? {
        val decoded = encoded(image) ?: return null
        // Crop to the middle square and scale it down.
        val side = min(decoded.width, decoded.height)
        val from = Rect.makeXYWH((decoded.width - side) / 2f, (decoded.height - side) / 2f, side.toFloat(), side.toFloat())
        val out = min(side, size)
        return draw(decoded, from, out, out).encodeToData(EncodedImageFormat.PNG)?.bytes
    }

    private fun draw(
        image: Image,
        from: Rect,
        width: Int,
        height: Int,
    ): Image {
        val surface = Surface.makeRasterN32Premul(width, height)
        surface.canvas.drawImageRect(image, from, Rect.makeWH(width.toFloat(), height.toFloat()))
        return surface.makeImageSnapshot()
    }

    override fun videoImages(): VideoImages =
        object : VideoImages() {
            private var bytes = ByteArray(0)

            override fun draw(
                argb: IntArray,
                width: Int,
                height: Int,
            ): ImageBitmap {
                // ARGB ints in little-endian byte order are BGRA. We can reuse `bytes`, as Skia copies them.
                if (bytes.size != argb.size * 4) bytes = ByteArray(argb.size * 4)
                ByteBuffer
                    .wrap(bytes)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .asIntBuffer()
                    .put(argb)
                return Image
                    .makeRaster(ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE), bytes, width * 4)
                    .toComposeImageBitmap()
            }
        }

    override fun openSound(
        recorded: (ShortArray) -> Unit,
        playout: Playout,
        outputsChanged: () -> Unit,
    ): CallSound? = JavaSound.open(recorded, playout)

    /** The webcams. We list them again every few seconds, as they can be plugged in and out. */
    private var devices = emptyList<String>()
    private var looked = 0L

    @Synchronized
    private fun devices(): List<String> {
        if (System.currentTimeMillis() - looked > LOOK_AGAIN_MS) {
            devices = V4l2.devices()
            looked = System.currentTimeMillis()
        }
        return devices
    }

    override val cameras get() = devices().size

    /** We use the first webcam as the front camera and the second as the back camera. */
    override fun openCamera(
        front: Boolean,
        frame: (VideoFrame) -> Unit,
    ): AutoCloseable? {
        val all = devices()
        val first = if (front || all.size < 2) 0 else 1
        return (all.drop(first) + all.take(first)).firstNotNullOfOrNull { V4l2Camera.open(it, frame) }
    }

    private var ringer: Speaker? = null

    /** Ring for incoming calls. */
    @Synchronized
    override fun callChanged(
        profile: ProfileId,
        call: Call?,
        friend: Friend?,
    ) {
        val ring = call != null && !call.outgoing && call.ringing
        if (ring && ringer == null) {
            ringer = Speaker(Playout().apply { setTone(Tone.RING) })
        } else if (!ring) {
            ringer?.close()
            ringer = null
        }
    }

    private const val LOOK_AGAIN_MS = 5_000L

    private val PICTURES = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")
}
