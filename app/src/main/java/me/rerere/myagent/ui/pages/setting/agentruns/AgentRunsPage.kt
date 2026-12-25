package me.rerere.myagent.ui.pages.setting.agentruns

import android.text.format.DateUtils
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.plus
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.myagent.R
import me.rerere.myagent.data.agentrun.AgentRun
import me.rerere.myagent.data.agentrun.AgentRunKind
import me.rerere.myagent.data.agentrun.AgentRunRepository
import me.rerere.myagent.data.agentrun.AgentRunStatus
import me.rerere.myagent.ui.components.nav.BackButton
import me.rerere.myagent.ui.theme.CustomColors
import org.koin.compose.koinInject

/**
 * One page for every autonomous run the app opens — cron jobs, workflows, sub-agents,
 * Telegram turns and external automation — read from the cross-pillar `agent_runs` ledger.
 *
 * Why this exists: the ledger (Phase 24) already records all five paths and survives process
 * death, but until now the only surface was the per-session in-memory sub-agent list and a
 * boot-recovery notification. A failed cron job or an interrupted Telegram turn therefore had
 * no place a user could look. This page applies the rule the DeepSeek super-agent panel uses
 * — *list first what waits for a person* — to the data already stored.
 *
 * Read-only on purpose: every row states what happened and what failed. Acting on a run
 * (retry, cancel, open its conversation) belongs to the owning domain screen, where its
 * retry semantics are already implemented; a generic button here would have to guess them.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentRunsPage(
    repository: AgentRunRepository = koinInject(),
    subAgentRegistry: me.rerere.myagent.subagent.SubAgentRegistry = koinInject(),
    scheduledJobRepository: me.rerere.myagent.data.repository.ScheduledJobRepository = koinInject(),
) {
    val runs by remember(repository) { repository.observeRecent(LEDGER_WINDOW) }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val groups = remember(runs) { groupAgentRuns(runs) }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val scope = rememberCoroutineScope()

    // Stopping is deliberately per-kind: a sub-agent has a live coroutine to cancel, while a
    // scheduled job's row is one firing of a recurring task — the only meaningful action is to
    // take the task out of the future schedule. Anything else (a Telegram turn, an external
    // automation) belongs to its own screen, so no button pretends otherwise.
    val onStop: (AgentRun) -> Unit = { run ->
        scope.launch {
            when (AgentRunKind.fromWire(run.kind)) {
                AgentRunKind.SubAgent -> subAgentRegistry.requestCancel(run.domainId)
                AgentRunKind.Cron -> runCatching {
                    scheduledJobRepository.getById(run.domainId.substringBefore(':'))
                        ?.let { job -> scheduledJobRepository.update(job.copy(enabled = false)) }
                }
                else -> Unit
            }
        }
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.agent_runs_page_title)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = innerPadding + PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (runs.isEmpty()) {
                item { EmptyRow() }
            } else {
                section(R.string.agent_runs_section_attention, groups.attention, onStop)
                section(R.string.agent_runs_section_active, groups.active, onStop)
                section(R.string.agent_runs_section_done, groups.done, onStop)
            }
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.section(
    @StringRes title: Int,
    rows: List<AgentRun>,
    onStop: (AgentRun) -> Unit,
) {
    if (rows.isEmpty()) return
    item(key = "section-$title") {
        Text(
            text = stringResource(title),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 4.dp, top = 8.dp, bottom = 4.dp),
        )
    }
    items(count = rows.size, key = { "run-${rows[it].id}" }) { index ->
        AgentRunRow(rows[index], onStop)
    }
}

@Composable
private fun EmptyRow() {
    Text(
        text = stringResource(R.string.agent_runs_empty),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(vertical = 24.dp),
    )
}

@Composable
private fun AgentRunRow(run: AgentRun, onStop: (AgentRun) -> Unit) {
    val status = AgentRunStatus.fromName(run.status)
    val summary = agentRunSummary(run)
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CustomColors.cardColorsOnSurfaceContainer,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = stringResource(agentRunKindLabel(run.kind)),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = stringResource(agentRunStatusLabel(status)),
                    style = MaterialTheme.typography.labelMedium,
                    color = statusColor(status),
                )
            }
            if (!summary.isNullOrBlank()) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            run.lastError?.takeIf { it.isNotBlank() }?.let { error ->
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (status == AgentRunStatus.failed) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = timestampText(run),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (isStoppable(run)) {
                TextButton(
                    onClick = { onStop(run) },
                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp),
                ) {
                    Text(
                        text = stringResource(
                            if (AgentRunKind.fromWire(run.kind) == AgentRunKind.Cron) {
                                R.string.agent_runs_action_disable
                            } else {
                                R.string.agent_runs_action_stop
                            }
                        ),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------
// Pure helpers — kept free of Compose so they can be unit-tested and reasoned about.
// ---------------------------------------------------------------------------------------

/** How many ledger rows the page reads; the table itself is capped at 1000. */
internal const val LEDGER_WINDOW = 200

/** Most completed rows shown; the attention and in-progress sections are never truncated. */
internal const val DONE_LIMIT = 20

/**
 * How long a failed or interrupted run keeps asking for attention.
 *
 * Without a window the section would only ever grow: the ledger keeps 1000 rows and a
 * failed job is never rewritten, so a month of one-off failures would land in "Needs you"
 * and stay there — the opposite of the rule this page follows (a healthy state takes no
 * space). Past the window the row is not dropped; it moves to history, where the reason is
 * still readable but nothing claims a person must act.
 */
internal const val ATTENTION_WINDOW_MS = 7L * 24 * 60 * 60 * 1000

/** The moment a row last meant something to a person: its end, else its start, else its last write. */
internal fun AgentRun.lastTouchedAtMs(): Long = finishedAtMs ?: startedAtMs ?: updatedAtMs

/**
 * Rows waiting for a person, rows still moving, and recent terminal history — in that
 * order, because that is the order a user needs them. Status names come from the ledger and
 * are parsed through [AgentRunStatus.fromName] so an unknown name degrades to `running`
 * rather than disappearing.
 *
 * [attentionSinceMs] is a parameter rather than a clock read so the window is testable and
 * so a caller that already knows "now" does not pay for another [System.currentTimeMillis].
 */
internal data class AgentRunGroups(
    val attention: List<AgentRun>,
    val active: List<AgentRun>,
    val done: List<AgentRun>,
)

internal fun groupAgentRuns(
    runs: List<AgentRun>,
    doneLimit: Int = DONE_LIMIT,
    attentionSinceMs: Long = System.currentTimeMillis() - ATTENTION_WINDOW_MS,
): AgentRunGroups {
    val attention = ArrayList<AgentRun>()
    val active = ArrayList<AgentRun>()
    val done = ArrayList<AgentRun>()
    runs.forEach { run ->
        when (AgentRunStatus.fromName(run.status)) {
            // A parked question is not "stale news": the run did not finish, it is waiting for
            // an answer, and the answer may come late. It stays in attention until the reply
            // closes it (ChatService.resolveAwaitingAnswer), regardless of age.
            AgentRunStatus.awaiting_answer -> attention += run

            AgentRunStatus.awaiting_approval,
            AgentRunStatus.failed,
            AgentRunStatus.process_lost,
            -> if (run.lastTouchedAtMs() >= attentionSinceMs) {
                attention += run
            } else {
                // Stale attention is still worth reading, just not worth interrupting for.
                done += run
            }

            AgentRunStatus.queued,
            AgentRunStatus.running,
            -> active += run

            AgentRunStatus.succeeded,
            AgentRunStatus.cancelled,
            -> done += run
        }
    }
    return AgentRunGroups(
        attention = attention,
        active = active,
        done = done.take(doneLimit),
    )
}

/** Whether this row has an action the page can actually perform (see `onStop`). */
internal fun isStoppable(run: AgentRun): Boolean {
    val status = AgentRunStatus.fromName(run.status)
    if (status != AgentRunStatus.running && status != AgentRunStatus.queued) return false
    return when (AgentRunKind.fromWire(run.kind)) {
        AgentRunKind.SubAgent, AgentRunKind.Cron -> true
        else -> false
    }
}

private val metadataJson = Json { ignoreUnknownKeys = true }

/**
 * One line a person can recognize the run by. The ledger stores no content by design, so
 * this picks the most identifying metadata key each path writes (job name, sub-agent label,
 * external request id, Telegram chat id) and falls back to the domain id.
 */
internal fun agentRunSummary(run: AgentRun): String? {
    val obj = runCatching {
        run.metadataJson?.let { metadataJson.parseToJsonElement(it).jsonObject }
    }.getOrNull()
    val keys = listOf("job_name", "label", "request_id", "model_id", "chat_id")
    val fromMetadata = keys.firstNotNullOfOrNull { key ->
        runCatching { obj?.get(key)?.jsonPrimitive?.content }.getOrNull()?.takeIf { it.isNotBlank() }
    }
    return fromMetadata ?: run.domainId.takeIf { it.isNotBlank() }
}

@StringRes
private fun agentRunKindLabel(wire: String): Int = when (AgentRunKind.fromWire(wire)) {
    AgentRunKind.Cron -> R.string.agent_runs_kind_cron
    AgentRunKind.Workflow -> R.string.agent_runs_kind_workflow
    AgentRunKind.SubAgent -> R.string.agent_runs_kind_subagent
    AgentRunKind.Telegram -> R.string.agent_runs_kind_telegram
    AgentRunKind.ExternalAutomation -> R.string.agent_runs_kind_external_automation
    AgentRunKind.AgentDefWrite,
    AgentRunKind.PriceTable,
    AgentRunKind.ModelWrite,
    -> R.string.agent_runs_kind_other

    null -> R.string.agent_runs_kind_other
}

@StringRes
private fun agentRunStatusLabel(status: AgentRunStatus): Int = when (status) {
    AgentRunStatus.queued -> R.string.agent_runs_status_queued
    AgentRunStatus.awaiting_approval -> R.string.agent_runs_status_awaiting_approval
    AgentRunStatus.awaiting_answer -> R.string.agent_runs_status_awaiting_answer
    AgentRunStatus.running -> R.string.agent_runs_status_running
    AgentRunStatus.succeeded -> R.string.agent_runs_status_succeeded
    AgentRunStatus.failed -> R.string.agent_runs_status_failed
    AgentRunStatus.cancelled -> R.string.agent_runs_status_cancelled
    AgentRunStatus.process_lost -> R.string.agent_runs_status_process_lost
}

@Composable
private fun statusColor(status: AgentRunStatus): Color = when (status) {
    AgentRunStatus.failed, AgentRunStatus.process_lost -> MaterialTheme.colorScheme.error
    AgentRunStatus.awaiting_approval, AgentRunStatus.awaiting_answer -> MaterialTheme.colorScheme.tertiary
    AgentRunStatus.running, AgentRunStatus.queued -> MaterialTheme.colorScheme.primary
    AgentRunStatus.succeeded -> MaterialTheme.colorScheme.onSurfaceVariant
    AgentRunStatus.cancelled -> MaterialTheme.colorScheme.onSurfaceVariant
}

private fun timestampText(run: AgentRun): String {
    return DateUtils.getRelativeTimeSpanString(
        run.lastTouchedAtMs(),
        System.currentTimeMillis(),
        DateUtils.MINUTE_IN_MILLIS,
    ).toString()
}
