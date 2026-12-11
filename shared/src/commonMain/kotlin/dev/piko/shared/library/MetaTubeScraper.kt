package dev.piko.shared.library

import dev.piko.data.auth.PikoUserPreferences
import dev.piko.shared.log.PikoLog
import dev.piko.shared.naming.av.matchAvFile
import dev.piko.shared.naming.av.normalizeAvCode
import dev.piko.shared.scrape.MetaTubeClient
import dev.piko.shared.scrape.MetaTubeImages
import dev.piko.shared.scrape.MetaTubeMovie
import io.ktor.client.HttpClient
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first

/**
 * MetaTube 刮削源：按番号搜 → 命中的那条拉详情 → 把图片全部换成服务端的代理地址。
 *
 * 为什么图片一定走 MetaTube：`v1/images/...` 是 public 接口，服务端自己去源站取图、
 * 重新编码成 JPEG 再返回，客户端既不碰防盗链，也不受源站在手机网络里不可达的影响。
 * 这一版砍掉 JavBus 直抓就是因为直连源站这条路走不通（反爬 + 图片 403）。
 *
 * 地址与令牌复用设置里的 MetaTube 配置：用户只配一次，改名与刮削共用。
 */
class MetaTubeScraper(
    private val preferences: PikoUserPreferences,
    newHttpClient: () -> HttpClient,
) : LibraryScraper {
    private val http by lazy(newHttpClient)

    override val providerId: String = PROVIDER_ID
    override val displayName: String = "MetaTube"

    /**
     * 探一下服务通不通：拿 MetaTube 自己的 `/v1/db/version` 试一次（与设置里「测试连接」同一个端点）。
     * 通就返回 null；不通给出一句用户看得懂的原因，好区分「服务不通」与「这片子没有」。
     */
    override suspend fun probe(): String? {
        val base = preferences.metaTubeUrlFlow.first().trim()
        if (base.isEmpty()) return "设置里还没填 MetaTube 地址"
        val client = MetaTubeClient(http, base, preferences.metaTubeTokenFlow.first())
        return client.checkToken().exceptionOrNull()?.let { error ->
            PikoLog.w(TAG, "MetaTube 探测失败：${error.message}")
            // 只留说得清的那部分：地址、令牌或超时，够用户知道下一步查什么
            error.message?.takeIf { it.isNotBlank() } ?: "连接失败"
        }
    }

    override suspend fun scrape(code: String): ScrapedMovie? {
        // 文件名认不出番号的作品（key 就是文件名）不可能搜到，直接跳过，不发无谓请求
        val av = matchAvFile(code) ?: return null
        // 用解析出的规范番号去搜，不用原始 code：库里可能还留着「R-670-C」这种带旗标的旧 key，
        // 原样拿它去搜既会少命中，也会让下面的番号比对全部落空
        val query = av.code
        val base = preferences.metaTubeUrlFlow.first().trim()
        if (base.isEmpty()) return null
        val client = MetaTubeClient(http, base, preferences.metaTubeTokenFlow.first())

        val found = searchFast(client, query)
        // 同一番号可能在多个源上都有，各源字段覆盖差别很大（同一个番号，A 源有简介/演员/截图，
        // B 源只有标题甚至只有番号）。先按源优先级排，再逐个拉详情比较完整度。
        val candidates = found.filter { matches(it.number, query) }
            .sortedBy { providerRank(it.provider) }
        if (candidates.isEmpty()) {
            PikoLog.i(TAG, "$code: 没有数据源命中")
            return null
        }

        // 候选各自拉详情，并发出去：搜索列表比详情少字段，只看搜索结果无法判断哪个源更全。
        // 详情请求失败就退回搜索结果（字段少，但至少还有 provider/id）。
        // 只拉前 4 个：再往后的源命中率很低，多拉只是白等。
        val detailed = coroutineScope {
            candidates.take(MAX_DETAIL_SOURCES).map { candidate ->
                async {
                    candidate to client.movie(candidate.provider, candidate.id).getOrElse { candidate }
                }
            }.awaitAll()
        }
        // 主源按「内容完整度」选，而不是「谁有预览片」。以前只要第一个候选没预览片就换下一个源，
        // 常常从字段齐全的源换到只有标题的源，最后写进库里的是个空壳。
        val (chosen, primaryInfo) = detailed.maxWithOrNull(
            compareBy<Pair<MetaTubeMovie, MetaTubeMovie>> { completeness(it.second) }
                .thenByDescending { providerRank(it.first.provider) },
        )!!

        val provider = chosen.provider
        val id = chosen.id
        if (provider.isBlank() || id.isBlank()) return null

        // 字段级拼接：主源当骨架，哪个字段主源是空的就从别的源借哪个。
        // 只补空、不覆盖——各源的标题/日期口径不同，混着用会让同一部片的字段互相打架。
        val info = mergeSources(primaryInfo, detailed.map { it.second })

        // 一个字段都没拿到（标题、简介、截图全空）：这不是「刮到了」，不入库，留给下一轮重试。
        // 以前这种记录照样写库并打上 scraped_at，之后 codesNeedingScrape 再也不会选中它，
        // 于是「搜索有命中、详情是空的」片子会永久停在只有封面没有标题的状态。
        if (info.title.isBlank() && info.summary.isBlank() && info.previewImages.isNullOrEmpty()) {
            PikoLog.w(TAG, "$code: ${candidates.size} 个源都只有番号没有详情，按没刮到处理，下次重试")
            return null
        }

        // 图片单独挑源：JavBus 的图站防盗链，代理过去也是 403，用它当封面等于没封面。
        // 优先挑「有封面地址、且不是已知坏图源」的候选，全都不行才退回主源。
        val imageSource = detailed.map { it.first }.firstOrNull { candidate ->
            candidate.provider.isNotBlank() && candidate.id.isNotBlank() &&
                candidate.provider.lowercase() !in UNRELIABLE_IMAGE_PROVIDERS &&
                candidate.coverUrl.isNotBlank()
        } ?: chosen
        // 原图比例：不带 ratio 参数，服务端按 provider 的默认比例输出（封面多为竖版）
        val cover = MetaTubeImages.primary(base, imageSource.provider, imageSource.id)
        val backdrop = MetaTubeImages.backdrop(base, imageSource.provider, imageSource.id)
        val shots = info.previewImages.orEmpty()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { MetaTubeImages.byUrl(base, imageSource.provider, imageSource.id, it) }

        // 详情接口偶尔比搜索结果少字段：同一个源有时在 detail 里给 actors / genres 空表或 null，
        // 搜索列表里却有。空着不用就会变成「有标题有演员、就是没有标签」——缺哪样就用候选补哪样，
        // 只在 detail 完全没有时才补，免得把另一个源的标签混进来。
        // 候选里既有搜索结果（字段少），也有上面拉到的另一个源的详情（字段全），后者优先。
        fun valuesOf(pick: (MetaTubeMovie) -> List<String>?, source: MetaTubeMovie): List<String> =
            pick(source).orEmpty().map { it.trim() }.filter { it.isNotEmpty() }

        fun complement(pick: (MetaTubeMovie) -> List<String>?): List<String> =
            valuesOf(pick, info).ifEmpty {
                (detailed.map { it.second } + candidates).flatMap { valuesOf(pick, it) }
            }.distinct()

        var tags = complement { it.genres }
        if (tags.isEmpty()) {
            // 候选里也没有：再去别的源的详情问一次。同一部片各源字段覆盖不一样，标签常常只在另一处有。
            // 只在缺标签时多这一次请求，拿到就停
            for (candidate in candidates) {
                if (candidate.provider == provider && candidate.id == id) continue
                val other = runCatching { client.movie(candidate.provider, candidate.id) }
                    .getOrNull()?.getOrNull() ?: continue
                val found = valuesOf({ it.genres }, other)
                if (found.isNotEmpty()) {
                    PikoLog.i(TAG, "$code: 标签取自另一个源 ${candidate.provider}/${candidate.id}")
                    tags = found.distinct()
                    break
                }
            }
        }

        // 预览片：主源没有就从别的源借一个地址。它只是一段几十秒的样片 URL，与主源的
        // provider/id 无关，不需要为此换源（换了 provider/id，封面、截图代理地址全跟着变）。
        var preview = info.previewVideoUrl?.trim().orEmpty()
        if (preview.isEmpty()) {
            preview = detailed.asSequence()
                .mapNotNull { it.second.previewVideoUrl?.trim() }
                .firstOrNull { it.isNotEmpty() }
                .orEmpty()
        }
        if (preview.isEmpty()) {
            // 还没找到：再问最多两个别的源。预览片常常只在 FANZA/DMM 这类源上有
            for (candidate in candidates.drop(2).take(2)) {
                val url = client.movie(candidate.provider, candidate.id).getOrNull()
                    ?.previewVideoUrl?.trim().orEmpty()
                if (url.isNotEmpty()) {
                    preview = url
                    break
                }
            }
        }

        val scraped = ScrapedMovie(
            code = code,
            title = info.title.trim().ifEmpty { null },
            coverUrl = cover,
            bigCoverUrl = backdrop,
            releaseDate = info.releaseDate?.trim()?.ifEmpty { null },
            durationMinutes = info.runtime.takeIf { it > 0 },
            summary = info.summary.trim().ifEmpty { null },
            studio = info.maker?.trim()?.ifEmpty { null },
            series = info.series?.trim()?.ifEmpty { null },
            actors = complement { it.actors },
            tags = tags,
            provider = PROVIDER_ID,
            previewVideoUrl = preview.ifEmpty { null },
            // 封面固定排第一：详情页截图墙按这个顺序展示，封面也是一张截图
            previewImages = listOf(cover) + shots,
            remoteProvider = provider,
            remoteId = id,
        )
        PikoLog.i(
            TAG,
            "$code: 刮到《${scraped.title ?: "?"}》 via $provider/$id，" +
                "截图 ${scraped.previewImages.size} 张，演员 ${scraped.actors.size}，标签 ${scraped.tags.size}",
        )
        // 有标题有演员却没有标签，多半是源端 genres 空：记一条，下次看日志就知道是源的问题还是解析的问题
        if (scraped.tags.isEmpty()) {
            PikoLog.w(TAG, "$code: 源 $provider/$id 与 ${candidates.size} 个候选都没给标签（genres 为空）")
        }
        return scraped
    }

    /**
     * 按番号搜：先并发问几个常用源，一个都没命中才退回服务端全量搜索。
     *
     * 不带 provider 的全量搜索会让服务端把全部数据源串行跑一遍，实测 20–25 秒，
     * 而客户端单请求超时是 15 秒——服务通、设置里「测试连接」也通（那个端点 0.2 秒），
     * 但刮削永远超时返回空，表现就是「明明搜得到，App 里就是刮不到」。
     * 单源搜索只要 0.3–5 秒，几个源并发出去，通常 6 秒内就能出结果。
     *
     * 源名以服务端 /v1/providers 返回的为准（大小写敏感，写错就是 404），
     * 交集为空（服务端禁用/改名）时退回全量，行为与旧版一致。
     */
    private suspend fun searchFast(client: MetaTubeClient, query: String): List<MetaTubeMovie> {
        val available = client.providers().getOrElse { emptyList() }
        val targets = if (available.isEmpty()) {
            FAST_PROVIDERS
        } else {
            FAST_PROVIDERS.mapNotNull { want -> available.firstOrNull { it.equals(want, ignoreCase = true) } }
        }
        if (targets.isNotEmpty()) {
            val hits = coroutineScope {
                targets.map { provider ->
                    async {
                        client.search(query, provider, FAST_TIMEOUT_MILLIS).getOrElse { emptyList() }
                    }
                }.awaitAll().flatten()
            }
            if (hits.isNotEmpty()) return hits
            PikoLog.i(TAG, "$query: 常用源（${targets.joinToString("/")}）都没命中，改问全量")
        }
        return client.search(query, timeoutMillis = FULL_TIMEOUT_MILLIS).getOrElse { error ->
            PikoLog.w(TAG, "$query: 搜索失败 ${error.message}")
            emptyList()
        }
    }

    /**
     * 多源字段级拼接：主源当骨架，哪个字段主源是空的就从别的源借哪个。
     *
     * 各源的长处不一样——JavBus/A 源标题全但没图，JavDB 有封面和中文题，
     * 另一个源可能独有标签或预览图。以前只用完整度最高的那一个源，等于把别的源白跑一遍。
     * 这里只补空、不覆盖：标题、日期这类各源口径不同（时区、蓝光后缀），
     * 覆盖会让同一部片在两次刮削间来回跳。演员同理——JavDB 会把男优也列进去，
     * 主源有人就不合并，免得详情页多出一个不认识的名字。
     */
    private fun mergeSources(primary: MetaTubeMovie, others: List<MetaTubeMovie>): MetaTubeMovie {
        fun text(value: String?): String? = value?.trim()?.takeIf { it.isNotEmpty() }
        fun clean(values: List<String>?): List<String> =
            values.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }

        val pool = listOf(primary) + others
        fun firstText(pick: (MetaTubeMovie) -> String?): String? = pool.firstNotNullOfOrNull { text(pick(it)) }
        fun firstList(pick: (MetaTubeMovie) -> List<String>?): List<String> = pool.flatMap { clean(pick(it)) }.distinct()

        // 简介取最长的一份：主源常只有一行，别的源有完整梗概
        val longestSummary = pool.map { it.summary.trim() }.filter { it.isNotEmpty() }.maxByOrNull { it.length }
        val shots = firstList { it.previewImages }.take(MAX_PREVIEW_IMAGES)

        return primary.copy(
            title = text(primary.title) ?: firstText { it.title } ?: primary.title,
            summary = text(primary.summary) ?: longestSummary ?: primary.summary,
            releaseDate = text(primary.releaseDate) ?: firstText { it.releaseDate },
            runtime = primary.runtime.takeIf { it > 0 }
                ?: pool.firstNotNullOfOrNull { it.runtime.takeIf { minutes -> minutes > 0 } }
                ?: primary.runtime,
            maker = text(primary.maker) ?: firstText { it.maker },
            series = text(primary.series) ?: firstText { it.series },
            actors = clean(primary.actors).ifEmpty { firstList { it.actors } },
            genres = clean(primary.genres).ifEmpty { firstList { it.genres } },
            previewImages = shots.ifEmpty { primary.previewImages },
            previewVideoUrl = text(primary.previewVideoUrl) ?: firstText { it.previewVideoUrl },
        )
    }

    /**
     * 数据源优先级：同分时的兜底排序。FANZA（DMM）这类源字段更全、也常带预览片，排前面；
     * JavBus 只抓页面字段、没有预览片，明确排最后。不在列表里的按中档处理。
     */
    private fun providerRank(provider: String): Int {
        val index = PREFERRED_PROVIDERS.indexOfFirst { it.equals(provider, ignoreCase = true) }
        return if (index >= 0) index else PREFERRED_PROVIDERS.size / 2
    }

    /**
     * 一条详情「值不值得入库」的粗评分。标题权重最高：没有标题的卡片在海报墙上等于没刮到；
     * 简介、演员、标签决定详情页有没有内容；截图和预览片只影响观感，分给得低。
     *
     * 只用来在同一番号的几个源之间比大小，绝对值没有意义。
     */
    private fun completeness(movie: MetaTubeMovie): Int {
        var score = 0
        if (movie.title.isNotBlank()) score += 6
        if (movie.summary.isNotBlank()) score += 3
        if (!movie.actors.isNullOrEmpty()) score += 3
        if (!movie.genres.isNullOrEmpty()) score += 3
        if (!movie.previewImages.isNullOrEmpty()) score += 2
        if (!movie.previewVideoUrl.isNullOrBlank()) score += 1
        if (!movie.releaseDate.isNullOrBlank()) score += 1
        if (!movie.maker.isNullOrBlank()) score += 1
        if (!movie.series.isNullOrBlank()) score += 1
        return score
    }

    /** 只认番号对得上的结果，宁可不用也不套上别的片子的名字。 */
    private fun matches(number: String, code: String): Boolean {
        if (number.isBlank()) return false
        if (number.equals(code, ignoreCase = true)) return true
        return runCatching { normalizeAvCode(number) == code }.getOrDefault(false)
    }

    private companion object {
        const val TAG = "MetaTubeScraper"
        const val PROVIDER_ID = "metatube"

        /** 字段更全、通常也带预览片的数据源，越靠前越优先；JavBus 没有预览片，排最后兜底。 */
        val PREFERRED_PROVIDERS = listOf(
            "FANZA", "DMM", "AVBASE", "JavDB", "JAV321", "FALENO", "S1", "MOODYZ", "SOD", "MGS",
            "PRESTIGE", "JAVFREE", "JavBus",
        )

        /**
         * 首轮并发的源：覆盖主流单体/片商站，命中率最高、响应最快。
         * 名字要和服务端 /v1/providers 的 key 完全一致，请求前会先求交集。
         */
        val FAST_PROVIDERS = listOf("AVBASE", "JavDB", "JAV321", "JavBus", "FANZA", "FALENO")

        /** 单源搜索的超时：实测最慢的源 5.5 秒，给到 20 秒容错。 */
        const val FAST_TIMEOUT_MILLIS = 20_000L

        /** 全量兜底的超时：服务端串行跑全部源要 20–25 秒，必须放宽，否则等于没兜底。 */
        const val FULL_TIMEOUT_MILLIS = 45_000L

        /** 一次刮削最多拉几个源的详情：再多命中率提升有限，只是白等。 */
        const val MAX_DETAIL_SOURCES = 4

        /** 截图墙最多保留多少张：多源合并后可能重复堆到二十几张，页面反而变卡。 */
        const val MAX_PREVIEW_IMAGES = 12

        /**
         * 图片站会挡爬虫、代理过去也拿不到图的源（小写比较）。
         * 实测 JavBus 的 `www.javbus.com/pics/...` 直连 403，拿它当封面源等于没封面。
         */
        val UNRELIABLE_IMAGE_PROVIDERS = setOf("javbus")
    }
}
