package migrations

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.sqlite.SQLiteDataSource
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant as JavaInstant
import kotlin.time.Instant as KotlinInstant

class MigratorTest {
    @Test
    fun `published migration scripts cannot change under existing version numbers`() {
        val checksums = migrations.associate { migration ->
            val bytes = migration.script.toByteArray()
            migration.version to MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        }
        assertEquals(
            mapOf(
                1 to "62ef795616c5281aa64938488ea6c594338ca1755b184b093c4de6d9656f767c",
                2 to "6f15f8c985d1dfaff997f8a794d3ba3d0170ed5d84ce949ca7a5e4ae0ad40af3",
                3 to "9d669dbdbc1fa30d39ace6d0f261a92e436ac277b7fbb1616c0e733082682d6d",
            ),
            checksums,
            "Append a new migration and its checksum instead of editing released SQL",
        )
    }

    @Test
    fun `legacy v3 databases fail closed without losing notes or delivery history`(@TempDir dir: Path) {
        val db = SQLiteDataSource().apply { url = "jdbc:sqlite:${dir.resolve("legacy.db")}" }
        val fixture = checkNotNull(javaClass.getResource("/sql/schema-9839f08.sql")).readText()
        db.connection.use { c -> c.createStatement().use { it.executeUpdate(fixture) } }

        val failure = assertThrows(RuntimeException::class.java) { val _ = Migrator(db).migrate() }
        val message = failure.message.orEmpty()
        assertTrue(message.contains("BOOK_ENRICHMENT"), message)
        assertTrue(message.contains("USER_NOTES references BOOKS ON DELETE CASCADE"), message)
        db.connection.use { connection ->
            connection.createStatement().use { statement ->
                for (table in listOf("BOOKS", "USER_NOTES", "KINDLE_SEND_QUEUE", "KINDLE_SEND_EVENTS")) {
                    statement.executeQuery("SELECT count(*) FROM $table").use { rows ->
                        assertTrue(rows.next())
                        assertEquals(1, rows.getInt(1), table)
                    }
                }
            }
        }
    }

    @Test
    fun `a failed schema check rolls back pending migrations`(@TempDir dir: Path) {
        val db = SQLiteDataSource().apply { url = "jdbc:sqlite:${dir.resolve("drift.db")}" }
        db.connection.use { c ->
            c.createStatement().use { it.execute("CREATE TABLE notes (book_id REFERENCES books ON DELETE CASCADE)") }
        }
        val error = assertThrows(RuntimeException::class.java) { val _ = Migrator(db).migrate() }
        assertTrue(error.message.orEmpty().contains("notes references books"), error.message)
        db.connection.use { c ->
            c.createStatement().use { statement ->
                statement.executeQuery("SELECT name FROM sqlite_schema WHERE type='table'").use { rows ->
                    val remaining = buildList { while (rows.next()) add(rows.getString(1)) }
                    assertEquals(listOf("notes"), remaining)
                }
            }
        }
    }

    @Test
    fun `migrate records Java-compatible installation timestamps`(
        @TempDir tempDir: Path,
    ) {
        val dataSource = SQLiteDataSource().apply {
            url = "jdbc:sqlite:${tempDir.resolve("migrator.db")}"
        }

        val result = Migrator(dataSource).migrate()
        val records = dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT version, installed_at FROM schema_version ORDER BY version",
                ).use { resultSet ->
                    buildList {
                        while (resultSet.next()) {
                            add(
                                MigrationRecord(
                                    version = resultSet.getInt("version"),
                                    installedAt = resultSet.getString("installed_at"),
                                ),
                            )
                        }
                    }
                }
            }
        }

        assertEquals(migrations.map { it.version }, result.migrations)
        assertEquals(result.migrations, records.map { it.version })
        records.forEach { record ->
            val javaInstant = JavaInstant.parse(record.installedAt)
            val kotlinInstant = KotlinInstant.parse(record.installedAt)

            assertEquals(javaInstant.epochSecond, kotlinInstant.epochSeconds)
            assertEquals(javaInstant.nano, kotlinInstant.nanosecondsOfSecond)
            assertEquals(javaInstant.toString(), kotlinInstant.toString())
            assertEquals(record.installedAt, javaInstant.toString())
        }
    }

    private data class MigrationRecord(
        val version: Int,
        val installedAt: String,
    )
}
