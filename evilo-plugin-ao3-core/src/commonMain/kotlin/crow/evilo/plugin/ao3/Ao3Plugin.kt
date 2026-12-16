package crow.evilo.plugin.ao3

import crow.evilo.model.MediaId
import crow.evilo.model.MediaKind
import crow.evilo.plugin.api.EviloHostService
import crow.evilo.plugin.api.EviloPluginService
import crow.evilo.plugin.api.HostDescriptor
import crow.evilo.plugin.api.PluginDescriptor
import crow.evilo.plugin.api.PluginFilterScope
import crow.evilo.plugin.api.PluginFilterValue
import crow.evilo.plugin.api.PluginJson
import crow.evilo.plugin.api.PluginOperation
import crow.evilo.plugin.api.PluginOperationKind
import crow.evilo.plugin.api.PluginResult
import crow.evilo.plugin.api.PluginStep
import crow.evilo.plugin.api.SourceResponse
import crow.evilo.plugin.api.resolvePluginFilters
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val Ao3Json = Json { ignoreUnknownKeys = true }
private const val GOOD_ORIGIN_KEY = "ao3.good_origin.v1"

@Serializable
internal data class Ao3Continuation(
    val operation: PluginOperationKind,
    val query: String,
    val page: Int,
    val workId: String?,
    val chapterId: String?,
    val origin: String,
    val attemptedOrigins: List<String>,
    val filters: Map<String, PluginFilterValue> = emptyMap(),
    val exchanges: Int = 0,
)

class Ao3Plugin(
    private val descriptor: PluginDescriptor,
    private val config: Ao3Config = Ao3Config(),
    private val host: () -> EviloHostService? = { null },
) : EviloPluginService {
    private val parser = Ao3HtmlParser(descriptor.id)
    private val description = PluginJson.encodeToString(descriptor)
    private val capabilities: Set<String> by lazy { readCapabilities() }
    private var cachedGoodOrigin: String? = null
    private var loadedGoodOrigin = false

    init {
        require(
            descriptor.id.isNotBlank() &&
                descriptor.version.isNotBlank() &&
                descriptor.kinds == setOf(MediaKind.NOVEL),
        ) {
            "AO3 plugin requires a novel release descriptor."
        }
    }

    override fun describe(): String = description

    override fun start(operationJson: String): String {
        val operation = parseAndValidateOperation(operationJson)
        val origin = initialOrigin(operation)
        val continuation = Ao3Continuation(
            operation = operation.operation,
            query = operation.query,
            page = operation.page,
            workId = operation.item?.id?.value ?: operation.chapter?.itemId?.value,
            chapterId = operation.chapter?.id,
            origin = origin,
            attemptedOrigins = listOf(origin),
            filters = operation.filters.toMap(),
        )
        return requestStep(continuation)
    }

    override fun resume(operationJson: String, context: String, responseJson: String): String {
        val operation = parseAndValidateOperation(operationJson)
        require(context.length <= 128 * 1024) { "AO3 continuation exceeds 128 KiB." }
        val continuation = Ao3Json.decodeFromString<Ao3Continuation>(context)
        validateContinuation(operation, continuation)
        val response = PluginJson.decodeFromString<SourceResponse>(responseJson)

        if (isRetryableResponse(response)) {
            val nextOrigin = Ao3Config.BASE_URLS.firstOrNull { it !in continuation.attemptedOrigins }
            if (nextOrigin != null) {
                return requestStep(
                    continuation.copy(
                        origin = nextOrigin,
                        attemptedOrigins = continuation.attemptedOrigins + nextOrigin,
                    ),
                )
            }
            error(buildErrorMessage(response))
        }

        if (response.statusCode !in 200..299) {
            error(buildErrorMessage(response))
        }

        saveGoodOrigin(continuation.origin)

        val result = when (operation.operation) {
            PluginOperationKind.SEARCH -> {
                val page = parser.parseWorkList(response.body, continuation.origin)
                PluginResult(items = page.items, hasNextPage = page.hasNextPage)
            }
            PluginOperationKind.DETAILS -> {
                val details = parser.parseWorkDetails(requireNotNull(operation.item), response.body, continuation.origin)
                PluginResult(details = details)
            }
            PluginOperationKind.CHAPTERS -> {
                val chapters = parser.parseChapters(requireNotNull(operation.item).id, response.body, continuation.origin)
                PluginResult(chapters = chapters)
            }
            PluginOperationKind.CONTENT -> {
                val content = parser.parseChapterContent(requireNotNull(operation.chapter), response.body)
                PluginResult(content = content)
            }
            else -> error("Unsupported AO3 operation: ${operation.operation}")
        }
        return PluginJson.encodeToString(PluginStep(result = result))
    }

    private fun isRetryableResponse(response: SourceResponse): Boolean {
        if (response.statusCode == AO3_TRANSPORT_FAILURE_STATUS) return true
        if (response.statusCode in setOf(403, 408, 429, 500, 502, 503, 504)) return true
        if (response.statusCode in 200..299 && response.body.contains("Shields are up!", ignoreCase = true)) return true
        return false
    }

    private fun buildErrorMessage(response: SourceResponse): String = when (response.statusCode) {
        AO3_TRANSPORT_FAILURE_STATUS -> "AO3 mirrors could not be reached. Please check your network connection."
        429 -> "AO3 rate limit reached (HTTP 429). Please wait a moment and retry."
        503 -> "AO3 servers are temporarily busy (HTTP 503). Please retry in a moment."
        403 -> "AO3 blocked the request (HTTP 403 / Shields are up)."
        else -> "AO3 returned HTTP ${response.statusCode}."
    }

    private fun requestStep(continuation: Ao3Continuation): String {
        require(continuation.exchanges < 16) { "AO3 mirror retry limit exceeded." }
        val next = continuation.copy(exchanges = continuation.exchanges + 1)
        val url = requestUrl(next)
        return PluginJson.encodeToString(
            PluginStep(
                request = Ao3Requests.get(url),
                context = Ao3Json.encodeToString(next),
            ),
        )
    }

    private fun requestUrl(continuation: Ao3Continuation): String {
        val path = when (continuation.operation) {
            PluginOperationKind.SEARCH -> Ao3Requests.searchPath(continuation.query, continuation.page, continuation.filters)
            PluginOperationKind.DETAILS -> Ao3Requests.detailsPath(requireNotNull(continuation.workId))
            PluginOperationKind.CHAPTERS -> Ao3Requests.navigatePath(requireNotNull(continuation.workId))
            PluginOperationKind.CONTENT -> Ao3Requests.chapterContentPath(
                requireNotNull(continuation.workId),
                requireNotNull(continuation.chapterId),
            )
            else -> error("Unsupported AO3 operation: ${continuation.operation}")
        }
        return continuation.origin + path
    }

    private fun initialOrigin(operation: PluginOperation): String {
        val preferred = when (operation.operation) {
            PluginOperationKind.CONTENT -> operation.chapter?.extensions?.get(AO3_ORIGIN_EXTENSION)
            else -> operation.item?.extensions?.get(AO3_ORIGIN_EXTENSION)
        }
        if (preferred != null && preferred in Ao3Config.BASE_URLS) return preferred
        return loadGoodOrigin() ?: config.baseUrl
    }

    private fun parseAndValidateOperation(encoded: String): PluginOperation =
        PluginJson.decodeFromString<PluginOperation>(encoded).also { op ->
            require(op.kind == MediaKind.NOVEL && op.page > 0 && op.query.length <= 4096) { "Invalid AO3 operation." }
            val resolved = resolvePluginFilters(descriptor.configuration, op.filters, PluginFilterScope.PROVIDER)
            require(op.filters.keys.all { it in SUPPORTED_FILTERS } && resolved.keys.all { it in SUPPORTED_FILTERS }) {
                "Unsupported AO3 filter."
            }
            op.item?.let { requireId(it.id) }
            op.chapter?.let {
                requireId(it.itemId)
                Ao3Requests.requireChapterId(it.id)
            }
            when (op.operation) {
                PluginOperationKind.SEARCH -> require(op.item == null && op.chapter == null)
                PluginOperationKind.DETAILS, PluginOperationKind.CHAPTERS -> require(op.item != null && op.chapter == null)
                PluginOperationKind.CONTENT -> require(op.chapter != null)
                else -> error("Unsupported AO3 operation: ${op.operation}")
            }
        }

    private fun validateContinuation(operation: PluginOperation, continuation: Ao3Continuation) {
        require(
            continuation.operation == operation.operation &&
                continuation.query == operation.query &&
                continuation.page == operation.page &&
                continuation.workId == (operation.item?.id?.value ?: operation.chapter?.itemId?.value) &&
                continuation.chapterId == operation.chapter?.id &&
                continuation.origin in Ao3Config.BASE_URLS &&
                continuation.attemptedOrigins.isNotEmpty() &&
                continuation.attemptedOrigins.last() == continuation.origin &&
                continuation.exchanges in 1..16,
        ) { "Invalid AO3 continuation." }
    }

    private fun requireId(id: MediaId) {
        require(id.pluginId == descriptor.id && id.kind == MediaKind.NOVEL) { "Work belongs to another plugin or media kind." }
        Ao3Requests.requireWorkId(id.value)
    }

    private fun loadGoodOrigin(): String? {
        if (!loadedGoodOrigin) {
            loadedGoodOrigin = true
            cachedGoodOrigin = if (AO3_STORAGE_CAPABILITY in capabilities) {
                runCatching { host()?.readValue(GOOD_ORIGIN_KEY) }.getOrNull()?.takeIf { it in Ao3Config.BASE_URLS }
            } else null
        }
        return cachedGoodOrigin
    }

    private fun saveGoodOrigin(origin: String) {
        if (origin !in Ao3Config.BASE_URLS || cachedGoodOrigin == origin) return
        cachedGoodOrigin = origin
        loadedGoodOrigin = true
        if (AO3_STORAGE_CAPABILITY !in capabilities) return
        runCatching { host()?.writeValue(GOOD_ORIGIN_KEY, origin) }
    }

    private fun readCapabilities(): Set<String> {
        val raw = runCatching { host()?.describeHost() }.getOrNull() ?: return emptySet()
        return runCatching { PluginJson.decodeFromString<HostDescriptor>(raw).capabilities }.getOrDefault(emptySet())
    }

    companion object {
        private val SUPPORTED_FILTERS = setOf("sort", "rating", "language", "complete")
    }
}
