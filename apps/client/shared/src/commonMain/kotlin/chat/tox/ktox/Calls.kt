package chat.tox.ktox

import im.tox.tox4j.av.ToxAv
import im.tox.tox4j.av.ToxAvEvent
import im.tox.tox4j.av.data.ToxAvBitRate
import im.tox.tox4j.av.data.ToxAvChannels
import im.tox.tox4j.av.data.ToxAvHeight
import im.tox.tox4j.av.data.ToxAvSamplingRate
import im.tox.tox4j.av.data.ToxAvWidth
import im.tox.tox4j.av.enums.ToxAvCallControl
import im.tox.tox4j.av.enums.ToxAvFriendCallState
import im.tox.tox4j.core.data.ToxFriendNumber
import im.tox.tox4j.exceptions.ToxException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** The video of a call. We keep only the newest frame from the friend and from our camera. */
class CallVideo internal constructor() {
    internal val friendFrames = MutableStateFlow<VideoFrame?>(null)
    internal val selfFrames = MutableStateFlow<VideoFrame?>(null)
    val friend: StateFlow<VideoFrame?> = friendFrames.asStateFlow()
    val self: StateFlow<VideoFrame?> = selfFrames.asStateFlow()
}

/** For a linked profile, calls go through the home. The home calls us with toxav once the friend is in the call. */
internal interface CallRelay {
    /** Ask the home to answer [friend]'s call or to call them, and then to connect us to the call. */
    fun connect(
        friend: FriendKey,
        video: Boolean,
    )

    fun hangUp(friend: FriendKey)
}

/**
 * Run friend calls over toxav. All profiles share a single call slot. The active profile acquires [line] during a
 * call.
 *
 * This class runs on the Tox thread alongside [ToxClient]. The platform uses separate threads to record audio and
 * video and pass frames via [post].
 */
internal class Calls(
    private val profile: ProfileId,
    private val line: CallLine,
    private val platform: Platform,
    /** Run a block on the Tox thread. */
    private val post: (() -> Unit) -> Unit,
    private val number: (FriendKey) -> ToxFriendNumber?,
    private val key: (ToxFriendNumber) -> FriendKey?,
    private val friend: (FriendKey) -> Friend?,
    private val changed: () -> Unit,
    /** Notify the client when a call ends to add a chat entry. */
    private val ended: (call: Call, note: CallNote) -> Unit,
    /** For a linked profile, the home. Calls with the home stand in for calls with friends. */
    private val relay: CallRelay? = null,
) {
    private var av: ToxAv? = null

    var call: Call? = null
        private set

    val video = CallVideo()

    /** Call counter. Frames recorded for an ended call must not go into the next call. */
    private var session = 0L
    private var sound: CallSound? = null

    /** The available outputs when we last looked. */
    private var outputs = emptyList<AudioOutput>()
    private var camera: AutoCloseable? = null
    private val playout = Playout()

    /** The number of sound frames recorded but not sent yet. When the Tox thread falls behind, we drop new frames. */
    private val queuedSound = AtomicInteger()

    /** The newest video frame to send, and when we filmed it. We drop older frames that the Tox thread hasn't sent. */
    private val nextPicture = AtomicReference<Pair<VideoFrame, Long>?>()

    /** The video bit rate now, and when it last changed. It follows what toxav says the network can take. */
    private var videoBitRate = START_VIDEO_BIT_RATE
    private var videoBitRateSince = 0L

    private val stats = CallStats()
    private var lastLog = 0L

    val iterationInterval: Int get() = av?.iterationInterval ?: Int.MAX_VALUE

    fun start(av: ToxAv) {
        this.av = av
    }

    /** Call this before Tox stops. The call can't go on without Tox. */
    fun stop() {
        hangUp()
        av?.close()
        av = null
    }

    fun iterate() {
        av?.iterate()?.forEach(::on)
        val call = call ?: return
        val now = now()
        if ((call.outgoing || connecting) && call.ringing && now - ringingSince > RING_TIMEOUT_MS) {
            relay?.hangUp(call.friend)
            cancel(call.friend)
            end(CallOutcome.MISSED)
            return
        }
        if (call.answered && call.video && videoBitRate < MAX_VIDEO_BIT_RATE && now - videoBitRateSince >= RAISE_EVERY_MS) {
            // If toxav hasn't asked for less in a while, we slowly raise the bit rate again.
            setVideoBitRate(minOf(MAX_VIDEO_BIT_RATE, videoBitRate * 11 / 10))
        }
        if (call.answered && now - lastLog >= LOG_EVERY_MS) {
            if (lastLog != 0L) platform.log(stats.take(videoBitRate))
            lastLog = now
        }
    }

    private var ringingSince = 0L

    /** True after we asked the home to connect us to the ringing call, until the home does. */
    private var connecting = false

    /**
     * On a home: the device that has the call. Frames pass between the call with the device and the call with the
     * friend.
     */
    private var device: ToxFriendNumber? = null
    private var deviceVideo = false

    fun call(
        friend: FriendKey,
        video: Boolean,
    ) {
        val current = call
        if (current != null) {
            // If they're calling us, we answer instead.
            if (current.friend == friend && !current.outgoing && current.ringing) answer(video)
            return
        }
        if (relay != null) {
            if (av == null || !line.take(profile)) return
            relay.connect(friend, video)
        } else {
            val number = number(friend) ?: return
            val av = av ?: return
            if (!line.take(profile)) return
            try {
                av.call(number, AUDIO_BIT_RATE, if (video) ToxAvBitRate(START_VIDEO_BIT_RATE) else NO_BIT_RATE)
            } catch (_: ToxException) {
                line.release(profile)
                return
            }
        }
        begin(Call(friend, outgoing = true, videoCall = video, video = video, output = startOutput(video)))
        playout.setTone(Tone.RINGBACK)
        startSound()
        if (video) startCamera()
    }

    fun answer(video: Boolean) {
        val current = call?.takeIf { !it.outgoing && it.ringing } ?: return
        if (relay != null) {
            // The home answers the friend. Then it calls us.
            if (connecting) return
            connecting = true
            ringingSince = now()
            relay.connect(current.friend, video)
            update(current.copy(video = video))
            return
        }
        val number = number(current.friend) ?: return
        try {
            av?.answer(number, AUDIO_BIT_RATE, if (video) ToxAvBitRate(START_VIDEO_BIT_RATE) else NO_BIT_RATE)
        } catch (_: ToxException) {
            end(CallOutcome.MISSED)
            return
        }
        update(current.copy(answered = true, started = now(), video = video, output = startOutput(video)))
        startSound()
        if (video) startCamera()
    }

    /** End the call or decline an incoming call. */
    fun hangUp() {
        val current = call ?: return
        relay?.hangUp(current.friend)
        device?.let { cancel(it) }
        cancel(current.friend)
        end(
            when {
                current.answered -> CallOutcome.ANSWERED
                current.outgoing -> CallOutcome.MISSED
                else -> CallOutcome.DECLINED
            },
        )
    }

    fun setMuted(muted: Boolean) {
        val current = call ?: return
        update(current.copy(muted = muted))
        if (current.answered) setBitRates()
    }

    fun setVideo(on: Boolean) {
        val current = call ?: return
        if (current.video == on) return
        update(current.copy(video = on, problem = null))
        if (on) {
            startCamera()
        } else {
            stopCamera()
        }
        if (current.answered) setBitRates()
    }

    fun switchCamera() {
        val current = call ?: return
        update(current.copy(frontCamera = !current.frontCamera))
        if (camera != null) {
            stopCamera()
            startCamera()
        }
    }

    fun setOutput(output: AudioOutput) {
        val current = call ?: return
        sound?.setOutput(output)
        update(current.copy(output = output))
    }

    /** Pick a headset if there is one, else the loudspeaker for video and the earpiece for voice calls. */
    private fun startOutput(video: Boolean): AudioOutput =
        platform.audioOutputs().firstOrNull { it in HEADSETS }
            ?: if (video) AudioOutput.SPEAKER else AudioOutput.EARPIECE

    /** Use a headset once it connects. Pick another output if the current one is gone. */
    private fun outputsChanged() {
        val current = call ?: return
        val before = outputs
        outputs = platform.audioOutputs()
        val headset = outputs.firstOrNull { it in HEADSETS && it !in before }
        if (headset != null || current.output !in outputs) setOutput(headset ?: startOutput(current.video))
    }

    /** On a home, let a device answer the call with [friend] or place one. The call then goes through the device. */
    fun connectDevice(
        number: ToxFriendNumber,
        friend: FriendKey,
        video: Boolean,
    ) {
        val av = av ?: return
        val friendNumber = number(friend) ?: return
        val rates = if (video) ToxAvBitRate(START_VIDEO_BIT_RATE) else NO_BIT_RATE
        val current = call
        when {
            current == null -> {
                if (!line.take(profile)) return
                try {
                    av.call(friendNumber, AUDIO_BIT_RATE, rates)
                } catch (_: ToxException) {
                    line.release(profile)
                    return
                }
                device = number
                deviceVideo = video
                begin(Call(friend, outgoing = true, videoCall = video, video = video, onDevice = true))
            }

            current.friend == friend && !current.outgoing && current.ringing && device == null -> {
                try {
                    av.answer(friendNumber, AUDIO_BIT_RATE, rates)
                } catch (_: ToxException) {
                    end(CallOutcome.MISSED)
                    return
                }
                device = number
                deviceVideo = video
                update(current.copy(answered = true, started = now(), video = video, onDevice = true))
                callDevice()
            }
        }
    }

    /** On a home, call the device once the friend is in the call. */
    private fun callDevice() {
        val number = device ?: return
        try {
            av?.call(number, AUDIO_BIT_RATE, if (deviceVideo) ToxAvBitRate(START_VIDEO_BIT_RATE) else NO_BIT_RATE)
        } catch (_: ToxException) {
            hangUp()
        }
    }

    /** On a home, hang up or decline the call with [friend] for a device. */
    fun hangUpDevice(
        number: ToxFriendNumber,
        friend: FriendKey,
    ) {
        val current = call ?: return
        if (current.friend != friend || (device != null && device != number)) return
        hangUp()
    }

    /** For a linked profile, start ringing here while [friend]'s call rings at the home. */
    fun ring(
        friend: FriendKey,
        video: Boolean,
    ) {
        if (call != null || !line.take(profile)) return
        begin(Call(friend, outgoing = false, videoCall = video, friendVideo = video))
    }

    /**
     * For a linked profile, end the call when it stops ringing at the home. The friend gave up, or another device
     * answered.
     */
    fun stoppedRinging(friend: FriendKey) {
        val current = call ?: return
        if (current.friend != friend || current.outgoing || !current.ringing || connecting) return
        end(CallOutcome.MISSED)
    }

    /**
     * End the call when [friend] disconnects. toxav may report disconnection
     * late.
     */
    fun friendGone(friend: FriendKey) {
        val current = call?.takeIf { it.friend == friend } ?: return
        end(if (current.answered) CallOutcome.ANSWERED else CallOutcome.MISSED)
    }

    private fun begin(call: Call) {
        session++
        ringingSince = now()
        videoBitRate = START_VIDEO_BIT_RATE
        videoBitRateSince = ringingSince
        lastLog = 0
        stats.take(videoBitRate)
        platform.log("call ${if (call.outgoing) "to" else "from"} ${call.friend.short}, video ${call.videoCall}")
        update(call)
    }

    private fun update(call: Call) {
        this.call = call
        platform.callChanged(profile, call, friend(call.friend))
        changed()
    }

    /** Set our bit rates in toxav. Muted or disabled media get a bit rate of 0. */
    private fun setBitRates() {
        val current = call ?: return
        val number = number(current.friend) ?: return
        val av = av ?: return
        try {
            av.audioSetBitRate(number, if (current.muted) NO_BIT_RATE else AUDIO_BIT_RATE)
            av.videoSetBitRate(number, ToxAvBitRate(if (current.video) videoBitRate else 0))
        } catch (_: ToxException) {
            // The call is ending. toxav will tell us soon.
        }
    }

    private fun setVideoBitRate(rate: Int) {
        videoBitRate = rate
        videoBitRateSince = now()
        val current = call?.takeIf { it.answered && it.video } ?: return
        val number = number(current.friend) ?: return
        try {
            av?.videoSetBitRate(number, ToxAvBitRate(rate))
        } catch (_: ToxException) {
            // The call is ending. toxav will tell us soon.
        }
    }

    private fun cancel(friend: FriendKey) = number(friend)?.let { cancel(it) }

    private fun cancel(number: ToxFriendNumber) {
        try {
            av?.callControl(number, ToxAvCallControl.CANCEL)
        } catch (_: ToxException) {
            // Gone already.
        }
    }

    private fun end(outcome: CallOutcome) {
        val current = call ?: return
        call = null
        connecting = false
        device?.let { cancel(it) }
        device = null
        line.release(profile)
        session++
        sound?.close()
        sound = null
        stopCamera()
        playout.setTone(null)
        video.friendFrames.value = null
        val seconds = if (current.answered) (now() - current.started) / 1000 else 0
        if (current.answered) platform.log(stats.take(videoBitRate))
        platform.log("call ended: $outcome after $seconds s")
        ended(current, CallNote(current.videoCall, outcome, seconds))
        platform.callChanged(profile, null, null)
        changed()
    }

    private fun startSound() {
        val current = session
        outputs = platform.audioOutputs()
        sound = platform.openSound({ recorded(current, it) }, playout) { post { if (session == current) outputsChanged() } }
        val call = call ?: return
        if (sound == null) {
            update(call.copy(problem = "There's no microphone or speaker the app can use."))
        } else {
            sound?.setOutput(call.output)
        }
    }

    private fun startCamera() {
        val call = call ?: return
        val current = session
        camera = platform.openCamera(call.frontCamera) { filmed(current, it, call.frontCamera) }
        if (camera == null) {
            update(call.copy(video = false, problem = "There's no camera the app can use."))
            if (call.answered) setBitRates()
        }
    }

    private fun stopCamera() {
        camera?.close()
        camera = null
        nextPicture.set(null)
        video.selfFrames.value = null
    }

    /** This runs on the microphone thread. */
    private fun recorded(
        session: Long,
        pcm: ShortArray,
    ) {
        if (queuedSound.get() >= MAX_QUEUED_SOUND) {
            stats.soundDropped.incrementAndGet()
            return
        }
        queuedSound.incrementAndGet()
        val recordedAt = System.nanoTime()
        post {
            queuedSound.decrementAndGet()
            val call = call?.takeIf { session == this.session && it.answered && !it.muted } ?: return@post
            val number = number(call.friend) ?: return@post
            stats.soundWaited(System.nanoTime() - recordedAt)
            try {
                av?.audioSendFrame(number, pcm, MONO, ToxAvSamplingRate(AUDIO_RATE))
            } catch (_: ToxException) {
                // The friend doesn't take sound now.
            }
        }
    }

    /** This runs on the camera thread. */
    private fun filmed(
        session: Long,
        frame: VideoFrame,
        front: Boolean,
    ) {
        if (session != this.session) return
        video.selfFrames.value = if (front) frame.mirrored() else frame
        stats.filmed.incrementAndGet()
        if (nextPicture.getAndSet(frame to System.nanoTime()) == null) post { sendPicture(session) }
    }

    private fun sendPicture(session: Long) {
        val (frame, filmedAt) = nextPicture.getAndSet(null) ?: return
        val call = call?.takeIf { session == this.session && it.answered && it.video } ?: return
        val number = number(call.friend) ?: return
        val start = System.nanoTime()
        try {
            av?.videoSendFrame(number, ToxAvWidth(frame.width), ToxAvHeight(frame.height), frame.y, frame.u, frame.v)
        } catch (_: ToxException) {
            // The friend doesn't take video now.
        }
        stats.sent(start - filmedAt, System.nanoTime() - start)
    }

    private fun on(event: ToxAvEvent) {
        when (event) {
            is ToxAvEvent.Call -> event.handle()
            is ToxAvEvent.CallState -> event.handle()
            is ToxAvEvent.VideoBitRate -> event.handle()
            is ToxAvEvent.AudioReceiveFrame -> event.handle()
            is ToxAvEvent.VideoReceiveFrame -> event.handle()
            is ToxAvEvent.AudioBitRate -> Unit
        }
    }

    private fun ToxAvEvent.Call.handle() {
        if (relay != null) {
            connected(friendNumber)
            return
        }
        val friend = key(friendNumber) ?: return
        if (call != null || !line.take(profile)) {
            // There's already a call, here or in another profile. The friend hears that we didn't answer.
            cancel(friend)
            ended(Call(friend, outgoing = false, videoCall = videoEnabled), CallNote(videoEnabled, CallOutcome.MISSED, 0))
            return
        }
        begin(Call(friend, outgoing = false, videoCall = videoEnabled, friendAudio = audioEnabled, friendVideo = videoEnabled))
    }

    /** For a linked profile, accept the call from the home. The home calls us for each call we place or answer. */
    private fun connected(home: ToxFriendNumber) {
        val current = call?.takeIf { it.friend == key(home) && (it.outgoing || connecting) }
        if (current == null) {
            cancel(home)
            return
        }
        try {
            av?.answer(home, AUDIO_BIT_RATE, if (current.video) ToxAvBitRate(START_VIDEO_BIT_RATE) else NO_BIT_RATE)
        } catch (_: ToxException) {
            relay?.hangUp(current.friend)
            end(CallOutcome.MISSED)
            return
        }
        connecting = false
        playout.setTone(null)
        update(
            current.copy(answered = true, started = now(), output = if (current.outgoing) current.output else startOutput(current.video)),
        )
        // We already started audio and video when the outgoing call began
        // ringing.
        if (!current.outgoing) {
            startSound()
            if (current.video) startCamera()
        }
    }

    private fun ToxAvEvent.CallState.handle() {
        if (friendNumber == device) {
            // Hang up on the friend as well.
            if (state and (ToxAvFriendCallState.FINISHED or ToxAvFriendCallState.ERROR) != 0) hangUp()
            return
        }
        val current = call?.takeIf { it.friend == key(friendNumber) } ?: return
        if (state and (ToxAvFriendCallState.FINISHED or ToxAvFriendCallState.ERROR) != 0) {
            end(
                when {
                    current.answered -> CallOutcome.ANSWERED
                    current.outgoing && state and ToxAvFriendCallState.FINISHED != 0 -> CallOutcome.DECLINED
                    else -> CallOutcome.MISSED
                },
            )
            return
        }
        val sending =
            current.copy(
                friendAudio = state and ToxAvFriendCallState.SENDING_A != 0,
                friendVideo = state and ToxAvFriendCallState.SENDING_V != 0,
            )
        if (!sending.friendVideo) video.friendFrames.value = null
        if (current.answered) {
            update(sending)
            return
        }
        // Friend answered the outgoing call.
        playout.setTone(null)
        update(sending.copy(answered = true, started = now()))
        setBitRates()
        callDevice()
    }

    /** toxav asks for a lower bit rate because the network can't keep up. */
    private fun ToxAvEvent.VideoBitRate.handle() {
        if (call?.friend != key(friendNumber)) return
        platform.log("toxav asks for ${videoBitRate.value} kbit/s of video")
        setVideoBitRate(videoBitRate.value.coerceIn(MIN_VIDEO_BIT_RATE, MAX_VIDEO_BIT_RATE))
    }

    /** On a home, get the destination of a frame from [from] while a device has the call. */
    private fun relayed(from: ToxFriendNumber): ToxFriendNumber? {
        val through = device ?: return null
        val friend = call?.friend?.let(number) ?: return null
        return when (from) {
            through -> friend
            friend -> through
            else -> null
        }
    }

    private fun ToxAvEvent.AudioReceiveFrame.handle() {
        if (device != null) {
            val to = relayed(friendNumber) ?: return
            try {
                av?.audioSendFrame(to, pcm, channels, samplingRate)
            } catch (_: ToxException) {
                // The other side doesn't take sound now.
            }
            return
        }
        if (call?.friend != key(friendNumber)) return
        stats.soundReceived++
        playout.add(SoundFrame(pcm, channels.value.toInt(), samplingRate.value))
    }

    private fun ToxAvEvent.VideoReceiveFrame.handle() {
        if (device != null) {
            val to = relayed(friendNumber) ?: return
            val w = width.value
            val h = height.value
            val packedY = packed(y, abs(ystride), w, h)
            val packedU = packed(u, abs(ustride), w / 2, h / 2)
            val packedV = packed(v, abs(vstride), w / 2, h / 2)
            try {
                av?.videoSendFrame(to, width, height, packedY, packedU, packedV)
            } catch (_: ToxException) {
                // The other side doesn't take video now.
            }
            return
        }
        if (call?.friend != key(friendNumber)) return
        stats.picturesReceived++
        // The UI can keep these arrays. Each event has new ones.
        video.friendFrames.value = VideoFrame(width.value, height.value, y, u, v, abs(ystride), abs(ustride), abs(vstride))
    }

    private companion object {
        /** Pack a plane into [width] by [height] bytes, dropping the padding at the end of each row. */
        fun packed(
            plane: ByteArray,
            stride: Int,
            width: Int,
            height: Int,
        ): ByteArray =
            if (stride == width) {
                plane.copyOf(width * height)
            } else {
                ByteArray(width * height).also { out ->
                    for (row in 0 until height) {
                        plane.copyInto(
                            out,
                            row * width,
                            row * stride,
                            row * stride + width,
                        )
                    }
                }
            }

        /**
         * Bit rates in kbit/s. Opus speech is clear at 48. Video starts at 1000 and follows toxav between the min and
         * max.
         */
        val AUDIO_BIT_RATE = ToxAvBitRate(48)
        const val START_VIDEO_BIT_RATE = 1000
        const val MIN_VIDEO_BIT_RATE = 150
        const val MAX_VIDEO_BIT_RATE = 1500
        val NO_BIT_RATE = ToxAvBitRate(0)

        /** Raise the video bit rate by a tenth after this long without toxav asking for less. */
        const val RAISE_EVERY_MS = 5_000L
        const val LOG_EVERY_MS = 5_000L
        val MONO = ToxAvChannels(1)

        /** An unanswered call stops ringing after a minute. */
        const val RING_TIMEOUT_MS = 60_000L

        val HEADSETS = setOf(AudioOutput.WIRED, AudioOutput.BLUETOOTH)

        /** At most 200 ms of sound (10 frames of 20 ms). */
        const val MAX_QUEUED_SOUND = 10

        fun now() = System.currentTimeMillis()
    }
}

/**
 * Call statistics for the log: frames sent and received, encoding time, and how long the Tox thread kept frames
 * waiting. The platform's threads update the atomic counters, and the Tox thread updates the rest.
 */
private class CallStats {
    val filmed = AtomicInteger()
    val soundDropped = AtomicInteger()
    var soundReceived = 0
    var picturesReceived = 0
    private var picturesSent = 0
    private var soundSent = 0
    private var encoding = 0L
    private var longestEncoding = 0L
    private var longestPictureWait = 0L
    private var longestSoundWait = 0L
    private var since = System.nanoTime()

    fun sent(
        waited: Long,
        encoded: Long,
    ) {
        picturesSent++
        encoding += encoded
        longestEncoding = maxOf(longestEncoding, encoded)
        longestPictureWait = maxOf(longestPictureWait, waited)
    }

    fun soundWaited(waited: Long) {
        soundSent++
        longestSoundWait = maxOf(longestSoundWait, waited)
    }

    /** Get the log line for the time since the last one, and start counting again. */
    fun take(videoBitRate: Int): String {
        val seconds = (System.nanoTime() - since) / 1e9
        val line =
            "call %.0f s: sent %d of %d pictures (%d kbit/s), encoding %.0f ms each, at most %.0f, waited at most %.0f ms; ".format(
                seconds,
                picturesSent,
                filmed.get(),
                videoBitRate,
                if (picturesSent == 0) 0.0 else encoding / 1e6 / picturesSent,
                longestEncoding / 1e6,
                longestPictureWait / 1e6,
            ) +
                "sent %d sound frames, dropped %d, waited at most %.0f ms; got %d pictures, %d sound frames".format(
                    soundSent,
                    soundDropped.get(),
                    longestSoundWait / 1e6,
                    picturesReceived,
                    soundReceived,
                )
        filmed.set(0)
        soundDropped.set(0)
        soundReceived = 0
        picturesReceived = 0
        picturesSent = 0
        soundSent = 0
        encoding = 0
        longestEncoding = 0
        longestPictureWait = 0
        longestSoundWait = 0
        since = System.nanoTime()
        return line
    }
}
