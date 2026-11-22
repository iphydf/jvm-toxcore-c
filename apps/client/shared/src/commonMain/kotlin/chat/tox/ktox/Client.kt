package chat.tox.ktox

import im.tox.tox4j.core.enums.ToxGroupRole
import im.tox.tox4j.core.enums.ToxUserStatus
import kotlinx.coroutines.flow.StateFlow

/**
 * A profile for the UI. [ToxClient] runs the account's Tox on this device, and [LinkedClient] shows an account that
 * runs on another device. The UI reads [state] and calls the functions here.
 */
interface Client {
    val id: ProfileId

    /** All profiles share this, because there can only be one call at a time. */
    val line: CallLine

    val state: StateFlow<ClientState>

    /** The video of the call. It changes too often to go in [state]. */
    val callVideo: CallVideo

    fun start()

    /** Save and stop. The client can't start again. */
    fun close()

    /**
     * Send a file that the user picked. We copy it first, so that the transfer can resume after a reconnection or
     * restart. If [picture] is true, friends with [setPicturesAsQoi] on get it as QOI.
     */
    fun sendFile(
        friend: FriendKey,
        picked: PickedFile,
        picture: Boolean = false,
    )

    fun acceptFile(message: Message)

    /** Pause a file transfer in either direction until [resumeFile]. */
    fun pauseFile(message: Message)

    /** Resume a file that [pauseFile] stopped. */
    fun resumeFile(message: Message)

    /** Decline or stop a file in either direction. */
    fun cancelFile(message: Message)

    /** Set our picture (made into a small PNG), or remove it. Return false if [image] isn't a picture. */
    suspend fun setAvatar(image: ByteArray?): Boolean

    /** Create a group. Return an error message or `null`. */
    suspend fun createGroup(
        name: String,
        private: Boolean,
    ): String?

    /**
     * Export the Tox save data as a `.tox` file, encrypted with [password] unless it's empty. The export doesn't
     * include chats.
     */
    suspend fun exportSave(password: String): ByteArray

    /** Add the profile to [backup], with the chats and keys but without files. */
    suspend fun backUp(backup: BackupWriter)

    /** Create a conference named [name] for friends without NGC groups. Return an error message or `null`. */
    suspend fun createConference(name: String): String?

    /** Join a public group by chat ID. Return an error message or `null`. */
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

    /** Mute the chat with [friend], or unmute it if [mute] is `null`. */
    fun mute(
        friend: FriendKey,
        mute: Mute?,
    )

    /** Mute [group], or unmute it if [mute] is `null`. */
    fun muteGroup(
        group: GroupId,
        mute: Mute?,
    )

    /** Save a friend chat draft. */
    fun setDraft(
        friend: FriendKey,
        draft: Draft,
    )

    /** Save a group chat draft. */
    fun setGroupDraft(
        group: GroupId,
        draft: Draft,
    )

    /** Return up to [limit] friend calls in reverse chronological order. */
    suspend fun calls(limit: Int): List<Message>

    fun leaveGroup(group: GroupId)

    /** Send [text] to everyone in [group], or only to [to]. Conferences have no private messages. */
    fun sendGroupMessage(
        group: GroupId,
        text: String,
        action: Boolean = false,
        to: Recipient? = null,
    )

    /** Share a picked file in [group]. Peers fetch the chunks from any peer that has them. */
    fun sendGroupFile(
        group: GroupId,
        picked: PickedFile,
    )

    fun acceptGroupFile(message: GroupMessage)

    /** Stop fetching a group file. */
    fun cancelGroupFile(message: GroupMessage)

    /** Hide or display future messages from [peer] in [group]. */
    fun setIgnored(
        group: GroupId,
        peer: PeerKey,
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

    /** Accept files up to [bytes] without asking. 0 turns this off. */
    fun setAutoAccept(bytes: Long)

    /** Set the relay bot peer of [group], or clear it with `null`. */
    fun setRelayBot(
        group: GroupId,
        bot: PeerKey?,
    )

    /** Get up to [limit] of the latest messages in [group], oldest first, for the relay bot settings. */
    suspend fun groupHistory(
        group: GroupId,
        limit: Int,
    ): List<GroupMessage>

    /** Set a local name for [friend]. An empty name shows the friend's own name. */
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
        peer: PeerKey,
        role: ToxGroupRole,
    )

    fun kick(
        group: GroupId,
        peer: PeerKey,
    )

    /** Call [friend], with video if [video]. */
    fun call(
        friend: FriendKey,
        video: Boolean,
    )

    fun answer(video: Boolean)

    /** End the call or decline a ringing call. */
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

    /** Add a friend by Tox ID. Return an error message or `null`. */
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

    /** Open the chat [key] in place of the open one. `null` closes the open chat. */
    fun open(key: ChatKey?)

    /** Load an older page of the open chat. */
    fun loadOlder()

    /** Set whether the window is in front. Only then does the open chat count as read. */
    fun setVisible(visible: Boolean)

    fun setTyping(
        friend: FriendKey,
        typing: Boolean,
    )

    fun updateSettings(settings: Settings)

    /**
     * Get a link that a new device can pair with. The link works once, and only for a while. Return `null` on a linked
     * device.
     */
    suspend fun pairDevice(): String?

    fun removeDevice(key: DeviceKey)
}
