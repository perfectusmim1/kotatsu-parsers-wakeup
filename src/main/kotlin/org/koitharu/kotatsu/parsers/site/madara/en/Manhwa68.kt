package org.koitharu.kotatsu.parsers.site.madara.en

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaSourceParser
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.model.*
import org.koitharu.kotatsu.parsers.util.*
import org.koitharu.kotatsu.parsers.util.json.asTypedList
import org.koitharu.kotatsu.parsers.util.suspendlazy.suspendLazy
import java.util.*

@MangaSourceParser("MANHWA68", "Manhwa68", "en", ContentType.HENTAI)
internal class Manhwa68(context: MangaLoaderContext) :
	PagedMangaParser(context, MangaParserSource.MANHWA68, pageSize = 24, searchPageSize = SEARCH_PAGE_SIZE) {

	override val configKeyDomain = ConfigKey.Domain("manhwa68.org")

	override fun onCreateConfig(keys: MutableCollection<ConfigKey<*>>) {
		super.onCreateConfig(keys)
		keys.add(userAgentKey)
	}

	// /popular mirrors the latest updates grid on manhwa68.org
	override val availableSortOrders: Set<SortOrder> = EnumSet.of(SortOrder.UPDATED)

	override val filterCapabilities: MangaListFilterCapabilities
		get() = MangaListFilterCapabilities(
			isSearchSupported = true,
		)

	private val tags = suspendLazy(initializer = ::fetchTags)
	private val sitemapSlugs = suspendLazy(initializer = ::fetchSitemapSlugs)

	override suspend fun getFilterOptions() = MangaListFilterOptions(
		availableTags = tags.get(),
	)

	override suspend fun getListPage(page: Int, order: SortOrder, filter: MangaListFilter): List<Manga> {
		if (!filter.query.isNullOrBlank()) {
			return searchBySitemap(page, filter.query.orEmpty())
		}
		val tag = filter.tags.oneOrThrowIfMany()
		val url = urlBuilder().apply {
			if (tag != null) {
				addPathSegment("tags")
				addPathSegment(tag.key)
			}
			addQueryParameter("page", page.toString())
		}.build()
		val doc = webClient.httpGet(url).parseHtml()
		return doc.select("div.mgrid > a.mcard, div.grid-cards > a.mcard").map { card ->
			val href = card.attrAsRelativeUrl("href")
			val title = card.selectFirst("span.mtitle, h3")?.textOrNull()?.stripAgePrefix()
				?: card.attr("title").stripAgePrefix()
			Manga(
				id = generateUid(href),
				url = href,
				publicUrl = href.toAbsoluteUrl(domain),
				coverUrl = card.selectFirst("img")?.src(),
				title = title,
				altTitles = emptySet(),
				rating = RATING_UNKNOWN,
				tags = emptySet(),
				authors = emptySet(),
				state = null,
				source = source,
				contentRating = ContentRating.ADULT,
			)
		}
	}

	override suspend fun getDetails(manga: Manga): Manga {
		val doc = webClient.httpGet(manga.url.toAbsoluteUrl(domain)).parseHtml()
		val title = doc.selectFirst("div.dinfo h1, h1")?.textOrNull()?.stripAgePrefix() ?: manga.title
		val author = doc.select("div.facts span.fact")
			.firstOrNull { it.text().startsWith("Author:", ignoreCase = true) }
			?.selectFirst("b")
			?.textOrNull()
			?.takeUnless { it.equals("Updating", ignoreCase = true) || it.equals("N/A", ignoreCase = true) }
		val detailTags = doc.select("div.dinfo div.tags a.tg[href*='/tags/']").mapToSet { a ->
			MangaTag(
				key = a.attr("href").removeSuffix("/").substringAfterLast('/'),
				title = a.text().toTitleCase(sourceLocale),
				source = source,
			)
		}
		val chapters = doc.select("div.cgrid > a.chp").mapChapters(reversed = true) { _, a ->
			val href = a.attrAsRelativeUrl("href")
			val match = chapterSlugRegex.find(href)
			val number = match?.let { m ->
				val major = m.groupValues[1]
				val minor = m.groupValues[2]
				(if (minor.isNotEmpty()) "$major.$minor" else major).toFloatOrNull()
			} ?: -1f
			val rawTitle = a.selectFirst("span")?.textOrNull()
			val chapterTitle = if (match != null) {
				val minor = match.groupValues[2]
				"Chapter ${match.groupValues[1]}${if (minor.isNotEmpty()) ".$minor" else ""}"
			} else {
				rawTitle ?: href.removeSuffix("/").substringAfterLast('/')
			}
			MangaChapter(
				id = generateUid(href),
				title = chapterTitle,
				number = number,
				volume = 0,
				url = href,
				scanlator = null,
				uploadDate = 0L,
				branch = null,
				source = source,
			)
		}
		return manga.copy(
			title = title,
			authors = setOfNotNull(author),
			description = doc.selectFirst("p.syn")?.html().orEmpty(),
			coverUrl = doc.selectFirst("img.dcover")?.src() ?: manga.coverUrl,
			tags = detailTags,
			contentRating = ContentRating.ADULT,
			chapters = chapters,
		)
	}

	override suspend fun getPages(chapter: MangaChapter): List<MangaPage> {
		val path = chapter.url.removePrefix("/read/").trim('/')
		val upstreamUrl = "https://manhwa18.cc/webtoon/$path"
		val apiUrl = "https://$domain/api-proxy/v1/chapter?url=${upstreamUrl.urlEncoded()}"
		val json = webClient.httpGet(apiUrl).parseJson()
		val pages = json.optJSONArray("pages") ?: return emptyList()
		return List(pages.length()) { i ->
			val rawUrl = pages.getString(i)
			MangaPage(
				id = generateUid(rawUrl),
				url = imgProxyUrl(rawUrl),
				preview = null,
				source = source,
			)
		}
	}

	// /api-proxy/v1/search ignores query q on the server and returns only the latest 24 items,
	// so search filters both the live search endpoint (catches brand-new titles missing from sitemap.xml)
	// and the full catalog from /sitemap.xml, deduplicated and paginated.
	private suspend fun searchBySitemap(page: Int, query: String): List<Manga> {
		val tokens = tokenize(query)
		if (tokens.isEmpty()) {
			return emptyList()
		}
		val compactQuery = tokens.joinToString("")
		val apiMatches = fetchApiSearchMatches(tokens, query)
		val seenIds = apiMatches.mapTo(HashSet()) { it.id }

		val slugs = sitemapSlugs.get()
		val exact = ArrayList<String>()
		val allTokens = ArrayList<String>()
		for (slug in slugs) {
			val compactSlug = slug.replace("-", "")
			if (compactSlug == compactQuery) {
				exact += slug
			} else if (tokens.all { it in compactSlug }) {
				allTokens += slug
			}
		}
		val matched = if (exact.isNotEmpty() || allTokens.isNotEmpty()) {
			exact + allTokens
		} else {
			val significant = tokens.filterNot { it in STOP_WORDS }
			if (significant.isEmpty() || tokens.size < 3) {
				emptyList()
			} else {
				slugs.filter { slug ->
					val compactSlug = slug.replace("-", "")
					significant.all { it in compactSlug }
				}
			}
		}.filter { slug -> generateUid("/webtoon/$slug") !in seenIds }

		if (page == 1) {
			val remainingSlots = (SEARCH_PAGE_SIZE - apiMatches.size).coerceAtLeast(0)
			return if (remainingSlots == 0 || matched.isEmpty()) {
				apiMatches.take(SEARCH_PAGE_SIZE)
			} else {
				apiMatches + hydrateSlugs(matched.take(remainingSlots))
			}
		}
		val offsetAfterPage1 = (SEARCH_PAGE_SIZE - apiMatches.size).coerceAtLeast(0)
		val fromIndex = offsetAfterPage1 + (page - 2) * SEARCH_PAGE_SIZE
		if (fromIndex >= matched.size) {
			return emptyList()
		}
		return hydrateSlugs(matched.subList(fromIndex, minOf(fromIndex + SEARCH_PAGE_SIZE, matched.size)))
	}

	private suspend fun fetchApiSearchMatches(tokens: List<String>, query: String): List<Manga> {
		val json = runCatchingCancellable {
			webClient.httpGet("https://$domain/api-proxy/v1/search?q=${query.urlEncoded()}").parseJson()
		}.getOrNull() ?: return emptyList()
		val data = json.optJSONArray("data") ?: return emptyList()
		return data.asTypedList<JSONObject>().mapNotNull { obj ->
			val title = obj.optString("title").stripAgePrefix()
			if (title.isEmpty()) return@mapNotNull null
			val compactTitle = tokenize(title).joinToString("")
			if (!tokens.all { it in compactTitle }) return@mapNotNull null
			val href = obj.optString("href").ifEmpty { "/webtoon/${obj.getString("id")}" }
			Manga(
				id = generateUid(href),
				url = href,
				publicUrl = href.toAbsoluteUrl(domain),
				coverUrl = obj.optString("cover").takeIf { it.isNotEmpty() }?.let(::imgProxyUrl),
				title = title,
				altTitles = emptySet(),
				rating = RATING_UNKNOWN,
				tags = emptySet(),
				authors = emptySet(),
				state = null,
				source = source,
				contentRating = ContentRating.ADULT,
			)
		}
	}

	private suspend fun hydrateSlugs(slugs: List<String>): List<Manga> = coroutineScope {
		slugs.map { slug ->
			async {
				runCatchingCancellable {
					fetchSearchItem(slug)
				}.getOrNull()
			}
		}.awaitAll().filterNotNull()
	}

	private suspend fun fetchSearchItem(slug: String): Manga {
		val json = webClient.httpGet("https://$domain/api-proxy/v1/manga/manhwa18/$slug").parseJson()
		val href = "/webtoon/$slug"
		val title = json.getString("title").stripAgePrefix()
		val cover = json.optString("cover").takeIf { it.isNotEmpty() }?.let(::imgProxyUrl)
		val author = json.optString("author").takeIf {
			it.isNotEmpty() && !it.equals("Updating", ignoreCase = true) && !it.equals("N/A", ignoreCase = true)
		}
		return Manga(
			id = generateUid(href),
			url = href,
			publicUrl = href.toAbsoluteUrl(domain),
			coverUrl = cover,
			title = title,
			altTitles = emptySet(),
			rating = RATING_UNKNOWN,
			tags = emptySet(),
			authors = setOfNotNull(author),
			state = null,
			source = source,
			contentRating = ContentRating.ADULT,
			description = json.optString("description").nullIfEmpty(),
		)
	}

	private suspend fun fetchTags(): Set<MangaTag> {
		val json = webClient.httpGet("https://$domain/api-proxy/v1/genres").parseJson()
		return json.getJSONArray("data").asTypedList<JSONObject>().mapToSet { obj ->
			MangaTag(
				key = obj.getString("slug"),
				title = obj.getString("name").toTitleCase(sourceLocale),
				source = source,
			)
		}
	}

	private suspend fun fetchSitemapSlugs(): List<String> {
		val xml = webClient.httpGet("https://$domain/sitemap.xml").parseRaw()
		return sitemapSlugRegex.findAll(xml).map { it.groupValues[1] }.distinct().toList()
	}

	private fun imgProxyUrl(rawUrl: String): String {
		if (rawUrl.startsWith("/")) {
			return rawUrl.toAbsoluteUrl(domain)
		}
		if ("/api-proxy/v1/imgproxy" in rawUrl) {
			return rawUrl
		}
		val encoded = rawUrl.urlEncoded().replace(proxyKeywordRegex) { match ->
			match.value.map { ch -> "%${ch.code.toString(16).uppercase(Locale.ROOT).padStart(2, '0')}" }
				.joinToString("")
		}
		return "https://$domain/api-proxy/v1/imgproxy?url=$encoded"
	}

	private fun String.stripAgePrefix(): String = removePrefix("18+").trim()

	private fun tokenize(input: String): List<String> {
		val cleaned = input.lowercase(Locale.ROOT).replace("'", "").replace("\u2019", "")
		return tokenRegex.findAll(cleaned).map { it.value }.toList()
	}

	private companion object {

		const val SEARCH_PAGE_SIZE = 20
		val chapterSlugRegex = Regex("""/chapter-(\d+)(?:-(\d+))?/?$""")
		val sitemapSlugRegex = Regex("""<loc>https?://[^/]+/webtoon/([^</]+)</loc>""")
		val tokenRegex = Regex("""[a-z0-9]+""")
		val proxyKeywordRegex = Regex("""(ref|utm|source|fbclid|gclid)""", RegexOption.IGNORE_CASE)
		val STOP_WORDS = setOf("a", "an", "the", "of", "for", "in", "to", "and", "is", "on")
	}
}
