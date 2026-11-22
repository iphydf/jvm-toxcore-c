package chat.tox.ktox

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

/** The durations of user-visible operations, for comparing builds. */
interface Timings {
    /** Record that [operation] took [nanos]. */
    fun record(
        operation: String,
        nanos: Long,
    )

    companion object {
        /** Timings for tests: nothing is kept. */
        val NONE: Timings =
            object : Timings {
                override fun record(
                    operation: String,
                    nanos: Long,
                ) {}
            }
    }
}

/**
 * Opening a friend chat or group. The total time runs from the tap on the chat until the frame after the chat shows.
 */
enum class Opening(
    val total: String,
) {
    CHAT("Open chat"),
    GROUP("Open group"),
    ;

    /** Get the name of a [part] of this opening. */
    fun of(part: Part) = "$total: ${part.label}"

    /** The parts of an opening. Each one starts when the one before it ends. */
    enum class Part(
        val label: String,
    ) {
        WAIT("wait for the Tox thread"),
        READ("read the messages"),
        MARK_READ("mark them read"),
        FETCH("fetch files"),
        PUBLISH("publish"),
    }
}

val ChatKey.opening: Opening
    get() =
        when (this) {
            is FriendKey -> Opening.CHAT
            is GroupId -> Opening.GROUP
        }

/** Time the parts of an [opening]. The first part starts now, and each part ends when we call [done]. */
class OpeningTimer(
    private val timings: Timings,
    private val opening: Opening,
) {
    private var last = System.nanoTime()

    fun done(part: Opening.Part) {
        val now = System.nanoTime()
        timings.record(opening.of(part), now - last)
        last = now
    }
}

/** The timings of an operation in a build. */
data class TimingSummary(
    val operation: String,
    val build: AppBuild,
    val count: Int,
    val medianMillis: Double,
    val slowestMillis: Double,
)

/**
 * Timings of [build], stored in the SQLite database at [path]. We keep the last [KEPT] timings of each operation.
 * The database has its own thread.
 */
class StoredTimings(
    private val path: String,
    private val build: AppBuild,
    private val open: (String) -> SQLiteConnection,
) : Timings {
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "timings").apply { isDaemon = true } }
    private val thread = executor.asCoroutineDispatcher()

    private val db: SQLiteConnection by lazy {
        openOrReplace().apply {
            val version =
                prepare("PRAGMA user_version").use {
                    it.step()
                    it.getLong(0).toInt()
                }
            if (version == 0) {
                execSQL(SCHEMA)
                execSQL("PRAGMA user_version = $SCHEMA_VERSION")
            } else {
                check(version == SCHEMA_VERSION) { "Unsupported timings.db schema $version (max supported: $SCHEMA_VERSION)" }
            }
        }
    }

    /** Open the database. If we no longer have the key, start a new database. */
    private fun openOrReplace(): SQLiteConnection =
        try {
            open(path)
        } catch (_: StorageLocked) {
            for (suffix in listOf("", "-wal", "-shm", "-journal")) File("$path$suffix").delete()
            open(path)
        }

    override fun record(
        operation: String,
        nanos: Long,
    ) {
        val at = System.currentTimeMillis()
        executor.execute {
            run("INSERT INTO timings (operation, millis, at, commit_id, debuggable) VALUES (?, ?, ?, ?, ?)") {
                it.bindText(1, operation)
                it.bindDouble(2, nanos / NANOS_PER_MILLI)
                it.bindLong(3, at)
                it.bindText(4, build.commit)
                it.bindBoolean(5, build.debuggable)
            }
            run(
                "DELETE FROM timings WHERE operation = ? AND id <= (SELECT id FROM timings WHERE operation = ? ORDER BY id DESC LIMIT 1 OFFSET ?)",
            ) {
                it.bindText(1, operation)
                it.bindText(2, operation)
                it.bindLong(3, KEPT.toLong())
            }
        }
    }

    /** Summarise the timings of each operation and build. The latest build comes first. */
    suspend fun summaries(): List<TimingSummary> =
        withContext(thread) {
            val rows = rows()
            val latest = rows.groupBy { it.build }.mapValues { (_, timed) -> timed.maxOf { it.at } }
            rows
                .groupBy { it.operation to it.build }
                .map { (key, timed) ->
                    val millis = timed.map { it.millis }.sorted()
                    TimingSummary(key.first, key.second, millis.size, millis[millis.size / 2], millis.last())
                }.sortedWith(compareBy<TimingSummary> { it.operation }.thenByDescending { latest.getValue(it.build) })
        }

    /** Get all timings as tab-separated lines, with a heading. */
    suspend fun export(): String =
        withContext(thread) {
            (
                listOf("operation\tmillis\tat\tcommit\tdebuggable") +
                    rows().map { "${it.operation}\t${it.millis}\t${it.at}\t${it.build.commit}\t${it.build.debuggable}" }
            ).joinToString("\n")
        }

    private class Row(
        val operation: String,
        val millis: Double,
        val at: Long,
        val build: AppBuild,
    )

    private fun rows(): List<Row> =
        db.prepare("SELECT operation, millis, at, commit_id, debuggable FROM timings ORDER BY id").use { statement ->
            buildList {
                while (statement.step()) {
                    add(
                        Row(
                            statement.getText(0),
                            statement.getDouble(1),
                            statement.getLong(2),
                            AppBuild(statement.getText(3), statement.getBoolean(4)),
                        ),
                    )
                }
            }
        }

    private fun run(
        sql: String,
        bind: (SQLiteStatement) -> Unit,
    ) {
        db.prepare(sql).use {
            bind(it)
            it.step()
        }
    }

    private companion object {
        /** The number of timings to keep of each operation. */
        const val KEPT = 200

        const val NANOS_PER_MILLI = 1_000_000.0

        const val SCHEMA_VERSION = 1

        const val SCHEMA =
            "CREATE TABLE timings (id INTEGER PRIMARY KEY, operation TEXT NOT NULL, millis REAL NOT NULL, at INTEGER NOT NULL, " +
                "commit_id TEXT NOT NULL, debuggable INTEGER NOT NULL)"
    }
}
