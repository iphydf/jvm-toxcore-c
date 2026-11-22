package chat.tox.ktox

import chat.tox.sync.Bytes
import chat.tox.sync.ChatId
import chat.tox.sync.DeviceInfo
import chat.tox.sync.EventId
import chat.tox.sync.HeldAccount
import chat.tox.sync.Role
import chat.tox.sync.Session
import chat.tox.sync.SessionMessage
import chat.tox.sync.UserStatus
import im.tox.tox4j.core.enums.ToxConnection
import im.tox.tox4j.core.enums.ToxGroupRole
import im.tox.tox4j.core.enums.ToxUserStatus
import java.io.File
import java.security.MessageDigest

// Conversions between kTox values and sync library values.

/** The name we show for this device in the device list. */
internal fun deviceLabel(platform: Platform) = platform.deviceName.ifBlank { null }?.let { "$it (kTox)" } ?: "kTox"

/** The self-description of this device for the other devices of the account, with the [accounts] that kTox holds. */
internal fun deviceInfo(
    platform: Platform,
    accounts: List<HeldAccount>,
) = DeviceInfo("kTox", platform.deviceName, platform.osName, accounts)

/** Convert a sync `ChatId` to the `GroupId` that the UI uses. */
internal fun idOf(chat: ChatId) = GroupId.of(chat.id)

/** Convert a group or conference ID to a sync `ChatId`. */
internal fun chatOf(
    id: GroupId,
    kind: GroupKind,
): ChatId = if (kind == GroupKind.GROUP) ChatId.Group(id.bytes) else ChatId.Conference(id.bytes)

internal fun sha256(file: File): Bytes {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return Bytes.of(digest.digest())
}

internal fun toxStatus(status: UserStatus) =
    when (status) {
        UserStatus.ONLINE -> ToxUserStatus.NONE
        UserStatus.AWAY -> ToxUserStatus.AWAY
        UserStatus.BUSY -> ToxUserStatus.BUSY
    }

internal fun syncStatus(status: ToxUserStatus) =
    when (status) {
        ToxUserStatus.NONE -> UserStatus.ONLINE
        ToxUserStatus.AWAY -> UserStatus.AWAY
        ToxUserStatus.BUSY -> UserStatus.BUSY
    }

internal fun toxConnection(connection: chat.tox.sync.Connection) =
    when (connection) {
        chat.tox.sync.Connection.NONE -> ToxConnection.NONE
        chat.tox.sync.Connection.TCP -> ToxConnection.TCP
        chat.tox.sync.Connection.UDP -> ToxConnection.UDP
    }

internal fun toxRole(role: Role) =
    when (role) {
        Role.FOUNDER -> ToxGroupRole.FOUNDER
        Role.MODERATOR -> ToxGroupRole.MODERATOR
        Role.USER -> ToxGroupRole.USER
        Role.OBSERVER -> ToxGroupRole.OBSERVER
    }

internal fun syncRole(role: ToxGroupRole) =
    when (role) {
        ToxGroupRole.FOUNDER -> Role.FOUNDER
        ToxGroupRole.MODERATOR -> Role.MODERATOR
        ToxGroupRole.USER -> Role.USER
        ToxGroupRole.OBSERVER -> Role.OBSERVER
    }

/** Answer a request for events from the store. */
internal fun Store.answer(read: Session.Reading): List<SessionMessage> =
    when (read) {
        is Session.Reading.Events -> {
            Session.eventsAnswer(read.ids, eventBytes(read.ids))
        }

        is Session.Reading.History -> {
            // Walk the ancestors in the same order as the sync library. Higher ranks go first, and we visit each event
            // only once.
            val found = HashMap<EventId, Session.Walked>()
            val queue = sortedSetOf(compareBy<Pair<ULong, EventId>>({ it.first }, { it.second }))

            fun visit(ids: List<EventId>) {
                val here = events(ids.filter { it !in found })
                val bytes = eventBytes(here.map { it.id })
                for (e in here) {
                    val parents = events(e.event.parents).associate { it.id to it.event.rank }
                    found[e.id] =
                        Session.Walked(
                            e.event.rank,
                            e.event.graph,
                            bytes.getValue(e.id),
                            e.event.parents.mapNotNull { p -> parents[p]?.let { p to it } },
                        )
                    queue.add(e.event.rank to e.id)
                }
            }
            visit(read.before)
            queue.clear()
            visit(read.before.flatMap { found[it]?.parents.orEmpty().map { (p, _) -> p } })
            var taken = 0
            while (taken < read.limit) {
                val (_, i) = queue.pollLast() ?: break
                visit(found[i]?.parents.orEmpty().map { it.first })
                taken++
            }
            Session.historyAnswer(read.graph, read.before, read.limit, found)
        }
    }
