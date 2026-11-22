package chat.tox.ktox

import im.tox.tox4j.core.enums.ToxGroupRole
import im.tox.tox4j.core.enums.ToxUserStatus
import kotlinx.coroutines.flow.StateFlow

/**
 * A profile for the UI. [ToxClient] runs the Tox of the account here, and [LinkedClient] shows an account that
 * runs on another device. The UI reads [state] and calls the functions here.
 */
interface Client {
    val id: ProfileId

    /** The one call there can be, which all profiles share. */
    val line: CallLine

    val state: StateFlow<ClientState>

    /** The call's pictures, which change too often for [state]. */
    val callVideo: CallVideo

    fun start()

    /** Saves and stops. The client can't start again. */
    fun close()

    /**
     * Sends a file the user picked. It's copied first, so it can go on after a reconnection or restart. A
     * [picture] goes as QOI to friends who take pictures that way.
     */
    fun sendFile(
        friend: FriendKey,
        picked: PickedFile,
        picture: Boolean = false,
    )

    fun acceptFile(message: Message)

    /** Stops a moving file in either direction until [resumeFile]. */
    fun pauseFile(message: Message)

    /** Goes on with a file [pauseFile] stopped. */
    fun resumeFile(message: Message)

    /** Declines, or stops, a file in either direction. */
    fun cancelFile(message: Message)

    /** Sets our picture, made into a small PNG, or removes it. Returns false if [image] isn't a picture. */
    suspend fun setAvatar(image: ByteArray?): Boolean

    /** Starts a group. Returns why it failed, or null. */
    suspend fun createGroup(
        name: String,
        private: Boolean,
    ): String?

    /** The Tox save as a .tox file, encrypted with [password] unless it's empty. Chats stay here. */
    suspend fun exportSave(password: String): ByteArray

    /** Starts a conference named [name], for friends with apps lacking NGC groups. Returns the reason for a failure, or null. */
    suspend fun createConference(name: String): String?

    /** Joins a public group by its chat ID. Returns why it failed, or null. */
    suspend fun joinGroup(
        chatId: String,
        password: String,
    ): String?

    fun acceptInvite(invite: GroupInvite)

    fun declineInvite(invite: GroupInvite)

    fun inviteFriend(
        group: GroupId,
        friend: FriendKey,
    )

    /** Set or clear (null) the mute of a friend's chat. */
    fun mute(
        friend: FriendKey,
        mute: Mute?,
    )

    /** Set or clear (null) the mute of a group. */
    fun muteGroup(
        group: GroupId,
        mute: Mute?,
    )

    /** Keep the draft of a friend's chat. */
    fun setDraft(
        friend: FriendKey,
        draft: Draft,
    )

    /** Keep the draft of a group's chat. */
    fun setGroupDraft(
        group: GroupId,
        draft: Draft,
    )

    /** Up to [limit] calls with any friend, the latest first. */
    suspend fun calls(limit: Int): List<Message>

    fun leaveGroup(group: GroupId)

    /** Sends [text] to everyone in [group], or to [to] alone. Conferences have no private messages. */
    fun sendGroupMessage(
        group: GroupId,
        text: String,
        action: Boolean = false,
        to: Recipient? = null,
    )

    /** Shares a picked file in [group]. Members fetch the chunks from any member that has them. */
    fun sendGroupFile(
        group: GroupId,
        picked: PickedFile,
    )

    fun acceptGroupFile(message: GroupMessage)

    /** Stops fetching a group file. */
    fun cancelGroupFile(message: GroupMessage)

    /** Hides [peer]'s messages in [group] from now on, or shows them again. */
    fun setIgnored(
        group: GroupId,
        peer: String,
        ignored: Boolean,
    )

    fun setHideAfterZero(
        friend: FriendKey,
        hide: Boolean,
    )

    fun setPicturesAsQoi(
        friend: FriendKey,
        qoi: Boolean,
    )

    /** Set the limit for accepting files without asking to [bytes]. 0 turns it off. */
    fun setAutoAccept(bytes: Long)

    /** Set or clear (null) the relay bot member of [group]. */
    fun setRelayBot(
        group: GroupId,
        bot: String?,
    )

    /** Up to [limit] of the latest messages in [group], oldest first, for the relay bot settings. */
    suspend fun groupHistory(
        group: GroupId,
        limit: Int,
    ): List<GroupMessage>

    /** Set a local name for [friend]. Empty for their own name. */
    fun setNickname(
        friend: FriendKey,
        nickname: String,
    )

    fun setTopic(
        group: GroupId,
        topic: String,
    )

    fun setGroupPrivacy(
        group: GroupId,
        private: Boolean,
    )

    fun setGroupPassword(
        group: GroupId,
        password: String,
    )

    fun setPeerLimit(
        group: GroupId,
        limit: Int,
    )

    fun setTopicLock(
        group: GroupId,
        locked: Boolean,
    )

    fun setRole(
        group: GroupId,
        peer: String,
        role: ToxGroupRole,
    )

    fun kick(
        group: GroupId,
        peer: String,
    )

    /** Shows [group]'s chat, or none. */
    fun openGroup(group: GroupId?)

    fun loadOlderGroupMessages()

    /** Calls [friend], with video if [video]. */
    fun call(
        friend: FriendKey,
        video: Boolean,
    )

    fun answer(video: Boolean)

    /** Ends the call, or says no to one that rings. */
    fun hangUp()

    fun setMuted(muted: Boolean)

    fun setVideo(video: Boolean)

    fun switchCamera()

    fun setOutput(output: AudioOutput)

    fun send(
        friend: FriendKey,
        text: String,
        action: Boolean = false,
    )

    /** Adds a friend by Tox ID. Returns why it failed, or null. */
    suspend fun addFriend(
        id: String,
        message: String,
    ): String?

    fun accept(request: FriendRequest)

    fun decline(request: FriendRequest)

    fun delete(friend: FriendKey)

    fun setName(name: String)

    fun setStatusMessage(message: String)

    fun setStatus(status: ToxUserStatus)

    /** Shows [friend]'s chat, or none. */
    fun open(friend: FriendKey?)

    fun loadOlder()

    /** Whether the window is in front, so the open chat counts as read. */
    fun setVisible(visible: Boolean)

    fun setTyping(
        friend: FriendKey,
        typing: Boolean,
    )

    fun updateSettings(settings: Settings)

    /** The link for a new device to pair with, valid once for a while. Null on a linked device. */
    suspend fun pairDevice(): String?

    /** Remove a device, given its key in hex. */
    fun removeDevice(key: String)
}
