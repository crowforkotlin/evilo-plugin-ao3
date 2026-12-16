package crow.evilo.plugin.ao3

import crow.evilo.plugin.api.PluginFilterValue
import crow.evilo.plugin.api.SourceRequest

internal const val AO3_ORIGIN_EXTENSION = "ao3.origin"
internal const val AO3_TRANSPORT_FAILURE_CAPABILITY = "http.transport-failure.v1"
internal const val AO3_STORAGE_CAPABILITY = "storage.kv.v1"
internal const val AO3_TRANSPORT_FAILURE_STATUS = 0

data class Ao3Config(
    val baseUrl: String = PRIMARY_BASE_URL,
) {
    init {
        require(baseUrl in BASE_URLS) { "AO3 requires an approved HTTPS origin." }
    }

    companion object {
        const val PRIMARY_BASE_URL = "https://archiveofourown.org"
        const val SECONDARY_BASE_URL = "https://archive.transformativeworks.org"
        const val TERTIARY_BASE_URL = "https://archiveofourown.gay"
        const val QUATERNARY_BASE_URL = "https://ao3.org"

        val BASE_URLS: List<String> = listOf(
            PRIMARY_BASE_URL,
            SECONDARY_BASE_URL,
            TERTIARY_BASE_URL,
            QUATERNARY_BASE_URL,
        )

        val DEFAULT_HEADERS: Map<String, String> = mapOf(
            "User-Agent" to "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36",
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9,zh-CN;q=0.8",
        )
    }
}

internal object Ao3Requests {
    fun get(url: String): SourceRequest {
        require(url.length <= 4096) { "AO3 request URL exceeds evilo's 4096-character limit." }
        return SourceRequest(url = url, headers = Ao3Config.DEFAULT_HEADERS)
    }

    fun searchPath(query: String, page: Int, filters: Map<String, PluginFilterValue>): String {
        require(page > 0) { "AO3 pages start at 1." }
        val sort = filters["sort"]?.choiceIds?.firstOrNull()?.let { SORT_PARAMS[it] }
        val rating = filters["rating"]?.choiceIds?.firstOrNull()?.let { RATING_PARAMS[it] }
        val language = filters["language"]?.choiceIds?.firstOrNull()?.takeIf { it in VALID_LANGUAGES }
        val complete = filters["complete"]?.toggle == true

        val trimmed = query.trim()
        val hasFilters = sort != null || rating != null || language != null || complete
        if (trimmed.isEmpty() && !hasFilters) {
            return "/works?page=$page"
        }

        val params = mutableListOf<String>()
        if (trimmed.isNotEmpty()) {
            params += "work_search%5Bquery%5D=${encodeAo3Component(trimmed)}"
        }
        if (sort != null) {
            params += "work_search%5Bsort_column%5D=${encodeAo3Component(sort)}"
            params += "work_search%5Bsort_direction%5D=desc"
        }
        if (rating != null) {
            params += "work_search%5Brating_ids%5D=${encodeAo3Component(rating)}"
        }
        if (language != null) {
            params += "work_search%5Blanguage_id%5D=${encodeAo3Component(language)}"
        }
        if (complete) {
            params += "work_search%5Bcomplete%5D=T"
        }
        params += "page=$page"
        return "/works/search?${params.joinToString("&")}"
    }

    fun detailsPath(workId: String): String = "/works/${requireWorkId(workId)}?view_adult=true"

    fun navigatePath(workId: String): String = "/works/${requireWorkId(workId)}/navigate"

    fun chapterContentPath(workId: String, chapterId: String): String {
        val cleanWork = requireWorkId(workId)
        val cleanChapter = requireChapterId(chapterId)
        return if (cleanChapter == SINGLE_CHAPTER_ID || cleanChapter == cleanWork) {
            "/works/$cleanWork?view_adult=true"
        } else {
            "/works/$cleanWork/chapters/$cleanChapter?view_adult=true"
        }
    }

    fun workPublicUrl(origin: String, workId: String): String = "$origin/works/${requireWorkId(workId)}"

    fun chapterPublicUrl(origin: String, workId: String, chapterId: String): String {
        val cleanWork = requireWorkId(workId)
        val cleanChapter = requireChapterId(chapterId)
        return if (cleanChapter == SINGLE_CHAPTER_ID || cleanChapter == cleanWork) {
            "$origin/works/$cleanWork"
        } else {
            "$origin/works/$cleanWork/chapters/$cleanChapter"
        }
    }

    const val SINGLE_CHAPTER_ID = "single"

    private val SORT_PARAMS = mapOf(
        "revised-at" to "revised_at",
        "kudos-count" to "kudos_count",
        "hits" to "hits",
        "bookmarks-count" to "bookmarks_count",
        "word-count" to "word_count",
        "created-at" to "created_at",
    )
    private val RATING_PARAMS = mapOf(
        "not-rated" to "9",
        "general" to "10",
        "teen" to "11",
        "mature" to "12",
        "explicit" to "13",
    )
    private val VALID_LANGUAGES = setOf("en", "zh", "ja", "ko", "es", "fr", "ru")
    private val NUMERIC_ID = Regex("[0-9]{1,20}")

    fun requireWorkId(value: String): String {
        require(NUMERIC_ID.matches(value)) { "AO3 work ID must be numeric." }
        return value
    }

    fun requireChapterId(value: String): String {
        require(value == SINGLE_CHAPTER_ID || NUMERIC_ID.matches(value)) { "AO3 chapter ID must be numeric or 'single'." }
        return value
    }
}

internal fun encodeAo3Component(value: String): String = buildString {
    val hex = "0123456789ABCDEF"
    for (byte in value.encodeToByteArray()) {
        val code = byte.toInt() and 0xff
        if (code in 'a'.code..'z'.code || code in 'A'.code..'Z'.code || code in '0'.code..'9'.code ||
            code == '-'.code || code == '_'.code || code == '.'.code || code == '~'.code
        ) {
            append(code.toChar())
        } else if (code == ' '.code) {
            append('+')
        } else {
            append('%')
            append(hex[code ushr 4])
            append(hex[code and 0x0f])
        }
    }
}
