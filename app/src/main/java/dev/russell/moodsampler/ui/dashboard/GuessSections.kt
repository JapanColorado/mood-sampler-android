package dev.russell.moodsampler.ui.dashboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.russell.moodsampler.data.MoodScale
import dev.russell.moodsampler.data.PainScale
import dev.russell.moodsampler.data.settings.InsightsReveal
import dev.russell.moodsampler.ui.capture.TapScale
import dev.russell.moodsampler.ui.components.Aside
import dev.russell.moodsampler.ui.components.BigStat
import dev.russell.moodsampler.ui.components.JournalCard
import dev.russell.moodsampler.ui.components.OptionChip
import dev.russell.moodsampler.ui.dashboard.charts.MoodChartColors

/** Progress only: nothing here says how the answers are turning out. */
@Composable
internal fun LockedInsights(state: GateState.Locked) {
    JournalCard(spacing = 16.dp) {
        Text("Still gathering", style = MaterialTheme.typography.titleLarge)
        Row(Modifier.fillMaxWidth()) {
            BigStat("${state.answers.coerceAtMost(InsightsGate.MIN_ANSWERS)}", "of ${InsightsGate.MIN_ANSWERS} answers", Modifier.weight(1f))
            BigStat("${state.days.coerceAtMost(InsightsGate.MIN_DAYS)}", "of ${InsightsGate.MIN_DAYS} days", Modifier.weight(1f))
        }
        Aside(
            "Early patterns are mostly noise, and seeing them could color your answers. Once there's " +
                "enough to go on, you'll get to guess what they say before this page opens.",
        )
    }
}

@Composable
internal fun GuessForm(state: GateState.Guessing, onReveal: (Guesses) -> Unit) {
    // Saved one by one: each fits in a Bundle, so a half-filled form survives a rotation or tab switch.
    var valence by rememberSaveable { mutableStateOf<Int?>(null) }
    var energy by rememberSaveable { mutableStateOf<Int?>(null) }
    var pain by rememberSaveable { mutableStateOf<Int?>(null) }
    var dayPart by rememberSaveable { mutableStateOf<DayPart?>(null) }
    var activityId by rememberSaveable { mutableStateOf<Long?>(null) }
    var emotionId by rememberSaveable { mutableStateOf<Long?>(null) }
    var confirmSkip by rememberSaveable { mutableStateOf(false) }
    val guesses = Guesses(valence, energy, pain, dayPart, activityId, emotionId)

    Aside(
        "Your ${state.samples.size} answers are ready. Before you look: what do you think they say? " +
            "Leave blank anything you'd rather not guess; tap a pick again to clear it.",
    )
    JournalCard(spacing = 20.dp) {
        TapScale(
            title = "Average mood",
            range = MoodScale.MIN..MoodScale.MAX,
            value = valence,
            colors = (MoodScale.MIN..MoodScale.MAX).map { MoodChartColors.valenceAt(it.toDouble()) },
            lowAnchor = "Awful",
            highAnchor = "Great",
            onPick = { valence = it.takeIf { pick -> pick != valence } },
        )
        TapScale(
            title = "Average energy",
            range = MoodScale.MIN..MoodScale.MAX,
            value = energy,
            colors = (MoodScale.MIN..MoodScale.MAX).map { MoodChartColors.arousalAt(it.toDouble()) },
            lowAnchor = "Drained",
            highAnchor = "Wired",
            onPick = { energy = it.takeIf { pick -> pick != energy } },
        )
        if (state.hasPain) {
            TapScale(
                title = "Average pain",
                range = PainScale.MIN..PainScale.MAX,
                value = pain,
                colors = (PainScale.MIN..PainScale.MAX).map { MoodChartColors.painAt(it.toDouble()) },
                lowAnchor = "None",
                highAnchor = "Worst imaginable",
                onPick = { pain = it.takeIf { pick -> pick != pain } },
            )
        }
    }
    GuessChoice("When is your mood best?", state.dayParts, dayPart, { it.label }) { dayPart = it }
    GuessChoice(
        "Which activity goes with your best mood?",
        state.activities.map { it.id },
        activityId,
        { state.labels[it].orEmpty() },
    ) { activityId = it }
    GuessChoice(
        "Which feeling do you name most?",
        state.emotions.map { it.id },
        emotionId,
        { state.labels[it].orEmpty() },
    ) { emotionId = it }

    Button(onClick = { onReveal(guesses) }, enabled = guesses.any, modifier = Modifier.fillMaxWidth()) {
        Text("Lock in guesses and reveal")
    }
    TextButton(onClick = { confirmSkip = true }, modifier = Modifier.fillMaxWidth()) {
        Text("Skip guessing and show Insights")
    }

    // Guessing only works before the charts have been seen, so a stray tap must not use it up.
    if (confirmSkip) {
        AlertDialog(
            onDismissRequest = { confirmSkip = false },
            title = { Text("Skip guessing?") },
            text = { Text("Once Insights is open, you can't come back and guess.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmSkip = false
                    onReveal(Guesses())
                }) { Text("Show Insights") }
            },
            dismissButton = { TextButton(onClick = { confirmSkip = false }) { Text("Keep guessing") } },
        )
    }
}

/** One pick from [options]; tapping the pick again clears it. Hidden when there's nothing to choose between. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> GuessChoice(title: String, options: List<T>, selected: T?, label: (T) -> String, onSelect: (T?) -> Unit) {
    if (options.size < 2) return
    JournalCard {
        Text(title, style = MaterialTheme.typography.titleLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { option ->
                OptionChip(
                    selected = option == selected,
                    onClick = { onSelect(option.takeIf { it != selected }) },
                    label = { Text(label(option)) },
                )
            }
        }
    }
}

@Composable
internal fun GuessResults(reveal: InsightsReveal) {
    JournalCard(spacing = 14.dp) {
        Column {
            Text("Your guesses", style = MaterialTheme.typography.titleLarge)
            Text(
                "Against your first ${reveal.answers} answers",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        reveal.guesses.forEach { result ->
            Column {
                Text(
                    result.question,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("You: ${result.guess}", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    Text("Actual: ${result.actual}", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}
