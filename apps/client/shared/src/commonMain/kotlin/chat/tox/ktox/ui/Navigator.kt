package chat.tox.ktox.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.tox.ktox.ChatKey
import chat.tox.ktox.FriendKey
import chat.tox.ktox.GroupId
import chat.tox.ktox.Recipient

sealed interface Page {
    data object Chats : Page

    /** A chat page for writing messages. The user can forward messages here. */
    sealed interface Conversation : Page {
        val chat: ChatKey
    }

    data class Chat(
        val friend: FriendKey,
    ) : Conversation {
        override val chat get() = friend
    }

    data class Friend(
        val friend: FriendKey,
    ) : Page

    /** A group's chat. With [to], it's ready to write to that one person. */
    data class Group(
        val group: GroupId,
        val to: Recipient? = null,
    ) : Conversation {
        override val chat get() = group
    }

    data class GroupInfo(
        val group: GroupId,
    ) : Page

    data object Add : Page

    data object Profile : Page

    data object Settings : Page

    /** The current call. */
    data object Call : Page
}

/** The tab shown in the chat list. */
enum class ListTab { CHATS, CALLS }

/** This stack stores open pages above the root chat list. */
class Navigator {
    private val stack = mutableStateListOf<Page>(Page.Chats)

    var tab by mutableStateOf(ListTab.CHATS)

    /**
     * Close transient state on Back before leaving. Message selection uses this callback.
     */
    var closeFirst: (() -> Unit)? by mutableStateOf(null)

    val current: Page get() = stack.last()

    val canGoBack: Boolean get() = closeFirst != null || stack.size > 1

    /** Go to [page] from the chat list, e.g. from a notification or a tap in the list. */
    fun show(page: Page) {
        stack.clear()
        stack += Page.Chats
        if (page != Page.Chats) stack += page
    }

    /** Go to [page] on top of the current one. */
    fun push(page: Page) {
        if (current != page) stack += page
    }

    /** Take [page] out wherever it is, e.g. when a call ends. */
    fun drop(page: Page) {
        stack.removeAll { it == page }
        if (stack.isEmpty()) stack += Page.Chats
    }

    fun back(): Boolean {
        closeFirst?.let {
            it()
            return true
        }
        if (!canGoBack) return false
        stack.removeAt(stack.lastIndex)
        return true
    }
}
