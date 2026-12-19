package migrations

import java.sql.Connection

// Two incompatible releases recorded the same versions 1–3. Check the actual layout.
private val requiredColumns = mapOf(
    "BOOKS" to setOf("ID", "TITLE", "ARCHIVE_PATH"),
    "BOOK_ENRICHMENT" to setOf("BOOK_ID", "ANNOTATION", "EMBEDDING"),
    "FEATURED_BOOKS" to setOf("BOOK_ID", "SOURCE", "SOURCE_RANK", "RATING"),
    "KINDLE_SEND_QUEUE" to setOf("BOOK_ID", "BOOK_TITLE"),
    "KINDLE_UPLOAD_QUEUE" to setOf("STORED_PATH", "SOURCE_FORMAT", "SEND_FORMAT"),
)

/** Call on the same connection and in the same transaction as the catalog replacement. */
fun verifyCatalogSchema(connection: Connection) {
    val problems = mutableListOf<String>()
    connection.createStatement().use { statement ->
        for ((table, required) in requiredColumns) {
            val columns = statement.executeQuery("PRAGMA main.table_info($table)").use { rows ->
                buildSet { while (rows.next()) add(rows.getString("name").uppercase()) }
            }
            val missing = required - columns
            if (missing.isNotEmpty()) problems += "$table missing ${missing.joinToString()}"
        }

        // Only catalog data may disappear when the importer clears and repopulates these tables.
        statement.executeQuery(
            """
            WITH catalog(name) AS (
                VALUES ('BOOKS'), ('AUTHORS'), ('GENRES'), ('SERIES'),
                       ('BOOK_AUTHORS'), ('BOOK_GENRES'), ('FEATURED_BOOKS')
            )
            SELECT t.name, fk."table", fk.on_delete
            FROM main.sqlite_schema t JOIN pragma_foreign_key_list(t.name, 'main') fk
            WHERE t.type = 'table' AND upper(fk."table") IN catalog
              AND upper(t.name) NOT IN catalog
              AND fk.on_delete IN ('CASCADE', 'SET NULL', 'SET DEFAULT')
            """.trimIndent(),
        ).use { rows ->
            while (rows.next()) {
                problems += "${rows.getString(1)} references ${rows.getString(2)} ON DELETE ${rows.getString(3)}"
            }
        }
    }
    check(problems.isEmpty()) {
        "Incompatible Kotbusta schema. Back up the database and migrate it before importing. " +
            problems.joinToString("; ")
    }
}
