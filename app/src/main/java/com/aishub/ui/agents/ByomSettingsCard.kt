package com.aishub.ui.agents

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aishub.data.agent.byom.ByomBridgeClient
import com.aishub.data.agent.byom.ByomModel
import com.aishub.data.agent.byom.ByomProviders
import com.aishub.data.agent.opencode.FreeNoKeyProviders
import com.aishub.data.agent.opencode.OpenCodeBridgeClient
import com.aishub.data.agent.opencode.OpenCodeCustomModel
import com.aishub.data.agent.opencode.OpenCodeCustomProvider
import com.aishub.data.homescreen.HomeShortcuts
import com.aishub.i18n.L
import kotlinx.coroutines.launch

/**
 * Settings → Antigravity → Free Ai models: register an OpenAI-compatible provider ("bring your own model") —
 * the in-app equivalent of setting up a local BYOM proxy for Antigravity on a PC. Fetch the provider's chat
 * models, tick the ones to keep, Save & register (idempotent: saving again updates the same provider), then
 * Test models / Doctor check report OK or FAILED per model and step. The API key is write-only here: it is
 * stored by the bridge on this device and never shown again (only a masked hint). Registered models join
 * the Antigravity chats' model picker; the same provider is mirrored into OpenCode's custom providers.
 */
@Composable
fun ByomSettingsCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val registered by ByomProviders.registered.collectAsState()
    val subtle = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)

    var name by remember { mutableStateOf("Free Ai") }
    var baseUrl by remember { mutableStateOf("https://www.freeai.com/api/v1") }
    var apiKey by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var fetched by remember { mutableStateOf<List<ByomModel>>(emptyList()) }
    var checked by remember { mutableStateOf<Set<String>>(emptySet()) }
    var skippedCount by remember { mutableStateOf(0) }
    var report by remember { mutableStateOf<List<String>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmRemove by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { ByomProviders.refresh() }

    val existing = registered.firstOrNull {
        it.name.equals(name.trim(), ignoreCase = true) ||
            it.base_url.equals(baseUrl.trim().trimEnd('/'), ignoreCase = true)
    }
    // a provider that is already registered: show its models pre-ticked
    LaunchedEffect(existing?.id) {
        if (fetched.isEmpty() && existing != null) {
            fetched = existing.models
            checked = existing.models.map { it.id }.toSet()
        }
    }

    fun picked(): List<ByomModel> = fetched.filter { it.id in checked }
        .ifEmpty { existing?.models.orEmpty() }

    fun doFetch() {
        scope.launch {
            busy = true; error = null
            ByomBridgeClient.fetchModels(baseUrl.trim(), apiKey.trim(), existing?.id ?: "").fold(
                onSuccess = { r ->
                    fetched = r.models
                    checked = r.models.map { it.id }.toSet()
                    skippedCount = r.skipped.size
                    report = listOf(L.agents.byom.modelsFoundSkipped(r.models.size, r.skipped.size))
                },
                onFailure = { error = it.message }
            )
            busy = false
        }
    }

    fun doSave() {
        scope.launch {
            busy = true; error = null
            val saved = ByomBridgeClient.saveProvider(name.trim(), baseUrl.trim(), apiKey.trim(), picked())
            saved.fold(
                onSuccess = { (provider, created) ->
                    // mirror the same provider into OpenCode, so its chats reach it too
                    val oc = OpenCodeBridgeClient()
                    val ocExisting = oc.customProviders().getOrNull()?.firstOrNull { it.id == provider.id }
                    val ocProvider = (ocExisting ?: OpenCodeCustomProvider()).copy(
                        name = provider.name, kind = "openai", base_url = provider.base_url,
                        // blank keeps the key saved in OpenCode, a typed one replaces it
                        api_key = apiKey.trim(),
                        models = provider.models.map { m ->
                            OpenCodeCustomModel(
                                id = m.id, name = m.name,
                                reasoning = m.reasoning, images = m.images,
                                context_length = m.context_length
                            )
                        }
                    )
                    oc.saveCustomProvider(ocProvider)
                        .onFailure { error = it.message }
                    ByomProviders.refresh()
                    apiKey = ""
                    fetched = provider.models
                    checked = provider.models.map { it.id }.toSet()
                    report = listOf(
                        L.agents.byom.savedRegistered(provider.name, provider.models.size),
                        L.agents.byom.gatewayNote(ByomBridgeClient.gatewayBaseUrl())
                    )
                    // the desktop-shortcut equivalent: ask the launcher for a "Free Ai" home-screen icon
                    if (created) HomeShortcuts.pinByom(context, provider.name)
                },
                onFailure = { error = it.message }
            )
            busy = false
        }
    }

    fun doTest() {
        val ids = picked().map { it.id }
        if (ids.isEmpty()) {
            error = L.agents.byom.fetchFirst
            return
        }
        scope.launch {
            busy = true; error = null
            ByomBridgeClient.testModels(existing?.id ?: "", baseUrl.trim(), apiKey.trim(), ids).fold(
                onSuccess = { results ->
                    val okCount = results.count { it.ok }
                    report = listOf(L.agents.byom.testSummary(okCount, results.size)) + results.map { r ->
                        if (r.ok) "${L.agents.byom.stepOk} — ${r.model} (${r.latency_ms} ms)"
                        else "${L.agents.byom.stepFailed} — ${r.model}: ${r.error ?: ""}"
                    }
                },
                onFailure = { error = it.message }
            )
            busy = false
        }
    }

    fun doDoctor() {
        scope.launch {
            busy = true; error = null
            ByomBridgeClient.doctor().fold(
                onSuccess = { lines ->
                    report = lines.map { line ->
                        "${if (line.ok) L.agents.byom.stepOk else L.agents.byom.stepFailed} — ${line.step}: ${line.detail}"
                    } + L.agents.byom.gatewayNote(ByomBridgeClient.gatewayBaseUrl())
                },
                onFailure = { error = it.message }
            )
            busy = false
        }
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    L.agents.byom.title, fontWeight = FontWeight.Bold, fontSize = 14.sp,
                    modifier = Modifier.weight(1f).semantics { heading() }
                )
                if (busy) CircularProgressIndicator(Modifier.padding(2.dp), strokeWidth = 2.dp)
            }
            Text(L.agents.byom.subtitle, fontSize = 12.sp, color = subtle)

            // one tap fills name + URL of a known free provider; only the key stays to paste (none needed for Kilo / APIsFreeLLM)
            Text(L.agents.byom.quickProviders, fontSize = 12.sp, color = subtle)
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                val quickProviders = listOf(
                    "Free Ai" to "https://www.freeai.com/api/v1",
                    "Kilo Free" to FreeNoKeyProviders.KILO.baseUrl,
                    "APIsFreeLLM" to FreeNoKeyProviders.APISFREELLM.baseUrl,
                    "OpenRouter" to "https://openrouter.ai/api/v1",
                    "Groq" to "https://api.groq.com/openai/v1",
                    "Gemini" to "https://generativelanguage.googleapis.com/v1beta/openai",
                    "ZenMux" to "https://zenmux.ai/api/v1"
                )
                quickProviders.forEach { (n, u) ->
                    TextButton(onClick = {
                        name = n; baseUrl = u
                        fetched = emptyList(); checked = emptySet()
                        report = emptyList(); error = null
                    }) { Text(n) }
                }
            }

            OutlinedTextField(
                value = name, onValueChange = { name = it },
                label = { Text(L.agents.byom.providerName) },
                singleLine = true, modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = baseUrl, onValueChange = { baseUrl = it },
                label = { Text(L.agents.byom.baseUrl) },
                singleLine = true, modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = apiKey, onValueChange = { apiKey = it },
                label = { Text(L.agents.byom.apiKey) },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true, modifier = Modifier.fillMaxWidth()
            )
            Text(
                when {
                    existing?.has_api_key == true ->
                        L.agents.byom.apiKeySavedKeep(existing.api_key_hint ?: "•••")
                    else -> L.agents.byom.apiKeyStoredNote
                },
                fontSize = 11.5.sp, color = subtle
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = ::doFetch, enabled = !busy) { Text(L.agents.byom.fetchModels) }
                Button(onClick = ::doSave, enabled = !busy) { Text(L.agents.byom.saveRegister) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = ::doTest, enabled = !busy) { Text(L.agents.byom.testModels) }
                OutlinedButton(onClick = ::doDoctor, enabled = !busy) { Text(L.agents.byom.doctor) }
            }

            if (fetched.isNotEmpty()) {
                Text(
                    L.agents.byom.modelsFoundSkipped(fetched.size, skippedCount),
                    fontSize = 12.sp, color = subtle
                )
                Column(
                    Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState())
                ) {
                    for (m in fetched) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = m.id in checked,
                                onCheckedChange = { on ->
                                    checked = if (on) checked + m.id else checked - m.id
                                }
                            )
                            Text(
                                (m.name?.takeIf { it.isNotBlank() } ?: m.id) +
                                    if (m.reasoning) " · ${L.agents.byom.reasoningTag}" else "",
                                fontSize = 13.sp
                            )
                        }
                    }
                }
            } else {
                Text(L.agents.byom.noProviderYet, fontSize = 12.sp, color = subtle)
            }

            if (existing != null) {
                Text(
                    L.agents.byom.gatewayNote(ByomBridgeClient.gatewayBaseUrl()),
                    fontSize = 11.5.sp, color = subtle
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { HomeShortcuts.pinByom(context, name.trim().ifBlank { "Free Ai" }) }
                    ) { Text(L.agents.byom.addShortcut) }
                    OutlinedButton(onClick = { confirmRemove = true }, enabled = !busy) {
                        Text(L.agents.byom.removeProvider)
                    }
                }
            }

            error?.let { Text(it, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.error) }
            if (report.isNotEmpty()) {
                Text(
                    report.joinToString("\n"),
                    fontSize = 12.sp, fontFamily = FontFamily.Monospace
                )
            }
        }
    }

    if (confirmRemove && existing != null) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text(L.agents.byom.removeTitle(existing.name)) },
            text = { Text(L.agents.byom.removeText) },
            confirmButton = {
                TextButton(onClick = {
                    confirmRemove = false
                    val target = existing
                    scope.launch {
                        busy = true; error = null
                        val oc = OpenCodeBridgeClient()
                        oc.deleteCustomProvider(target.id)
                        ByomBridgeClient.deleteProvider(target.id).fold(
                            onSuccess = {
                                ByomProviders.refresh()
                                fetched = emptyList()
                                checked = emptySet()
                                report = listOf(L.agents.byom.removedProvider(target.name))
                            },
                            onFailure = { error = it.message }
                        )
                        busy = false
                    }
                }) { Text(L.agents.byom.removeProvider) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemove = false }) { Text(L.common.cancel) }
            }
        )
    }
}
