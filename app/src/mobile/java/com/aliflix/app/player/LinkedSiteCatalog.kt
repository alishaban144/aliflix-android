package com.aliflix.app.player

import androidx.activity.ComponentActivity
import com.aliflix.app.model.*
import com.aliflix.app.data.MobileEpisodeRepository
import com.aliflix.app.recommendation.RecommendationAiClient
import kotlinx.coroutines.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

internal data class SitePlaybackLink(val server: String, val language: String, val url: String,
    val token: String = "", val variant: String = "") {
    val audioLabel: String get() = when(language) {
        "ja-de" -> "Japanese · German subtitles"
        "ja-en" -> "Japanese · English subtitles"
        else -> formatAudioTrackLabel(language, null)
    }
    val label get() = listOf(audioLabel, server, variant).filter(String::isNotBlank).joinToString(" · ")
}

private fun siteTitle(value: String) = java.text.Normalizer.normalize(value.lowercase(), java.text.Normalizer.Form.NFKD)
    .replace(Regex("\\p{M}"), "").replace(Regex("[^\\p{L}\\p{N}]"), "")
private fun encoded(value: String) = URLEncoder.encode(value, "UTF-8")
private fun ownedSiteUrl(raw: String, base: String, path: Regex): String? = runCatching {
    URI(base).resolve(raw).takeIf { it.scheme == "https" && it.host == URI(base).host && it.userInfo == null &&
        it.port in setOf(-1,443) && path.matches(it.path) }?.toString()
}.getOrNull()

/** Public site actions only: opaque provider tokens are submitted unchanged to
 * their own origin. Audio editions, hardsub variants and TV episode numbering
 * stay explicit; no guessed video URL or title-only substring match is used. */
internal class LinkedSiteCatalog(private val activity: ComponentActivity) {
    private suspend fun page(url: String, referer: String = url): Document {
        val response=SerienstreamHttp.get(url,referer)
        return Jsoup.parse(String(response.bytes,Charsets.UTF_8),response.finalUrl.ifBlank { url })
    }
    suspend fun links(selection: PlaybackSelection): Pair<Document,List<SitePlaybackLink>> = withTimeout(30_000) {
        if (selection.source.identity == MobilePlaybackProvider.FILMO) {
            require(selection.media.type == MediaType.MOVIE)
            val base=selection.source.baseUrl.trimEnd('/')
            val cached=titles["filmo:${selection.media.key}"]
            val direct=cached ?: "$base/movies/${selection.media.title.lowercase().replace(Regex("[^a-z0-9]+"),"-").trim('-')}"
            val first=(try { page(direct) } catch(cancelled:CancellationException) { throw cancelled }
                catch(_:Exception) { currentCoroutineContext().ensureActive();null })?.takeIf { filmoTitleMatches(it,selection.media) }
            val document=first ?: run {
                val response=SerienstreamHttp.get("$base/search/suggest?q=${encoded(selection.media.title)}",base)
                val results=filmoSearchMovies(String(response.bytes,Charsets.UTF_8))
                if(results.length()==0) throw ProviderItemUnavailable(selection.source.identity)
                val candidates=(0 until results.length()).mapNotNull { index ->
                    ownedSiteUrl(results.getJSONObject(index).optString("url"),base,Regex("/movies/[^/]+"))
                }.distinct().take(12)
                firstSuccessful(candidates.map { url -> suspend {
                    page(url).also { require(filmoTitleMatches(it,selection.media)) { "Filmo title/year mismatch" } }
                } },parallelism=2)
            }
            titles["filmo:${selection.media.key}"]=document.location()
            document to filmoPlaybackLinks(document)
        } else {
            require(selection.source.identity == MobilePlaybackProvider.ANIWORLD && selection.media.isJapaneseAnime)
            // AniWorld's displayed year can precede the television premiere (Black Clover: 2016/2017).
            // Resolve the canonical external ID; never weaken identity matching to title alone.
            val identified=if(selection.media.imdbId.isNullOrBlank()) {
                val identity=withTimeoutOrNull(2_500) {
                    try { RecommendationAiClient(com.aliflix.app.BuildConfig.RECOMMENDATION_AI_BASE_URL,
                        metadataCacheDir=java.io.File(activity.cacheDir,"mobile-taste-metadata"))
                        .getTitleDetails(selection.media.type.routeName,selection.media.id).imdbId }
                    catch(error:Exception){currentCoroutineContext().ensureActive();null}
                }
                selection.media.copy(imdbId=identity)
            } else selection.media
            val base = selection.source.baseUrl.trimEnd('/')
            val titleKey = "aniworld:${selection.media.key}"
            val slug = java.text.Normalizer.normalize(selection.media.title.lowercase(java.util.Locale.ROOT), java.text.Normalizer.Form.NFKD)
                .replace(Regex("\\p{M}"), "").replace(Regex("[^a-z0-9]+"), "-").trim('-')
            val index = titles[titleKey]?.let { cachedUrl ->
                try {
                    page(cachedUrl).also { require(aniworldTitleMatches(it, identified)) { "AniWorld title changed" } }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    titles.remove(titleKey, cachedUrl)
                    throw error
                }
            } ?: run {
                val direct = "$base/anime/$slug"
                val directPage = try {
                    if (slug.isNotBlank()) page(direct).takeIf { aniworldTitleMatches(it, identified) } else null
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    null
                }
                if (directPage != null) {
                    return@run directPage.also { titles[titleKey] = it.location() }
                }

                val candidates = linkedSetOf<String>()
                val searchPage = runCatching { page("$base/suche?term=${encoded(selection.media.title)}", base) }.getOrNull()
                currentCoroutineContext().ensureActive()
                if (searchPage != null) {
                    candidates += aniworldSearchCandidates(searchPage, base)
                }
                if (candidates.isEmpty()) {
                    val raw = runCatching { SerienstreamHttp.post("$base/ajax/search", base, "keyword=${encoded(selection.media.title)}") }.getOrNull()
                    currentCoroutineContext().ensureActive()
                    if (raw != null && raw.trimStart().startsWith("[")) {
                        val results = JSONArray(raw)
                        for (index in 0 until results.length()) {
                            ownedSiteUrl(results.getJSONObject(index).optString("link"), base, Regex("/anime/(?:stream/)?[^/]+"))
                                ?.let(candidates::add)
                        }
                    }
                }
                if (candidates.isEmpty()) throw ProviderItemUnavailable(selection.source.identity)
                firstSuccessful(candidates.take(10).map { url -> suspend {
                    page(url).also { require(aniworldTitleMatches(it, identified)) { "AniWorld title identity mismatch" } }
                } }, parallelism = 2).also { titles[titleKey] = it.location() }
            }
            val repository = MobileEpisodeRepository(activity, RecommendationAiClient(com.aliflix.app.BuildConfig.RECOMMENDATION_AI_BASE_URL))
            val seasons = repository.seasons(selection.media.id).filter { it.number > 0 }
            val requestedSeason = selection.seasonNumber ?: 1
            require(seasons.any { it.number == requestedSeason && (selection.episodeNumber ?: 1) in 1..it.episodeCount }) { "Unknown catalogue episode" }
            var remaining = seasons.filter { it.number < requestedSeason }.sumOf { it.episodeCount } + (selection.episodeNumber ?: 1)
            require(remaining > 0)
            val siteSeasons = index.select("a[href]").mapNotNull { ownedSiteUrl(it.absUrl("href"), base,
                Regex("/anime/(?:stream/)?[^/]+/staffel-[1-9][0-9]*")) }.distinct().sortedBy { it.substringAfterLast("staffel-").toInt() }
            var episodePage: Document? = null
            for (seasonUrl in siteSeasons.take(80)) {
                currentCoroutineContext().ensureActive()
                val season = page(seasonUrl)
                val episodes = season.select("a[href]").mapNotNull { ownedSiteUrl(it.absUrl("href"), base,
                    Regex(Regex.escape(URI(seasonUrl).path) + "/episode-[1-9][0-9]*")) }.distinct()
                    .sortedBy { it.substringAfterLast("episode-").toInt() }
                if (remaining <= episodes.size) { episodePage = page(episodes[remaining - 1]); break }
                remaining -= episodes.size
            }
            val document = episodePage ?: error("AniWorld episode mapping could not be verified")
            document to aniworldPlaybackLinks(document)
        }
    }

    suspend fun resolve(selection:PlaybackSelection,position:Long,excluded:Set<String>,preferred:String?,strict:Boolean,
        audio:String?,onServers:(List<String>)->Unit,onServer:(String)->Unit,
        embedded:suspend (String,String)->NativePlaybackRequest):NativePlaybackRequest = withTimeout(30_000) {
        val (document,links)=links(selection)
        android.util.Log.i("AliflixSite","${selection.source.identity.name}: catalogue links=${links.size}")
        require(links.isNotEmpty()) { "No playable site links" }
        onServers(links.map { it.label })
        val desired=audio ?: links.firstOrNull { it.label==preferred }?.language ?: selection.media.originalLanguage
        val eligible=links.filter { it.label !in excluded && (!strict || it.label==preferred) &&
            (audio==null || it.language==audio) }
        val ordered=eligible.sortedWith(compareBy<SitePlaybackLink> { if(it.label==preferred) 0 else 1 }
            .thenBy { if(it.language==desired || it.language.substringBefore('-')==desired) 0 else 1 }
            .thenBy { if(it.server.equals("VOE", true)) 0 else 1 })
        require(ordered.isNotEmpty()) { "Selected site audio/host unavailable" }
        // Race host mirrors within a bounded budget; an unresponsive first host cannot hide a working second.
        val winner=firstSuccessful(ordered.mapIndexed { index,link -> suspend {
            if(index>0)delay(650)
            try {
                // Host discovery and actual HLS/audio validation have separate
                // deadlines. A valid URL found near the discovery deadline must
                // still get Media3's normal buffer validation, within the total
                // provider budget; cold CDN startup is not a broken mirror.
                val request=withTimeout(if (link.server == "Byse") 18_000L else 8_000L) {
                val action=if(link.token.isNotBlank()) {
                    val csrf=document.selectFirst("meta[name=csrf-token]")?.attr("content") ?: error("Missing site session")
                    val docUri = URI(document.location())
                    val docOrigin = "${docUri.scheme}://${docUri.rawAuthority}"
                    val result=JSONObject(SerienstreamHttp.post("$docOrigin/n",document.location(),
                        JSONObject().put("p",link.token).toString(),json=true,csrf=csrf))
                    "$docOrigin/n/${encoded(result.getString("x"))}"
                } else link.url
                val target=if (link.server.equals("Byse", true) && link.token.isNotBlank()) {
                    val playerPage = page(action, document.location())
                    val external = playerPage.selectFirst("a.open[href]")?.absUrl("href").orEmpty()
                    require(URI(playerPage.location()).host == URI(document.location()).host &&
                        isNativeStreamUrl(external) && URI(external).scheme == "https") {
                        "Filmo did not provide its public external player"
                    }
                    external
                } else action
                val request=if(link.server.equals("VOE",true)) try { publicVoeRequest(selection,target,position) }
                    catch(cancelled:CancellationException) { throw cancelled }
                    catch(error:Exception) {
                        currentCoroutineContext().ensureActive()
                        if(error is ProviderSiteHttpException && error.status in setOf(404,410))throw error
                        android.util.Log.w("AliflixSite","${selection.source.identity.name}: public VOE ${error.javaClass.simpleName}: ${error.message.orEmpty().replace(Regex("https?://\\S+"),"[url]").take(160)}")
                        embedded(link.label,target)
                    }
                    else embedded(link.label,target)
                request
                }
                if(com.aliflix.app.BuildConfig.DEBUG)android.util.Log.d("AliflixSite","${selection.source.identity.name}: host resolved; validating native media")
                val language = link.language.substringBefore('-')
                StartupStreamCache.awaitPlayable(activity, request, audioLanguage = language,
                    requireAudioLanguage = selection.source.identity == MobilePlaybackProvider.FILMO)
                val resolved=request.copy(sourceAudioLanguage=link.language,sourceAudioOptions=JSONArray().apply {
                    links.distinctBy { it.language }.forEach { put(JSONObject().put("language",it.language).put("label",it.audioLabel)) }
                }.toString())
                link.label to resolved
            } catch(timeout:TimeoutCancellationException) {
                currentCoroutineContext().ensureActive();throw timeout
            } catch(cancelled:CancellationException) { throw cancelled }
            catch(error:Exception) {
                currentCoroutineContext().ensureActive()
                android.util.Log.w("AliflixSite","${selection.source.identity.name}:${link.label}:${error.javaClass.simpleName}: ${error.message.orEmpty().replace(Regex("https?://\\S+"),"[url]").take(160)}")
                throw error
            }
        } },parallelism=2)
        onServer(winner.first)
        winner.second
    }
    private suspend fun publicVoeRequest(selection:PlaybackSelection,url:String,position:Long):NativePlaybackRequest {
        val document=followPublicVoeRelay(page(url),url)
        val config=decodeVoeConfig(document)
        val source=config.optString("source").takeIf(::isNativeStreamUrl) ?: error("Video host has no stream")
        val voeTitle = listOf(
            config.optString("title"),
            document.selectFirst("meta[property=og:title]")?.attr("content").orEmpty(),
            document.title(),
        ).map(VideoReleaseParser::cleanWrapperNoise).firstOrNull {
            it.isNotBlank() && VideoReleaseParser.looksInformativeReleaseName(it)
        }.orEmpty()
        return NativePlaybackRequest(source,if(source.substringBefore('?').endsWith(".m3u8")) "application/x-mpegURL" else "video/mp4",
            document.location(),SerienstreamNativeCatalog.USER_AGENT,"",selection.media.title,position,false,
            selectionJson=selection.nativeJson(),sourceSubtitleOptions=config.optJSONArray("captions")?.toString().orEmpty(),
            detectedReleaseName=voeTitle)
    }
    companion object {
        private val titles=ConcurrentHashMap<String,String>()
    }
}

internal fun filmoTitleMatches(page:Document,media:Media):Boolean {
    val visibleTitle = siteTitle(page.selectFirst("h1")?.text().orEmpty())
    val acceptedTitles = listOf(media.title, media.originalTitle)
        .filter { it.isNotBlank() }
        .map(::siteTitle)
        .toSet()
    return visibleTitle in acceptedTitles &&
        media.year.take(4).matches(Regex("[0-9]{4}")) &&
        page.select(".ft-meta-label").any { it.text().trim()==media.year.take(4) }
}
internal fun filmoSearchMovies(raw:String):JSONArray = requireNotNull(JSONObject(raw).optJSONArray("movies")) { "Filmo search response changed" }
internal fun filmoPlaybackLinks(page:Document):List<SitePlaybackLink> = page.select(".provider-row").flatMap { row ->
    val language=when(row.selectFirst(".provider-row__lang")?.text()?.lowercase()) { "english"->"en";"deutsch","german"->"de";"español","spanish"->"es";else->return@flatMap emptyList() }
    row.select("[data-provider-chip][data-p]").mapNotNull { chip ->
        val name=chip.selectFirst(".provider-chip__name")?.text().orEmpty()
        val token = chip.attr("data-p").takeIf(String::isNotBlank) ?: return@mapNotNull null
        val variant = chip.text().trim().removePrefix(name).trim()
        if(name !in setOf("VOE", "Byse")) null else SitePlaybackLink(name,language,page.location(),token,variant)
    }
}.distinctBy { it.label }
internal fun aniworldSearchCandidates(page: Document, base: String): List<String> =
    page.select("a.show-cover[href], .show-cover[href], a[href^=/anime/]").mapNotNull { anchor ->
        ownedSiteUrl(anchor.absUrl("href").ifBlank { anchor.attr("href") }, base, Regex("/anime/(?:stream/)?[^/]+"))
    }.distinct()

internal fun aniworldTitleMatches(page:Document,media:Media):Boolean {
    val imdb=(page.select("a[data-imdb]").map { it.attr("data-imdb") } +
        page.select("a[href*=imdb.com/title/]").mapNotNull { Regex("tt[0-9]+").find(it.attr("href"))?.value })
        .filter { it.matches(Regex("tt[0-9]+")) }.distinct()
    if(!media.imdbId.isNullOrBlank() && imdb.isNotEmpty()) return media.imdbId in imdb
    val title=page.selectFirst("h1") ?: return false
    return (listOf(title.text())+title.attr("data-alternativeTitles").split(',')).any { siteTitle(it)==siteTitle(media.title) } &&
        page.select("a[href*=/jahr/]").any { it.text().trim()==media.year.take(4) }
}
internal fun aniworldPlaybackLinks(page:Document):List<SitePlaybackLink> {
    val supportedHosts = setOf("VOE","Doodstream","Filemoon","Vidmoly")
    val modern = page.select("#episode-links [data-play-url]").mapNotNull { button ->
        val name = button.attr("data-provider-name").trim()
        if (name !in supportedHosts) return@mapNotNull null
        val audio = when (button.attr("data-track-key").lowercase().trim()) {
            "de" -> "de"
            "ja+en" -> "ja-en"
            "ja+de" -> "ja-de"
            else -> when (button.attr("data-language-id").trim()) {
                "1" -> "de"
                "2" -> "ja-en"
                "3" -> "ja-de"
                else -> return@mapNotNull null
            }
        }
        val url = ownedSiteUrl(button.absUrl("data-play-url").ifBlank { button.attr("data-play-url") }, page.location(), Regex("/r")) ?: return@mapNotNull null
        SitePlaybackLink(name, audio, url)
    }
    if (modern.isNotEmpty()) {
        return modern.distinctBy { it.label }.sortedBy { if (it.server.equals("VOE", true)) 0 else 1 }
    }
    return page.select(".hosterSiteVideo li[data-link-target]").mapNotNull { link ->
        val name=link.selectFirst("h4")?.text().orEmpty()
        val audio=when(link.attr("data-lang-key")) { "1"->"de";"2"->"ja-en";"3"->"ja-de";else->return@mapNotNull null }
        val url=ownedSiteUrl(link.attr("data-link-target"),page.location(),Regex("/redirect/[0-9]+")) ?: return@mapNotNull null
        if(name !in supportedHosts) null else SitePlaybackLink(name,audio,url)
    }.distinctBy { it.label }
}
