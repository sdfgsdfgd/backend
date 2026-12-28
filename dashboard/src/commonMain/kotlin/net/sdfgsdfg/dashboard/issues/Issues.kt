package net.sdfgsdfg.dashboard

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import net.sdfgsdfg.data.model.IssueItemDto
import net.sdfgsdfg.data.model.OpsSessionSummaryDto
import net.sdfgsdfg.data.model.OpsSessionStateDto
import net.sdfgsdfg.data.model.OpsAgentDto
import net.sdfgsdfg.data.model.TODO_MODEL
import kotlin.random.Random
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.sdfgsdfg.data.model.IssueMutationRequestDto
import net.sdfgsdfg.data.model.OPS_SUMMARY_PATH
import net.sdfgsdfg.data.model.OpsIssuePatchDto

@Composable
internal fun Issues(
    loadState: OpsLoadState,
    pageWidth: Dp,
    pageHeight: Dp,
    canWriteIssues: Boolean,
    openX: (XDestination) -> Unit,
    onIssuePatch: (OpsIssuePatchDto) -> Unit,
    onEditorActiveChanged: (Boolean) -> Unit = {},
) {
    var editor by remember { mutableStateOf<IssueEditorState?>(null) }
    var archiveRepo by remember { mutableStateOf<IssueRepoModel?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var ticket by remember { mutableStateOf<Pair<IssueRepoModel, IssueItemDto>?>(null) }
    var automation by remember { mutableStateOf<IssueRepoModel?>(null) }
    val drag = remember { IssueBoardDrag() }

    fun mutate(request: IssueMutationRequestDto, accepted: (OpsIssuePatchDto) -> Unit = {}) {
        if (saving) return
        if (!canWriteIssues) {
            drag.clearOptimisticMoves()
            error = "Read-only viewer"
            return
        }
        saving = true
        error = null
        mutateIssue(
            request = request,
            onLoaded = { patch ->
                saving = false
                onIssuePatch(patch)
                accepted(patch)
                drag.clearOptimisticMoves()
                archiveRepo = archiveRepo?.let { open ->
                    val updated = patch.repos.firstOrNull { it.id == open.id }?.issues
                        ?: patch.issueBoards.firstOrNull { it.id == open.id }?.issues
                    updated?.let { open.copy(issues = it.mergeIssuePatch(open.issues, patch.generatedAtMs)) } ?: open
                }
                error = null
            },
            onFailed = {
                saving = false
                drag.clearOptimisticMoves()
                error = it
            },
        )
    }
    LaunchedEffect(editor != null) {
        onEditorActiveChanged(editor != null)
    }
    LaunchedEffect(canWriteIssues) {
        if (!canWriteIssues) {
            editor = null
            drag.clearOptimisticMoves()
        }
    }

    when (loadState) {
        OpsLoadState.Loading -> WorkSurface(
            title = "Issues",
            detail = "Waiting for local .arcana/issues.json summaries before shaping lanes.",
            items = issueLanes.map { it.label },
        )
        is OpsLoadState.Failed -> WorkSurface(
            title = "Issues Unavailable",
            detail = loadState.message,
            items = listOf(OPS_SUMMARY_PATH, "issue summary DTO", "repo lanes"),
        )
        is OpsLoadState.Ready -> Box(modifier = Modifier.fillMaxWidth()) {
            val board = rememberIssueBoardModel(loadState.summary)
            val issueAgeNowMs = (board.generatedAtMs / 60_000L) * 60_000L
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                if (canWriteIssues) Row(
                    Modifier.fillMaxWidth().background(Color(0xD9141C29), RoundedCornerShape(14.dp)).padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    MiniActionPill("General", cyan) { openX(XDestination()) }
                    Text("Fleet · repositories · recent conversations", Modifier.weight(1f), color = muted, fontSize = 12.sp)
                    MiniActionPill("+ Add repo", amber) { openX(XDestination(trackedIds = board.repos.mapNotNull { it.repositoryId }.toSet())) }
                }
                error?.let { Text(it, color = rose, fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                IssuePanels(
                    repos = board.repos,
                    generatedAtMs = issueAgeNowMs,
                    pageWidth = pageWidth,
                    pageHeight = pageHeight,
                    drag = drag,
                    canWriteIssues = canWriteIssues,
                    onCreate = { repo, status -> editor = IssueEditorState(repo.id, status) },
                    onEdit = { repo, issue -> editor = IssueEditorState(repo.id, issue.status, issue.id, issue.issueEditorText(), issue.updatedAtMs) },
                    onArchiveIssue = { repo, issue -> mutate(IssueMutationRequestDto("archive", repo.id, id = issue.id, status = "archive", expectedMs = issue.updatedAtMs)) },
                    onArchive = { archiveRepo = it },
                    onAutomation = { automation = it },
                    onRun = { repo, issue -> ticket = repo to issue },
                    onMoveIssue = { repo, issue, status -> mutate(IssueMutationRequestDto("move", repo.id, id = issue.id, status = status, expectedMs = issue.updatedAtMs)) },
                )
                IssueEventStrip(board, animatedFreshness = false, motionSafeSurface = true)
            }
        }
    }
    fun showRun(repo: IssueRepoModel, issue: IssueItemDto) {
        val runId = issue.runId ?: return
        ticket = null
        openX(XDestination(ticketRun = OpsSessionSummaryDto(
            sessionId = runId, runtimeId = runId, agent = OpsAgentDto.ARCANA,
            title = issue.title, updatedAtMs = issue.updatedAtMs ?: 0L, repositoryId = repo.repositoryId,
            workspaceName = repo.name, state = OpsSessionStateDto.RUNNING,
        )))
    }
    automation?.let { repo ->
        AlertDialog(onDismissRequest = { automation = null },
            title = { Text(if (repo.automatic) "Pause automatic TODOs?" else "Run new TODOs in ${repo.name}?") },
            text = {
                Text(if (repo.automatic) "Active runs can finish." else
                    "DeepSeek Flash · Max. Up to four requests and six minutes per ticket. Results go to Review or Blocked. Existing TODOs stay queued.")
            },
            confirmButton = {
                TextButton(enabled = !saving, onClick = {
                    mutate(IssueMutationRequestDto("automation", repo.id, status = if (repo.automatic) "off" else "on")) { automation = null }
                }) { Text(if (repo.automatic) "Pause" else "Enable") }
            },
            dismissButton = { TextButton(onClick = { automation = null }) { Text("Cancel") } })
    }
    ticket?.let { (repo, issue) ->
        var model by remember(issue.id) { mutableStateOf(TODO_MODEL) }
        val result = issue.runResult
        AlertDialog(onDismissRequest = { if (!saving) ticket = null },
            title = { Text("${repo.name} · ${issue.id}") },
            text = {
                Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(issue.title, fontWeight = FontWeight.Bold)
                    if (issue.runId == null) {
                        Text("Committed snapshot · four requests · six minutes. Proposals return for review.")
                        listOf(TODO_MODEL to "DeepSeek Flash · Max", "latest-instant" to "ChatGPT · Instant").forEach { (wire, name) ->
                            TextButton(onClick = { model = wire }) { Text(if (model == wire) "✓  $name" else name) }
                        }
                    } else Text("${issue.runModel} · ${issue.runId?.take(8)}")
                    if (result != null) SelectionContainer { Text(result) }
                    error?.let { Text(it, color = rose) }
                }
            },
            confirmButton = {
                if (result == null) TextButton(enabled = !saving, onClick = {
                    if (issue.runId != null) showRun(repo, issue) else {
                        mutate(IssueMutationRequestDto("run", repo.id, issue.id, model = model, expectedMs = issue.updatedAtMs)) { patch ->
                            val summary = patch.repos.firstOrNull { it.id == repo.id }?.issues
                                ?: patch.issueBoards.firstOrNull { it.id == repo.id }?.issues
                            val started = summary?.items?.firstOrNull { it.id == issue.id }
                            if (started?.runId != null) showRun(repo, started) else ticket = null
                        }
                    }
                }) { Text(if (issue.runId != null) "Open in X" else "Run with Arcana") }
            },
            dismissButton = { TextButton(onClick = { ticket = null }) { Text("Close") } })
    }
    editor?.let { state ->
        val creationId = remember(state) { "issue-${Random.nextLong()}" }
        IssueEditorDialog(
            state = state,
            saving = saving,
            error = error,
            onDismiss = { if (!saving) editor = null },
            onSave = { text ->
                val body = text.trim()
                val request = body.takeIf { it.isNotBlank() }
                    ?.let { IssueMutationRequestDto(if (state.id == null) "create" else "update", state.repoId, state.id, state.status, it,
                        expectedMs = state.expectedMs, requestId = creationId) }
                if (request != null) mutate(request) { editor = null }
            },
        )
    }
    archiveRepo?.let { repo ->
        ArchiveDialog(
            repo = repo,
            onDismiss = { archiveRepo = null },
            onRestore = if (canWriteIssues) { issue ->
                mutate(IssueMutationRequestDto("restore", repo.id, issue.id, status = "todo", expectedMs = issue.updatedAtMs))
            } else null,
        )
    }
}
