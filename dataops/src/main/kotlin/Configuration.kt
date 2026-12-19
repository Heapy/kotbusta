import io.heapy.komok.tech.config.dotenv.dotenv
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.Path

object Configuration {
    val env by lazy { System.getenv() + dotenv {}.properties }
    val dbPath by lazy { prepareDatabasePath(env.getValue("KOTBUSTA_DB_PATH")) }

    fun prepareDatabasePath(value: String): Path {
        require(value.isNotBlank()) { "KOTBUSTA_DB_PATH must name a database file" }
        val path = Path(value).toAbsolutePath().normalize()
        require(!Files.isDirectory(path)) { "KOTBUSTA_DB_PATH points to a directory: $path" }
        Files.createDirectories(path.parent)
        return path
    }
}
