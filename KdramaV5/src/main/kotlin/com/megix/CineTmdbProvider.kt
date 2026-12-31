package com.megix

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.api.Log
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.megix.CineStreamExtractors.invokeAllSources
import com.megix.CineStreamExtractors.invokeAnimes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

class CineTmdbProvider: MainAPI() {
    override var name = "Kdrama TMDB"
    override var mainUrl = "https://www.themoviedb.org"
    override var supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.AsianDrama
    )
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    // override val providerType = ProviderType.MetaProvider
    private val apiUrl = "https://api.themoviedb.org/3"
    private val image_proxy = "https://wsrv.nl/?url="

    companion object {
        private val apiKey = BuildConfig.TMDB_KEY
        private val traktClientId = BuildConfig.TRAKT_CLIENT_ID
        private val mdblistApiKey = BuildConfig.MDBLIST_API_KEY
        private const val adultKeywords = "190370|13059|226161|195669"
        private const val blKeywords = "289844|384569|365317" // boys' love (bl) + variantes
    }

    override val mainPage = mainPageOf(
        // === MDbList curated lists ===
        "latest-kdrama" to "Latest Kdrama",
        // === Korean Drama (TMDB discover) ===
        "discover/tv?api_key=$apiKey&with_original_language=ko&with_genres=18&without_genres=16&with_type=2%7C4&sort_by=first_air_date.desc&first_air_date.lte={TODAY}" to "Korean Drama - Recent",
        "discover/tv?api_key=$apiKey&with_original_language=ko&with_genres=18&sort_by=vote_average.desc&vote_count.gte=200" to "Korean Drama - Top Rated",
        // === Latest CDrama (MyDramaList API) ===
        "latest-cdrama" to "Latest Cdrama",
        // === Chinese Drama (TMDB discover) ===
        "discover/tv?api_key=$apiKey&with_original_language=zh&with_genres=18&without_genres=16&with_type=2%7C4&sort_by=first_air_date.desc&first_air_date.lte={TODAY}" to "Chinese Drama - Recent",
        "discover/tv?api_key=$apiKey&with_original_language=zh&with_genres=18&sort_by=vote_average.desc&vote_count.gte=200" to "Chinese Drama - Top Rated",
        // === Movies from MDbList ===
        "mdblist/an-kah/popular-korean-movies/items/movie" to "Korean Movies",
        "mdblist/thedeterminist8/chinese-movies/items/movie" to "Chinese Movies",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // === MDbList branch ===
        if (request.data.startsWith("mdblist/")) {
            val path = request.data.removePrefix("mdblist/")
            val parts = path.split("/")
            val username  = parts[0]
            val listName  = parts[1]
            val mediaType = parts[3]

            val offset = (page - 1) * 50

            val response = app.get(
                "https://api.mdblist.com/lists/$username/$listName/items/$mediaType" +
                    "?limit=50&offset=$offset&append_to_response=poster&apikey=$mdblistApiKey",
                timeout = 15L
            )

            // Rate limit validation
            val remaining = response.headers["X-RateLimit-Remaining"]?.toIntOrNull()
            if (remaining != null && remaining <= 0) {
                Log.w("CineTmdb", "MDbList rate limit reached: $remaining remaining")
                return newHomePageResponse(request.name, emptyList())
            }

            if (response.code == 429) {
                Log.w("CineTmdb", "MDbList HTTP 429: Rate limit exceeded")
                return newHomePageResponse(request.name, emptyList())
            }

            if (response.code != 200) {
                throw ErrorLoadingException("MDbList API error: ${response.code}")
            }

            val json = response.text
            val mdbResponse = tryParseJson<MDbListResponse>(json)
                ?: throw ErrorLoadingException("Invalid MDbList response")

            val items = if (mediaType == "movie") mdbResponse.movies else mdbResponse.shows

            val home = items?.mapNotNull { item ->
                val tmdbId = item.ids?.tmdb ?: return@mapNotNull null
                val title = item.title ?: return@mapNotNull null

                // Adult content filter for Chinese Movies
                val isChineseMovies = request.data.contains("chinese-movies")
                if (isChineseMovies && item.adult == 1) return@mapNotNull null

                val tvType = if (mediaType == "movie") TvType.Movie else TvType.TvSeries
                val normalizedType = if (mediaType == "movie") "movie" else "tv"

                newMovieSearchResponse(
                    title,
                    Data(id = tmdbId, type = normalizedType).toJson(),
                    tvType
                ) {
                    this.posterUrl = item.poster
                }
            } ?: emptyList()

            return newHomePageResponse(request.name, home)
        }

        // === Latest Kdrama/Cdrama branch (MyDramaList API) ===
        if (request.data == "latest-kdrama" || request.data == "latest-cdrama") {
            val path = if (request.data == "latest-cdrama") "/api/cdrama/latest" else "/api/kdramas/latest"
            val json = app.get(
                "$mydramaAPI$path?page=$page&per_page=100",
                headers = mapOf("x-api-key" to mydramaApiKey),
                timeout = 15L
            ).text

            val errorResp = tryParseJson<MyDramaErrorResponse>(json)
            if (errorResp?.error == true) {
                val msg = errorResp.message ?: "Unknown error"
                val retry = errorResp.retry_after ?: 30
                throw ErrorLoadingException("$msg (retry in ${retry}s)")
            }

            val response = tryParseJson<MyDramaLatestResponse>(json)
                ?: throw ErrorLoadingException("Invalid MyDramaList response")

            val home = response.results?.mapNotNull { item ->
                val tmdbId = item.tmdbId ?: return@mapNotNull null
                val title = item.name ?: return@mapNotNull null

                newMovieSearchResponse(
                    title,
                    Data(id = tmdbId, type = "tv").toJson(),
                    TvType.TvSeries
                ) {
                    this.posterUrl = item.poster_path?.let { "https://image.tmdb.org/t/p/w342$it" }
                    // MDL preferido; si no existe/cayó (tmdb_only), usa vote_average del backend.
                    val mdl = item.mdl_rating?.takeIf { it in 0.0..10.0 }
                    val tmdb = item.vote_average?.takeIf { it > 0 }
                    this.score = (mdl ?: tmdb)?.let { Score.from10(it) }
                }
            } ?: emptyList()

            return newHomePageResponse(request.name, home)
        }

        // === TMDB branch ===
        // "Recent" catálogos usan {TODAY}; SimpleDateFormat evita java.time (minSdk 21 sin desugaring).
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val data = request.data.replace("{TODAY}", today)
        val type = if (data.contains("/movie")) "movie" else "tv"
        // Solo Chinese Drama - Recent excluye BL; un segundo without_keywords= en la URL sería ambiguo.
        val blExtra = if (data.contains("with_original_language=zh")
            && data.contains("sort_by=first_air_date")) "|$blKeywords" else ""

        val response = app.get(
            "$apiUrl/$data&without_keywords=$adultKeywords$blExtra&page=$page",
            timeout = HTTP_TIMEOUT_SLOW_SECONDS
        )
        if (response.code == 429) {
            Log.w("CineTmdb", "TMDB HTTP 429: Rate limit exceeded")
            return newHomePageResponse(request.name, emptyList())
        }
        if (response.code != 200) {
            throw ErrorLoadingException("TMDB API error: ${response.code}")
        }

        val home = tryParseJson<Results>(response.text)?.results?.mapNotNull { media ->
            media.toSearchResponse(type)
        } ?: throw ErrorLoadingException("Invalid Json response")
        return newHomePageResponse(request.name, home)
    }

     private fun Media.toSearchResponse(type: String? = null): SearchResponse? {
        return newMovieSearchResponse(
            title ?: name ?: originalTitle ?: return null,
            Data(id = id, type = mediaType ?: type).toJson(),
            TvType.Movie,
        ) {
            this.posterUrl = getImageUrl(posterPath)
            this.score= Score.from10(voteAverage)
        }
    }

    private fun getImageUrl(link: String?): String? {
        if (link == null) return null
        return if (link.startsWith("/")) "https://image.tmdb.org/t/p/w500/$link" else link
    }

    private fun getOriImageUrl(link: String?): String? {
        if (link == null) return null
        return if (link.startsWith("/")) "https://image.tmdb.org/t/p/original/$link" else link
    }

    fun getType(t: String?): TvType {
        return when (t) {
            "movie" -> TvType.Movie
            else -> TvType.TvSeries
        }
    }

    fun getStatus(t: String?): ShowStatus {
        return when (t) {
            "Returning Series" -> ShowStatus.Ongoing
            else -> ShowStatus.Completed
        }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        return app.get("$apiUrl/search/multi?api_key=$apiKey&language=en-US&query=$query&page=$page")
            .parsedSafe<Results>()?.results?.mapNotNull { media ->
                if (media.mediaType.toString() == "person") return@mapNotNull null
                media.toSearchResponse()
            }?.toNewSearchResponseList()
    }

    override suspend fun load(url: String): LoadResponse? {
        val data = parseJson<Data>(url)
        val type = getType(data.type)

        val append = "alternative_titles,credits,external_ids,videos,recommendations,content_ratings,release_dates"

        val resUrl = if (type == TvType.Movie) {
            "$apiUrl/movie/${data.id}?api_key=$apiKey&append_to_response=$append"
        } else {
            "$apiUrl/tv/${data.id}?api_key=$apiKey&append_to_response=$append"
        }

        Log.d("CineLoad", "Fetching TMDB: $resUrl")
        val res = app.get(resUrl).parsedSafe<MediaDetail>()
            ?: throw ErrorLoadingException("Invalid Json Response")
        val title = res.title ?: res.name
            ?: throw ErrorLoadingException("TMDB response missing title/name: id=${res.id} adult=${res.adult}")
        val poster = getOriImageUrl(res.posterPath)
        val bgPoster = getOriImageUrl(res.backdropPath)
        val ageRating = res.usAgeRating
        val orgTitle = res.originalTitle ?: res.originalName
        val releaseDate = res.releaseDate ?: res.firstAirDate
        val year = releaseDate?.split("-")?.first()?.toIntOrNull()
        val genres = res.genres?.mapNotNull { it.name }
        val imdbId = res.external_ids?.imdb_id
        val isCartoon = genres?.contains("Animation") ?: false
        val isAnime = isCartoon && (res.original_language == "zh" || res.original_language == "ja" || res.original_language == "ko")
        val isAsian = !isAnime && (res.original_language == "zh" || res.original_language == "ko")
        val isBollywood = res.production_countries?.any { it.name == "India" } ?: false

        val keywords = res.keywords?.results?.mapNotNull { it.name }.orEmpty()
            .ifEmpty { res.keywords?.keywords?.mapNotNull { it.name } }

        val actors = res.credits?.cast?.mapNotNull { cast ->
            val name = cast.name ?: cast.originalName ?: return@mapNotNull null
            ActorData(
                Actor(name, getImageUrl(cast.profilePath)), roleString = cast.character
            )
        } ?: emptyList()

        val logo = fetchTmdbLogoUrl(
            apiUrl,
            apiKey,
            type,
            res.id,
            "en"
        )

        val recommendations =
            res.recommendations?.results?.mapNotNull { media -> media.toSearchResponse() }

        val trailer = res.videos?.results.orEmpty()
            .filter { it.type == "Trailer" }
            .map { "https://www.youtube.com/watch?v=${it.key}" }
            .reversed()
            .ifEmpty {
                res.videos?.results?.map { "https://www.youtube.com/watch?v=${it.key}" } ?: emptyList()
            }

         if (type == TvType.TvSeries) {
            val lastSeason = res.last_episode_to_air?.season_number
            val episodes = res.seasons?.filter { it.seasonNumber != 0 }?.mapNotNull { season ->
                app.get("$apiUrl/${data.type}/${data.id}/season/${season.seasonNumber}?api_key=$apiKey")
                    .parsedSafe<MediaDetailEpisodes>()?.episodes?.map { eps ->
                        newEpisode(
                            LinkData(
                                data.id,
                                res.external_ids?.imdb_id,
                                res.external_ids?.tvdb_id,
                                data.type,
                                eps.seasonNumber,
                                eps.episodeNumber,
                                eps.id,
                                title = title,
                                year = season.airDate?.split("-")?.first()?.toIntOrNull(),
                                orgTitle = orgTitle,
                                isAnime = isAnime,
                                airedYear = year,
                                lastSeason = lastSeason,
                                epsTitle = eps.name,
                                jpTitle = res.alternative_titles?.results?.find { it.iso_3166_1 == "JP" }?.title,
                                date = season.airDate,
                                airedDate = res.releaseDate ?: res.firstAirDate,
                                isAsian = isAsian,
                                isBollywood = isBollywood,
                                isCartoon = isCartoon,
                                alttitle = res.title,
                                nametitle = res.name
                            ).toJson()
                        ) {
                            this.name = eps.name
                            // eps.name + if (isUpcoming(eps.airDate)) " • [UPCOMING]" else ""
                            this.season = eps.seasonNumber
                            this.episode = eps.episodeNumber
                            this.posterUrl = getImageUrl(eps.stillPath) ?: "https://github.com/SaurabhKaperwan/Utils/raw/refs/heads/main/missing_thumbnail.png"
                            this.score = Score.from10(eps.voteAverage)
                            this.description = eps.overview
                            this.runTime = eps.runtime
                        }.apply {
                            this.addDate(eps.airDate)
                        }
                    }
            }?.flatten() ?: listOf()

            return newAnimeLoadResponse(title, url, if(isAnime) TvType.Anime else TvType.TvSeries) {
                addEpisodes(DubStatus.Subbed, episodes)
                this.posterUrl = poster
                this.backgroundPosterUrl = bgPoster
                this.year = year
                this.plot = res.overview
                this.contentRating = ageRating
                this.logoUrl = logo
                this.tags = keywords?.map { word -> word.replaceFirstChar { it.titlecase() } }
                    ?.takeIf { it.isNotEmpty() } ?: genres
                this.score = Score.from10(res.vote_average.toString())
                this.showStatus = getStatus(res.status)
                this.recommendations = recommendations
                this.actors = actors
                addTrailer(trailer)
                addImdbId(imdbId)
            }
        } else {
            return newMovieLoadResponse(
                title,
                url,
                if(isAnime) TvType.AnimeMovie  else TvType.Movie,
                LinkData(
                    data.id,
                    res.external_ids?.imdb_id,
                    res.external_ids?.tvdb_id,
                    data.type,
                    title = title,
                    year = year,
                    orgTitle = orgTitle,
                    isAnime = isAnime,
                    jpTitle = res.alternative_titles?.results?.find { it.iso_3166_1 == "JP" }?.title,
                    airedDate = res.releaseDate ?: res.firstAirDate,
                    isAsian = isAsian,
                    isBollywood = isBollywood,
                    alttitle = res.title,
                    nametitle = res.name
                ).toJson(),
            ) {
                this.posterUrl = poster
                this.backgroundPosterUrl = bgPoster
                // this.comingSoon = isUpcoming(releaseDate)
                this.year = year
                this.plot = res.overview
                this.duration = res.runtime
                this.contentRating = ageRating
                this.logoUrl = logo
                this.tags = keywords?.map { word -> word.replaceFirstChar { it.titlecase() } }
                    ?.takeIf { it.isNotEmpty() } ?: genres

                this.score = Score.from10(res.vote_average.toString())
                this.recommendations = recommendations
                this.actors = actors
                addTrailer(trailer)
                addImdbId(imdbId)
            }
        }
    }

     override suspend fun loadLinks(
            data: String,
            isCasting: Boolean,
            subtitleCallback: (SubtitleFile) -> Unit,
            callback: (ExtractorLink) -> Unit
    ): Boolean {
        val res = parseJson<LinkData>(data)

        val year = res.airedYear ?: res.year
        val seasonYear = res.year ?: res.airedYear
        val session = LoadLinksSession.start(res.season, res.episode, res.isAnime)
        val sessionSubtitleCallback: (SubtitleFile) -> Unit = { sub ->
            if (session.onSubtitle()) {
                subtitleCallback(sub)
            } else {
                appLog(LOAD_LINK_TAG, "late-drop session=${session.id} kind=sub")
            }
        }
        val sessionCallback: (ExtractorLink) -> Unit = { link ->
            if (session.onLink()) {
                callback(link)
            } else {
                appLog(LOAD_LINK_TAG, "late-drop session=${session.id} kind=link")
            }
        }
        val dedupedSubtitleCallback = dedupeSubtitleCallback(sessionSubtitleCallback)

        appLog(
            LOAD_LINK_TAG,
            "start session=${session.id} season=${res.season ?: "-"} episode=${res.episode ?: "-"} " +
                "anime=${res.isAnime} deadlineMs=$GLOBAL_LINK_DEADLINE_MS providerTimeoutMs=$PROVIDER_TIMEOUT_MS"
        )
        var outcome = "ok"
        // El trabajo corre en un scope propio para poder volver en el deadline aunque
        // algun proveedor ignore la cancelacion cooperativa; sus callbacks se cortan
        // cerrando la sesion y el job se cancela sin bloquear loadLinks.
        val loadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val loadJob = loadScope.async {
            coroutineScope {
                val sources = async {
                    invokeAllSources(
                        AllLoadLinksData(
                            res.title,
                            res.imdbId,
                            res.id,
                            res.aniId?.toIntOrNull(),
                            null,
                            null,
                            year,
                            seasonYear,
                            res.season,
                            res.episode,
                            res.isAnime,
                            res.isBollywood,
                            res.isAsian,
                            res.isCartoon,
                            res.orgTitle,
                            null,
                            null,
                            null,
                            null,
                        ),
                        dedupedSubtitleCallback,
                        sessionCallback,
                        session.id
                    )
                }
                val anime = if (res.isAnime) {
                    async {
                        val (aniId, malId) = convertTmdbToAnimeId(
                            res.title,
                            res.date,
                            res.airedDate,
                            if (res.season == null) TvType.AnimeMovie else TvType.Anime
                        )
                        invokeAnimes(
                            malId,
                            aniId,
                            res.episode,
                            res.airedYear,
                            "imdb",
                            dedupedSubtitleCallback,
                            sessionCallback,
                            session.id
                        )
                    }
                } else {
                    null
                }
                sources.await()
                anime?.await()
                Unit
            }
        }
        try {
            val completed = withTimeoutOrNull(GLOBAL_LINK_DEADLINE_MS) {
                loadJob.await()
                true
            }
            if (completed == null) {
                outcome = "deadline"
                appLog(
                    LOAD_LINK_TAG,
                    "deadline session=${session.id} deadlineMs=$GLOBAL_LINK_DEADLINE_MS"
                )
            }
        } catch (e: CancellationException) {
            outcome = "cancelled"
            throw e
        } catch (e: Throwable) {
            outcome = "error:${e.javaClass.simpleName}"
            appLog(
                LOAD_LINK_TAG,
                "load-error session=${session.id} error=${e.javaClass.simpleName}"
            )
        } finally {
            session.close()
            loadJob.cancel()
            loadScope.cancel()
            appLog(
                LOAD_LINK_TAG,
                "end session=${session.id} outcome=$outcome durationMs=${session.elapsedMs()} " +
                    "links=${session.linkCount()} subs=${session.subtitleCount()} " +
                    "firstLinkMs=${session.firstLinkMs() ?: "-"}"
            )
        }

        return true
    }

    data class LinkData(
        val id: Int? = null,
        val imdbId: String? = null,
        val tvdbId: Int? = null,
        val type: String? = null,
        val season: Int? = null,
        val episode: Int? = null,
        val epid: Int? = null,
        val aniId: String? = null,
        val animeId: String? = null,
        val title: String? = null,
        val year: Int? = null,
        val orgTitle: String? = null,
        val isAnime: Boolean = false,
        val airedYear: Int? = null,
        val lastSeason: Int? = null,
        val epsTitle: String? = null,
        val jpTitle: String? = null,
        val date: String? = null,
        val airedDate: String? = null,
        val isAsian: Boolean = false,
        val isBollywood: Boolean = false,
        val isCartoon: Boolean = false,
        val alttitle: String? = null,
        val nametitle: String? = null,
    )

    data class Data(
        val id: Int? = null,
        val type: String? = null,
        val aniId: String? = null,
        val malId: Int? = null,
    )

    data class Results(
        @param:JsonProperty("results") val results: ArrayList<Media>? = arrayListOf(),
    )

    data class Media(
        @param:JsonProperty("id") val id: Int? = null,
        @param:JsonProperty("name") val name: String? = null,
        @param:JsonProperty("title") val title: String? = null,
        @param:JsonProperty("original_title") val originalTitle: String? = null,
        @param:JsonProperty("media_type") val mediaType: String? = null,
        @param:JsonProperty("poster_path") val posterPath: String? = null,
        @param:JsonProperty("vote_average") val voteAverage: Double? = null,
    )

    data class TraktItem(
        @param:JsonProperty("type") val type: String? = null,
        @param:JsonProperty("show") val show: TraktShow? = null,
        @param:JsonProperty("movie") val movie: TraktShow? = null,
    )

    data class TraktShow(
        @param:JsonProperty("title") val title: String? = null,
        @param:JsonProperty("ids") val ids: TraktIds? = null,
    )

    data class TraktIds(
        @param:JsonProperty("tmdb") val tmdb: Int? = null,
    )

    data class TraktTmdbLookup(
        @param:JsonProperty("poster_path") val posterPath: String? = null,
        @param:JsonProperty("adult") val adult: Boolean? = null,
    )

    data class MDbListItem(
        @param:JsonProperty("id") val id: Int? = null,
        @param:JsonProperty("rank") val rank: Int? = null,
        @param:JsonProperty("adult") val adult: Int? = null,
        @param:JsonProperty("title") val title: String? = null,
        @param:JsonProperty("ids") val ids: MDbListIds? = null,
        @param:JsonProperty("mediatype") val mediatype: String? = null,
        @param:JsonProperty("release_year") val releaseYear: Int? = null,
        @param:JsonProperty("poster") val poster: String? = null,
    )

    data class MDbListIds(
        @param:JsonProperty("tmdb") val tmdb: Int? = null,
        @param:JsonProperty("imdb") val imdb: String? = null,
    )

    data class MDbListResponse(
        @param:JsonProperty("movies") val movies: ArrayList<MDbListItem>? = arrayListOf(),
        @param:JsonProperty("shows") val shows: ArrayList<MDbListItem>? = arrayListOf(),
    )

    data class Genres(
        @param:JsonProperty("id") val id: Int? = null,
        @param:JsonProperty("name") val name: String? = null,
    )

    data class Keywords(
        @param:JsonProperty("id") val id: Int? = null,
        @param:JsonProperty("name") val name: String? = null,
    )

    data class KeywordResults(
        @param:JsonProperty("results") val results: ArrayList<Keywords>? = arrayListOf(),
        @param:JsonProperty("keywords") val keywords: ArrayList<Keywords>? = arrayListOf(),
    )

    data class LastEpisodeToAir(
        @param:JsonProperty("episode_number") val episode_number: Int? = null,
        @param:JsonProperty("season_number") val season_number: Int? = null,
    )

    data class Seasons(
        @param:JsonProperty("id") val id: Int? = null,
        @param:JsonProperty("name") val name: String? = null,
        @param:JsonProperty("season_number") val seasonNumber: Int? = null,
        @param:JsonProperty("air_date") val airDate: String? = null,
    )

    data class Trailers(
        @param:JsonProperty("key") val key: String? = null,
        @param:JsonProperty("type") val type: String? = null,
    )

    data class ResultsTrailer(
        @param:JsonProperty("results") val results: ArrayList<Trailers>? = arrayListOf(),
    )

    data class ExternalIds(
        @param:JsonProperty("imdb_id") val imdb_id: String? = null,
        @param:JsonProperty("tvdb_id") val tvdb_id: Int? = null,
    )

    data class Credits(
        @param:JsonProperty("cast") val cast: ArrayList<Cast>? = arrayListOf(),
    )

    data class Cast(
        @param:JsonProperty("id") val id: Int? = null,
        @param:JsonProperty("name") val name: String? = null,
        @param:JsonProperty("original_name") val originalName: String? = null,
        @param:JsonProperty("character") val character: String? = null,
        @param:JsonProperty("known_for_department") val knownForDepartment: String? = null,
        @param:JsonProperty("profile_path") val profilePath: String? = null,
    )

    data class ResultsRecommendations(
        @param:JsonProperty("results") val results: ArrayList<Media>? = arrayListOf(),
    )

    data class AltTitles(
        @param:JsonProperty("iso_3166_1") val iso_3166_1: String? = null,
        @param:JsonProperty("title") val title: String? = null,
        @param:JsonProperty("type") val type: String? = null,
    )

    data class ResultsAltTitles(
        @param:JsonProperty("results") val results: ArrayList<AltTitles>? = arrayListOf(),
    )

    data class ProductionCountries(
        @param:JsonProperty("name") val name: String? = null,
    )

    data class MediaDetail(
        @param:JsonProperty("id") val id: Int? = null,
        @param:JsonProperty("adult") val adult: Boolean? = null,
        @param:JsonProperty("imdb_id") val imdbId: String? = null,
        @param:JsonProperty("title") val title: String? = null,
        @param:JsonProperty("name") val name: String? = null,
        @param:JsonProperty("original_title") val originalTitle: String? = null,
        @param:JsonProperty("original_name") val originalName: String? = null,
        @param:JsonProperty("poster_path") val posterPath: String? = null,
        @param:JsonProperty("backdrop_path") val backdropPath: String? = null,
        @param:JsonProperty("release_date") val releaseDate: String? = null,
        @param:JsonProperty("first_air_date") val firstAirDate: String? = null,
        @param:JsonProperty("overview") val overview: String? = null,
        @param:JsonProperty("runtime") val runtime: Int? = null,
        @param:JsonProperty("vote_average") val vote_average: Any? = null,
        @param:JsonProperty("original_language") val original_language: String? = null,
        @param:JsonProperty("status") val status: String? = null,
        @param:JsonProperty("genres") val genres: ArrayList<Genres>? = arrayListOf(),
        @param:JsonProperty("keywords") val keywords: KeywordResults? = null,
        @param:JsonProperty("last_episode_to_air") val last_episode_to_air: LastEpisodeToAir? = null,
        @param:JsonProperty("seasons") val seasons: ArrayList<Seasons>? = arrayListOf(),
        @param:JsonProperty("videos") val videos: ResultsTrailer? = null,
        @param:JsonProperty("external_ids") val external_ids: ExternalIds? = null,
        @param:JsonProperty("credits") val credits: Credits? = null,
        @param:JsonProperty("recommendations") val recommendations: ResultsRecommendations? = null,
        @param:JsonProperty("alternative_titles") val alternative_titles: ResultsAltTitles? = null,
        @param:JsonProperty("episode_run_time") val episode_run_time: ArrayList<Int>? = arrayListOf(),
        @param:JsonProperty("number_of_episodes") val number_of_episodes: Int? = null,
        @param:JsonProperty("production_countries") val production_countries: ArrayList<ProductionCountries>? = arrayListOf(),
        @param:JsonProperty("content_ratings") val contentRatings: ContentRatings? = null,
        @param:JsonProperty("release_dates") val releaseDates: ReleaseDates? = null
    ) {
        // HELPER PROPERTY: Instantly grabs the US Rating for both Movies and TV
        val usAgeRating: String?
            get() {
                contentRatings?.results?.firstOrNull { it.iso3166_1 == "US" }?.rating?.takeIf { it.isNotBlank() }?.let { return it }
                releaseDates?.results?.firstOrNull { it.iso3166_1 == "US" }?.releaseDates?.firstOrNull { !it.certification.isNullOrBlank() }?.certification?.let { return it }
                return null
            }
    }

    data class Episodes(
        @param:JsonProperty("id") val id: Int? = null,
        @param:JsonProperty("name") val name: String? = null,
        @param:JsonProperty("overview") val overview: String? = null,
        @param:JsonProperty("air_date") val airDate: String? = null,
        @param:JsonProperty("still_path") val stillPath: String? = null,
        @param:JsonProperty("vote_average") val voteAverage: Double? = null,
        @param:JsonProperty("episode_number") val episodeNumber: Int? = null,
        @param:JsonProperty("season_number") val seasonNumber: Int? = null,
        @param:JsonProperty("runtime") val runtime: Int? = null,
    )

     data class MediaDetailEpisodes(
        @param:JsonProperty("episodes") val episodes: ArrayList<Episodes>? = arrayListOf(),
    )

    data class ContentRatings(
        @param:JsonProperty("results") val results: ArrayList<ContentRatingResult>? = arrayListOf()
    )

    data class ContentRatingResult(
        @param:JsonProperty("iso_3166_1") val iso3166_1: String? = null,
        @param:JsonProperty("rating") val rating: String? = null
    )

    data class ReleaseDates(
        @param:JsonProperty("results") val results: ArrayList<ReleaseDatesResult>? = arrayListOf()
    )

    data class ReleaseDatesResult(
        @param:JsonProperty("iso_3166_1") val iso3166_1: String? = null,
        @param:JsonProperty("release_dates") val releaseDates: ArrayList<ReleaseDateItem>? = arrayListOf()
    )

    data class ReleaseDateItem(
        @param:JsonProperty("certification") val certification: String? = null
    )
}
