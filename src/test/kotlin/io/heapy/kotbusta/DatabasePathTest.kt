package io.heapy.kotbusta

import Configuration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class DatabasePathTest {
    @Test
    fun `first startup creates missing parents and both connections open the same database`(@TempDir dir: Path) {
        val file = dir.resolve("new/.data/kotbusta.db")
        val app = ApplicationModule()
        app.envOverrides.setValue(mapOf("KOTBUSTA_DB_PATH" to file.toString()))
        try {
            app.initializeDatabase()
            assertTrue(Files.isRegularFile(file))
            app.rwDataSource.value.connection.use { connection ->
                connection.createStatement().use { it.execute("CREATE TABLE test_marker (id INTEGER)") }
            }
            app.initializeDatabase()
            app.roDataSource.value.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT COUNT(*) FROM test_marker").use { rows ->
                        assertTrue(rows.next())
                        assertEquals(0, rows.getInt(1))
                    }
                }
            }
        } finally {
            app.close()
        }
    }

    @Test
    fun `single file names work and a blocking file is preserved`(@TempDir dir: Path) {
        assertEquals(Path.of("kotbusta.db").toAbsolutePath(), Configuration.prepareDatabasePath("kotbusta.db"))
        val blocked = Files.writeString(dir.resolve("blocked"), "preserve")
        assertThrows(IOException::class.java) {
            val _ = Configuration.prepareDatabasePath(blocked.resolve("kotbusta.db").toString())
        }
        assertEquals("preserve", Files.readString(blocked))
        assertThrows(IllegalArgumentException::class.java) { val _ = Configuration.prepareDatabasePath(dir.toString()) }
        assertThrows(IllegalArgumentException::class.java) { val _ = Configuration.prepareDatabasePath("  ") }
    }
}
