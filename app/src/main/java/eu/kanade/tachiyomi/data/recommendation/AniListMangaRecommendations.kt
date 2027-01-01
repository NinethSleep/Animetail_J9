package eu.kanade.tachiyomi.data.recommendation

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** Finds AniList community recommendations that can be opened in the current manga source. */
@Inject
@SingleIn(AppScope::class)
class AniListMangaRecommendations(private val network: NetworkHelper) {
    private val cache = LinkedHashMap<Pair<Long, String>, Pair<Long, List<SManga>>>()

    suspend fun get(source: CatalogueSource, title: String): List<SManga> = withContext(Dispatchers.IO) {
        val key = source.id to normalizeTitle(title)
        synchronized(cache) {
            cache[key]?.takeIf { System.currentTimeMillis() - it.first < CACHE_TTL }?.second
        }?.let { return@withContext it }

        val matches = request(SEARCH_QUERY, JSONObject().put("search", title))
            .getJSONObject("Page").optJSONArray("media") ?: return@withContext emptyList()
        val media = matches.objects().firstOrNull { titleKey ->
            titleKey.titleNames().any { normalizeTitle(it) == key.second }
        } ?: return@withContext emptyList()

        val recommendations = request(RECOMMENDATIONS_QUERY, JSONObject().put("id", media.getInt("id")))
            .optJSONObject("Media")?.optJSONObject("recommendations")?.optJSONArray("nodes")
            ?: return@withContext emptyList()
        val found = mutableListOf<SManga>()
        val seenUrls = mutableSetOf<String>()
        for (recommendation in recommendations.objects().take(MAX_RECOMMENDATIONS)) {
            if (recommendation.optInt("rating") <= 0) continue
            val recommended = recommendation.optJSONObject("mediaRecommendation") ?: continue
            if (recommended.optString("type") != "MANGA" || recommended.optString("format") == "NOVEL") continue
            val names = recommended.titleNames()
            val normalized = names.map(::normalizeTitle).toSet()
            for (name in names.take(2)) {
                val result = try {
                    source.getSearchManga(1, name, FilterList()).mangas.firstOrNull {
                        normalizeTitle(it.title) in normalized
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (result != null) {
                    if (seenUrls.add(result.url)) found.add(result)
                    break
                }
            }
        }
        synchronized(cache) {
            if (cache.size >= CACHE_SIZE) cache.remove(cache.keys.first())
            cache[key] = System.currentTimeMillis() to found
        }
        found
    }

    private fun request(query: String, variables: JSONObject): JSONObject {
        val body = JSONObject().put("query", query).put("variables", variables).toString()
            .toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("https://graphql.anilist.co").post(body).build()
        return network.client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("AniList returned HTTP ${response.code}")
            JSONObject(response.body.string()).optJSONObject("data") ?: throw IOException("Invalid AniList response")
        }
    }

    private fun JSONObject.titleNames(): List<String> {
        val title = optJSONObject("title")
        return (
            listOfNotNull(title?.optString("english"), title?.optString("romaji"), title?.optString("native")) +
                optJSONArray("synonyms").strings()
            ).filter { it.isNotBlank() && it != "null" }.distinct()
    }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONArray?.strings(): List<String> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optString(it).takeIf(String::isNotBlank) }

    private companion object {
        const val CACHE_TTL = 30 * 60 * 1000L
        const val CACHE_SIZE = 100
        const val MAX_RECOMMENDATIONS = 8
        const val SEARCH_QUERY = """
            query SearchManga(${'$'}search: String!) {
              Page(perPage: 5) {
                media(search: ${'$'}search, type: MANGA, format_not: NOVEL) {
                  id title { english romaji native } synonyms
                }
              }
            }
        """
        const val RECOMMENDATIONS_QUERY = """
            query MangaRecommendations(${'$'}id: Int!) {
              Media(id: ${'$'}id, type: MANGA) {
                recommendations(perPage: 15, sort: RATING_DESC) {
                  nodes {
                    rating
                    mediaRecommendation {
                      type format title { english romaji native } synonyms
                    }
                  }
                }
              }
            }
        """

        fun normalizeTitle(title: String): String =
            title.lowercase().filter { it.isLetterOrDigit() }
    }
}
