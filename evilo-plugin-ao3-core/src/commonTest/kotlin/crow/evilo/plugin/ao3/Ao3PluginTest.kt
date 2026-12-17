package crow.evilo.plugin.ao3

import crow.evilo.model.MediaKind
import crow.evilo.plugin.api.PluginConfiguration
import crow.evilo.plugin.api.PluginDescriptor
import crow.evilo.plugin.api.PluginFilterOption
import crow.evilo.plugin.api.PluginFilterControl
import crow.evilo.plugin.api.PluginFilterField
import crow.evilo.plugin.api.PluginFilterGroup
import crow.evilo.plugin.api.PluginFilterScope
import crow.evilo.plugin.api.PluginFilterValue
import crow.evilo.plugin.api.PluginJson
import crow.evilo.plugin.api.PluginLabel
import crow.evilo.plugin.api.PluginOperation
import crow.evilo.plugin.api.PluginOperationKind
import crow.evilo.plugin.api.PluginStep
import crow.evilo.plugin.api.SourceRequest
import crow.evilo.plugin.api.SourceResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Ao3PluginTest {
    private fun descriptor(): PluginDescriptor = PluginDescriptor(
        id = "crow.evilo.source.ao3",
        name = "Archive of Our Own (AO3)",
        version = "1.0.0",
        versionCode = 1,
        kinds = setOf(MediaKind.NOVEL),
        languages = listOf("en", "zh", "ja"),
        extensions = mapOf("evilo.catalog.coverless" to "true"),
        configuration = PluginConfiguration(
            groups = listOf(
                PluginFilterGroup(
                    id = "search",
                    label = PluginLabel("Work Filters"),
                    fields = listOf(
                        PluginFilterField(
                            id = "sort",
                            label = PluginLabel("Sort By"),
                            scope = PluginFilterScope.PROVIDER,
                            control = PluginFilterControl.CHOICE,
                            options = listOf(
                                PluginFilterOption("revised-at", PluginLabel("Date Updated")),
                                PluginFilterOption("kudos-count", PluginLabel("Kudos")),
                            ),
                        ),
                        PluginFilterField(
                            id = "rating",
                            label = PluginLabel("Rating"),
                            scope = PluginFilterScope.PROVIDER,
                            control = PluginFilterControl.CHOICE,
                            options = listOf(PluginFilterOption("teen", PluginLabel("Teen And Up"))),
                        ),
                        PluginFilterField(
                            id = "language",
                            label = PluginLabel("Language"),
                            scope = PluginFilterScope.PROVIDER,
                            control = PluginFilterControl.CHOICE,
                            options = listOf(PluginFilterOption("zh", PluginLabel("中文"))),
                        ),
                        PluginFilterField(
                            id = "complete",
                            label = PluginLabel("Complete Works Only"),
                            scope = PluginFilterScope.PROVIDER,
                            control = PluginFilterControl.TOGGLE,
                        ),
                    ),
                ),
            ),
        ),
    )

    private fun runOp(
        plugin: Ao3Plugin,
        operation: PluginOperation,
        handler: (SourceRequest) -> SourceResponse,
    ): PluginStep {
        val opJson = PluginJson.encodeToString(operation)
        var step = PluginJson.decodeFromString<PluginStep>(plugin.start(opJson))
        while (step.result == null) {
            val req = checkNotNull(step.request)
            val resp = handler(req)
            step = PluginJson.decodeFromString<PluginStep>(
                plugin.resume(opJson, step.context, PluginJson.encodeToString(resp)),
            )
        }
        return step
    }

    @Test
    fun descriptorDeclaresCoverlessCatalog() {
        val plugin = Ao3Plugin(descriptor())
        val decoded = PluginJson.decodeFromString<PluginDescriptor>(plugin.describe())
        assertEquals("true", decoded.extensions["evilo.catalog.coverless"])
    }

    @Test
    fun catalogSearchDetailsNavigateAndChapterReading() {
        val plugin = Ao3Plugin(descriptor())

        val catalogStep = runOp(
            plugin,
            PluginOperation(PluginOperationKind.SEARCH, MediaKind.NOVEL, query = "", page = 1),
        ) { req ->
            assertEquals("https://archiveofourown.org/works?page=1", req.url)
            SourceResponse(req.url, 200, emptyMap(), SAMPLE_WORK_LIST_HTML)
        }
        val items = catalogStep.result!!.items
        assertEquals(2, items.size)
        assertTrue(catalogStep.result!!.hasNextPage)
        val first = items.first()
        assertEquals("123456", first.id.value)
        assertEquals("A Study in Starlight & Shadows", first.title)
        assertNull(first.coverUrl)
        assertEquals(listOf("BakerStreetWriter"), first.authors)
        assertTrue(first.tags.contains("Teen And Up Audiences"))
        assertTrue(first.tags.contains("Sherlock (TV)"))
        assertTrue(first.tags.contains("Sherlock/John"))
        assertTrue(first.tags.contains("Mystery"))
        assertTrue(first.description!!.contains("221B Baker Street"))
        assertEquals("Teen And Up Audiences", first.extensions["ao3.rating"])
        assertEquals("Complete", first.extensions["ao3.status"])
        assertEquals("English", first.extensions["ao3.language"])
        assertEquals("12,450", first.extensions["ao3.words"])
        assertEquals("2/2", first.extensions["ao3.chapters"])
        assertEquals("345", first.extensions["ao3.kudos"])
        assertEquals("4,210", first.extensions["ao3.hits"])
        assertEquals("16 Dec 2026", first.extensions["ao3.updated"])

        val second = items[1]
        assertNull(second.coverUrl)
        assertEquals(listOf("Anonymous"), second.authors)
        assertEquals("General Audiences", second.extensions["ao3.rating"])
        assertEquals("In Progress", second.extensions["ao3.status"])

        val detailsStep = runOp(
            plugin,
            PluginOperation(PluginOperationKind.DETAILS, MediaKind.NOVEL, item = first),
        ) { req ->
            assertEquals("https://archiveofourown.org/works/123456?view_adult=true", req.url)
            SourceResponse(req.url, 200, emptyMap(), SAMPLE_WORK_DETAILS_HTML)
        }
        val detailed = detailsStep.result!!.details!!
        assertTrue(detailed.description!!.contains("Extended summary paragraph"))
        assertTrue(detailed.tags.contains("Teen And Up Audiences"))
        assertEquals("Teen And Up Audiences", detailed.extensions["ao3.rating"])
        assertEquals("Complete", detailed.extensions["ao3.status"])
        assertEquals("12,450", detailed.extensions["ao3.words"])

        val chaptersStep = runOp(
            plugin,
            PluginOperation(PluginOperationKind.CHAPTERS, MediaKind.NOVEL, item = detailed),
        ) { req ->
            assertEquals("https://archiveofourown.org/works/123456/navigate", req.url)
            SourceResponse(req.url, 200, emptyMap(), SAMPLE_NAVIGATE_HTML)
        }
        val chapters = chaptersStep.result!!.chapters
        assertEquals(2, chapters.size)
        assertEquals("9001", chapters[0].id)
        assertEquals("1. Rain on Baker Street", chapters[0].title)
        assertEquals("9002", chapters[1].id)

        val contentStep = runOp(
            plugin,
            PluginOperation(PluginOperationKind.CONTENT, MediaKind.NOVEL, item = detailed, chapter = chapters[0]),
        ) { req ->
            assertEquals("https://archiveofourown.org/works/123456/chapters/9001?view_adult=true", req.url)
            SourceResponse(req.url, 200, emptyMap(), SAMPLE_CHAPTER_HTML)
        }
        val text = contentStep.result!!.content!!.text!!
        assertTrue(text.contains("[Notes]"))
        assertTrue(text.contains("Thanks for reading!"))
        assertTrue(text.contains("“The game is afoot,” he whispered—quietly."))
        assertTrue(text.contains("* * *"))
        assertTrue(text.contains("[End Notes]"))
        assertFalse(text.contains("Chapter Text"))
    }

    @Test
    fun searchBuildsFilterQueryAndRotatesMirrorOn429() {
        val plugin = Ao3Plugin(descriptor())
        val seenUrls = mutableListOf<String>()
        val step = runOp(
            plugin,
            PluginOperation(
                operation = PluginOperationKind.SEARCH,
                kind = MediaKind.NOVEL,
                query = "starlight",
                page = 2,
                filters = mapOf(
                    "sort" to PluginFilterValue(choiceIds = listOf("kudos-count")),
                    "rating" to PluginFilterValue(choiceIds = listOf("teen")),
                    "language" to PluginFilterValue(choiceIds = listOf("zh")),
                    "complete" to PluginFilterValue(toggle = true),
                ),
            ),
        ) { req ->
            seenUrls += req.url
            if (seenUrls.size == 1) {
                SourceResponse(req.url, 429, emptyMap(), "Retry later")
            } else {
                SourceResponse(req.url, 200, emptyMap(), SAMPLE_WORK_LIST_HTML)
            }
        }
        assertEquals(2, seenUrls.size)
        assertTrue(seenUrls[0].startsWith("https://archiveofourown.org/works/search?"))
        assertTrue(seenUrls[0].contains("work_search%5Bquery%5D=starlight"))
        assertTrue(seenUrls[0].contains("work_search%5Bsort_column%5D=kudos_count"))
        assertTrue(seenUrls[0].contains("work_search%5Brating_ids%5D=11"))
        assertTrue(seenUrls[0].contains("work_search%5Blanguage_id%5D=zh"))
        assertTrue(seenUrls[0].contains("work_search%5Bcomplete%5D=T"))
        assertTrue(seenUrls[0].contains("page=2"))
        assertTrue(seenUrls[1].startsWith("https://archive.transformativeworks.org/works/search?"))
        assertEquals(2, step.result!!.items.size)
    }

    companion object {
        private val SAMPLE_WORK_LIST_HTML = """
            <html><body>
            <ol class="work index group">
              <li id="work_123456" class="work blurb group">
                <div class="header module">
                  <h4 class="heading">
                    <a href="/works/123456">A Study in Starlight &amp; Shadows</a>
                    by <a rel="author" href="/users/BakerStreetWriter">BakerStreetWriter</a>
                  </h4>
                  <h5 class="fandoms heading"><a class="tag" href="/tags/Sherlock">Sherlock (TV)</a></h5>
                  <ul class="required-tags">
                    <li><a href="/help/symbols-key.html"><span class="rating-teen rating" title="Teen And Up Audiences"><span class="text">Teen And Up Audiences</span></span></a></li>
                    <li><a href="/help/symbols-key.html"><span class="complete-yes iswip" title="Complete Work"><span class="text">Complete Work</span></span></a></li>
                  </ul>
                  <p class="datetime">16 Dec 2026</p>
                </div>
                <ul class="tags commas">
                  <li class="relationships"><a class="tag" href="/tags/rel">Sherlock/John</a></li>
                  <li class="freeforms"><a class="tag" href="/tags/ff">Mystery</a></li>
                </ul>
                <blockquote class="userstuff summary"><p>Fog rolls into 221B Baker Street.</p></blockquote>
                <dl class="stats">
                  <dd class="language">English</dd>
                  <dd class="words">12,450</dd>
                  <dd class="chapters"><a href="/works/123456/chapters/9002">2</a>/2</dd>
                  <dd class="kudos"><a href="/works/123456#kudos">345</a></dd>
                  <dd class="hits">4,210</dd>
                </dl>
              </li>
              <li id="work_789012" class="work blurb group">
                <div class="header module">
                  <h4 class="heading"><a href="/works/789012">月光下的约定</a> by Anonymous</h4>
                  <h5 class="fandoms heading"><a class="tag" href="/tags/Original">Original Work</a></h5>
                  <ul class="required-tags">
                    <li><a href="/help/symbols-key.html"><span class="rating-general-audience rating" title="General Audiences"><span class="text">General Audiences</span></span></a></li>
                    <li><a href="/help/symbols-key.html"><span class="complete-no iswip" title="Work in Progress"><span class="text">Work in Progress</span></span></a></li>
                  </ul>
                </div>
                <blockquote class="userstuff summary"><p>一篇中文短篇小说。</p></blockquote>
              </li>
            </ol>
            <ol class="pagination actions"><li class="next"><a rel="next" href="/works?page=2">Next &#8594;</a></li></ol>
            </body></html>
        """.trimIndent()

        private val SAMPLE_WORK_DETAILS_HTML = """
            <html><body>
            <dl class="work meta group">
              <dd class="rating tags"><ul class="commas"><li><a class="tag" href="#">Teen And Up Audiences</a></li></ul></dd>
              <dd class="fandom tags"><ul class="commas"><li><a class="tag" href="#">Sherlock (TV)</a></li></ul></dd>
              <dd class="language">English</dd>
              <dd class="published">2026-12-01</dd>
              <dd class="status">2026-12-16</dd>
              <dd class="words">12,450</dd>
              <dd class="chapters">2/2</dd>
              <dd class="kudos">345</dd>
            </dl>
            <div class="preface group">
              <h2 class="title heading">A Study in Starlight &amp; Shadows</h2>
              <h3 class="byline heading"><a rel="author" href="/users/BakerStreetWriter">BakerStreetWriter</a></h3>
              <div class="summary module">
                <blockquote class="userstuff"><p>Extended summary paragraph with <em>emphasis</em>.</p></blockquote>
              </div>
            </div>
            </body></html>
        """.trimIndent()

        private val SAMPLE_NAVIGATE_HTML = """
            <html><body>
            <ol class="chapter index group">
              <li><a href="/works/123456/chapters/9001">1. Rain on Baker Street</a> <span class="datetime">(2026-12-01)</span></li>
              <li><a href="/works/123456/chapters/9002">2. Dawn Over the Thames</a> <span class="datetime">(2026-12-16)</span></li>
            </ol>
            </body></html>
        """.trimIndent()

        private val SAMPLE_CHAPTER_HTML = """
            <html><body>
            <div id="chapters">
              <div class="chapter">
                <div class="chapter preface group">
                  <h3 class="title"><a href="/works/123456/chapters/9001">Chapter 1</a>: Rain on Baker Street</h3>
                  <div class="notes module">
                    <blockquote class="userstuff"><p>Thanks for reading!</p></blockquote>
                  </div>
                </div>
                <div class="userstuff module" role="article">
                  <h3 class="landmark heading" id="work">Chapter Text</h3>
                  <p>&ldquo;The game is afoot,&rdquo; he whispered&mdash;quietly.</p>
                  <hr/>
                  <p>Hours later, the rain stopped.</p>
                </div>
                <div class="chapter preface group">
                  <div class="end notes module">
                    <blockquote class="userstuff"><p>See you next chapter.</p></blockquote>
                  </div>
                </div>
              </div>
            </div>
            </body></html>
        """.trimIndent()
    }
}
