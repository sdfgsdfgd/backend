package net.sdfgsdfg.dashboard

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import net.sdfgsdfg.data.model.IssueEventDto
import net.sdfgsdfg.data.model.IssueItemDto
import net.sdfgsdfg.data.model.IssueSummaryDto
import net.sdfgsdfg.data.model.OpsSummaryDto
import net.sdfgsdfg.data.model.isFreshForIssuePatch

internal const val issueCardGapPx = 6f
internal const val issueLanePaddingPx = 8f
internal const val issueLaneEmptyDropTopPx = 42f

internal val issueLanes = listOf(
    IssueLaneSpec("BLOCKED", "blocked", rose) { it.blocked },
    IssueLaneSpec("TODO", "todo", Color(0xFF8EA0B8)) { it.todo },
    IssueLaneSpec("WIP", "wip", cyan) { it.wip },
    IssueLaneSpec("REVIEW", "review", amber) { it.review },
    IssueLaneSpec("DONE", "done", green) { it.done },
)

@Immutable
internal data class IssueBoardModel(
    val generatedAtMs: Long,
    val repos: List<IssueRepoModel>,
    val events: List<IssueEventModel>,
)

@Immutable
internal data class IssueRepoModel(
    val id: String,
    val name: String,
    val role: String,
    val note: String?,
    val issues: IssueSummaryDto,
    val repositoryId: Long? = null,
    val automatic: Boolean = false,
)

@Immutable
internal data class IssueEventModel(
    val repo: IssueRepoModel,
    val event: IssueEventDto,
)

internal fun OpsSummaryDto.issueBoardModel(): IssueBoardModel {
    val boards = issueBoards.associateBy { it.id }
    val issueRepos = repos.map { repo ->
        val settings = boards[repo.id]
        IssueRepoModel(repo.id, repo.name, repo.role, repo.note, repo.issues,
            settings?.repositoryId, settings?.automatic == true)
    } + issueBoards.mapNotNull { board ->
        board.issues?.let { IssueRepoModel(board.id, board.name, "Tracked", null, it,
            board.repositoryId, board.automatic) }
    }
    return IssueBoardModel(
        generatedAtMs = generatedAtMs,
        repos = issueRepos.map { it.copy(issues = it.issues.copy(events = emptyList())) },
        events = issueRepos.flatMap { repo -> repo.issues.events.map { IssueEventModel(repo, it) } },
    )
}

@Composable
internal fun rememberIssueBoardModel(summary: OpsSummaryDto): IssueBoardModel {
    val previous = remember { arrayOf<IssueBoardModel?>(null) }
    val next = remember(summary.generatedAtMs, summary.repos, summary.issueBoards) {
        val model = summary.issueBoardModel()
        previous[0]?.let {
            model.copy(
                repos = if (it.repos == model.repos) it.repos else model.repos,
                events = if (it.events == model.events) it.events else model.events,
            )
        } ?: model
    }
    SideEffect {
        previous[0] = next
    }
    return next
}

internal fun IssueItemDto.motionKey(repoId: String) = "$repoId:$source:$id"

internal fun IssueItemDto.ticketKey(repoId: String) = "${motionKey(repoId)}:$status"

internal fun IssueItemDto.issueEditorText() = buildString {
    append(title.ifBlank { id })
    if (description.isNotBlank()) append("\n").append(description)
}

internal fun String.visibleNotes(description: String) = trim().takeIf { it.isNotBlank() && !description.contains(it) }

internal fun IssueSummaryDto.mergeIssuePatch(previous: IssueSummaryDto, nowMs: Long): IssueSummaryDto {
    val previousItems = previous.items.associateBy { it.source to it.id }
    return copy(items = items.map { item ->
        val old = previousItems[item.source to item.id]
        if (old == null || item.isFreshForIssuePatch(nowMs)) {
            item
        } else {
            val merged = item.copy(
                url = item.url ?: old.url,
                description = item.description.ifBlank { old.description },
                notes = item.notes.ifBlank { old.notes },
            )
            if (merged == old) old else merged
        }
    })
}

internal fun IssueRepoModel.issueCode(issue: IssueItemDto) = issueCode(issue.id)

internal fun IssueRepoModel.issueCode(id: String): String {
    if (id.issueRepoPrefixOrNull() != null) return id
    val prefix = id.issueRepoPrefixOrNull() ?: issueRepoPrefix()
    id.issueNumberOrNull(prefix)?.let { return "$prefix-${it.toString().padStart(3, '0')}" }
    val index = issues.items.indexOfFirst { it.id == id }.coerceAtLeast(0)
    return "$prefix-${index.toString().padStart(3, '0')}"
}

internal fun String.issueSourceShort() = removeSuffix(" issues").removeSuffix(" Issues")

private fun IssueRepoModel.issueRepoPrefix() = when (id) {
    "arcana" -> "ARC"
    "backend" -> "BCK"
    "server_py" -> "SPY"
    else -> name.take(3).uppercase().padEnd(3, 'X')
}

private fun String.issueRepoPrefixOrNull() = takeIf { length > 4 && this[3] == '-' && take(3).all(Char::isLetter) && drop(4).all(Char::isDigit) }
    ?.take(3)

private fun String.issueNumberOrNull(prefix: String) =
    takeIf { startsWith("$prefix-") }?.substringAfter('-')?.takeIf { it.isNotBlank() && it.all(Char::isDigit) }?.toIntOrNull()
