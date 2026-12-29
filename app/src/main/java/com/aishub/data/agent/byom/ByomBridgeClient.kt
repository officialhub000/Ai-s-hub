package com.aishub.data.agent.byom

import com.aishub.data.preferences.AuthPreferences
import com.aishub.data.remote.AgyBridgeService
import com.aishub.domain.model.AiModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Model ids this app invents for BYOM providers: `byom:<providerId>/<modelId>`. The Antigravity hub only knows
 * Google's models, so a chat with such a model streams through the bridge's BYOM gateway instead of a cascade
 * (see AgyChatBackend.executeByomStream), and the hub must never silently swap it for the default model
 * (see AgyModelService.resolveModelEnum).
 */
const val BYOM_MODEL_PREFIX = "byom:"

@Serializable
data class ByomModel(
    val id: String,
    val name: String? = null,
    val reasoning: Boolean = false,
    val images: Boolean = false,
    val context_length: Long? = null,
    /** Fetch-models only: where the bridge inferred the capabilities from ("endpoint"). */
    val detected: String? = null
)

@Serializable
data class ByomProvider(
    val id: String = "",
    val name: String = "",
    val base_url: String = "",
    val has_api_key: Boolean = false,
    val api_key_hint: String? = null,
    val models: List<ByomModel> = emptyList()
)

@Serializable
private data class ByomProvidersResponse(
    val success: Boolean = false,
    val error: String? = null,
    val providers: List<ByomProvider> = emptyList()
)

@Serializable
private data class ByomProviderResponse(
    val success: Boolean = false,
    val error: String? = null,
    val created: Boolean = false,
    val provider: ByomProvider? = null
)

@Serializable
data class ByomFetchResult(
    val models: List<ByomModel> = emptyList(),
    val skipped: List<String> = emptyList()
)

@Serializable
private data class ByomFetchResponse(
    val success: Boolean = false,
    val error: String? = null,
    val models: List<ByomModel> = emptyList(),
    val skipped_count: Int = 0,
    val skipped: List<String> = emptyList()
)

@Serializable
data class ByomTestResult(
    val model: String = "",
    val ok: Boolean = false,
    val error: String? = null,
    val latency_ms: Long = 0
)

@Serializable
private data class ByomTestResponse(
    val success: Boolean = false,
    val error: String? = null,
    val results: List<ByomTestResult> = emptyList()
)

@Serializable
data class ByomDoctorLine(
    val step: String = "",
    val ok: Boolean = false,
    val detail: String = ""
)

@Serializable
private data class ByomDoctorResponse(
    val success: Boolean = false,
    val error: String? = null,
    val lines: List<ByomDoctorLine> = emptyList(),
    val providers: Int = 0,
    val models: Int = 0,
    val gateway_path: String? = null
)

@Serializable
private data class ByomSimpleResponse(
    val success: Boolean = false,
    val error: String? = null
)

/**
 * Talks to the bridge's BYOM gateway endpoints (under `/api/byom/`). The API key is only ever sent when saving or
 * testing; the bridge stores it on the device (0600) and never sends it back — providers come back with a
 * masked hint only.
 */
object ByomBridgeClient {

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true; isLenient = true }
    private val jsonType = "application/json".toMediaType()

    private fun base() = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')

    private fun url(path: String) = base() + "/api/byom" + path

    /** The local OpenAI-compatible gateway the registered models are served on. */
    fun gatewayBaseUrl() = url("/gateway/v1")

    /** The agent-loop endpoint: runs the tool-calling loop in the bridge and streams step events (SSE). */
    fun agentUrl() = url("/agent")

    private suspend fun execute(req: Request): String = withContext(Dispatchers.IO) {
        AgyBridgeService.instance.client.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (r.code == 404) error("The bridge is older than the app (no BYOM support). Update the bridge.")
            if (!r.isSuccessful) {
                val msg = runCatching { JSONObject(text).optString("error") }.getOrNull()?.takeIf { it.isNotBlank() }
                error(msg ?: "The bridge answered HTTP ${r.code}")
            }
            text
        }
    }

    private fun bodyOf(fields: Map<String, Any?>): String {
        val o = JSONObject()
        for ((k, v) in fields) {
            when (v) {
                null -> Unit
                is String -> o.put(k, v)
                is Boolean -> o.put(k, v)
                is Number -> o.put(k, v)
                is List<*> -> {
                    val arr = org.json.JSONArray()
                    for (e in v) arr.put(e?.toString() ?: "")
                    o.put(k, arr)
                }
                else -> o.put(k, v.toString())
            }
        }
        return o.toString()
    }

    suspend fun providers(): Result<List<ByomProvider>> = runCatching {
        val r = json.decodeFromString<ByomProvidersResponse>(
            execute(Request.Builder().url(url("/providers")).get().build())
        )
        if (!r.success) error(r.error ?: "Could not list BYOM providers")
        r.providers
    }

    /** Registers (or updates) a provider. Returns the saved provider and whether it was newly created. */
    suspend fun saveProvider(
        name: String,
        baseUrl: String,
        apiKey: String,
        models: List<ByomModel>
    ): Result<Pair<ByomProvider, Boolean>> = runCatching {
        val body = JSONObject().apply {
            put("name", name)
            put("base_url", baseUrl)
            if (apiKey.isNotBlank()) put("api_key", apiKey)
            val arr = org.json.JSONArray()
            for (m in models) {
                arr.put(JSONObject().apply {
                    put("id", m.id)
                    m.name?.takeIf { it.isNotBlank() }?.let { put("name", it) }
                    put("reasoning", m.reasoning)
                    put("images", m.images)
                    m.context_length?.let { put("context_length", it) }
                })
            }
            put("models", arr)
        }.toString().toRequestBody(jsonType)
        val r = json.decodeFromString<ByomProviderResponse>(
            execute(Request.Builder().url(url("/providers")).post(body).build())
        )
        if (!r.success) error(r.error ?: "Could not register the provider")
        (r.provider ?: error("The bridge saved nothing")) to r.created
    }

    suspend fun deleteProvider(id: String): Result<Unit> = runCatching {
        val r = json.decodeFromString<ByomSimpleResponse>(
            execute(Request.Builder().url(url("/providers/$id")).delete().build())
        )
        if (!r.success) error(r.error ?: "Could not remove the provider")
    }

    /** Fetches a provider's chat models (non-chat ones come back as skipped). A blank key keeps a saved one. */
    suspend fun fetchModels(baseUrl: String, apiKey: String, providerId: String = ""): Result<ByomFetchResult> = runCatching {
        val body = bodyOf(
            mapOf(
                "base_url" to baseUrl,
                "api_key" to apiKey.ifBlank { null },
                "provider_id" to providerId.ifBlank { null }
            )
        ).toRequestBody(jsonType)
        val r = json.decodeFromString<ByomFetchResponse>(
            execute(Request.Builder().url(url("/fetch-models")).post(body).build())
        )
        if (!r.success) error(r.error ?: "Could not fetch the models")
        ByomFetchResult(models = r.models, skipped = r.skipped)
    }

    /** Sends one tiny chat per model and reports OK/FAILED per model (with the provider's own error words). */
    suspend fun testModels(providerId: String, baseUrl: String, apiKey: String, modelIds: List<String>): Result<List<ByomTestResult>> = runCatching {
        val body = bodyOf(
            mapOf(
                "provider_id" to providerId.ifBlank { null },
                "base_url" to baseUrl.ifBlank { null },
                "api_key" to apiKey.ifBlank { null },
                "models" to modelIds
            )
        ).toRequestBody(jsonType)
        val r = json.decodeFromString<ByomTestResponse>(
            execute(Request.Builder().url(url("/test")).post(body).build())
        )
        if (!r.success) error(r.error ?: "The model test failed")
        r.results
    }

    suspend fun doctor(): Result<List<ByomDoctorLine>> = runCatching {
        val r = json.decodeFromString<ByomDoctorResponse>(
            execute(Request.Builder().url(url("/doctor")).get().build())
        )
        if (!r.success) error(r.error ?: "The doctor check failed")
        r.lines
    }
}

/**
 * The registered BYOM providers and their models as picker entries. The Antigravity chat backend merges
 * [aiModels] into its model list on every refresh, so a model registered in Settings shows up in the picker
 * with no restart, and a removed one drops out.
 */
object ByomProviders {

    private val _registered = MutableStateFlow<List<ByomProvider>>(emptyList())
    /** Providers as the bridge has them (for the settings page and its counters). */
    val registered: StateFlow<List<ByomProvider>> = _registered.asStateFlow()

    private val _aiModels = MutableStateFlow<List<AiModel>>(emptyList())
    val aiModels: StateFlow<List<AiModel>> = _aiModels.asStateFlow()

    fun toAiModels(providers: List<ByomProvider>): List<AiModel> = providers.flatMap { p ->
        p.models.map { m ->
            AiModel(
                id = BYOM_MODEL_PREFIX + p.id + "/" + m.id,
                displayName = m.name?.takeIf { it.isNotBlank() && it != m.id } ?: m.id,
                supportsThinking = m.reasoning || m.id.contains("thinking", ignoreCase = true),
                description = p.name,
                key = BYOM_MODEL_PREFIX + p.id + "/" + m.id,
                baseName = m.name?.takeIf { it.isNotBlank() } ?: m.id,
                supportsImages = m.images
            )
        }
    }

    /** Reloads the providers from the bridge; returns the picker entries (the last good list on failure). */
    suspend fun refresh(): List<AiModel> {
        val res = ByomBridgeClient.providers()
        if (res.isSuccess) {
            val providers = res.getOrThrow()
            _registered.value = providers
            _aiModels.value = toAiModels(providers)
        }
        return _aiModels.value
    }

    fun modelCount(): Int = _registered.value.sumOf { it.models.size }
}
