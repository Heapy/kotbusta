package io.heapy.kotbusta.service

import org.apache.lucene.index.IndexWriter
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import kotlin.io.path.name

/** The configured root is a container. Only files of a known Lucene generation may be retired. */
internal class LuceneIndexStore(
    private val root: Path,
    private val protectedPaths: List<Path>,
) {
    private val current = root.resolve("kotbusta.current")

    private fun validateRoot() {
        val canonical = root.toFile().canonicalFile.toPath()
        require(root.toString().isNotBlank() && canonical.parent != null) {
            "KOTBUSTA_LUCENE_INDEX_PATH must name a dedicated directory"
        }
        for (path in protectedPaths) {
            val protected = path.toFile().canonicalFile.toPath()
            require(!canonical.startsWith(protected) && !protected.startsWith(canonical)) {
                "Lucene index $root overlaps protected application data at $path"
            }
        }
    }

    fun currentPath(): Path {
        validateRoot()
        // The former flat index can serve reads during the first rebuild. Never retire its files.
        if (Files.notExists(current, NOFOLLOW_LINKS)) return root
        check(Files.isRegularFile(current, NOFOLLOW_LINKS) && Files.size(current) == GENERATION_LENGTH) {
            "Invalid Kotbusta index pointer at $current"
        }
        val name = Files.readString(current)
        check(generationName.matches(name)) { "Invalid Kotbusta index generation in $current" }
        val path = root.resolve(name)
        check(!Files.isSymbolicLink(path)) { "Lucene generation cannot be a symbolic link: $path" }
        return path
    }

    fun createGeneration(): Path {
        val _ = currentPath()
        Files.createDirectories(root)
        return Files.createDirectory(root.resolve("index-${UUID.randomUUID()}"))
    }

    fun publish(path: Path) {
        check(path.parent == root && generationName.matches(path.name))
        // Refuse to replace an unrelated file or follow a redirected generation.
        val _ = currentPath()
        val pending = Files.createTempFile(root, ".kotbusta-current-", ".tmp")
        try {
            Files.writeString(pending, path.name)
            Files.move(pending, current, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(pending)
        }
    }

    fun retire(path: Path, files: Collection<String>) {
        if (path == root || currentPath() == path) return
        check(path.parent == root && generationName.matches(path.name) && !Files.isSymbolicLink(path))
        for (file in files + IndexWriter.WRITE_LOCK_NAME) {
            val target = path.resolve(file)
            check(target.parent == path && target.fileName.toString() == file)
            Files.deleteIfExists(target)
        }
        try {
            Files.deleteIfExists(path)
        } catch (_: DirectoryNotEmptyException) {
            // Files outside the Lucene commit belong to someone else.
        }
    }

    private companion object {
        const val GENERATION_LENGTH = 42L
        val generationName = Regex("index-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}
