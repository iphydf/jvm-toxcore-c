package chat.tox.ktox.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.tox.ktox.Client
import chat.tox.ktox.ClientState
import chat.tox.ktox.DEFAULT_QUOTE_SEARCH
import chat.tox.ktox.Friend
import chat.tox.ktox.Group
import chat.tox.ktox.Identicon
import chat.tox.ktox.Picture
import chat.tox.ktox.Platform
import chat.tox.ktox.unhexOrNull
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import im.tox.tox4j.core.enums.ToxConnection
import im.tox.tox4j.core.enums.ToxUserStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.chrono.IsoChronology
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.FormatStyle
import java.util.Locale
import kotlin.math.roundToInt

val LocalPlatform = staticCompositionLocalOf<Platform> { error("no Platform") }

/** The number of messages to search back for the original of a quote. */
val LocalQuoteSearch = compositionLocalOf { DEFAULT_QUOTE_SEARCH }

/** Runs [action] on a right click, which opens menus where a touch would hold. */
internal fun Modifier.onSecondaryClick(action: () -> Unit): Modifier =
    pointerInput(action) {
        awaitEachGesture {
            val event = awaitPointerEvent()
            if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                event.changes.forEach { it.consume() }
                action()
            }
        }
    }

/** Decoded pictures, so lists don't decode them again as they scroll. */
private object Images {
    private const val COUNT = 100

    private val cache =
        object : LinkedHashMap<String, ImageBitmap>(COUNT, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>) = size > COUNT
        }

    @Synchronized
    operator fun get(key: String) = cache[key]

    @Synchronized
    operator fun set(
        key: String,
        image: ImageBitmap,
    ) {
        cache[key] = image
    }
}

/** [file] as a picture at most [size] pixels across, once it's decoded; [version] changes when the file does. */
@Composable
fun rememberImage(
    file: File,
    version: String,
    size: Int,
): ImageBitmap? {
    val platform = LocalPlatform.current
    val key = "${file.path} $version $size"
    val image = remember(key) { mutableStateOf(Images[key]) }
    LaunchedEffect(key) {
        if (image.value == null) {
            image.value = withContext(Dispatchers.IO) { platform.decodeImage(file, size) }?.also { Images[key] = it }
        }
    }
    return image.value
}

/** The picture if there is one, else a circle in a colour of its own for each key with the name's first letter. */
@Composable
fun Avatar(
    key: String,
    name: String,
    size: Dp = 44.dp,
    connection: ToxConnection? = null,
    status: ToxUserStatus = ToxUserStatus.NONE,
    picture: Picture? = null,
) {
    val hue = (key.take(6).toIntOrNull(16) ?: 0) % 360
    val image = picture?.let { rememberImage(it.file, it.hash, AVATAR_PIXELS) }
    val identicon = rememberIdenticon(key)
    Box {
        if (image != null) {
            Image(image, null, Modifier.size(size).clip(CircleShape), contentScale = ContentScale.Crop)
        } else if (identicon != null) {
            IdenticonPicture(identicon, Modifier.size(size).clip(CircleShape))
        } else {
            Box(
                Modifier.size(size).clip(CircleShape).background(Color.hsl(hue.toFloat(), 0.45f, 0.5f)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    name.firstOrNull()?.uppercase() ?: "?",
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = (size.value * 0.42f).sp,
                )
            }
        }
        if (connection != null) {
            PresenceDot(
                connection,
                status,
                Modifier.align(Alignment.BottomEnd).border(2.dp, MaterialTheme.colorScheme.surface, CircleShape),
                size = size * 0.3f,
            )
        }
    }
}

@Composable
fun PresenceDot(
    connection: ToxConnection,
    status: ToxUserStatus,
    modifier: Modifier = Modifier,
    size: Dp = 10.dp,
) {
    val color =
        when {
            connection == ToxConnection.NONE -> MaterialTheme.colorScheme.outline
            status == ToxUserStatus.AWAY -> Away
            status == ToxUserStatus.BUSY -> Busy
            else -> Online
        }
    Box(modifier.size(size).clip(CircleShape).background(color))
}

fun presence(
    connection: ToxConnection,
    status: ToxUserStatus,
): String =
    when {
        connection == ToxConnection.NONE -> "offline"
        status == ToxUserStatus.AWAY -> "away"
        status == ToxUserStatus.BUSY -> "busy"
        else -> "online"
    }

fun Friend.subtitle(): String =
    when {
        typing -> "typing…"
        statusMessage.isNotBlank() -> statusMessage
        else -> presence(connection, status)
    }

private val zone: ZoneId get() = ZoneId.systemDefault()

/** How a profile is connected to the Tox network, in a word or two. */
fun connectionLabel(connection: ToxConnection): String =
    when (connection) {
        ToxConnection.NONE -> "Connecting…"
        ToxConnection.TCP -> "Online (TCP)"
        ToxConnection.UDP -> "Online"
    }

fun day(time: Long): LocalDate = Instant.ofEpochMilli(time).atZone(zone).toLocalDate()

fun clock(time: Long): String = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).format(Instant.ofEpochMilli(time).atZone(zone))

/** The time today, and a short date on other days. */
fun shortTime(time: Long): String {
    val date = day(time)
    val today = LocalDate.now(zone)
    return if (date == today) clock(time) else shortDate(date, today, Locale.getDefault())
}

internal fun shortDate(
    date: LocalDate,
    today: LocalDate,
    locale: Locale,
): String =
    when {
        date.isAfter(
            today.minusDays(WEEK),
        ) && date.isBefore(today.plusDays(WEEK)) -> DateTimeFormatter.ofPattern("EEE", locale).format(date)

        date.year == today.year -> DateTimeFormatter.ofPattern(monthDay(locale), locale).format(date)

        else -> DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT).withLocale(locale).format(date)
    }

fun dayHeading(date: LocalDate): String {
    val today = LocalDate.now(zone)
    val locale = Locale.getDefault()
    return when {
        date == today -> "Today"
        date == today.minusDays(1) -> "Yesterday"
        date.year == today.year -> DateTimeFormatter.ofPattern(monthDay(locale), locale).format(date)
        else -> DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale).format(date)
    }
}

/**
 * Get the medium date pattern of [locale] without the year, like "MMM d" or "d MMM". Java has no pattern for the day
 * and month alone, so we cut the year field and the separators around the year out of the medium pattern.
 */
private fun monthDay(locale: Locale): String =
    DateTimeFormatterBuilder
        .getLocalizedDateTimePattern(FormatStyle.MEDIUM, null, IsoChronology.INSTANCE, locale)
        .replace(Regex("""y+年\s*|(\s*'[^']*')?[^\p{L}']*y+[^\p{L}']*"""), "")
        .trim()

/** The days either side of today that show as days of the week. */
private const val WEEK = 7L

/** A Tox ID in groups of 4, so people can read it out and compare it. */
fun groupedId(id: String): String = id.chunked(4).joinToString(" ")

/** A file size people read: 512 B, 1.4 MB. */
fun fileSize(bytes: Long): String {
    var value = bytes.toDouble()
    for (unit in listOf("B", "KB", "MB", "GB")) {
        if (value < KILO || unit == "GB") return if (unit == "B") "$bytes B" else "%.1f %s".format(value, unit)
        value /= KILO
    }
    error("unreachable")
}

private const val KILO = 1024.0

/** Avatars are decoded at this size, enough for the biggest place they're shown. */
private const val AVATAR_PIXELS = 256

/** [text] as a QR code, black on white with a quiet border, so phones can scan it from a screen. */
@Composable
fun QrCode(
    text: String,
    modifier: Modifier = Modifier,
) {
    val matrix = remember(text) { QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 2)) }
    Canvas(modifier.background(Color.White)) {
        val cell = size.minDimension / matrix.width
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                if (matrix[x, y]) drawRect(Color.Black, Offset(x * cell, y * cell), Size(cell, cell))
            }
        }
    }
}

/** A group's picture: its first letter on a rounded square, so groups and friends look apart. */
@Composable
fun GroupAvatar(
    group: Group,
    size: Dp = 44.dp,
) {
    val hue =
        (
            group.id.hex
                .take(6)
                .toIntOrNull(16) ?: 0
        ) % 360
    val shape = RoundedCornerShape(size * 0.3f)
    val identicon = rememberIdenticon(group.id.hex)
    if (identicon != null) {
        IdenticonPicture(identicon, Modifier.size(size).clip(shape))
        return
    }
    Box(
        Modifier.size(size).clip(shape).background(Color.hsl(hue.toFloat(), 0.4f, 0.45f)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            group.displayName.firstOrNull()?.uppercase() ?: "#",
            color = Color.White,
            fontWeight = FontWeight.SemiBold,
            fontSize =
                (
                    size.value *
                        0.42f
                ).sp,
        )
    }
}

/** The identicon of the public key at the start of [key] in hex: a Tox ID starts with one. Null if it isn't hex. */
@Composable
private fun rememberIdenticon(key: String): Identicon? =
    remember(key) {
        key
            .take(PUBLIC_KEY_HEX)
            .takeIf { it.length == PUBLIC_KEY_HEX }
            ?.unhexOrNull()
            ?.let(Identicon::of)
    }

/** Draw [identicon] as blocks filling the [modifier] size. The modifier clips it to the avatar shape. */
@Composable
private fun IdenticonPicture(
    identicon: Identicon,
    modifier: Modifier,
) {
    val colours = identicon.hues.mapIndexed { i, hue -> Color.hsl(hue, Identicon.SATURATION, Identicon.lightness(i)) }
    Canvas(modifier) {
        // Rounded to whole pixels, so neighbouring blocks meet without a seam.
        fun edge(i: Int) = (i * size.width / Identicon.ROWS).roundToInt().toFloat()
        identicon.blocks.forEachIndexed { row, cols ->
            cols.forEachIndexed { col, colour ->
                drawRect(colours[colour], Offset(edge(col), edge(row)), Size(edge(col + 1) - edge(col), edge(row + 1) - edge(row)))
            }
        }
    }
}

/** A public key's length in hex. */
private const val PUBLIC_KEY_HEX = 64

fun Group.subtitle(withTopic: Boolean = true): String =
    when {
        problem != null -> problem

        // Conferences have no connection state: peers come and go.
        kind.conference && !connected -> "Nobody else here"

        !connected -> "Connecting…"

        // Joined by chat ID and nobody found yet: the name comes from the others.
        name.isEmpty() && peers.size <= 1 -> "Looking for the group…"

        else -> "${peers.size} ${if (peers.size == 1) "person" else "people"}${if (withTopic && topic.isNotBlank()) " · $topic" else ""}"
    }

/**
 * Whether we can call [friend] now. Calling back someone who is calling answers them; another profile's call
 * keeps the line.
 */
@Composable
internal fun canCall(
    friend: Friend?,
    state: ClientState,
    client: Client,
): Boolean {
    val calling by client.line.profile.collectAsState()
    return friend?.online == true &&
        (calling == null || calling == client.id) &&
        state.call.let { it == null || (it.friend == friend.key && !it.outgoing) }
}
