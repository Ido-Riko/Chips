package com.chips.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.chips.aicontext.AI_ACTIVITY_TYPES
import com.chips.aicontext.AI_CATEGORIES
import com.chips.aicontext.AiContextRemote
import com.chips.aicontext.AiPolicy
import com.chips.aicontext.AiPreview
import com.chips.aicontext.AiSettings
import com.chips.aicontext.AiTarget
import com.chips.aicontext.CategoryPolicy
import com.chips.dashboard.ActivityType
import com.chips.dashboard.DashboardCard
import com.chips.data.SyncCredentials
import com.chips.data.SyncFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val WEEK_DAYS = listOf("Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday")

private fun categoryLabel(category: String): String = when (category) {
    "activity" -> "Activity"
    "beat_saber" -> "Beat Saber"
    "sleep_hr_summary" -> "Sleep summary"
    "pantry" -> "Pantry"
    "drawing_feedback" -> "Drawing feedback"
    "voice_history" -> "Voice history"
    "meals" -> "Meals"
    else -> category
}

/**
 * Brief 3b settings: weekly targets, week start, timezone, cloud-visibility
 * toggles, and a read-only preview of exactly what would be sent to a local
 * or cloud provider. Everything is stored on the owner's server (PR #14);
 * until that is deployed this card says so instead of failing silently.
 */
@Composable
fun AiContextSettingsCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val config = remember {
        val credentials = SyncCredentials(context)
        if (credentials.connected()) runCatching { credentials.read() }.getOrNull() else null
    }
    var settings by remember { mutableStateOf<AiSettings?>(null) }
    var policy by remember { mutableStateOf<AiPolicy?>(null) }
    var preview by remember { mutableStateOf<AiPreview?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun failureText(e: Exception): String = when ((e as? SyncFailure)?.code) {
        404 -> "Your server does not have the AI context update yet. Settings will appear here once it is deployed."
        401, 403 -> "Check server enrollment in Synchronization above."
        else -> "Could not reach your server. Try again when connected."
    }

    LaunchedEffect(config) {
        if (config == null) return@LaunchedEffect
        busy = true
        try {
            val remote = AiContextRemote(config)
            settings = withContext(Dispatchers.IO) { remote.settings() }
            policy = withContext(Dispatchers.IO) { remote.policy() }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { message = failureText(e) }
        finally { busy = false }
    }

    DashboardCard("AI context", modifier = Modifier.testTag("ai-context-settings")) {
        Text(
            "Weekly numbers are computed on your server. Choose what a local model and " +
                "what a cloud provider may see. Cloud sharing is off unless you turn it on.",
            style = MaterialTheme.typography.bodyMedium
        )
        if (config == null) {
            Text("Connect synchronization above to edit these settings.")
            return@DashboardCard
        }
        message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val currentSettings = settings
        val currentPolicy = policy
        if (currentSettings == null || currentPolicy == null) {
            if (busy) Text("Loading from your server…")
            return@DashboardCard
        }

        Text("Weekly targets", style = MaterialTheme.typography.titleSmall)
        for (typeName in AI_ACTIVITY_TYPES) {
            val label = ActivityType.valueOf(typeName).label
            val target = currentSettings.targets[typeName]
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(label)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = target == null,
                        onClick = { settings = currentSettings.copy(targets = currentSettings.targets - typeName) },
                        label = { Text("No target") }
                    )
                    FilterChip(
                        selected = target?.kind == "daily",
                        onClick = {
                            settings = currentSettings.copy(
                                targets = currentSettings.targets + (typeName to AiTarget("daily", null))
                            )
                        },
                        label = { Text("Daily") }
                    )
                    FilterChip(
                        selected = target?.kind == "per_week",
                        onClick = {
                            settings = currentSettings.copy(
                                targets = currentSettings.targets +
                                    (typeName to AiTarget("per_week", target?.n ?: 3))
                            )
                        },
                        label = { Text("Per week") }
                    )
                }
                if (target?.kind == "per_week") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            enabled = (target.n ?: 1) > 1,
                            onClick = {
                                settings = currentSettings.copy(
                                    targets = currentSettings.targets +
                                        (typeName to AiTarget("per_week", (target.n ?: 1) - 1))
                                )
                            }
                        ) { Text("−") }
                        Text("${target.n} days a week")
                        TextButton(
                            enabled = (target.n ?: 7) < 7,
                            onClick = {
                                settings = currentSettings.copy(
                                    targets = currentSettings.targets +
                                        (typeName to AiTarget("per_week", (target.n ?: 7) + 1))
                                )
                            }
                        ) { Text("+") }
                    }
                }
            }
        }

        Text("Week starts on", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            WEEK_DAYS.forEachIndexed { index, day ->
                FilterChip(
                    selected = currentSettings.weekStart == index,
                    onClick = { settings = currentSettings.copy(weekStart = index) },
                    label = { Text(day.take(3)) },
                    modifier = Modifier.semantics { contentDescription = "Week starts $day" }
                )
            }
        }
        OutlinedTextField(
            value = currentSettings.timezone,
            onValueChange = { settings = currentSettings.copy(timezone = it) },
            label = { Text("Timezone") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        Button(enabled = !busy, onClick = {
            busy = true; message = null
            scope.launch {
                try {
                    settings = withContext(Dispatchers.IO) { AiContextRemote(config).putSettings(currentSettings) }
                    message = "Targets saved on your server."
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { message = failureText(e) }
                finally { busy = false }
            }
        }) { Text("Save targets") }

        Text("What may be shared", style = MaterialTheme.typography.titleSmall)
        Text(
            "Local = a model on your PC. Cloud = an outside provider. " +
                "Policy version ${currentPolicy.version}.",
            style = MaterialTheme.typography.bodyMedium
        )
        for (category in AI_CATEGORIES) {
            val entry = currentPolicy.categories[category] ?: CategoryPolicy(cloud = false, local = true)
            Column {
                Text(categoryLabel(category))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Local", Modifier.weight(1f))
                    Switch(
                        checked = entry.local,
                        onCheckedChange = { value ->
                            policy = currentPolicy.copy(
                                categories = currentPolicy.categories + (category to entry.copy(local = value))
                            )
                        },
                        modifier = Modifier.semantics {
                            contentDescription = "${categoryLabel(category)} shared with local model"
                        }
                    )
                    Text("Cloud", Modifier.padding(start = 16.dp, end = 8.dp))
                    Switch(
                        checked = entry.cloud,
                        onCheckedChange = { value ->
                            policy = currentPolicy.copy(
                                categories = currentPolicy.categories + (category to entry.copy(cloud = value))
                            )
                        },
                        modifier = Modifier.semantics {
                            contentDescription = "${categoryLabel(category)} shared with cloud provider"
                        }
                    )
                }
            }
        }
        Button(enabled = !busy, onClick = {
            busy = true; message = null
            scope.launch {
                try {
                    policy = withContext(Dispatchers.IO) { AiContextRemote(config).putPolicy(currentPolicy) }
                    message = "Sharing settings saved on your server."
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { message = failureText(e) }
                finally { busy = false }
            }
        }) { Text("Save sharing settings") }

        Text("Preview what would be sent", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (kind in listOf("local", "cloud")) {
                OutlinedButton(enabled = !busy, onClick = {
                    busy = true; message = null
                    scope.launch {
                        try {
                            preview = withContext(Dispatchers.IO) { AiContextRemote(config).preview(kind) }
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { message = failureText(e) }
                        finally { busy = false }
                    }
                }) { Text(if (kind == "local") "Local preview" else "Cloud preview") }
            }
        }
        preview?.let { result ->
            Text(
                "For a ${result.providerKind} provider · policy version ${result.policyVersion}",
                style = MaterialTheme.typography.bodyMedium
            )
            for (block in result.included) {
                Text("${categoryLabel(block.category)} · included · ${block.bytes} bytes",
                    style = MaterialTheme.typography.titleSmall)
                Text(block.text, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
            for (block in result.blocked) {
                Text("${categoryLabel(block.category)} · blocked · ${block.bytes} bytes",
                    style = MaterialTheme.typography.titleSmall)
                Text(block.text, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
            if (result.noData.isNotEmpty()) {
                Text("No data: " + result.noData.joinToString(", ") { categoryLabel(it) })
            }
        }
    }
}
