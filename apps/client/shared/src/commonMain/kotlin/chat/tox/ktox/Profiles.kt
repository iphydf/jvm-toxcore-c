package chat.tox.ktox

import chat.tox.sync.HeldAccount
import chat.tox.sync.PairingLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files

/** A profile ID. This is the name of the profile's directory. */
@JvmInline
value class ProfileId(
    val name: String,
)

/** The files in the directory of a profile. */
internal object ProfileFiles {
    const val SAVE = "profile.tox"
    const val CHATS = "chats.db"
    const val AVATAR = "avatar.png"
    const val AVATARS = "avatars"
    const val FILES = "files"
}

/** The accounts that kTox holds, one per profile. All profiles share this, and tell their devices about it. */
class Holdings {
    private val byProfile = MutableStateFlow<Map<ProfileId, HeldAccount>>(emptyMap())

    /** The accounts by profile. */
    val accounts: StateFlow<Map<ProfileId, HeldAccount>> = byProfile.asStateFlow()

    /** Get the accounts, by profile number. */
    val list: List<HeldAccount> get() =
        byProfile.value.entries
            .sortedBy { it.key.name.toIntOrNull() }
            .map { it.value }

    internal fun put(
        profile: ProfileId,
        account: HeldAccount,
    ) = byProfile.update { it + (profile to account) }

    internal fun remove(profile: ProfileId) = byProfile.update { it - profile }
}

/**
 * This coordinates the active call across profiles. The microphone and speaker are shared. Only a single profile
 * can call at a time. We claim this line from the Tox thread.
 */
class CallLine {
    private val holder = MutableStateFlow<ProfileId?>(null)

    /** The profile with a call: ringing, calling out or talking. */
    val profile: StateFlow<ProfileId?> = holder.asStateFlow()

    /** Take the line for [profile]. Return false if another profile has it. */
    internal fun take(profile: ProfileId) = holder.compareAndSet(null, profile) || holder.value == profile

    internal fun release(profile: ProfileId) {
        holder.compareAndSet(profile, null)
    }
}

/**
 * This loads the `profiles` directory under [root] and tracks the active UI profile. We run an online Tox instance per
 * profile. Only the UI thread may access this.
 */
class Profiles internal constructor(
    private val root: File,
    private val platform: Platform,
    /** List of built-in or test bootstrap nodes. */
    private val nodes: List<Node>,
) {
    constructor(root: File, platform: Platform) : this(root, platform, builtInNodes)

    private val dir = File(root, "profiles")
    private val shownFile = File(dir, SHOWN)

    /** Temporary directory for the profiles from a backup. Only directories with a number are profiles. */
    private val unpacked = File(dir, UNPACKED)

    val line = CallLine()

    private val held = Holdings()

    /** The timings of all profiles. */
    val timings = StoredTimings(File(root, "timings.db").path, platform.build, platform::openDatabase)

    private val all: MutableStateFlow<List<Client>>
    private val current: MutableStateFlow<Client>

    /** All profiles, oldest first. */
    val clients: StateFlow<List<Client>>

    val shown: StateFlow<Client>

    private val stays = MutableStateFlow(platform.stayConnected)

    private val textSizeFile = File(dir, TEXT_SIZE)
    private val scale =
        MutableStateFlow(
            textSizeFile
                .takeIf { it.exists() }
                ?.readText()
                ?.trim()
                ?.toFloatOrNull() ?: 1f,
        )

    /** Global text scale multiplier over the system setting. Use 1 for the system size. */
    val textSize: StateFlow<Float> = scale.asStateFlow()

    fun setTextSize(size: Float) {
        textSizeFile.writeText("$size")
        scale.value = size
    }

    private val quoteSearchFile = File(dir, QUOTE_SEARCH)
    private val searched =
        MutableStateFlow(
            quoteSearchFile
                .takeIf { it.exists() }
                ?.readText()
                ?.trim()
                ?.toIntOrNull() ?: DEFAULT_QUOTE_SEARCH,
        )

    /** The number of messages to search back for the original of a quote. */
    val quoteSearch: StateFlow<Int> = searched.asStateFlow()

    fun setQuoteSearch(messages: Int) {
        quoteSearchFile.writeText("$messages")
        searched.value = messages
    }

    /** On phones, true if Tox stays connected while the app is closed. */
    val stayConnected: StateFlow<Boolean> = stays.asStateFlow()

    init {
        dir.mkdirs()
        moveOldProfile()
        unpacked.deleteRecursively()
        val numbers =
            dir
                .listFiles()
                .orEmpty()
                .filter { it.isDirectory }
                .mapNotNull { it.name.toIntOrNull() }
                .sorted()
        val clients = numbers.ifEmpty { listOf(1) }.map(::client)
        val shownName = shownFile.takeIf { it.exists() }?.readText()?.trim()
        all = MutableStateFlow(clients)
        current = MutableStateFlow(clients.firstOrNull { it.id.name == shownName } ?: clients.first())
        this.clients = all.asStateFlow()
        shown = current.asStateFlow()
    }

    /** Get profile [number], creating it if it's new. A linked profile has a [Link.FILE] in its directory. */
    private fun client(number: Int): Client {
        val profile = File(dir, "$number").apply { mkdirs() }
        return if (File(profile, Link.FILE).exists()) {
            LinkedClient(profile, ProfileId("$number"), platform, line, nodes, timings, held)
        } else {
            ToxClient(profile, ProfileId("$number"), platform, line, nodes, timings, held)
        }
    }

    /** Active call profile or `null`. */
    val caller: Client? get() = all.value.firstOrNull { it.id == line.profile.value }

    fun start() = all.value.forEach(Client::start)

    /** Save and stop all profiles. */
    fun close() = all.value.forEach(Client::close)

    fun show(profile: ProfileId) {
        val client = all.value.firstOrNull { it.id == profile } ?: return
        current.value = client
        shownFile.writeText(profile.name)
    }

    /** The number for a new profile. */
    private val nextNumber get() = (all.value.maxOfOrNull { it.id.name.toInt() } ?: 0) + 1

    /** Start the new profiles in the directories [numbers], and show the first. */
    private fun open(numbers: List<Int>) {
        val clients = numbers.map(::client)
        clients.forEach(Client::start)
        all.value += clients
        show(clients.first().id)
    }

    /** Make a new profile, start it and show it. */
    fun add() = open(listOf(nextNumber))

    private val locked get() = all.value.filter { it.state.value.locked }

    /** Back up all profiles that we can read. We encrypt the backup with [password]. */
    suspend fun backUp(password: String): ByteArray {
        val clients = all.value - locked.toSet()
        return withContext(Dispatchers.IO) {
            val backup = BackupWriter()
            clients.forEach { it.backUp(backup) }
            exportFile(backup.finish(), password)
        }
    }

    /** Add and start the profiles in [backup] that we don't have yet, and show the first. Return the number of new ones. */
    suspend fun restore(backup: Backup): Int =
        // Rotating the phone cancels the caller. We don't want to stop halfway then.
        withContext(NonCancellable) {
            val here = (all.value - locked.toSet()).map { File(File(dir, it.id.name), ProfileFiles.SAVE) }
            val next = nextNumber
            try {
                val numbers = withContext(Dispatchers.IO) { unpack(backup, here, next) }
                for (number in numbers) Files.move(File(unpacked, "$number").toPath(), File(dir, "$number").toPath())
                if (numbers.isNotEmpty()) open(numbers)
                numbers.size
            } finally {
                unpacked.deleteRecursively()
            }
        }

    /** Unpack the new profiles in [backup] and number them from [next]. The saves in [here] are of the ones we have. */
    private fun unpack(
        backup: Backup,
        here: List<File>,
        next: Int,
    ): List<Int> {
        // A new profile may not have saved yet.
        val keys = here.filter { it.exists() }.map { publicKeyOf(platform.unseal(it.readBytes())) }.toMutableSet()
        val new = backup.saves.filterValues { keys.add(publicKeyOf(it)) }.keys
        return new.mapIndexed { i, profile -> (next + i).also { unpack(backup, profile, it) } }
    }

    private fun unpack(
        backup: Backup,
        profile: ProfileId,
        number: Int,
    ) {
        val target = File(unpacked, "$number")
        backup.read(profile) { name, content ->
            val file = File(target, name)
            file.parentFile?.mkdirs()
            when (name) {
                ProfileFiles.SAVE, Link.FILE -> file.writeBytes(platform.seal(content.readBytes()))
                else -> file.outputStream().use { content.copyTo(it) }
            }
        }
        val chats = File(target, ProfileFiles.CHATS)
        // Opening the store encrypts it. This also runs the migrations for an older backup.
        if (chats.exists()) {
            Store(chats.path, platform::openDatabase).use { it.withoutFiles(File(File(dir, "$number"), ProfileFiles.FILES)) }
        }
    }

    /**
     * Replace the profiles that we can't read. This restores [backup], or makes a new profile if there's no backup.
     * Return the number of restored profiles.
     */
    suspend fun replaceLocked(backup: Backup? = null): Int =
        // The page goes away once we can read a profile, and this cancels the caller too.
        withContext(NonCancellable) {
            locked.forEach { reopen(it) }
            locked.forEach(::remove)
            // Without other profiles, we don't need the old key any more.
            if (all.value.isEmpty()) platform.forgetKey()
            val restored = backup?.let { restore(it) } ?: 0
            if (all.value.isEmpty()) add()
            restored
        }

    /** Try to open a locked profile again. The keystore may only have failed for a moment. */
    private suspend fun reopen(old: Client) {
        old.close()
        val client = client(old.id.name.toInt())
        client.start()
        client.state.first { it.loaded || it.locked }
        all.value = all.value.map { if (it == old) client else it }
        if (current.value == old) current.value = client
    }

    /**
     * Create a linked profile from home pairing [link]. Start and display the new profile. Return an error message or
     * `null` on success.
     */
    fun link(link: String): String? {
        val pairing = PairingLink.parse(link) ?: return "Invalid pairing link (expected tox: with ?pair=)."
        val number = nextNumber
        Link.of(pairing).write(File(dir, "$number").apply { mkdirs() }, platform)
        open(listOf(number))
        return null
    }

    /** Stop [profile] and delete it with its chats. We don't delete the last profile or one in a call. */
    fun delete(profile: ProfileId) {
        val client = all.value.firstOrNull { it.id == profile } ?: return
        if (all.value.size == 1 || line.profile.value == profile) return
        remove(client)
    }

    private fun remove(client: Client) {
        all.value -= client
        if (current.value == client) all.value.firstOrNull()?.let { show(it.id) }
        client.close()
        held.remove(client.id)
        File(dir, client.id.name).deleteRecursively()
        platform.clearProfile(client.id)
    }

    fun setStayConnected(on: Boolean) {
        platform.stayConnected = on
        stays.value = on
    }

    /** Older kTox versions kept their only profile in [root]. Move it into the first profile. */
    private fun moveOldProfile() {
        val first = File(dir, "1")
        for (name in OLD_PROFILE) {
            val old = File(root, name)
            if (!old.exists()) continue
            first.mkdirs()
            Files.move(old.toPath(), File(first, name).toPath())
        }
    }

    private companion object {
        const val SHOWN = "shown"
        const val TEXT_SIZE = "text_size"
        const val QUOTE_SEARCH = "quote_search"
        const val UNPACKED = "unpacked"

        /** The files of a profile directory. [ToxClient] says what each one is. */
        val OLD_PROFILE =
            listOf("profile.tox", "chats.db", "chats.db-wal", "chats.db-shm", "chats.db-journal", "files", "avatars", "avatar.png")
    }
}
