package com.webunime.tv.data

object PlayerRouter {

    /** Film / series / horor: TurboVIP dulu, lalu Hydrax → Cast → P2P. */
    private val filmPrefer = listOf("turbovip", "hydrax", "cast")

    fun preferredPlayers(item: CatalogItem, episode: Episode? = null): List<PlayerServer> {
        val raw = resolvePlayers(item, episode).filter { !it.url.isNullOrBlank() }

        if (raw.isEmpty()) return emptyList()

        if (isAnimeContent(item, raw)) {
            return rankAnime(raw)
        }

        val ranked = filmPrefer.mapNotNull { key ->
            raw.firstOrNull { p -> matchesFilmKey(p, key) }
        }
        val rest = raw.filter { p ->
            ranked.none { it.url == p.url } && !isP2p(p)
        }
        val p2p = raw.filter { isP2p(it) }
        return (ranked + rest + p2p).distinctBy { it.url }
    }

    /**
     * Episode dipilih eksplisit → hanya server episode itu (jangan pinjam ep lain:
     * bug: ep6 kosong → memutar video ep11).
     * Tanpa episode (film) → players judul, lalu episode yang punya server.
     */
    private fun resolvePlayers(item: CatalogItem, episode: Episode?): List<PlayerServer> {
        if (episode != null) {
            return nonBlankPlayers(episode.players).orEmpty()
        }
        nonBlankPlayers(item.players)?.let { return it }
        return item.episodes.orEmpty()
            .asReversed()
            .firstNotNullOfOrNull { nonBlankPlayers(it.players) }
            .orEmpty()
    }

    private fun nonBlankPlayers(list: List<PlayerServer>?): List<PlayerServer>? =
        list?.filter { !it.url.isNullOrBlank() }?.takeIf { it.isNotEmpty() }

    private fun matchesFilmKey(p: PlayerServer, key: String): Boolean {
        val s = (p.server ?: "").lowercase()
        val l = (p.label ?: "").lowercase()
        val u = (p.url ?: "").lowercase()
        return when (key) {
            "turbovip" ->
                s.contains("turbo") || l.contains("turbo") ||
                    u.contains("turbo") || u.contains("emturbovid")
            "hydrax" ->
                s.contains("hydrax") || l.contains("hydrax") ||
                    u.contains("abyss") || u.contains("/iframe/hydrax") ||
                    u.contains("/iframe3/hydrax")
            "cast" ->
                s.contains("cast") || l.contains("cast") ||
                    WebPlayerProxy.isCastHost(u) || u.contains("/iframe/cast") ||
                    u.contains("/iframe3/cast")
            else -> s.contains(key) || l.contains(key) || u.contains(key)
        }
    }

    private fun isP2p(p: PlayerServer): Boolean {
        val s = (p.server ?: "").lowercase()
        val l = (p.label ?: "").lowercase()
        val u = (p.url ?: "").lowercase()
        return s.contains("p2p") || l.contains("p2p") || isP2pUrl(u)
    }

    /** URL player P2P (playcdn / p2pplay / wrapper /iframe/p2p/). */
    fun isP2pUrl(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("p2pplay") ||
            u.contains("playcdn.de") ||
            u.contains("/iframe/p2p/") ||
            u.contains("/iframe/p2p?")
    }

    /**
     * Anime: Wibufile 1080 → 720 → 480 → Mega 1080 → 720 → 480 → Blogspot → lainnya.
     * Mega didekripsi JS di WebView (berat di CPU TV + kuota transfer) → sering buffering di 1080p.
     */
    private fun rankAnime(raw: List<PlayerServer>): List<PlayerServer> {
        fun score(p: PlayerServer): Int {
            val u = (p.url ?: "").lowercase()
            val l = (p.label ?: "").lowercase()
            val s = (p.server ?: "").lowercase()
            val res = resolutionRank(l, u)

            val isMega = u.contains("mega.nz") || s.contains("mega") || l.contains("mega")
            val isWibu = u.contains("wibufile") || s.contains("wibu") || s.contains("premium") ||
                l.contains("wibufile") || l.contains("premium")
            val isBlog = u.contains("blogger.com") || s.contains("blogspot") || s.contains("anoboy") ||
                l.contains("blogspot") || l.contains("blogger") || l.contains("anoboy")

            return when {
                // Cek Mega dulu (label "premium" bisa ikut cocok isWibu), skor di bawah Wibufile.
                isMega -> 60 + res
                isWibu && (u.contains("wibufile.com/video") || u.contains(".mp4")) -> 40 + res
                isWibu -> 50 + res
                // Utamakan Anoboy/Blogspot resolusi lebih tinggi (720 sebelum 360)
                isBlog -> 70 + res
                u.contains("pixeldrain") || s.contains("nakama") -> 80 + res
                u.contains("filedon") || s.contains("pucuk") || s.contains("vip") -> 90
                else -> 100
            }
        }
        return raw.sortedBy { score(it) }.distinctBy { it.url }
    }

    /** 0=1080/HD, 1=720, 2=480, 3=360, 4=lain. */
    private fun resolutionRank(label: String, url: String): Int {
        val t = "$label $url"
        return when {
            t.contains("1080") || t.contains("mp4hd") || Regex("\\bhd\\b").containsMatchIn(t) -> 0
            t.contains("720") -> 1
            t.contains("480") -> 2
            t.contains("360") -> 3
            else -> 4
        }
    }

    fun pickDefault(item: CatalogItem, episode: Episode? = null): PlayerServer? =
        preferredPlayers(item, episode).firstOrNull()

    fun isAnimeContent(item: CatalogItem, players: List<PlayerServer> = emptyList()): Boolean {
        if (item.type == "anime" || item.type == "anime-movie" || item.anime_slug != null) {
            return true
        }
        val raw = players.ifEmpty { resolvePlayers(item, null) }
        return raw.any { p ->
            val u = (p.url ?: "").lowercase()
            u.contains("wibufile") || u.contains("blogger.com") ||
                u.contains("filedon") || u.contains("mega.nz") ||
                u.contains("pixeldrain") || u.contains("anoboy") ||
                (p.server ?: "").contains("anoboy", ignoreCase = true) ||
                (p.label ?: "").contains("anoboy", ignoreCase = true)
        }
    }

    fun isDirectMedia(url: String): Boolean {
        val u = url.lowercase()
        if (EmbedResolver.isWrapperEmbed(url) ||
            u.contains("abyssplayer") || WebPlayerProxy.isCastHost(u) ||
            u.contains("turbo") || u.contains("emturbovid") || u.contains("blogger.com") ||
            u.contains("mega.nz") || u.contains("filedon.co/embed") ||
            u.contains("api.wibufile.com/embed") || u.contains("login.wibufile.com") ||
            (u.contains("pixeldrain.com/u/") && !u.contains("/api/file/"))
        ) {
            return false
        }
        if (u.contains("drive.usercontent.google.com/download") ||
            u.contains("drive.google.com/uc?")
        ) {
            return true
        }
        return u.contains(".mp4") || u.contains(".m3u8") || u.contains(".webm") ||
            u.contains("wibufile.com/video") ||
            u.contains("pixeldrain.com/api/file/") ||
            (u.contains("r2.cloudflarestorage") && (
                u.contains(".mp4") || u.contains("video") || u.contains(".m3u8") ||
                    u.contains("X-Amz-Signature") || u.contains("x-amz-signature")
                ))
    }

    fun useExoPlayer(url: String): Boolean = isDirectMedia(url)

    /**
     * Referer untuk host.
     * R2 signed URL: JANGAN kirim Referer — bisa memicu InvalidArgument Authorization.
     */
    fun refererFor(url: String): String? {
        val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull() ?: return null
        return when {
            host.contains("r2.cloudflarestorage") -> null
            host.contains("drive.usercontent.google.com") || host == "drive.google.com" -> null
            host.contains("pixeldrain") -> "https://pixeldrain.com/"
            host.contains("wibufile") -> "https://api.wibufile.com/"
            host.contains("filedon") -> "https://filedon.co/"
            host.contains("blogger") || host.contains("google") -> "https://www.blogger.com/"
            host.contains("mega.nz") -> "https://mega.nz/"
            host.contains("p2pplay") -> "https://kconaz.com/"
            host.contains("playcdn") -> "https://videonode.de/"
            host.contains("turbovid") || host.contains("emturbo") || host.contains("emturbovid") ||
                host.contains("playeriframe") || host.contains("videonode") ->
                "https://playeriframe.sbs/"
            else -> null
        }
    }
}
