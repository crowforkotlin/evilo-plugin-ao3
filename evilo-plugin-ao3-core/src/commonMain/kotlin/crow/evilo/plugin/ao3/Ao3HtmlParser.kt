package crow.evilo.plugin.ao3

import crow.evilo.model.MediaChapter
import crow.evilo.model.MediaContent
import crow.evilo.model.MediaId
import crow.evilo.model.MediaItem
import crow.evilo.model.MediaKind

internal data class Ao3WorkListPage(
    val items: List<MediaItem>,
    val hasNextPage: Boolean,
)

/**
 * Pure-Kotlin HTML parser for Archive of Our Own (AO3) pages.
 * Runs identically on JVM and WasmWasi with zero external HTML-parser dependencies.
 */
internal class Ao3HtmlParser(
    private val pluginId: String,
) {
    fun parseWorkList(html: String, origin: String): Ao3WorkListPage {
        val blocks = splitWorkBlurbs(html)
        val seen = HashSet<String>(blocks.size)
        val items = mutableListOf<MediaItem>()

        for ((workId, block) in blocks) {
            if (!seen.add(workId)) continue
            val title = extractWorkTitle(block, workId) ?: continue
            val authors = extractAuthors(block)
            val rating = extractBlurbRating(block)
            val fandoms = extractAnchorTexts(block, """<h5[^>]*class="[^"]*fandoms[^"]*"[^>]*>(.*?)</h5>""")
            val tags = (listOfNotNull(rating) + fandoms + extractWorkBlurbTags(block)).distinct().take(24)
            val summary = extractSummary(block)
            val stats = extractStats(block)
            val status = extractBlurbStatus(block, stats["chapters"])
            val updated = extractFirstGroup(block, """<p[^>]*class="[^"]*datetime[^"]*"[^>]*>(.*?)</p>""")
                ?.let(::stripHtmlInline)
                ?.takeIf { it.isNotEmpty() }

            val descriptionParts = mutableListOf<String>()
            if (!summary.isNullOrBlank()) descriptionParts += summary
            val metaLine = buildStatsLine(stats, updated)
            if (metaLine.isNotEmpty()) descriptionParts += metaLine

            val extensions = mutableMapOf(AO3_ORIGIN_EXTENSION to origin)
            rating?.let { extensions["ao3.rating"] = it }
            status?.let { extensions["ao3.status"] = it }
            stats["language"]?.let { extensions["ao3.language"] = it }
            stats["words"]?.let { extensions["ao3.words"] = it }
            stats["chapters"]?.let { extensions["ao3.chapters"] = it }
            stats["kudos"]?.let { extensions["ao3.kudos"] = it }
            stats["hits"]?.let { extensions["ao3.hits"] = it }
            updated?.let { extensions["ao3.updated"] = it }

            items += MediaItem(
                id = MediaId(pluginId, MediaKind.NOVEL, workId),
                title = title.take(512),
                url = Ao3Requests.workPublicUrl(origin, workId),
                coverUrl = null,
                description = descriptionParts.joinToString("\n\n").takeIf { it.isNotEmpty() },
                authors = authors,
                tags = tags,
                extensions = extensions,
            )
        }

        val hasNextPage = NEXT_PAGE_REGEX.containsMatchIn(html)
        return Ao3WorkListPage(items = items, hasNextPage = hasNextPage)
    }

    fun parseWorkDetails(item: MediaItem, html: String, origin: String): MediaItem {
        val workId = item.id.value
        val title = extractFirstGroup(html, """<h2[^>]*class="[^"]*title\s+heading[^"]*"[^>]*>(.*?)</h2>""")
            ?.let(::stripHtmlInline)
            ?.takeIf { it.isNotEmpty() }
            ?: item.title
        val authors = extractAnchorTexts(html, """<h3[^>]*class="[^"]*byline\s+heading[^"]*"[^>]*>(.*?)</h3>""")
            .ifEmpty { item.authors }

        val metaBlock = extractBalancedTag(html, "dl", """class="[^"]*work\s+meta[^"]*"""") ?: html
        val rating = extractDdTags(metaBlock, "rating")
        val warnings = extractDdTags(metaBlock, "warning")
        val categories = extractDdTags(metaBlock, "category")
        val fandoms = extractDdTags(metaBlock, "fandom")
        val relationships = extractDdTags(metaBlock, "relationship")
        val characters = extractDdTags(metaBlock, "character")
        val freeforms = extractDdTags(metaBlock, "freeform")
        val allTags = (rating + fandoms + relationships + characters + freeforms + warnings + categories)
            .distinct()
            .take(32)
            .ifEmpty { item.tags }

        val summary = extractSummary(html)
        val stats = extractStats(metaBlock)
        val published = extractFirstGroup(metaBlock, """<dd[^>]*class="[^"]*published[^"]*"[^>]*>(.*?)</dd>""")
            ?.let(::stripHtmlInline)
        val updated = extractFirstGroup(metaBlock, """<dd[^>]*class="[^"]*status[^"]*"[^>]*>(.*?)</dd>""")
            ?.let(::stripHtmlInline)

        val descriptionParts = mutableListOf<String>()
        if (!summary.isNullOrBlank()) descriptionParts += summary
        val metaLines = mutableListOf<String>()
        if (fandoms.isNotEmpty()) metaLines += "Fandom: ${fandoms.joinToString(", ")}"
        if (rating.isNotEmpty()) metaLines += "Rating: ${rating.joinToString(", ")}"
        val statsLine = buildStatsLine(stats, updated ?: published)
        if (statsLine.isNotEmpty()) metaLines += statsLine
        if (metaLines.isNotEmpty()) descriptionParts += metaLines.joinToString("\n")

        val extensions = item.extensions.toMutableMap()
        extensions[AO3_ORIGIN_EXTENSION] = origin
        stats.forEach { (k, v) -> extensions["ao3.$k"] = v }
        rating.firstOrNull()?.let { extensions["ao3.rating"] = it }
        deriveStatusFromChapters(stats["chapters"])?.let { extensions["ao3.status"] = it }
        published?.let { extensions["ao3.published"] = it }
        updated?.let { extensions["ao3.updated"] = it }

        return item.copy(
            title = title.take(512),
            url = Ao3Requests.workPublicUrl(origin, workId),
            description = descriptionParts.joinToString("\n\n").takeIf { it.isNotEmpty() } ?: item.description,
            authors = authors,
            tags = allTags,
            extensions = extensions,
        )
    }

    fun parseChapters(workId: MediaId, html: String, origin: String): List<MediaChapter> {
        val olBlock = extractBalancedTag(html, "ol", """class="[^"]*chapter\s+index[^"]*"""")
        val chapters = mutableListOf<MediaChapter>()
        if (olBlock != null) {
            val seen = HashSet<String>()
            for (match in CHAPTER_NAV_LINK_REGEX.findAll(olBlock)) {
                val chapterId = match.groupValues[1]
                if (!seen.add(chapterId)) continue
                val rawTitle = stripHtmlInline(match.groupValues[2])
                val title = rawTitle.ifEmpty { "Chapter ${chapters.size + 1}" }.take(512)
                chapters += MediaChapter(
                    itemId = workId,
                    id = chapterId,
                    title = title,
                    url = Ao3Requests.chapterPublicUrl(origin, workId.value, chapterId),
                    number = (chapters.size + 1).toDouble(),
                    extensions = mapOf(AO3_ORIGIN_EXTENSION to origin),
                )
            }
        }
        if (chapters.isEmpty()) {
            // Single-chapter work (or navigate page without separate chapter links)
            val fallbackTitle = extractFirstGroup(html, """<h2[^>]*class="[^"]*heading[^"]*"[^>]*>(.*?)</h2>""")
                ?.let(::stripHtmlInline)
                ?.takeIf { it.isNotEmpty() }
                ?: "Chapter 1"
            chapters += MediaChapter(
                itemId = workId,
                id = Ao3Requests.SINGLE_CHAPTER_ID,
                title = fallbackTitle.take(512),
                url = Ao3Requests.chapterPublicUrl(origin, workId.value, Ao3Requests.SINGLE_CHAPTER_ID),
                number = 1.0,
                extensions = mapOf(AO3_ORIGIN_EXTENSION to origin),
            )
        }
        return chapters
    }

    fun parseChapterContent(chapter: MediaChapter, html: String): MediaContent {
        val sections = mutableListOf<String>()

        val chapterHeading = extractFirstGroup(html, """<h3[^>]*class="[^"]*title[^"]*"[^>]*>(.*?)</h3>""")
            ?.let(::stripHtmlInline)
            ?.takeIf { it.isNotEmpty() }
        if (chapterHeading != null) {
            sections += chapterHeading
        }

        // Beginning author's notes (inside #chapters or .preface, excluding .end notes)
        val beginNotes = extractNotesBlock(html, endNotes = false)
        if (!beginNotes.isNullOrBlank()) {
            sections += "[Notes]\n$beginNotes\n\n* * *"
        }

        // Primary chapter body: <div class="userstuff module" role="article"> or <div class="userstuff"> inside #chapters
        val chaptersContainer = extractBalancedTag(html, "div", """id="chapters"""") ?: html
        val bodyHtml = extractBalancedTag(chaptersContainer, "div", """class="[^"]*userstuff[^"]*"[^>]*role="article"""")
            ?: extractBalancedTag(chaptersContainer, "div", """role="article"[^>]*class="[^"]*userstuff[^"]*"""")
            ?: extractBalancedTag(chaptersContainer, "div", """class="[^"]*userstuff[^"]*"""")

        val bodyText = bodyHtml
            ?.let { htmlToReadableText(it, removeLandmarkHeading = true) }
            ?.takeIf { it.isNotBlank() }
            ?: error("AO3 chapter ${chapter.id} contains no readable text content.")
        sections += bodyText

        // End notes
        val endNotes = extractNotesBlock(html, endNotes = true)
        if (!endNotes.isNullOrBlank()) {
            sections += "* * *\n\n[End Notes]\n$endNotes"
        }

        val fullText = sections.joinToString("\n\n").trim()
        return MediaContent(
            text = fullText,
            extensions = mapOf("ao3.chapter_id" to chapter.id),
        )
    }

    private fun extractNotesBlock(html: String, endNotes: Boolean): String? {
        val pattern = if (endNotes) {
            """class="[^"]*end\s+notes[^"]*""""
        } else {
            """class="[^"]*notes\s+module[^"]*""""
        }
        val notesDiv = extractBalancedTag(html, "div", pattern) ?: return null
        if (!endNotes && notesDiv.substringBefore('>').contains("end")) return null
        val quote = extractBalancedTag(notesDiv, "blockquote", """class="[^"]*userstuff[^"]*"""") ?: return null
        return htmlToReadableText(quote, removeLandmarkHeading = false).takeIf { it.isNotBlank() }
    }

    private fun splitWorkBlurbs(html: String): List<Pair<String, String>> {
        val results = mutableListOf<Pair<String, String>>()
        val matches = WORK_BLURB_START_REGEX.findAll(html).toList()
        for (i in matches.indices) {
            val match = matches[i]
            val workId = match.groupValues[1]
            val start = match.range.first
            val end = if (i + 1 < matches.size) matches[i + 1].range.first else html.length
            results += workId to html.substring(start, end)
        }
        return results
    }

    private fun extractWorkTitle(block: String, workId: String): String? {
        val heading = extractFirstGroup(block, """<h4[^>]*class="[^"]*heading[^"]*"[^>]*>(.*?)</h4>""") ?: return null
        val linkRegex = Regex("""<a[^>]*href="[^"]*/works/$workId(?:/[^"]*)?"[^>]*>(.*?)</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val raw = linkRegex.find(heading)?.groupValues?.get(1) ?: return null
        return stripHtmlInline(raw).takeIf { it.isNotEmpty() }
    }

    private fun extractAuthors(block: String): List<String> {
        val heading = extractFirstGroup(block, """<h4[^>]*class="[^"]*heading[^"]*"[^>]*>(.*?)</h4>""") ?: return emptyList()
        val authors = AUTHOR_LINK_REGEX.findAll(heading)
            .map { stripHtmlInline(it.groupValues[1]) }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        if (authors.isNotEmpty()) return authors
        return if (heading.contains("Anonymous", ignoreCase = true)) listOf("Anonymous") else emptyList()
    }

    private fun extractWorkBlurbTags(block: String): List<String> {
        val tagsUl = extractBalancedTag(block, "ul", """class="(?:[^"]*\s)?tags(?:\s[^"]*)?"""") ?: return emptyList()
        return TAG_LINK_REGEX.findAll(tagsUl)
            .map { stripHtmlInline(it.groupValues[1]) }
            .filter { it.isNotEmpty() }
            .toList()
    }

    private fun extractBlurbRating(block: String): String? {
        val requiredTags = extractBalancedTag(block, "ul", """class="[^"]*required-tags[^"]*"""") ?: return null
        return extractRequiredTagText(requiredTags, """\brating\b""")
    }

    private fun extractBlurbStatus(block: String, chapters: String?): String? {
        val requiredTags = extractBalancedTag(block, "ul", """class="[^"]*required-tags[^"]*"""")
        if (requiredTags != null) {
            val openTag = REQUIRED_STATUS_OPEN_REGEX.find(requiredTags)?.value
            if (openTag != null) {
                if (openTag.contains("complete-yes", ignoreCase = true)) return "Complete"
                if (openTag.contains("complete-no", ignoreCase = true)) return "In Progress"
                val label = extractRequiredTagText(requiredTags, """(?:\biswip\b|\bcomplete-(?:yes|no)\b)""")
                if (label != null) {
                    return when {
                        label.contains("complete", ignoreCase = true) -> "Complete"
                        label.contains("progress", ignoreCase = true) -> "In Progress"
                        else -> label
                    }
                }
            }
        }
        return deriveStatusFromChapters(chapters)
    }

    private fun extractRequiredTagText(requiredTags: String, classTokenPattern: String): String? {
        val attrPattern = """class="[^"]*$classTokenPattern[^"]*""""
        val inner = extractBalancedTag(requiredTags, "span", attrPattern)
            ?.let(::stripHtmlInline)
            ?.takeIf { it.isNotEmpty() }
        if (inner != null) return inner
        val openTag = Regex("""<span\b[^>]*$attrPattern[^>]*>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(requiredTags)
            ?.value
            ?: return null
        return TITLE_ATTR_REGEX.find(openTag)
            ?.groupValues
            ?.getOrNull(1)
            ?.let(::decodeHtmlEntities)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun deriveStatusFromChapters(chapters: String?): String? {
        val raw = chapters?.trim()?.takeIf { '/' in it } ?: return null
        val parts = raw.split('/', limit = 2)
        val current = parts[0].replace(",", "").trim().toIntOrNull()
        val totalRaw = parts[1].replace(",", "").trim()
        if (totalRaw == "?") return "In Progress"
        val total = totalRaw.toIntOrNull() ?: return null
        if (current == null || total <= 0) return null
        return if (current >= total) "Complete" else "In Progress"
    }

    private fun extractDdTags(metaBlock: String, ddClass: String): List<String> {
        val dd = extractFirstGroup(metaBlock, """<dd[^>]*class="[^"]*$ddClass\s+tags[^"]*"[^>]*>(.*?)</dd>""") ?: return emptyList()
        return TAG_LINK_REGEX.findAll(dd)
            .map { stripHtmlInline(it.groupValues[1]) }
            .filter { it.isNotEmpty() }
            .toList()
    }

    private fun extractSummary(html: String): String? {
        val summaryDiv = extractBalancedTag(html, "div", """class="[^"]*summary[^"]*"""")
        val container = summaryDiv ?: html
        val quote = extractBalancedTag(container, "blockquote", """class="[^"]*userstuff\s+summary[^"]*"""")
            ?: (if (summaryDiv != null) extractBalancedTag(summaryDiv, "blockquote", """class="[^"]*userstuff[^"]*"""") else null)
            ?: return null
        return htmlToReadableText(quote, removeLandmarkHeading = false).takeIf { it.isNotBlank() }
    }

    private fun extractStats(block: String): Map<String, String> {
        val stats = linkedMapOf<String, String>()
        for (key in listOf("language", "words", "chapters", "kudos", "bookmarks", "hits")) {
            val raw = extractFirstGroup(block, """<dd[^>]*class="[^"]*$key[^"]*"[^>]*>(.*?)</dd>""")
                ?.let(::stripHtmlInline)
                ?.takeIf { it.isNotEmpty() }
            val value = if (key == "chapters") raw?.replace(CHAPTER_SLASH_WHITESPACE, "/") else raw
            if (value != null) stats[key] = value
        }
        return stats
    }

    private fun buildStatsLine(stats: Map<String, String>, date: String?): String {
        val parts = mutableListOf<String>()
        stats["language"]?.let { parts += it }
        stats["words"]?.let { parts += "$it words" }
        stats["chapters"]?.let { parts += "Chapters: $it" }
        stats["kudos"]?.let { parts += "Kudos: $it" }
        stats["hits"]?.let { parts += "Hits: $it" }
        if (!date.isNullOrBlank()) parts += "Updated: $date"
        return parts.joinToString(" · ")
    }

    private fun extractAnchorTexts(html: String, containerPattern: String): List<String> {
        val container = extractFirstGroup(html, containerPattern) ?: return emptyList()
        return ANY_ANCHOR_REGEX.findAll(container)
            .map { stripHtmlInline(it.groupValues[1]) }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
    }

    private fun extractFirstGroup(html: String, pattern: String): String? =
        Regex(pattern, setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(html)
            ?.groupValues
            ?.getOrNull(1)

    /**
     * Finds the first `<tag ...attrPattern...>` and returns its inner HTML using balanced
     * nesting so inner `<div>` or `<blockquote>` tags never truncate the match early.
     */
    private fun extractBalancedTag(html: String, tag: String, attrPattern: String): String? {
        val openRegex = Regex("""<$tag\b[^>]*$attrPattern[^>]*>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val startMatch = openRegex.find(html) ?: return null
        val contentStart = startMatch.range.last + 1
        val tokenRegex = Regex("""<(/?)$tag\b[^>]*>""", RegexOption.IGNORE_CASE)
        var depth = 1
        for (match in tokenRegex.findAll(html, contentStart)) {
            val isClosing = match.groupValues[1] == "/"
            val isSelfClosing = match.value.endsWith("/>")
            if (isClosing) {
                depth--
                if (depth == 0) {
                    return html.substring(contentStart, match.range.first)
                }
            } else if (!isSelfClosing) {
                depth++
            }
        }
        return null
    }

    companion object {
        private val WORK_BLURB_START_REGEX = Regex("""<li\b[^>]*id="work_([0-9]+)"[^>]*>""", RegexOption.IGNORE_CASE)
        private val NEXT_PAGE_REGEX = Regex("""<li\b[^>]*class="[^"]*next[^"]*"[^>]*>\s*<a\b[^>]*rel="next"""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val AUTHOR_LINK_REGEX = Regex("""<a\b[^>]*rel="author"[^>]*>(.*?)</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val TAG_LINK_REGEX = Regex("""<a\b[^>]*class="[^"]*tag[^"]*"[^>]*>(.*?)</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val REQUIRED_STATUS_OPEN_REGEX = Regex("""<span\b[^>]*class="[^"]*(?:\biswip\b|\bcomplete-(?:yes|no)\b)[^"]*"[^>]*>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val TITLE_ATTR_REGEX = Regex("""\btitle="([^"]*)"""", RegexOption.IGNORE_CASE)
        private val ANY_ANCHOR_REGEX = Regex("""<a\b[^>]*>(.*?)</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val CHAPTER_NAV_LINK_REGEX = Regex("""<a\b[^>]*href="[^"]*/works/[0-9]+/chapters/([0-9]+)"[^>]*>(.*?)</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val LANDMARK_HEADING_REGEX = Regex("""<h3\b[^>]*class="[^"]*landmark\s+heading[^"]*"[^>]*>.*?</h3>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val SCRIPT_STYLE_REGEX = Regex("""<(script|style)\b[^>]*>.*?</\1>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val HR_REGEX = Regex("""<hr\b[^>]*/?>""", RegexOption.IGNORE_CASE)
        private val BR_REGEX = Regex("""<br\b[^>]*/?>""", RegexOption.IGNORE_CASE)
        private val BLOCK_BREAK_REGEX = Regex("""</?(p|div|blockquote|h[1-6]|li|ul|ol|section|article|tr)\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val ANY_TAG_REGEX = Regex("""<[^>]+>""")
        private val MULTI_BLANK_LINES = Regex("""\n{3,}""")
        private val INLINE_WHITESPACE = Regex("""[ \t\r\n]+""")
        private val CHAPTER_SLASH_WHITESPACE = Regex("""\s*/\s*""")
        private val ENTITY_REGEX = Regex("""&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);""")

        internal fun stripHtmlInline(fragment: String): String {
            val withoutTags = ANY_TAG_REGEX.replace(fragment, " ")
            return INLINE_WHITESPACE.replace(decodeHtmlEntities(withoutTags), " ").trim()
        }

        internal fun htmlToReadableText(html: String, removeLandmarkHeading: Boolean): String {
            var text = SCRIPT_STYLE_REGEX.replace(html, "")
            if (removeLandmarkHeading) {
                text = LANDMARK_HEADING_REGEX.replace(text, "")
            }
            text = HR_REGEX.replace(text, "\n\n* * *\n\n")
            text = BR_REGEX.replace(text, "\n")
            text = BLOCK_BREAK_REGEX.replace(text, "\n\n")
            text = ANY_TAG_REGEX.replace(text, "")
            text = decodeHtmlEntities(text)
            val normalizedLines = text
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .lines()
                .map { line -> line.replace(' ', ' ').trim() }
                .joinToString("\n")
            return MULTI_BLANK_LINES.replace(normalizedLines, "\n\n").trim()
        }

        internal fun decodeHtmlEntities(input: String): String {
            if ('&' !in input) return input
            return ENTITY_REGEX.replace(input) { match ->
                val token = match.groupValues[1]
                when {
                    token.startsWith("#x", ignoreCase = true) -> {
                        val cp = token.substring(2).toIntOrNull(16)
                        if (cp != null && cp in 1..0x10FFFF) codePointToString(cp) else match.value
                    }
                    token.startsWith("#") -> {
                        val cp = token.substring(1).toIntOrNull(10)
                        if (cp != null && cp in 1..0x10FFFF) codePointToString(cp) else match.value
                    }
                    else -> NAMED_ENTITIES[token] ?: match.value
                }
            }
        }

        private fun codePointToString(cp: Int): String = if (cp <= 0xFFFF) {
            cp.toChar().toString()
        } else {
            val v = cp - 0x10000
            charArrayOf(((v ushr 10) + 0xD800).toChar(), ((v and 0x3FF) + 0xDC00).toChar()).concatToString()
        }

        private val NAMED_ENTITIES = mapOf(
            "amp" to "&",
            "lt" to "<",
            "gt" to ">",
            "quot" to "\"",
            "apos" to "'",
            "nbsp" to " ",
            "mdash" to "—",
            "ndash" to "–",
            "hellip" to "…",
            "lsquo" to "‘",
            "rsquo" to "’",
            "ldquo" to "“",
            "rdquo" to "”",
            "laquo" to "«",
            "raquo" to "»",
            "copy" to "©",
            "reg" to "®",
            "trade" to "™",
            "hearts" to "♥",
            "middot" to "·",
            "bull" to "•",
        )
    }
}
