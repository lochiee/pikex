package pikex.library

private val videoExtensions = setOf("mkv", "mp4", "mov", "avi", "m4v", "wmv", "ts", "m2ts", "webm", "flv", "rmvb", "mpg", "mpeg", "vob", "3gp", "ogv", "asf")
private val episodePattern = Regex("""(?i)(?:s(\d{1,3})[ ._-]*e(\d{1,4})|(?<!\d)(\d{1,2})x(\d{1,3}))(?!\d)""")
private val seasonFolder = Regex("""(?i)^(?:season|s)[ ._-]*([0-9０-９]{1,3})$|^(?:第\s*)?([0-9０-９一二两兩三四五六七八九十零〇]+)\s*[季期]$""")
private val seasonSuffix = Regex("""(?i)(?:[ ._\-\[(]+((?:season|s)[ ._-]*[0-9０-９]{1,3})|(第\s*[0-9０-９一二两兩三四五六七八九十零〇]+\s*[季期]))[\]) ]*$""")
private val numberedEpisode = Regex("""(?i)^(?:第\s*(\d{1,4})\s*[集话話]|(?:e(?:p(?:isode)?)?[ ._-]*)?(\d{1,4})(?:[ ._-]|$))""")
private val explicitEpisode = Regex("""(?i)^(?:第\s*\d+\s*[集话話]|e(?:p(?:isode)?)?[ ._-]*\d+(?:[ ._-]|$))""")
private val episodeSuffix = Regex("""(?i)(?:第\s*(\d{1,4})\s*[集话話]|[ ._-]+(?:ep?[ ._-]*)?(\d{1,3})(?:v\d+)?|\[(\d{1,3})(?:v\d+)?])(?:\s*\[[^\]]+])*\s*$""")
private val groupPrefix = Regex("""^(?:\[[^\]]+]\s*)+""")
private val yearPattern = Regex("""(?<![\p{L}\d])(?:19\d{2}|20\d{2})(?!\d)""")
private val explicitPattern = Regex("""(?i)[\[{(]tmdb(?:[-_: ](movie|tv))?[-_: ](\d+)[\]})]""")
private val releaseInfo = Regex("""(?i)(?<![\p{L}\d])(?:\d{3,4}p|\d{3,4}x\d{3,4}|4k|uhd|bluray|web[ ._-]?(?:dl|rip)|hdtv|x26[45]|hevc|remux|av1|hdr10?)(?![\p{L}\d]).*$""")

fun isVideo(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in videoExtensions

fun classifyFolder(name: String): LibraryKind? = when (name.lowercase()) {
    "movie", "movies", "电影", "電影" -> LibraryKind.MOVIE
    "tv", "shows", "series", "电视", "電視", "剧集", "劇集", "电视剧" -> LibraryKind.TV
    "anime", "动漫", "動畫", "动画", "番剧", "番劇" -> LibraryKind.ANIME
    else -> null
}

internal fun episodeNumber(stem: String): Int? =
    numberedEpisode.find(stem.replace(groupPrefix, ""))
        ?.groupValues?.let { it[1].ifEmpty { it[2] }.toInt() }?.takeIf { it > 0 && it !in 1900..2099 }

internal fun standaloneEpisode(stem: String): Int? {
    val value = stem.replace(groupPrefix, "").trim()
    return episodeNumber(value).takeIf { value.all(Char::isDigit) || explicitEpisode.containsMatchIn(value) }
}

internal fun seasonEpisodeSuffix(stem: String): Int? =
    episodeSuffix.find(stem.replace(groupPrefix, ""))?.groupValues
        ?.drop(1)?.firstOrNull(String::isNotEmpty)?.toIntOrNull()?.takeIf { it > 0 && it !in 1900..2099 }

fun folderSeason(name: String): Int? {
    val suffix = seasonSuffix.find(name)
    val label = suffix?.let { it.groupValues[1].ifBlank { it.groupValues[2] } } ?: name
    val match = seasonFolder.matchEntire(label.trim()) ?: return null
    val number = match.groupValues[1].ifEmpty { match.groupValues[2] }.map {
        if (it in '０'..'９') '0' + (it - '０') else it
    }.joinToString("")
    number.toIntOrNull()?.let { return it }
    fun digit(value: String): Int? = value.singleOrNull()?.let { char ->
        when (char) {
            '〇', '零' -> 0
            '两', '兩' -> 2
            else -> "零一二三四五六七八九".indexOf(char).takeIf { it >= 0 }
        }
    }
    val parts = number.split('十')
    if (parts.size == 1) return digit(number)
    if (parts.size != 2) return null
    val tens = if (parts[0].isEmpty()) 1 else digit(parts[0]) ?: return null
    val ones = if (parts[1].isEmpty()) 0 else digit(parts[1]) ?: return null
    return tens * 10 + ones
}

fun parseName(name: String, folders: List<Folder>, forced: LibraryKind?, mediaType: MediaKind? = null,
    numberedSeries: Boolean = false, singleVideoFolder: Boolean = true, sourceFolderId: String? = null): MediaName {
    val stem = name.substringBeforeLast('.')
    val classified = folders.indexOfLast { classifyFolder(it.name) != null }
    val seasonIndex = folders.indexOfLast { folderSeason(it.name) != null }
    val match = episodePattern.find(stem)
    val namedSeason = folders.getOrNull(seasonIndex)?.name?.let(::folderSeason)
        ?: match?.groupValues?.let { (it[1].ifEmpty { it[3] }).toInt() }
    val numbered = episodeNumber(stem)
    val folderKind = folders.getOrNull(classified)?.let { classifyFolder(it.name) }
    val kind = forced ?: when (mediaType) {
        MediaKind.MOVIE -> LibraryKind.MOVIE
        MediaKind.TV -> LibraryKind.TV
        null -> folderKind ?: if (namedSeason != null || numberedSeries || explicitEpisode.containsMatchIn(stem.replace(groupPrefix, "")))
            LibraryKind.TV else LibraryKind.OTHER
    }
    val movie = mediaType == MediaKind.MOVIE || mediaType == null && kind == LibraryKind.MOVIE
    val suffix = if (seasonIndex >= 0) seasonEpisodeSuffix(stem) else null
    val season = if (movie) null else namedSeason ?: 1.takeIf {
        numbered != null && (kind == LibraryKind.TV || kind == LibraryKind.ANIME &&
            (numberedSeries || explicitEpisode.containsMatchIn(stem.replace(groupPrefix, ""))))
    }
    val episode = if (movie) null else match?.groupValues?.let { (it[2].ifEmpty { it[4] }).toInt() }
        ?: (numbered ?: suffix)?.takeIf { season != null && it > 0 }
    val parent = folders.lastOrNull()?.takeIf { classifyFolder(it.name) == null }
    val seasonDirectory = folders.getOrNull(seasonIndex)
    val showFolder = folders.take(if (seasonIndex >= 0) seasonIndex else folders.size)
        .drop(classified + 1).lastOrNull { cleanTitle(it.name).isNotBlank() }
    val seasonWork = seasonDirectory?.let { folder ->
        val prefix = seasonSuffix.replace(folder.name, "").trimEnd(' ', '.', '_', '-', '[', '(')
        if (prefix.isBlank() || prefix == folder.name) showFolder
        else showFolder?.takeIf { normalized(cleanTitle(it.name)) == normalized(cleanTitle(prefix)) }
            ?: folder.copy(name = prefix)
    }
    val workFolder = when {
        movie -> parent
        kind == LibraryKind.TV || mediaType == MediaKind.TV -> {
            val root = if (classified >= 0) folders.getOrNull(classified + 1)
                else folders.firstOrNull { it.id == sourceFolderId }
            root?.takeIf { folderSeason(it.name) == null } ?: seasonWork ?: showFolder
        }
        kind == LibraryKind.OTHER -> parent?.takeIf { singleVideoFolder }
        seasonIndex >= 0 -> seasonWork
        kind == LibraryKind.TV || mediaType == MediaKind.TV || season != null || numbered != null -> showFolder
        else -> folders.getOrNull(classified + 1) ?: parent
    }
    val fileTitle = cleanTitle(stem.substring(0, if (movie) stem.length else match?.range?.first ?: stem.length))
    val directoryTitle = workFolder?.name?.let { cleanTitle(it, removeYear = true) }
    val original = workFolder?.name ?: stem
    val title = directoryTitle?.takeIf(String::isNotBlank) ?: fileTitle.ifBlank { stem }
    val candidates = mediaType?.let(::listOf) ?: when (kind) {
        LibraryKind.MOVIE -> listOf(MediaKind.MOVIE)
        LibraryKind.TV -> listOf(MediaKind.TV)
        LibraryKind.ANIME, LibraryKind.OTHER -> if (season != null || numbered != null)
            listOf(MediaKind.TV) else listOf(MediaKind.MOVIE, MediaKind.TV)
    }
    val year = (titleYear(original) ?: if (workFolder == null) titleYear(stem) else null)?.value?.toInt()
    val tagged = explicitPattern.find(stem) ?: explicitPattern.find(original)
    val explicit = tagged?.let {
        val type = MediaKind.entries.firstOrNull { kind -> kind.path == it.groupValues[1].lowercase() }
            ?: candidates.singleOrNull()
        val id = it.groupValues[2].toIntOrNull()?.takeIf { value -> value > 0 }
        if (type != null && id != null) MetaId(type, id) else null
    }
    val group = if (!movie && (kind == LibraryKind.TV || mediaType == MediaKind.TV || season != null || kind == LibraryKind.ANIME && numbered != null))
        workFolder?.id else null
    val key = if (group != null) "folder:$group" else "${folders.lastOrNull()?.id}:${normalized(title)}:$year"
    return MediaName(title, original, year, season, episode, key, kind, candidates, explicit,
        !movie && (kind == LibraryKind.TV || kind == LibraryKind.ANIME && (season != null || numbered != null)) && episode == null,
        mediaTypeOverride = mediaType)
}

internal fun cleanTitle(text: String, removeYear: Boolean = true): String {
    val stripped = explicitPattern.replace(text, "")
        .replace(Regex("""^(?:\[[^\]]+]\s*)+"""), "")
        .replace(releaseInfo, "")
        .trim()
    val year = titleYear(stripped)
    val title = if (removeYear && year != null && year.range.first > 0 &&
        stripped.substring(year.range.last + 1).trim(' ', '.', '_', '-', ')', ']', '}').isEmpty()
    ) stripped.substring(0, year.range.first) else stripped
    return title.replace(Regex("""[._]+"""), " ")
        .trim(' ', '-', '(', '[', '{').replace(Regex("""\s+"""), " ")
}

private fun titleYear(text: String): MatchResult? =
    yearPattern.findAll(text).lastOrNull { match -> text.take(match.range.first).any(Char::isLetterOrDigit) }

internal fun normalized(text: String): String = text.lowercase().filter(Char::isLetterOrDigit)

fun chooseMatch(name: MediaName, results: List<Metadata>): Metadata? {
    if (name.candidates == listOf(MediaKind.TV)) return results.firstOrNull { it.key.kind == MediaKind.TV }
    val candidates = results.filter { it.key.kind in name.candidates }.distinctBy { it.key }
    val movies = candidates.filter { it.key.kind == MediaKind.MOVIE }
    val exactShows = candidates.filter { item ->
        item.key.kind == MediaKind.TV && (name.year == null || item.year == name.year) &&
            listOf(item.title, item.original).any { normalized(it) == normalized(name.title) }
    }
    if (exactShows.isNotEmpty()) {
        val exactMovie = movies.any { item -> listOf(item.title, item.original).any { normalized(it) == normalized(name.title) } }
        if (!exactMovie) return exactShows.singleOrNull()
        return null
    }
    return movies.firstOrNull { name.year == null || it.year == name.year } ?: movies.firstOrNull()
}
