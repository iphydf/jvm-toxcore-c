package chat.tox.ktox.ui

import androidx.compose.animation.core.animate
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import chat.tox.ktox.Location
import chat.tox.ktox.PickedFile
import chat.tox.ktox.Platform
import chat.tox.ktox.Recipient
import chat.tox.ktox.Reply
import chat.tox.ktox.findLinks
import chat.tox.ktox.textParts
import kotlinx.coroutines.delay
import java.time.LocalDate
import kotlin.math.ceil
import kotlin.math.roundToInt

/** A chat's list as it's drawn: day headings between runs of bubbles. */
private sealed interface ChatItem<out M> {
    val key: String

    data class Day(
        val date: LocalDate,
    ) : ChatItem<Nothing> {
        override val key get() = "day $date"
    }

    data class Bubble<M>(
        val message: M,
        override val key: String,
        /** Whether it starts a run from one sender, where groups show who it is. */
        val first: Boolean,
        /** Whether it ends the run, which says when it was sent. */
        val last: Boolean,
    ) : ChatItem<M>
}

/** What a chat list needs to know about its messages. */
internal class Messages<M>(
    val all: List<M>,
    val key: (M) -> String,
    val time: (M) -> Long,
    /** Who sent it: messages from the same sender close together form a run. */
    val sender: (M) -> String,
    /** The name of who wrote it, for copies of several messages. */
    val author: (M) -> String,
    val use: (M) -> MessageUse,
)

/** Newest first, for a list that starts at the bottom. */
private fun <M> Messages<M>.items(): List<ChatItem<M>> {
    val items = mutableListOf<ChatItem<M>>()
    all.forEachIndexed { i, message ->
        val date = day(time(message))
        val previous = all.getOrNull(i - 1)
        val next = all.getOrNull(i + 1)
        if (previous == null || day(time(previous)) != date) items += ChatItem.Day(date)
        val first = previous == null || !inRun(previous, message)
        val last = next == null || !inRun(message, next)
        items += ChatItem.Bubble(message, "message ${key(message)}", first, last)
    }
    return items.asReversed()
}

/** The result of searching for the original of a quote. */
internal sealed interface Sought {
    data class At(
        val key: String,
    ) : Sought

    /** The original may be in older messages, which need to be loaded first. */
    data object Older : Sought

    data object Nowhere : Sought
}

/**
 * Searches back from the message with key [from] for the original of [quote], at most [limit] messages. Exact quotes
 * are preferred over messages containing the quote, and nearer messages over older ones.
 */
internal fun <M> Messages<M>.seek(
    from: String,
    quote: String,
    limit: Int,
    hasOlder: Boolean,
): Sought {
    val at = all.indexOfFirst { key(it) == from }.takeIf { it >= 0 } ?: return Sought.Nowhere
    val before = all.subList(maxOf(0, at - limit), at).asReversed()
    val wanted = quote.trim()
    val quoted = before.map { it to use(it).reply?.text?.trim() }
    val found = quoted.firstOrNull { it.second == wanted } ?: quoted.firstOrNull { it.second?.contains(wanted) == true }
    return when {
        found != null -> Sought.At(key(found.first))
        at < limit && hasOlder -> Sought.Older
        else -> Sought.Nowhere
    }
}

private fun <M> Messages<M>.inRun(
    above: M,
    below: M,
) = sender(above) == sender(below) && day(time(above)) == day(time(below)) && time(below) - time(above) < RUN_GAP_MILLIS

/**
 * A chat's messages from the bottom up, loading older ones as it scrolls to the top. When [seeking] is
 * set, the list scrolls to the original of the quote and then calls [sought].
 */
@Composable
internal fun <M> MessageList(
    messages: Messages<M>?,
    hasOlder: Boolean,
    loadOlder: () -> Unit,
    empty: String,
    modifier: Modifier = Modifier,
    seeking: Seek? = null,
    sought: () -> Unit = {},
    bubble: @Composable (message: M, first: Boolean, last: Boolean) -> Unit,
) {
    val items = remember(messages?.all) { messages?.items().orEmpty() }
    val list = rememberLazyListState()
    // New messages keep the view at the bottom if it was there.
    val newest = items.firstOrNull()?.key
    // Read before the list lays out the new items, which move it up: a new day brings a heading too.
    val atBottom = remember(newest) { Snapshot.withoutReadObservation { list.firstVisibleItemIndex <= 1 } }
    LaunchedEffect(newest) { if (atBottom) list.animateScrollToItem(0) }
    LaunchedEffect(hasOlder, items.size) {
        snapshotFlow {
            list.layoutInfo.visibleItemsInfo
                .lastOrNull()
                ?.index ?: 0
        }.collect { if (hasOlder && it >= items.size - OLDER_MARGIN) loadOlder() }
    }
    val limit = LocalQuoteSearch.current
    var notFound by remember { mutableStateOf(false) }
    // Key of the message highlighted after a jump to the original of a quote.
    var found by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(seeking, items, hasOlder) {
        val seek = seeking ?: return@LaunchedEffect
        when (val result = messages?.seek(seek.from, seek.quote, limit, hasOlder) ?: Sought.Nowhere) {
            is Sought.At -> {
                val key = "message ${result.key}"
                list.animateScrollToItem(items.indexOfFirst { it.key == key })
                found = key
                sought()
            }

            // This effect runs again when the older messages arrive.
            Sought.Older -> {
                loadOlder()
            }

            Sought.Nowhere -> {
                notFound = true
                sought()
            }
        }
    }
    LaunchedEffect(notFound) {
        if (notFound) {
            delay(NOT_FOUND_MILLIS)
            notFound = false
        }
    }
    LaunchedEffect(found) {
        if (found != null) {
            delay(FOUND_MILLIS)
            found = null
        }
    }
    Box(modifier) {
        if (messages != null && items.isEmpty()) {
            Text(empty, Modifier.align(Alignment.Center), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            state = list,
            reverseLayout = true,
            verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.Bottom),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        ) {
            items(items, key = { it.key }) { item ->
                when (item) {
                    is ChatItem.Day -> {
                        DayHeading(item.date)
                    }

                    is ChatItem.Bubble -> {
                        val tint =
                            if (item.key ==
                                found
                            ) {
                                MaterialTheme.colorScheme.primary.copy(alpha = SELECTED_ALPHA)
                            } else {
                                Color.Transparent
                            }
                        Box(Modifier.background(tint).semantics { selected = item.key == found }) {
                            bubble(item.message, item.first, item.last)
                        }
                    }
                }
            }
        }
        if (notFound) {
            Surface(
                Modifier.align(Alignment.BottomCenter).padding(16.dp),
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.inverseSurface,
            ) { Text("Original not found", Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
        }
    }
}

@Composable
private fun DayHeading(date: LocalDate) {
    Box(Modifier.fillMaxWidth().padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
        Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Text(
                dayHeading(date),
                Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * A bubble on its side of the chat. Its corners on that side are small where it joins the bubble above
 * or below in its run. The content gets the text colour, and whether to say when it was sent: the
 * last of a run does, as does one tapped. A long press or a right click opens the menu, and a swipe
 * to the right starts a reply. A [bare] one has no background, for big emoji.
 */
@Composable
internal fun BubbleFrame(
    outgoing: Boolean,
    first: Boolean,
    last: Boolean,
    actions: BubbleActions,
    tight: Boolean = false,
    bare: Boolean = false,
    content: @Composable ColumnScope.(foreground: Color, saysWhen: Boolean) -> Unit,
) {
    var tapped by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val above = if (first) BUBBLE_CORNER else JOINED_CORNER
    val below = if (last) BUBBLE_CORNER else JOINED_CORNER
    val shape =
        if (outgoing) {
            RoundedCornerShape(BUBBLE_CORNER, above, below, BUBBLE_CORNER)
        } else {
            RoundedCornerShape(above, BUBBLE_CORNER, BUBBLE_CORNER, below)
        }
    val selected = actions.selected
    // The swipe offset towards a reply, in pixels.
    var swiped by remember { mutableFloatStateOf(0f) }
    val swipe = with(LocalDensity.current) { SWIPE_TO_REPLY.toPx() }
    Box(
        Modifier
            .fillMaxWidth()
            .padding(top = if (first) RUN_SPACING else 0.dp)
            .background(if (selected == true) colors.primary.copy(alpha = SELECTED_ALPHA) else Color.Transparent)
            .then(if (selected != null) Modifier.clickable(onClick = actions.onSelect) else Modifier),
    ) {
        val reply = actions.onReply
        if (reply != null && swiped > 0f) {
            Icon(
                MessageIcons.Reply,
                null,
                Modifier.align(Alignment.CenterStart).alpha(swiped / swipe),
                tint = colors.onSurfaceVariant,
            )
        }
        Row(
            Modifier
                .fillMaxWidth()
                .offset { IntOffset(swiped.roundToInt(), 0) }
                .padding(start = if (outgoing && selected == null) OTHER_SIDE else 0.dp, end = if (outgoing) 0.dp else OTHER_SIDE),
            horizontalArrangement = if (outgoing) Arrangement.End else Arrangement.Start,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selected != null) {
                Icon(
                    if (selected) Icons.Default.CheckCircle else MessageIcons.RadioButtonUnchecked,
                    if (selected) "Selected" else "Not selected",
                    Modifier.padding(end = 8.dp),
                    tint = if (selected) colors.primary else colors.onSurfaceVariant,
                )
                if (outgoing) Spacer(Modifier.weight(1f))
            }
            Box {
                Column(
                    Modifier
                        .widthIn(max = BUBBLE_MAX_WIDTH)
                        .then(if (bare) Modifier else Modifier.clip(shape))
                        .background(
                            when {
                                bare -> Color.Transparent
                                outgoing -> colors.primaryContainer
                                else -> colors.surfaceContainerHighest
                            },
                        ).draggable(
                            rememberDraggableState { swiped = (swiped + it).coerceIn(0f, swipe) },
                            Orientation.Horizontal,
                            enabled = reply != null && selected == null,
                            onDragStopped = {
                                if (swiped >= swipe * SWIPE_ENOUGH) reply?.invoke()
                                animate(swiped, 0f) { value, _ -> swiped = value }
                            },
                        ).onSecondaryClick { if (selected == null) menu = true }
                        .combinedClickable(
                            interactionSource = null,
                            indication = null,
                            onLongClick = { if (selected == null) menu = true else actions.onSelect() },
                            onClick = { if (selected == null) tapped = !tapped else actions.onSelect() },
                        ).padding(
                            when {
                                bare -> PaddingValues(0.dp)
                                tight -> PaddingValues(6.dp)
                                else -> PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            },
                        ),
                ) {
                    content(if (outgoing && !bare) colors.onPrimaryContainer else colors.onSurface, last || tapped)
                }
                DropdownMenu(menu, onDismissRequest = { menu = false }) { MessageMenuItems(actions) { menu = false } }
            }
        }
    }
}

/** How far one of our messages got. */
internal enum class Delivery(
    val icon: ImageVector,
    val description: String,
) {
    /** Not confirmed yet: the friend may be offline, or its receipt not back. */
    PENDING(MessageIcons.Schedule, "Not delivered yet"),

    /** Taken by toxcore, where nothing confirmed it yet: groups have no receipts. */
    SENT(Icons.Default.Check, "Sent"),

    /** The friend's client confirmed it. */
    DELIVERED(MessageIcons.DoneAll, "Delivered"),
}

/**
 * What a bubble says at its end: when it was sent where it says that, and how far one of ours got.
 * Ours on its way shows that even where it doesn't say when. Null where there's nothing to show.
 */
internal fun stamp(
    time: Long,
    foreground: Color,
    saysWhen: Boolean,
    delivery: Delivery? = null,
): (@Composable () -> Unit)? =
    if (saysWhen || delivery == Delivery.PENDING) {
        { Stamp(time.takeIf { saysWhen }, foreground, delivery) }
    } else {
        null
    }

@Composable
private fun Stamp(
    time: Long?,
    foreground: Color,
    delivery: Delivery?,
) {
    val color = foreground.copy(alpha = 0.7f)
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
        if (time != null) Text(clock(time), style = MaterialTheme.typography.labelSmall, color = color)
        if (delivery != null) Icon(delivery.icon, delivery.description, Modifier.size(14.dp), tint = color)
    }
}

/** The reason the home gave for not sending a message, at the end of the bubble. */
@Composable
internal fun ColumnScope.Refusal(
    reason: String,
    foreground: Color,
) {
    Text(reason, Modifier.align(Alignment.End), color = foreground, style = MaterialTheme.typography.labelSmall)
}

/** A [stamp] in the bubble's bottom corner, under what came before it. */
@Composable
internal fun ColumnScope.StampUnder(
    stamp: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
) {
    if (stamp != null) Box(modifier.align(Alignment.End)) { stamp() }
}

/**
 * The text of a message, with quoted lines set apart and links underlined for a tap to open. The [stamp]
 * goes at the end, as in [StampedText]. A [big] one is a few emoji alone, shown large.
 */
@Composable
internal fun ColumnScope.MessageText(
    text: String,
    foreground: Color,
    stamp: (@Composable () -> Unit)?,
    fontStyle: FontStyle = FontStyle.Normal,
    big: Boolean = false,
    onQuote: ((String) -> Unit)? = null,
) {
    if (big) {
        Text(text, fontSize = BIG_EMOJI)
        StampUnder(stamp)
        return
    }
    val parts = remember(text) { textParts(text) }
    parts.forEachIndexed { i, part ->
        val last = i == parts.lastIndex
        when {
            part.quote -> {
                Quote(linked(part.text), foreground, onQuote?.let { { it(part.text) } })
                if (last) StampUnder(stamp)
            }

            last -> {
                StampedText(linked(part.text), foreground, stamp, fontStyle)
            }

            else -> {
                Text(linked(part.text), color = foreground, fontStyle = fontStyle, style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

/** [text] with links underlined for a tap to open. */
@Composable
private fun linked(text: String): AnnotatedString =
    remember(text) {
        buildAnnotatedString {
            var at = 0
            for (link in findLinks(text)) {
                append(text, at, link.start)
                withLink(LinkAnnotation.Url(link.url, TextLinkStyles(SpanStyle(textDecoration = TextDecoration.Underline)))) {
                    append(text, link.start, link.end)
                }
                at = link.end
            }
            append(text, at, text.length)
        }
    }

/** Lines quoted from another message, set apart by a bar on the side. */
@Composable
private fun Quote(
    text: AnnotatedString,
    foreground: Color,
    onTap: (() -> Unit)?,
) {
    val bar = foreground.copy(alpha = QUOTE_BAR_ALPHA)
    Text(
        text,
        Modifier
            .padding(vertical = 2.dp)
            .clip(RoundedCornerShape(QUOTE_CORNER))
            .then(if (onTap != null) Modifier.clickable(onClick = onTap) else Modifier)
            .background(foreground.copy(alpha = QUOTE_ALPHA))
            .drawBehind { drawRect(bar, size = Size(QUOTE_BAR.toPx(), size.height)) }
            .padding(start = QUOTE_BAR + 8.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
        color = foreground.copy(alpha = QUOTE_TEXT_ALPHA),
        style = MaterialTheme.typography.bodyMedium,
        maxLines = QUOTE_LINES,
        overflow = TextOverflow.Ellipsis,
    )
}

/** A message's text, with its [stamp] at the end of the last line where there's room, else under it. */
@Composable
internal fun StampedText(
    text: AnnotatedString,
    foreground: Color,
    stamp: (@Composable () -> Unit)?,
    fontStyle: FontStyle = FontStyle.Normal,
) {
    val style = MaterialTheme.typography.bodyLarge
    if (stamp == null) {
        Text(text, color = foreground, fontStyle = fontStyle, style = style)
        return
    }
    // Set while the text is measured, which happens before the stamp is placed.
    val lines = remember { LastTextLayout() }
    Layout({
        Text(text, color = foreground, fontStyle = fontStyle, style = style, onTextLayout = { lines.result = it })
        stamp()
    }) { measurables, constraints ->
        val words = measurables[0].measure(constraints.copy(minWidth = 0))
        val mark = measurables[1].measure(Constraints())
        // Where the stamp ends if it goes on the last line, if there's room there.
        val besideEnd =
            lines.result
                ?.lastLineEnd()
                ?.let { it + STAMP_GAP.roundToPx() + mark.width }
                ?.takeIf { it <= constraints.maxWidth }
        val width = maxOf(words.width, besideEnd ?: mark.width, constraints.minWidth)
        val height = words.height + if (besideEnd != null) 0 else mark.height
        layout(width, height) {
            words.place(0, 0)
            mark.place(width - mark.width, height - mark.height)
        }
    }
}

private class LastTextLayout {
    var result: TextLayoutResult? = null
}

/**
 * Where the last line ends on the right, or null where it ends on the left: text that runs right to
 * left leaves no room on the right of its last line.
 */
private fun TextLayoutResult.lastLineEnd(): Int? {
    val line = lineCount - 1
    val direction = getParagraphDirection(maxOf(0, getLineEnd(line) - 1))
    return if (direction == ResolvedTextDirection.Ltr) ceil(getLineRight(line)).toInt() else null
}

/**
 * Where messages are written. Enter sends, and "/me " at the start makes it an action. [conversation] keeps
 * the text per chat; [onTyping] and [attachments] are for chats that have them. The message being answered
 * shows over it.
 */
@Composable
internal fun MessageField(
    conversation: Conversation,
    onSend: (text: String, action: Boolean) -> Unit,
    onTyping: ((Boolean) -> Unit)? = null,
    attachments: List<Attachment> = emptyList(),
) {
    var attaching by remember { mutableStateOf(false) }
    var typing by remember(conversation) { mutableStateOf(false) }

    fun setTyping(now: Boolean) {
        if (onTyping != null && now != typing) {
            typing = now
            onTyping(now)
        }
    }

    fun send() {
        val text = conversation.text
        if (text.isBlank()) return
        val action = text.startsWith("/me ")
        val answer = if (action) text.removePrefix("/me ") else text
        onSend(conversation.reply?.message(answer) ?: answer, action)
        conversation.text = ""
        conversation.reply = null
        setTyping(false)
    }

    if (conversation.locating) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(12.dp))
            Text("Finding where you are…", style = MaterialTheme.typography.bodyMedium)
        }
    }
    if (conversation.lost) {
        AlertDialog(
            onDismissRequest = { conversation.lost = false },
            title = { Text("Couldn't find where you are") },
            text = { Text("Check that location is on, then try again, outside or by a window if it's inside.") },
            confirmButton = { TextButton(onClick = { conversation.lost = false }) { Text("OK") } },
        )
    }
    conversation.to?.let { PrivateBar(it) { conversation.to = null } }
    conversation.reply?.let { ReplyBar(it) { conversation.reply = null } }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.Bottom) {
        if (attachments.isNotEmpty()) {
            Box {
                IconButton(onClick = { attaching = true }, modifier = Modifier.size(52.dp)) { Icon(Icons.Default.Add, "Attach") }
                DropdownMenu(attaching, onDismissRequest = { attaching = false }) {
                    for (attachment in attachments) {
                        DropdownMenuItem(
                            text = { Text(attachment.label) },
                            leadingIcon = { Icon(attachment.icon, null) },
                            onClick = {
                                attaching = false
                                attachment.attach()
                            },
                        )
                    }
                }
            }
        }
        OutlinedTextField(
            value = conversation.text,
            onValueChange = {
                conversation.text = it
                setTyping(it.isNotEmpty())
            },
            modifier =
                Modifier.weight(1f).focusRequester(conversation.field).onPreviewKeyEvent {
                    // Enter sends and Shift+Enter starts a new line, on keyboards that have them.
                    if (it.key == Key.Enter && !it.isShiftPressed) {
                        if (it.type == KeyEventType.KeyDown) send()
                        true
                    } else {
                        false
                    }
                },
            placeholder = { Text("Message") },
            shape = RoundedCornerShape(24.dp),
            maxLines = 6,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            colors =
                OutlinedTextFieldDefaults.colors(
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
        )
        Spacer(Modifier.width(8.dp))
        FilledIconButton(onClick = ::send, enabled = conversation.text.isNotBlank(), modifier = Modifier.size(52.dp)) {
            Icon(Icons.AutoMirrored.Filled.Send, "Send")
        }
    }
}

/** Something the "+" by the message field sends. */
internal class Attachment(
    val label: String,
    val icon: ImageVector,
    val attach: () -> Unit,
)

/**
 * The attachments of a friend's chat. Camera pictures and the location need [platform] support. Pictures are
 * shown in [PicturePreview] before they are sent.
 */
internal fun attachments(
    platform: Platform,
    conversation: Conversation,
    onFile: (PickedFile) -> Unit,
    onLocation: (Location) -> Unit,
): List<Attachment> =
    listOfNotNull(
        Attachment("File", MessageIcons.AttachFile) { platform.pickFile(images = false, onFile) },
        Attachment("Picture", MessageIcons.Image) { platform.pickFile(images = true) { conversation.picture = it } },
        Attachment(
            "Camera",
            MessageIcons.PhotoCamera,
        ) { platform.takePicture { conversation.picture = it } }.takeIf { platform.canTakePicture },
        Attachment("Location", Icons.Default.LocationOn) {
            conversation.locating = true
            platform.locate {
                conversation.locating = false
                if (it == null) conversation.lost = true else onLocation(it)
            }
        }.takeIf { platform.canLocate },
    )

/** A location message, showing the coordinates. A tap opens a map. */
@Composable
internal fun LocationCard(
    location: Location,
    foreground: Color,
) {
    val platform = LocalPlatform.current
    Row(
        Modifier.clip(RoundedCornerShape(QUOTE_CORNER)).clickable { platform.showLocation(location) }.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.LocationOn, null, Modifier.size(32.dp), tint = foreground)
        Spacer(Modifier.width(8.dp))
        Column {
            Text("Location", color = foreground, style = MaterialTheme.typography.bodyLarge)
            Text(
                "%.5f, %.5f".format(location.latitude, location.longitude),
                color = foreground.copy(alpha = QUOTE_TEXT_ALPHA),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** The bar over the message field for a private message, with a button to write to everyone instead. */
@Composable
private fun PrivateBar(
    to: Recipient,
    onCancel: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().background(colors.tertiaryContainer).padding(start = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.Lock, null, tint = colors.onTertiaryContainer)
        Spacer(Modifier.width(12.dp))
        Text(
            "Only to ${to.name}",
            Modifier.weight(1f),
            color = colors.onTertiaryContainer,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        IconButton(onClick = onCancel) { Icon(Icons.Default.Close, "Write to everyone", tint = colors.onTertiaryContainer) }
    }
}

/** The message being answered, over the message field, with a button to answer nothing. */
@Composable
private fun ReplyBar(
    reply: Reply,
    onCancel: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().background(colors.surfaceContainerLow).padding(start = 20.dp, top = 6.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(MessageIcons.Reply, null, tint = colors.primary)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                "Reply to ${reply.name}",
                color = colors.primary,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                reply.text.replace('\n', ' '),
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onCancel) { Icon(Icons.Default.Close, "Don't reply") }
    }
}

/** Loads older messages when the list scrolls this close to the top. */
private const val OLDER_MARGIN = 10

/** Messages from one sender this close together form a run. */
private const val RUN_GAP_MILLIS = 3 * 60 * 1000L

/** A bubble's corners, and those where it joins the next in its run. */
private val BUBBLE_CORNER = 20.dp
private val JOINED_CORNER = 4.dp

/** Above each run, beyond the gap between bubbles. */
private val RUN_SPACING = 6.dp

/** Kept free beside a bubble, on the other side, so it's clear whose it is. */
private val OTHER_SIDE = 48.dp

/** The widest a bubble gets, in wide desktop windows. */
private val BUBBLE_MAX_WIDTH = 560.dp

/** Between a message's text and the stamp on its last line. */
private val STAMP_GAP = 8.dp

/** "Original not found" is shown for this long. */
private const val NOT_FOUND_MILLIS = 2000L

/** Duration of the highlight on the original of a quote. */
private const val FOUND_MILLIS = 1500L

/** The swipe distance for a reply, and the fraction of it that's enough. */
private val SWIPE_TO_REPLY = 48.dp
private const val SWIPE_ENOUGH = 0.8f

/** The tint over a selected message. */
private const val SELECTED_ALPHA = 0.12f

/** Emoji alone in a message show this big. */
private val BIG_EMOJI = 48.sp

/** The look of a quote in a bubble: corner radius, bar width, and the tints of the background, bar and text. */
private val QUOTE_CORNER = 6.dp
private val QUOTE_BAR = 3.dp
private const val QUOTE_ALPHA = 0.08f
private const val QUOTE_BAR_ALPHA = 0.5f
private const val QUOTE_TEXT_ALPHA = 0.8f

/** Most lines a quote shows. The quoted message has the rest. */
private const val QUOTE_LINES = 4
