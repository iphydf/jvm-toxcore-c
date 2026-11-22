package chat.tox.ktox

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver

/** A connection that only allows reading in a transaction that starts with a plain `BEGIN`, like SQLCipher on Android. */
internal class StrictConnection(
    private val connection: SQLiteConnection,
) : SQLiteConnection by connection {
    private var readOnly = false

    override fun prepare(sql: String): SQLiteStatement {
        when (sql.trimStart().substringBefore(' ')) {
            "BEGIN" -> readOnly = "IMMEDIATE" !in sql
            "COMMIT", "ROLLBACK" -> readOnly = false
            "SELECT" -> Unit
            else -> check(!readOnly) { "This transaction only allows reading: $sql" }
        }
        return connection.prepare(sql)
    }

    companion object {
        fun open(path: String) = StrictConnection(BundledSQLiteDriver().open(path))
    }
}
