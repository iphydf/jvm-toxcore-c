package chat.tox.ktox

import androidx.compose.ui.graphics.ImageBitmap
import kotlin.math.PI
import kotlin.math.sin

/** Calls record 20 ms frames of 48 kHz mono. */
const val AUDIO_RATE = 48000
const val AUDIO_FRAME = AUDIO_RATE / 50

/** The size that we ask cameras for. Phones rotate it to 480 × 640. */
const val VIDEO_WIDTH = 640
const val VIDEO_HEIGHT = 480

/** We send at most this many video frames a second, because each frame takes the Tox thread a while to encode. */
const val VIDEO_FPS = 24

/**
 * A video frame in I420. [y] has [width] × [height] samples, and [u] and [v] have half as many each way. Rows are
 * [yStride], [uStride] and [vStride] bytes apart. The frames that we send have even sizes.
 */
class VideoFrame(
    val width: Int,
    val height: Int,
    val y: ByteArray,
    val u: ByteArray,
    val v: ByteArray,
    val yStride: Int = width,
    val uStride: Int = width / 2,
    val vStride: Int = width / 2,
    /** If true, we show the frame mirrored. We do this for our own front camera, so it moves like a mirror. */
    val mirrored: Boolean = false,
) {
    fun mirrored() = VideoFrame(width, height, y, u, v, yStride, uStride, vStride, mirrored = true)

    /** Write the frame as ARGB pixels into [out], taking every [step]th pixel each way. */
    fun argb(
        step: Int,
        out: IntArray,
    ) {
        val w = width / step
        val h = height / step
        for (j in 0 until h) {
            val sy = j * step
            val yRow = sy * yStride
            val uRow = sy / 2 * uStride
            val vRow = sy / 2 * vStride
            for (i in 0 until w) {
                val sx = i * step
                val c = 298 * ((y[yRow + sx].toInt() and 0xFF) - 16)
                val d = (u[uRow + sx / 2].toInt() and 0xFF) - 128
                val e = (v[vRow + sx / 2].toInt() and 0xFF) - 128
                val r = clamp((c + 409 * e + 128) shr 8)
                val g = clamp((c - 100 * d - 208 * e + 128) shr 8)
                val b = clamp((c + 516 * d + 128) shr 8)
                out[j * w + if (mirrored) w - 1 - i else i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    private fun clamp(x: Int) =
        if (x < 0) {
            0
        } else if (x > 255) {
            255
        } else {
            x
        }
}

/** Rotate a plane of [width] × [height] samples (with rows [stride] apart) by [degrees] clockwise, into [out]. */
fun rotatePlane(
    plane: ByteArray,
    width: Int,
    height: Int,
    stride: Int,
    degrees: Int,
    out: ByteArray,
) {
    when (degrees) {
        90 -> {
            for (j in 0 until height) {
                for (i in 0 until width) out[i * height + (height - 1 - j)] = plane[j * stride + i]
            }
        }

        180 -> {
            for (j in 0 until height) {
                for (i in 0 until width) out[(height - 1 - j) * width + (width - 1 - i)] = plane[j * stride + i]
            }
        }

        270 -> {
            for (j in 0 until height) {
                for (i in 0 until width) out[(width - 1 - i) * height + j] = plane[j * stride + i]
            }
        }

        else -> {
            for (j in 0 until height) System.arraycopy(plane, j * stride, out, j * width, width)
        }
    }
}

/**
 * Convert a YUYV picture (Y0 U Y1 V for each two pixels, [stride] bytes a row) into [out], an I420 frame of the same
 * size without an odd last column or row. Each chroma sample is the average of the two rows it covers.
 */
fun yuyvToI420(
    src: ByteArray,
    stride: Int,
    out: VideoFrame,
): VideoFrame {
    val w = out.width
    val h = out.height
    val y = out.y
    val u = out.u
    val v = out.v
    for (j in 0 until h) {
        val row = j * stride
        for (i in 0 until w) y[j * w + i] = src[row + 2 * i]
    }
    for (j in 0 until h / 2) {
        val top = 2 * j * stride
        val bottom = top + stride
        for (i in 0 until w / 2) {
            u[j * w / 2 + i] = (((src[top + 4 * i + 1].toInt() and 0xFF) + (src[bottom + 4 * i + 1].toInt() and 0xFF) + 1) / 2).toByte()
            v[j * w / 2 + i] = (((src[top + 4 * i + 3].toInt() and 0xFF) + (src[bottom + 4 * i + 3].toInt() and 0xFF) + 1) / 2).toByte()
        }
    }
    return out
}

/** Lets through at most [fps] frames a second, evenly spread. From a 30 fps camera, we get 24 frames a second, not 15. */
class FrameGate(
    fps: Int = VIDEO_FPS,
) {
    private val interval = 1_000_000_000L / fps
    private var next = 0L

    fun open(now: Long = System.nanoTime()): Boolean {
        if (now < next) return false
        next = maxOf(next + interval, now)
        return true
    }
}

/**
 * Packed I420 frames that reuse their memory. A frame stays valid until [size] more frames have been taken. Cameras
 * write into these, so a new frame doesn't allocate memory.
 */
class FramePool(
    private val size: Int = 4,
) {
    private val frames = arrayOfNulls<VideoFrame>(size)
    private var next = 0

    fun take(
        width: Int,
        height: Int,
    ): VideoFrame {
        val old = frames[next]
        val frame =
            if (old != null && old.width == width && old.height == height) {
                old
            } else {
                VideoFrame(width, height, ByteArray(width * height), ByteArray(width * height / 4), ByteArray(width * height / 4))
            }
        frames[next] = frame
        next = (next + 1) % size
        return frame
    }
}

/**
 * Turns video frames into images, reusing memory. An image stays valid until two more images have been made. Use one
 * of these for each video view on screen, from one thread at a time.
 */
abstract class VideoImages {
    private var pixels = IntArray(0)

    fun image(
        frame: VideoFrame,
        step: Int,
    ): ImageBitmap {
        val width = frame.width / step
        val height = frame.height / step
        if (pixels.size != width * height) pixels = IntArray(width * height)
        frame.argb(step, pixels)
        return draw(pixels, width, height)
    }

    /** Make an image [width] wide from [argb] pixels. */
    protected abstract fun draw(
        argb: IntArray,
        width: Int,
        height: Int,
    ): ImageBitmap
}

/** Platform audio handle for call microphone capture and speaker [Playout] playback. */
interface CallSound : AutoCloseable {
    /** On phones, play the sound through [output]. */
    fun setOutput(output: AudioOutput) {}
}

/** One frame of sound to play. */
class SoundFrame(
    val pcm: ShortArray,
    val channels: Int,
    val rate: Int,
)

/**
 * Sound from the friend on its way to the speaker. Frames come in bursts (the Tox thread also encodes video). We keep
 * a few frames queued and play silence while the queue fills up again. The speaker thread calls [next] whenever it
 * has room for a frame, so the audio device sets the pace.
 */
class Playout {
    private val frames = ArrayDeque<SoundFrame>()
    private var filling = true
    private var tone: Tone? = null
    private var toneSample = 0L

    /** Play [tone] instead of friend audio while a call rings. */
    @Synchronized
    fun setTone(tone: Tone?) {
        this.tone = tone
        toneSample = 0
    }

    @Synchronized
    fun add(frame: SoundFrame) {
        frames.addLast(frame)
        // We're too far behind. Drop the oldest frames, so the delay doesn't grow.
        if (frames.size > MAX_FRAMES) repeat(frames.size - TARGET_FRAMES) { frames.removeFirst() }
    }

    /** Get the next frame to play: sound from the friend, a ringing tone, or silence. */
    @Synchronized
    fun next(): SoundFrame {
        tone?.let { t ->
            return SoundFrame(ShortArray(AUDIO_FRAME) { t.sample(toneSample + it) }, 1, AUDIO_RATE).also { toneSample += AUDIO_FRAME }
        }
        if (filling && frames.size >= START_FRAMES) filling = false
        if (filling || frames.isEmpty()) {
            filling = true
            val like = frames.firstOrNull()
            return SoundFrame(ShortArray((like?.pcm?.size ?: AUDIO_FRAME)), like?.channels ?: 1, like?.rate ?: AUDIO_RATE)
        }
        return frames.removeFirst()
    }

    private companion object {
        /** Counts of 20 ms frames. Start playing once 60 ms are here, aim for 80 ms, and keep at most 200 ms. */
        const val START_FRAMES = 3
        const val TARGET_FRAMES = 4
        const val MAX_FRAMES = 10
    }
}

/** The ringing tones, at [AUDIO_RATE]. */
enum class Tone(
    private val hertz: List<Double>,
    /** Repeating on-off timing in milliseconds. */
    private val cadence: List<Int>,
) {
    /** The caller hears this until the friend answers. This is the European tone: 425 Hz, one second on and four off. */
    RINGBACK(listOf(425.0), listOf(1000, 4000)),

    /** Desktops ring with this: two short chimes, then a pause. */
    RING(listOf(660.0, 880.0), listOf(300, 150, 300, 2000)),
    ;

    fun sample(n: Long): Short {
        val ms = (n * 1000 / AUDIO_RATE % cadence.sum()).toInt()
        var at = 0
        for ((i, length) in cadence.withIndex()) {
            if (ms < at + length) {
                if (i % 2 == 1) return 0
                val hz = hertz[i / 2 % hertz.size]
                return (sin(2 * PI * hz * n / AUDIO_RATE) * VOLUME).toInt().toShort()
            }
            at += length
        }
        return 0
    }

    private companion object {
        const val VOLUME = 6000.0
    }
}
