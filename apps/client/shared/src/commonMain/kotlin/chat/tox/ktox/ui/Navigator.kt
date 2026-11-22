package chat.tox.ktox.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import chat.tox.ktox.FriendKey
import chat.tox.ktox.GroupId
import chat.tox.ktox.Recipient

sealed interface Page {
    data object Chats : Page

    /** A page where messages are written, which they can be forwarded to. */
    sealed interface Conversation : Page

    data class Chat(
        val friend: FriendKey,
    ) : Conversation

    data class Friend(
        val friend: FriendKey,
    ) : Page

    /** A group's chat; with [to], ready to write to that one person in it. */
    data class Group(
        val group: GroupId,
        val to: Recipient? = null,
    ) : Conversation

    data class GroupInfo(
        val group: GroupId,
    ) : Page

    data object Add : Page

    data object Profile : Page

    data object Settings : Page

    /** The call there is, if there's one. */
    data object Call : Page
}

/** The tab shown in the chat list. */
enum class ListTab { CHATS, CALLS }

/** Where the user is: the chat list, then at most a page or two on top. */
class Navigator {
    private val stack = mutableStateListOf<Page>(Page.Chats)

    var tab by mutableStateOf(ListTab.CHATS)

    /** Something back closes before leaving the page, like a selection of messages. */
    var closeFirst: (() -> Unit)? by mutableStateOf(null)

    val current: Page get() = stack.last()

    val canGoBack: Boolean get() = closeFirst != null || stack.size > 1

    /** Goes to [page] from the chat list, like a notification or a tap in the list does. */
    fun show(page: Page) {
        stack.clear()
        stack += Page.Chats
        if (page != Page.Chats) stack += page
    }

    /** Goes to [page] on top of the current one. */
    fun push(page: Page) {
        if (current != page) stack += page
    }

    /** Takes [page] out wherever it is, as when a call ends. */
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
