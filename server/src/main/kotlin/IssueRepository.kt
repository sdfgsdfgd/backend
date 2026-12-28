package net.sdfgsdfg

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.sdfgsdfg.data.model.IssueBoardDto

internal fun ownsFleet() = File("/run/backend-fleet/primary").isFile

/** One registry for the Issues board, workspace launch and Arcana's canonical issue writer. */
@Serializable
internal data class IssueRepository(
    val id: String,
    val name: String,
    val repositoryId: Long,
    val directory: String = "",
    val enabledSince: Long? = null,
    val operator: String? = null,
) {
    val root: File get() = when (id) {
        "arcana" -> arcanaRepo
        "backend" -> File(System.getProperty("user.home"), "Desktop/kotlin/backend")
        "server_py" -> File(System.getProperty("user.home"), "Desktop/py/server_py")
        else -> {
            val (owner, repo) = name.split('/', limit = 2)
            require(directory == repositoryDirectoryName(owner, repo) && id == "gh-$repositoryId")
            File(System.getProperty("user.home"), "Desktop/server_repos/$directory").also {
                require(!Files.isSymbolicLink(it.toPath()) && !Files.isSymbolicLink(it.resolve(".arcana").toPath()))
            }
        }
    }

    fun board() = IssueBoardDto(id, name, repositoryId, enabledSince != null,
        if (directory.isEmpty()) null else localArcanaIssues(root))

    companion object {
        private val format = Json { encodeDefaults = true }
        private val file get() = File(System.getProperty("user.home"), ".local/share/arcana/boards.json")
        val core = listOf(
            IssueRepository("backend", "backend", 939223072),
            IssueRepository("server_py", "server_py", 969547284),
            IssueRepository("arcana", "arcana", LOCAL_ARCANA_REPOSITORY_ID),
        )

        fun all(): List<IssueRepository> = if (file.isFile) Json.decodeFromString(file.readText()) else core

        @Synchronized
        fun configure(repoId: String, viewer: String, enabled: Boolean? = null) {
            val current = all().toMutableList()
            if (enabled == null) {
                val selected = requireNotNull(WorkspaceTracker.getCurrentWorkspace(viewer)) { "Open a repository first" }
                val id = requireNotNull(selected.repositoryId)
                require(id > 0 && repoId == id.toString())
                if (current.any { it.repositoryId == id }) return
                require(selected.explicitPath == null)
                val dir = File(selected.getPath())
                require(dir.resolve(".git").isDirectory && !Files.isSymbolicLink(dir.toPath()) &&
                    !Files.isSymbolicLink(dir.resolve(".arcana").toPath()))
                current += IssueRepository("gh-$id", "${selected.owner}/${selected.name}", id, dir.name)
            } else {
                val index = current.indexOfFirst { it.id == repoId }
                require(index >= 0) { "Unknown issue board" }
                val previous = current[index]
                if ((previous.enabledSince != null) == enabled) return
                current[index] = previous.copy(
                    enabledSince = if (enabled) System.currentTimeMillis() else null,
                    operator = if (enabled) viewer else null,
                )
            }
            file.parentFile.mkdirs()
            val stage = Files.createTempFile(file.parentFile.toPath(), ".boards-", ".tmp")
            try {
                Files.writeString(stage, format.encodeToString(current))
                Files.move(stage, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(stage)
            }
        }
    }
}

internal fun generalWorkspace(viewer: String) = File(
    System.getProperty("user.home"), ".local/share/arcana/general/${stableWorkspaceHash(viewer)}",
)

internal data class TicketRun(val repo: IssueRepository, val key: String, val id: String, val prompt: String) {
    val directory get() = File(System.getProperty("user.home"), ".local/share/arcana/runs/$id")
}
