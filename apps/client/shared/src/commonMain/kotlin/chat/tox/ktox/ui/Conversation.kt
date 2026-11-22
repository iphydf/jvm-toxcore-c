package chat.tox.ktox.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.animateScrollBy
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
import androidx.compose.foundation.lazy.LazyListState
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
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.time.LocalDate
import kotlin.math.ceil
import kotlin.math.roundToInt

/** An item in a [MessageList]: a day heading or a bubble. */
private sealed interface ChatItem<out M> {
    val key: String

    data class Day(
        val date: LocalDate,
    ) : ChatItem<Nothing> {
        override val key get() = "day $date"
    }

    data class Bubble<M>(
        val message: M,
        /** The index of [message] in [Messages.all]. */
        val at: Int,
        override val key: String,
        /**
         * True if this bubble starts a single-sender run. We display the sender name above in
         * groups.
         */
        val first: Boolean,
        /** True if the bubble ends a run. The last bubble of a run shows the time. */
        val last: Boolean,
    ) : ChatItem<M>
}

/** The messages to show in a [MessageList]. */
internal class Messages<M>(
    val all: List<M>,
    val key: (M) -> String,
    val time: (M) -> Long,
    /** Messages from the same sender close together in time form a run. */
    val sender: (M) -> String,
    /** The author name to use when copying several messages. */
    val author: (M) -> String,
    val use: (M) -> MessageUse,
)

private fun bubbleKey(key: String) = "message $key"

/** Return chat items newest first, because the list starts at the bottom. */
private fun <M> Messages<M>.items(): List<ChatItem<M>> {
    val items = mutableListOf<ChatItem<M>>()
    all.forEachIndexed { i, message ->
        val date = day(time(message))
        val previous = all.getOrNull(i - 1)
        val next = all.getOrNull(i + 1)
        if (previous == null || day(time(previous)) != date) items += ChatItem.Day(date)
        val first = previous == null || !inRun(previous, message)
        val last = next == null || !inRun(message, next)
        items += ChatItem.Bubble(message, i, bubbleKey(key(message)), first, last)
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
 * Search back from the message at index [at] for the original of [quote], at most [limit] messages. Prefer exact
 * quotes over messages that contain the quote, and nearer messages over older ones.
 */
private fun <M> Messages<M>.original(
    at: Int,
    quote: String,
    limit: Int,
): M? {
    val before = all.subList(maxOf(0, at - limit), at).asReversed()
    val wanted = quote.trim()
    val quoted = before.map { it to use(it).reply?.text?.trim() }
    return (quoted.firstOrNull { it.second == wanted } ?: quoted.firstOrNull { it.second?.contains(wanted) == true })?.first
}

/** Search back from the message with key [from] for the original of [quote]. */
internal fun <M> Messages<M>.seek(
    from: String,
    quote: String,
    limit: Int,
    hasOlder: Boolean,
): Sought {
    val at = all.indexOfFirst { key(it) == from }.takeIf { it >= 0 } ?: return Sought.Nowhere
    val found = original(at, quote, limit)
    return when {
        found != null -> Sought.At(key(found))
        at < limit && hasOlder -> Sought.Older
        else -> Sought.Nowhere
    }
}

private fun <M> Messages<M>.inRun(
    above: M,
    below: M,
) = sender(above) == sender(below) && day(time(above)) == day(time(below)) && time(below) - time(above) < RUN_GAP_MILLIS

/**
 * Show a chat's messages from the bottom up, and load older ones when the user scrolls to the top. If [seeking] is
 * set, the list scrolls to the original of the quote and calls [sought] with the key of the original, or with `null`
 * if there is none. While the menu of the message with key [menu] is open, the rest of the list is dimmed.
 *
 * [bubble] draws a message. It can look up the original of a quote among the loaded messages.
 */
@Composable
internal fun <M> MessageList(
    messages: Messages<M>?,
    hasOlder: Boolean,
    loadOlder: () -> Unit,
    empty: String,
    modifier: Modifier = Modifier,
    seeking: Seek? = null,
    sought: (original: String?) -> Unit = {},
    menu: String? = null,
    bubble: @Composable (message: M, first: Boolean, last: Boolean, original: (quote: String) -> M?) -> Unit,
) {
    val items = remember(messages?.all) { messages?.items().orEmpty() }
    val list = rememberLazyListState()
    // Scroll to new messages if the view was at the bottom.
    val newest = items.firstOrNull()?.key
    // Read this before the list lays out the new items, because they move the list up. A new day adds a heading too.
    val atBottom = remember(newest) { Snapshot.withoutReadObservation { list.firstVisibleItemIndex <= 1 } }
    // We hide the arrow while we scroll to the newest message.
    var returning by remember { mutableStateOf(false) }

    suspend fun toNewest() {
        returning = true
        try {
            list.animateScrollToItem(0)
        } finally {
            returning = false
        }
    }
    LaunchedEffect(newest) { if (atBottom) toNewest() }
    // The newest message seen at the bottom. The arrow counts newer ones.
    var seen by remember { mutableStateOf<String?>(null) }
    val bottom by remember { derivedStateOf { list.firstVisibleItemIndex == 0 } }
    LaunchedEffect(bottom, newest) { if (bottom) seen = newest }
    val unseen = remember(items, seen) { if (seen == null) 0 else items.takeWhile { it.key != seen }.count { it is ChatItem.Bubble } }
    val scope = rememberCoroutineScope()
    LaunchedEffect(hasOlder, items.size) {
        snapshotFlow {
            list.layoutInfo.visibleItemsInfo
                .lastOrNull()
                ?.index ?: 0
        }.collect { if (hasOlder && it >= items.size - OLDER_MARGIN) loadOlder() }
    }
    val limit = LocalQuoteSearch.current
    var notFound by remember { mutableStateOf(false) }
    LaunchedEffect(seeking, items, hasOlder) {
        val seek = seeking ?: return@LaunchedEffect
        when (val result = messages?.seek(seek.from, seek.quote, limit, hasOlder) ?: Sought.Nowhere) {
            is Sought.At -> {
                val key = bubbleKey(result.key)
                list.showInMiddle(items.indexOfFirst { it.key == key })
                sought(result.key)
            }

            // This effect runs again when the older messages arrive.
            Sought.Older -> {
                loadOlder()
            }

            Sought.Nowhere -> {
                notFound = true
                sought(null)
            }
        }
    }
    LaunchedEffect(notFound) {
        if (notFound) {
            delay(NOT_FOUND_MILLIS)
            notFound = false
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
                val shown by animateFloatAsState(if (menu == null || item.key == bubbleKey(menu)) 1f else DIMMED_ALPHA)
                Box(Modifier.alpha(shown)) {
                    when (item) {
                        is ChatItem.Day -> {
                            DayHeading(item.date)
                        }

                        is ChatItem.Bubble -> {
                            bubble(item.message, item.first, item.last) { messages?.original(item.at, it, limit) }
                        }
                    }
                }
            }
        }
        AnimatedVisibility(
            !bottom && !returning,
            Modifier.align(Alignment.BottomEnd).padding(16.dp),
            enter = fadeIn() + scaleIn(),
            exit = fadeOut() + scaleOut(),
        ) {
            BadgedBox(badge = { if (unseen > 0) Badge { Text("$unseen") } }) {
                SmallFloatingActionButton(onClick = { scope.launch { toNewest() } }) {
                    Icon(Icons.Default.KeyboardArrowDown, "Newest messages")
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

/** Scroll item [index] to the middle of the view. Do nothing if the whole item shows already. */
private suspend fun LazyListState.showInMiddle(index: Int) {
    fun shown() = layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }

    fun middle(size: Int) = (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset - size) / 2
    val before = shown()
    if (before != null && before.offset >= layoutInfo.viewportStartOffset &&
        before.offset + before.size <= layoutInfo.viewportEndOffset
    ) {
        return
    }
    // An item out of view has no size yet, so it may need a second, smaller move.
    animateScrollToItem(index, -middle(before?.size ?: 0))
    shown()?.let { animateScrollBy((it.offset - middle(it.size)).toFloat()) }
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
 * A message bubble on its side of the chat. Corners are small where the bubble joins the one above or below in its
 * run.
 *
 * [content] gets the text colour and whether to show the time. The last bubble of a run shows the time, and so does a
 * tapped one.
 *
 * A long press or a right click opens the menu, and a swipe to the right starts a reply. If the user taps a quote, the
 * original bubble flashes. A [bare] bubble has no background, for big emoji.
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
    // Current reply swipe offset in pixels.
    var swiped by remember { mutableFloatStateOf(0f) }
    val swipe = with(LocalDensity.current) { SWIPE_TO_REPLY.toPx() }
    val flash = remember { Animatable(0f) }
    LaunchedEffect(actions.found) {
        if (actions.found) {
            repeat(FLASHES) {
                flash.animateTo(1f, tween(FLASH_MILLIS))
                flash.animateTo(0f, tween(FLASH_MILLIS))
            }
            actions.onFlashed()
        }
    }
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
                        ).drawBehind {
                            val tint = colors.primary.copy(alpha = FLASH_ALPHA * flash.value)
                            drawOutline(shape.createOutline(size, layoutDirection, this), tint)
                        }.semantics { this.selected = actions.found }
                        .draggable(
                            rememberDraggableState { swiped = (swiped + it).coerceIn(0f, swipe) },
                            Orientation.Horizontal,
                            enabled = reply != null && selected == null,
                            onDragStopped = {
                                if (swiped >= swipe * SWIPE_ENOUGH) reply?.invoke()
                                animate(swiped, 0f) { value, _ -> swiped = value }
                            },
                        ).onSecondaryClick { if (selected == null) actions.onMenu(true) }
                        .combinedClickable(
                            interactionSource = null,
                            indication = null,
                            onLongClick = { if (selected == null) actions.onMenu(true) else actions.onSelect() },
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
                DropdownMenu(actions.menu, onDismissRequest = { actions.onMenu(false) }) {
                    MessageMenuItems(actions) { actions.onMenu(false) }
                }
            }
        }
    }
}

/** Delivery state for an outgoing message. */
internal enum class Delivery(
    val icon: ImageVector,
    val description: String,
) {
    /** Not confirmed yet. The friend may be offline, or the receipt hasn't come back. */
    PENDING(MessageIcons.Schedule, "Not delivered yet"),

    /** toxcore took it, but nothing confirms delivery. Groups have no receipts. */
    SENT(Icons.Default.Check, "Sent"),

    /** The friend sent a receipt. */
    DELIVERED(MessageIcons.DoneAll, "Delivered"),
}

/**
 * Get the stamp at the end of a bubble: the time if [saysWhen], and the [delivery] state. A pending message shows its
 * state even without the time. Return `null` if there's nothing to show.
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

/** Display the home refusal reason for a rejected message. */
@Composable
internal fun ColumnScope.Refusal(
    reason: String,
    foreground: Color,
) {
    Text(reason, Modifier.align(Alignment.End), color = foreground, style = MaterialTheme.typography.labelSmall)
}

/** Put [stamp] in the bottom corner of the bubble, under the content. */
@Composable
internal fun ColumnScope.StampUnder(
    stamp: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
) {
    if (stamp != null) Box(modifier.align(Alignment.End)) { stamp() }
}

/**
 * The text of a message. Quoted lines get a bar on the side. If [quoteAuthor] knows who wrote a quote, the quote
 * shows their name. Links are underlined and open on a tap. The [stamp] goes at the end, as in [StampedText]. A [big]
 * message is a few emoji alone, shown large.
 */
@Composable
internal fun ColumnScope.MessageText(
    text: String,
    foreground: Color,
    stamp: (@Composable () -> Unit)?,
    quoteAuthor: (String) -> String?,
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
                Quote(linked(part.text), quoteAuthor(part.text), foreground, onQuote?.let { { it(part.text) } })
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

/** Return [text] with underlined links. Tap a link to open the URL. */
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

/** Display quoted lines from another message with a side bar. */
@Composable
private fun Quote(
    text: AnnotatedString,
    author: String?,
    foreground: Color,
    onTap: (() -> Unit)?,
) {
    val bar = foreground.copy(alpha = QUOTE_BAR_ALPHA)
    Column(
        Modifier
            .padding(vertical = 2.dp)
            .clip(RoundedCornerShape(QUOTE_CORNER))
            .then(if (onTap != null) Modifier.clickable(onClick = onTap) else Modifier)
            .background(foreground.copy(alpha = QUOTE_ALPHA))
            .drawBehind { drawRect(bar, size = Size(QUOTE_BAR.toPx(), size.height)) }
            .padding(start = QUOTE_BAR + 8.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
    ) {
        if (author != null) {
            Text(author, color = foreground, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(
            text,
            color = foreground.copy(alpha = QUOTE_TEXT_ALPHA),
            style = MaterialTheme.typography.bodyMedium,
            maxLines = QUOTE_LINES,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Show message text with the [stamp] at the end of the last line, or under the text if it doesn't fit. */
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
    // Set while measuring the text. This happens before we place the stamp.
    val lines = remember { LastTextLayout() }
    Layout({
        Text(text, color = foreground, fontStyle = fontStyle, style = style, onTextLayout = { lines.result = it })
        stamp()
    }) { measurables, constraints ->
        val words = measurables[0].measure(constraints.copy(minWidth = 0))
        val mark = measurables[1].measure(Constraints())
        // Stamp end position if the stamp fits on the last line or `null` otherwise.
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

/** Get the right edge of the last line. Return `null` for right-to-left text, as its free space is on the left. */
private fun TextLayoutResult.lastLineEnd(): Int? {
    val line = lineCount - 1
    val direction = getParagraphDirection(maxOf(0, getLineEnd(line) - 1))
    return if (direction == ResolvedTextDirection.Ltr) ceil(getLineRight(line)).toInt() else null
}

/**
 * The message field. Enter sends, and "/me " at the start makes an action. [conversation] keeps the text for each
 * chat. [onTyping] and [attachments] are only for chats that have them. The message being answered shows above the
 * field.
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
    val field = remember { FocusRequester() }
    val window = LocalWindowInfo.current
    val keyboard = LocalSoftwareKeyboardController.current
    if (conversation.writing) {
        LaunchedEffect(conversation) {
            // Wait for the menu to close. It can still have the focus.
            snapshotFlow { window.isWindowFocused }.first { it }
            field.requestFocus()
            // Show the keyboard even if the field already has the focus.
            keyboard?.show()
            conversation.writing = false
        }
    }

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
                Modifier.weight(1f).focusRequester(field).onPreviewKeyEvent {
                    // Enter sends the message on physical keyboards. Shift+Enter inserts a
                    // newline.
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

/** Something to send from the "+" menu next to the message field. */
internal class Attachment(
    val label: String,
    val icon: ImageVector,
    val attach: () -> Unit,
)

/**
 * Get the attachments for a friend's chat. Camera pictures and the location need [platform] support. Pictures are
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

/** Display the reply target above the message field with a cancel button. */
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

/** Load older messages when the list scrolls this close to the top. */
private const val OLDER_MARGIN = 10

/** Messages from one sender this close together form a run. */
private const val RUN_GAP_MILLIS = 3 * 60 * 1000L

/** Bubble corner radius. Corners where a bubble joins the next one in its run use [JOINED_CORNER]. */
private val BUBBLE_CORNER = 20.dp
private val JOINED_CORNER = 4.dp

/** Extra space above each run. */
private val RUN_SPACING = 6.dp

/**
 * Empty margin opposite a message bubble. We leave this space to distinguish
 * sender alignment.
 */
private val OTHER_SIDE = 48.dp

/** Maximum bubble width in large desktop windows. */
private val BUBBLE_MAX_WIDTH = 560.dp

/** The gap between message text and a stamp on the same line. */
private val STAMP_GAP = 8.dp

/** "Original not found" is shown for this long. */
private const val NOT_FOUND_MILLIS = 2000L

/** The number of flashes of the original of a tapped quote. */
private const val FLASHES = 2

/** The time each half of a flash takes. */
private const val FLASH_MILLIS = 250

/** The strongest tint of a flash. */
private const val FLASH_ALPHA = 0.3f

/** A swipe moves the bubble at most this far. Going `SWIPE_ENOUGH` of the way starts a reply. */
private val SWIPE_TO_REPLY = 48.dp
private const val SWIPE_ENOUGH = 0.8f

/** The tint over a selected message. */
private const val SELECTED_ALPHA = 0.12f

/** The opacity of the other messages while a menu is open. */
private const val DIMMED_ALPHA = 0.3f

/** Font size for emoji-only messages. */
private val BIG_EMOJI = 48.sp

/** The look of a quote in a bubble: corner radius, bar width, and the tints of the background, bar and text. */
private val QUOTE_CORNER = 6.dp
private val QUOTE_BAR = 3.dp
private const val QUOTE_ALPHA = 0.08f
private const val QUOTE_BAR_ALPHA = 0.5f
private const val QUOTE_TEXT_ALPHA = 0.8f

/** A quote shows at most this many lines. The full text is in the quoted message. */
private const val QUOTE_LINES = 4
