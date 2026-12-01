package dev.katv.tv.data

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URL
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Feed terbaru didekrip LANGSUNG DI DEVICE dari payload sumber — tanpa VM, tanpa Frida, tanpa cron.
 *
 * Chain (reverse-engineered dari libffmpeg.so + x8.a1.m):
 *   A1.m(raw) = base64decode(raw[::-1])[::-1]  (brute-force skip 0..8 utk padding)
 *   -> cari run base64 panjang (>=500 char) = ciphertext
 *   -> AES-128-CBC decrypt (KEY/IV statis) -> 16 byte garbage + JSON + PKCS#7
 */
object FeedRepository {
    /** Sync cukup sekali per app process — jangan ulang tiap balik dari fullscreen. */
    @Volatile
    private var synced = false

    /** Reset hanya dipakai saat pull-to-refresh manual. */
    private var lastSyncAt = 0L
    fun resetSync() { synced = false; lastSyncAt = 0L }
    fun isSynced(): Boolean = synced
    private const val SRC = "https://raw.githubusercontent.com/movietrailersxxi-pixel/newalpha/main/dt/v218_alpha/%s.json"
    // Source alternatif untuk EV: repo duktek2 punya lebih banyak event (18 vs 1).
    // Tetap dinamis — di-fetch tiap sync, bukan hardcode.
    private const val SRC_EV_ALT = "https://raw.githubusercontent.com/movietrailersxxi-pixel/duktek2/main/dt/v218_alpha/EV.json"
    // Source jadwal DINAMIS (data segar, tanpa enkripsi): Nobaryu/esportex.
    // API ini di-update tiap ~200 detik & punya event hari ini (22 Nov dst).
    private const val EVENTS_API = "https://api.esportex.site/api/streams"
    // Source PPW (api.ppv.st) — 176 event, 11 kategori, starts_at/ends_at unix epoch.
    private const val PPW_API = "https://api.ppv.st/api/streams"
    // Feed Samurai hasil scrape VPS — PUBLIK di GitHub raw, auto-update via cron.
    private const val SAMURAI_FEED_URL =
        "https://raw.githubusercontent.com/DanU-R/katv-android/main/samurai_events.json"
    // Endpoint resmi Blogger (JSON, no captcha) — jadwal event paling segar.
    // Player page SamuraiTV: sumber stream LANGSUNG. Feed GitHub hanya snapshot cron,
    // jadi event baru (mis. Barcelona malam ini) tidak ada di sana dan dulu terbuang
    // total karena server kosong -> event di-skip. Sekarang app fetch player page
    // sendiri, snapshot cuma jadi fallback bila fetch gagal.
    private const val SAMURAI_PLAYER = "https://live.samuraitv.biz.id/p/%s.html"
    private const val SAMURAI_UA =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Safari/537.36"

    private const val BLOGGER_JSON =
        "https://livesmrtv.blogspot.com/feeds/posts/default?alt=json&max-results=5"
    private val KEY = hex("99ca59b508fda1da71e41bb78f1e7bca")
    private val IV = hex("c6611a2a4f843de1c65e32eab81b325f")
    private val REGIONS = listOf(
        "EV","ID","SP","AR","AU","BE","BR","CA","CN","KD","FR","IN","IT","JP","KR","KW",
        "MY","MX","PH","PT","RU","SA","SG","SK","VN","TH","GB","US","UY","RI","LO"
    ) + (0..9).map { "C$it" }

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { i ->
        s.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }

    private fun b64decode(s: String): ByteArray? = try {
        Base64.decode(s.trim(), Base64.DEFAULT)
    } catch (e: Exception) { null }

    /** A1.m(raw[skip:]) dengan brute-force skip. */
    private fun a1m(raw: String): String? {
        val r = raw.trim()
        for (skip in 0..8) {
            try {
                val sub = r.substring(skip)
                val dec = b64decode(sub.reversed()) ?: continue
                val s = String(dec, Charsets.ISO_8859_1).reversed()
                if (s.length > 100) return s
            } catch (e: Exception) { /* coba skip berikutnya */ }
        }
        return null
    }

    private fun decryptBlock(ct: ByteArray): String? {
        if (ct.size < 32 || ct.size % 16 != 0) return null
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(KEY, "AES"), IvParameterSpec(IV))
        val out = cipher.doFinal(ct)
        // 16 byte garbage di depan
        val body = out.copyOfRange(16, out.size)
        val probe = String(body, 0, minOf(120, body.size), Charsets.ISO_8859_1)
        val prefixOk = body.size >= 2 && body[0] == '{'.toByte() && body[1] == '"'.toByte()
        if (!prefixOk && !probe.contains("\"token\"")) return null
        // buang PKCS#7
        val pad = body.last().toInt() and 0xff
        val clean = if (pad in 1..16 && pad <= body.size && body.takeLast(pad).all { it == pad.toByte() })
            body.copyOfRange(0, body.size - pad) else body
        return String(clean, Charsets.UTF_8)
    }

    /** Dekrip satu payload region -> JSON string, atau null. */
    fun decryptPayload(raw: String): String? {
        val m = a1m(raw) ?: return null
        val regex = Regex("[A-Za-z0-9+/]{500,}")
        for (match in regex.findAll(m)) {
            val ct = b64decode(match.value) ?: continue
            val json = decryptBlock(ct) ?: continue
            if (json.contains("\"token\"")) return json
        }
        return null
    }

    private fun fetchUrl(url: String): String = URL(url).openConnection().let { c ->
        c.connectTimeout = 6000
        c.readTimeout = 8000
        c.setRequestProperty("Cache-Control", "no-cache")
        c.getInputStream().bufferedReader().use { it.readText() }
    }
    private fun fetch(code: String): String = fetchUrl(SRC.format(code))

    /** "2026-11-22 18:15" (WIB/UTC+7) -> epoch detik. Dipakai biar status
     *  LIVE/UPCOMING/SELESAI dihitung dari clock dengan benar. */
    private fun kickoffToEpoch(s: String): String {
        if (s.isBlank()) return ""
        return try {
            // PENTING: api.esportex.site mengirim kickoff dalam UTC, BUKAN WIB.
            // Terbukti dengan mencocokkan event yang sama di api.ppv.st (epoch asli):
            //   "Lecce vs Atalanta"  PPW=2026-11-30 17:30 UTC  EsportEx="2026-12-01 00:30"
            //   selisihnya TEPAT 7 jam untuk SEMUA event -> string EsportEx = UTC.
            // Kode lama mem-parse dengan Asia/Jakarta (+7) sehingga setiap kickoff
            // bergeser 7 jam: event yang sudah selesai tampil "LIVE" (dan gagal
            // diputar -> "Couldn't play video"), event yang akan datang tampil
            // "UPCOMING" padahal sudah mulai.
            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
            fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
            val ms = fmt.parse(s.trim())?.time ?: return ""
            (ms / 1000).toString()
        } catch (e: Exception) { "" }
    }

    /**
     * Tambahkan server alternatif SamuraiTV ke event SEGAR (PPW/EsportEx).
     * Cocokkan liga dari nama event; fallback = server beIN global (masih live).
     * Event Samurai-nya sendiri BASI dan sengaja tidak dipakai sebagai feed.
     */
    private var samuraiCache: Map<String, List<String>>? = null
    private fun samuraiServers(context: Context): Map<String, List<String>> {
        samuraiCache?.let { return it }
        val map = mutableMapOf<String, List<String>>()
        try {
            val raw = org.json.JSONObject(
                context.assets.open("samurai_servers.json").bufferedReader().use { it.readText() }
            )
            val byLeague = raw.optJSONObject("by_league")
            if (byLeague != null) {
                val keys = byLeague.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val arr = byLeague.optJSONArray(k) ?: continue
                    val urls = (0 until arr.length()).map { arr.getString(it) }
                    if (urls.isNotEmpty()) map[k.lowercase()] = urls
                }
            }
        } catch (e: Exception) { /* asset gagal -> kosong */ }
        samuraiCache = map
        return map
    }

    /** Gabungkan server Samurai (match liga) ke array servers event yang sudah ada. */
    private fun augmentServers(context: Context, row: org.json.JSONObject, eventName: String) {
        try {
            val cur = org.json.JSONArray(row.optString("servers", "[]"))
            val have = HashSet<String>()
            for (i in 0 until cur.length()) have.add(cur.getJSONObject(i).optString("url", ""))
            val pool = samuraiServers(context)
            var added = 0
            for ((league, urls) in pool) {
                if (league.isBlank()) continue
                if (!eventName.lowercase().contains(league) && !league.contains(eventName.lowercase())) continue
                for (u in urls) {
                    if (u in have || u.isBlank()) continue
                    val o = org.json.JSONObject()
                    o.put("name", "Samurai")
                    o.put("url", u)
                    cur.put(o); have.add(u); added++
                    if (added >= 4) break
                }
                if (added >= 4) break
            }
            row.put("servers", cur.toString())
        } catch (e: Exception) { /* jangan gagalkan event */ }
    }

    /**
     * Ambil jadwal PALING SEGAR dari endpoint JSON resmi Blogger (no captcha).
     * Cocokkan tombol javascript:xxx() dengan stream dari feed GitHub (by function name
     * yang gue simpan sbg "namespace" di feed). Return array event siap pakai.
     */
    /** cache fungsi -> (streams, keys) selama satu sesi sync */
    private val playerCache = HashMap<String, Pair<List<String>, Map<String, String>>>()

    /**
     * Ambil stream .m3u8/.mpd langsung dari player page SamuraiTV untuk satu nama
     * fungsi javascript (mis. "beins2"). Return null kalau halaman tidak memberi stream.
     */
    private fun resolvePlayerPage(fn: String): Pair<List<String>, Map<String, String>>? {
        playerCache[fn]?.let { return it }
        val url = SAMURAI_PLAYER.format(fn)
        val html = try {
            URL(url).openConnection().let { c ->
                c.connectTimeout = 7000
                c.readTimeout = 9000
                c.setRequestProperty("User-Agent", SAMURAI_UA)
                c.setRequestProperty("Referer", "https://livesmrtv.blogspot.com/")
                c.setRequestProperty("Cache-Control", "no-cache")
                c.getInputStream().bufferedReader().use { it.readText() }
            }
        } catch (_: Exception) {
            return null
        }
        if (html.contains("sorry/index") || html.contains("unusual traffic", true)) return null

        // === DUA VARIAN PLAYER PAGE (hasil reverse 29 Nov) ===
        // A. Shaka:  const manifestUri = "https://.../cenc.mpd";
        //            player.configure({drm:{clearKeys:{"<KID>":"<KEY>"}}})
        // B. JW:     const DEFAULT_STREAM = "https://.../channelN.m3u8";
        //            streamUrl = getQueryParam("src") || DEFAULT_STREAM
        // Regex generik saja tidak cukup: halaman JW menyimpan URL di DEFAULT_STREAM
        // (bukan atribut src), dan halaman Shaka butuh clearKeys agar DASH bisa dibuka.
        val directU = mutableListOf<String>()
        Regex("""manifestUri\s*=\s*\n?\s*"([^"]+)"""").find(html)?.let {
            directU.add(it.groupValues[1].replace("\\/", "/"))
        }
        Regex("""DEFAULT_STREAM\s*=\s*\n?\s*"([^"]+)"""").find(html)?.let {
            directU.add(it.groupValues[1].replace("\\/", "/"))
        }

        // .m3u (tanpa 8) juga dipakai sebagian server (mis. .../channel17.m3u).
        // Tanpa varian ini, event seperti "Auxerre vs Marseille" kehilangan stream
        // saat tombol lain 404, sehingga event kadang hilang dari daftar.
        val streamRe = Regex("""https?://[^\s"'<>]+?\.(?:m3u8?|mpd)(?:\?[^\s"'<>]*)?""", RegexOption.IGNORE_CASE)
        val urls = mutableListOf<String>()
        for (d in directU) {
            if (d.startsWith("http") && d !in urls) urls.add(d)
        }
        for (m in streamRe.findAll(html)) {
            var u = m.value.replace("\\/", "/")
            // buka wrapper index.php?url= / cors-proxy
            unwrap@ for (round in 0 until 3) {
                val q = Regex("[?&]url=([^&]+)").find(u)
                if (q != null) {
                    val cand = try {
                        java.net.URLDecoder.decode(q.groupValues[1], "UTF-8")
                    } catch (_: Exception) { "" }
                    if (cand.startsWith("http")) { u = cand; continue@unwrap }
                }
                val proxy = Regex("""https?://(?:cors-proxy\.[\w.-]+|[\w.-]*cors[\w.-]*)/?(https?://.+)""",
                    RegexOption.IGNORE_CASE).find(u)
                if (proxy != null) { u = proxy.groupValues[1]; continue@unwrap }
                break@unwrap
            }
            if (u.contains("googleusercontent") || u.contains("jsdelivr") || u.contains("index.php")) continue
            if (u !in urls) urls.add(u)
        }
        val keys = Regex("""["']([0-9a-fA-F]{32})["']\s*:\s*["']([0-9a-fA-F]{32})["']""")
            .findAll(html).associate { it.groupValues[1].lowercase() to it.groupValues[2].lowercase() }
        if (urls.isEmpty()) return null
        val res = urls to keys
        playerCache[fn] = res
        return res
    }

    private fun fetchBloggerLive(base: org.json.JSONArray): org.json.JSONArray {
        val out = org.json.JSONArray()
        try {
            val resp = org.json.JSONObject(fetchUrl(BLOGGER_JSON))
            val entries = resp.optJSONObject("feed")?.optJSONArray("entry") ?: return out
            // index stream dari feed GitHub: namespace = "fn1,fn2" / servers sudah ada
            val byName = HashMap<String, org.json.JSONObject>()
            for (i in 0 until base.length()) {
                val r = base.getJSONObject(i)
                val nm = r.optString("name", "").lowercase()
                byName[nm] = r
            }
            // Pre-warm TERBATAS: hanya tombol pertama dari event yang masih relevan
            // (LIVE/UPCOMING + 6 jam ke belakang). JANGAN resolve semua fungsi di HTML:
            // sumber mendeklarasikan ~500 player page, dan memfetch semuanya membuat
            // server membalas 429 Too Many Requests — hasilnya event acak hilang dan
            // jumlah event berubah tiap sync (terukur 31/42/63 pada sumber yang sama).
            try {
                val nowS = System.currentTimeMillis() / 1000
                val needFns = LinkedHashSet<String>()
                val buf = StringBuilder()
                for (e in 0 until entries.length()) {
                    buf.append(entries.getJSONObject(e).optJSONObject("content")
                        ?.optString("\$t", "") ?: "")
                }
                val all = buf.toString()
                for (b in all.split("<div class=\"kotak2").drop(1)) {
                    val tm = Regex("data-time=\"([^\"]+)\"").find(b)?.groupValues?.get(1) ?: continue
                    val start = try {
                        java.time.OffsetDateTime.parse(tm).toInstant().epochSecond
                    } catch (_: Exception) { continue }
                    if (start < nowS - 6 * 3600) continue
                    val fns = Regex("href=\"javascript:(\\w+)\\(\\);?\"").findAll(b)
                        .map { it.groupValues[1] }.take(2).toList()
                    for (f in fns) if (needFns.size < 40) needFns.add(f)
                }
                // 3 thread + jeda kecil: cukup cepat, tetap sopan terhadap server.
                val pool = java.util.concurrent.Executors.newFixedThreadPool(3)
                val jobs = needFns.map { fn ->
                    java.util.concurrent.CompletableFuture.supplyAsync({
                        Thread.sleep(120)
                        runCatching { resolvePlayerPage(fn) }.getOrNull()
                    }, pool)
                }
                jobs.forEach { runCatching { it.get(10, java.util.concurrent.TimeUnit.SECONDS) } }
                pool.shutdown()
                android.util.Log.d("KaTvFeed", "prewarm: ${needFns.size} diminta, ${playerCache.size} berhasil")
            } catch (_: Exception) { }

            for (e in 0 until entries.length()) {
                val html = entries.getJSONObject(e).optJSONObject("content")?.optString("\$t", "") ?: ""
                // PENTING: jangan split pada string literal "<div class=\"kotak2".
            // HTML asli memakai class gabungan: <div class="kotak2 modern-card" ...>
            // sehingga split literal hanya menemukan sedikit blok (terukur 2 dari 65)
            // dan mayoritas event hilang. Pakai regex pada tag pembuka.
            val starts = Regex("""<div[^>]*class="[^"]*kotak2[^"]*"""").findAll(html)
                .map { it.range.first }.toList()
            val blocks = ArrayList<String>(starts.size)
            for (i in starts.indices) {
                val end = if (i + 1 < starts.size) starts[i + 1] else html.length
                blocks.add(html.substring(starts[i], end))
            }
            for (b in blocks) {
                    val tm = Regex("data-time=\"([^\"]+)\"").find(b)?.groupValues?.get(1) ?: continue
                    val dur = Regex("data-duration=\"(\\d+)\"").find(b)?.groupValues?.get(1)?.toIntOrNull() ?: 120
                    val league = Regex("class=\"league-name\">([^<]+)").find(b)?.groupValues?.get(1)
                        ?.replace(Regex("^[^\\w\\s]+"), "")?.trim() ?: ""
                    val teams = Regex("class=\"team\">\\s*<img[^>]*>\\s*<span>([^<]+)</span>")
                        .findAll(b).map { it.groupValues[1].trim() }.toList()
                    val fns = Regex("javascript:(\\w+)\\(\\)").findAll(b).map { it.groupValues[1] }.toList()
                    val start = try {
                        java.time.OffsetDateTime.parse(tm).toInstant().epochSecond.toString()
                    } catch (_: Exception) { "" }
                    if (start.isBlank()) continue

                    // cari baris feed lama yang cocok (nama tim) buat dapet server + clearkey
                    val name = if (teams.size >= 2) teams.joinToString(" vs ") else (teams.firstOrNull() ?: league)
                    var matched: org.json.JSONObject? = null
                    for ((k, v) in byName) {
                        if (k.isBlank()) continue
                        if (k.contains(name.lowercase()) || name.lowercase().contains(k)) { matched = v; break }
                    }
                    // Fallback: cocokkan lewat NAMA FUNGSI javascript (ch1, bein1, ...) yang
                    // tersimpan di field "namespace" feed. Tanpa ini, event yang timnya beda
                    // ejaan (mis. "FC" vs "F.C.") hilang total dari daftar.
                    if (matched == null && fns.isNotEmpty()) {
                        for ((k, v) in byName) {
                            val ns = v.optString("namespace", "").lowercase()
                            if (ns.isBlank()) continue
                            if (fns.any { ns.contains(it.lowercase()) }) { matched = v; break }
                        }
                    }
                    // === STREAM: LIVE DARI SAMURAI DULU ===
                    // Snapshot GitHub sering ketinggalan (cron 1x/hari) sehingga event
                    // baru seperti Barcelona malam ini tidak punya entry -> dulu event
                    // dibuang total. Sekarang resolve langsung dari player page.
                    val liveServers = mutableListOf<String>()
                    var liveKeys: Map<String, String> = emptyMap()
                    // Batasi 4 tombol pertama: event bisa punya 7+ tombol dan fetch
                    // semua membuat sync sangat lambat (ratusan request).
                    for (fn in fns.take(4)) {
                        val r = resolvePlayerPage(fn) ?: continue
                        for (u in r.first) if (u !in liveServers) liveServers.add(u)
                        if (liveKeys.isEmpty()) liveKeys = r.second
                        if (liveServers.size >= 2) break
                    }
                    val servers = if (liveServers.isNotEmpty()) {
                        val arr = org.json.JSONArray()
                        fns.forEach { fn ->
                            if (liveServers.isNotEmpty()) {
                                val o = org.json.JSONObject()
                                o.put("name", fn)
                                o.put("url", liveServers.first())
                                if (arr.length() == 0) arr.put(o)
                            }
                        }
                        // semua stream live jadi server alternatif (failover)
                        for (u in liveServers) {
                            var dup = false
                            for (i in 0 until arr.length()) {
                                if (arr.getJSONObject(i).optString("url") == u) { dup = true; break }
                            }
                            if (!dup) {
                                val o = org.json.JSONObject()
                                o.put("name", "Samurai")
                                o.put("url", u)
                                arr.put(o)
                            }
                        }
                        arr.toString()
                    } else {
                        matched?.optString("servers", "[]") ?: "[]"
                    }
                    val arrS = try { org.json.JSONArray(servers) } catch (_: Exception) { org.json.JSONArray() }
                    if (arrS.length() == 0) continue  // benar-benar tidak ada stream -> skip
                    val row = org.json.JSONObject()
                    row.put("region", "EV"); row.put("region_name", "Events")
                    row.put("id", "blg_" + start + "_" + name.hashCode())
                    row.put("name", name); row.put("tagline", "$league | $name")
                    row.put("hls", arrS.getJSONObject(0).optString("url", ""))
                    row.put("servers", servers)
                    val ckJson = when {
                        liveKeys.isNotEmpty() -> org.json.JSONObject(liveKeys as Map<*, *>).toString()
                        else -> matched?.optString("clearkeys", "{}") ?: "{}"
                    }
                    row.put("clearkeys", ckJson)
                    row.put("logo", matched?.optString("logo", "") ?: "")
                    // .m3u dan .m3u8 dua-duanya playlist HLS (sebagian server memakai
                    // .m3u tanpa angka 8). Sebelumnya .m3u jatuh ke dash-widevine sehingga
                    // ExoPlayer salah memilih MediaSource dan stream tidak tampil.
                    val hlsUrl = row.optString("hls")
                    row.put(
                        "jenis",
                        if (hlsUrl.contains(".m3u", true)) "hls"
                        else if (hlsUrl.contains(".mpd", true)) "dash-widevine"
                        else "hls"
                    )
                    row.put("namespace", league)
                    row.put("t_stamp", start)
                    row.put("s_stamp", (start.toLong() + dur * 60).toString())
                    out.put(row)
                }
            }
        } catch (e: Exception) { /* gagal -> pakai feed GitHub apa adanya */ }
        return out
    }

    /**
     * Bangun array JSON event dari API jadwal dinamis (PPW + EsportEx).
     * Dedup by nama+jam biar event yang sama gak dobel. Return null kalau dua-duanya gagal.
     */
    private fun buildEventsJson(context: Context): String? {
        val out = org.json.JSONArray()
        val seen = mutableSetOf<String>()
        fun add(row: org.json.JSONObject) {
            // Normalisasi agresif buat dedup: "Barcelona vs. Villarreal" ==
            // "Villarreal vs Barcelona" == "Barcelona vs Villarreal".
            var n = row.optString("name").lowercase()
            n = n.replace(Regex("[.,'-]"), " ").replace(Regex("\\s+"), " ").trim()
            val tm = n.split(Regex("\\s+vs\\.?\\s+|\\s+at\\s+")).map { it.trim() }
                .filter { it.isNotBlank() }.sorted()
            val key = tm.joinToString("|")
            val ts = row.optString("t_stamp")
            val full = if (tm.size >= 2) key + "|" + ts.substring(0, minOf(10, ts.length)) else n + "|" + ts
            if (full.isNotBlank() && !seen.add(full)) return
            out.put(row)
        }

        // --- 1. EVENT = SAMURAI LANGSUNG. ---
        // Snapshot GitHub TIDAK dipakai lagi sebagai basis event: isinya hasil cron yang
        // bisa tertinggal berjam-jam, sehingga event seperti "Dep. A Coruna vs Barcelona"
        // hilang dari daftar. Tab ini murni dari livesmrtv (jadwal) + player page Samurai
        // (stream). Asset APK hanya dipakai bila jaringan mati total.
        // Catatan: tab region (ID/SP/... alias "TV Nusantara") TIDAK terpengaruh — itu
        // tetap memakai payload GitHub terenkripsi lewat jalur lain (REGIONS/SRC).
        var samuraiCount = 0

        // Jadwal PALING SEGAR langsung dari JSON endpoint Blogger (no captcha).
        // Stream dicocokkan ke feed GitHub di atas. Blogger adalah sumber jadwal terbaru,
        // jadi kalau ia menghasilkan event, PAKAI itu — jangan dibandingkan jumlahnya
        // dengan feed lama (feed lama bisa lebih banyak tapi sudah basi).
        // base = snapshot opsional (hanya untuk clearkeys/logo bila ada). Kalau kosong pun
        // jadwal + stream tetap didapat karena fetchBloggerLive() resolve langsung ke Samurai.
        val baseSnapshot = try {
            org.json.JSONArray(fetchUrl(SAMURAI_FEED_URL))
        } catch (_: Exception) {
            try {
                org.json.JSONArray(
                    context.assets.open("samurai_events.json").bufferedReader().use { it.readText() }
                )
            } catch (_: Exception) { org.json.JSONArray() }
        }
        val blogger = try {
            fetchBloggerLive(baseSnapshot)
        } catch (_: Exception) { org.json.JSONArray() }
        if (blogger.length() == 0) {
            // Fetch langsung gagal (jaringan mati / Samurai down). Pakai asset APK
            // sebagai cadangan supaya tab EVENTS tidak kosong sama sekali. Asset ini
            // TIDAK menjadi sumber utama — hanya jaring pengaman offline.
            try {
                val assetRows = org.json.JSONArray(
                    context.assets.open("samurai_events.json").bufferedReader().use { it.readText() }
                )
                for (i in 0 until assetRows.length()) {
                    val r = assetRows.getJSONObject(i)
                    if (r.optString("hls", "").isNotBlank()) {
                        add(r)
                        samuraiCount++
                    }
                }
                android.util.Log.d("KaTvFeed", "fallback asset offline: ${assetRows.length()} baris")
            } catch (_: Exception) { }
        }
        if (blogger.length() > 0) {
            // Buang baris Samurai lama, ganti dengan jadwal Blogger yang lebih segar.
            var i = out.length() - 1
            while (i >= 0) {
                if (out.getJSONObject(i).optString("id", "").startsWith("smr_")) out.remove(i)
                i--
            }
            for (i2 in 0 until blogger.length()) {
                val r = blogger.getJSONObject(i2)
                if (r.optString("hls", "").isNotBlank()) out.put(r)
            }
            samuraiCount = out.length()
        }

        // Kalau Samurai kosong — ATAU semua event Samurai sudah BASI — pakai PPW + EsportEx
        // sebagai cadangan. Jangan biarkan tab EV kosong.
        //
        // Bug lama: syaratnya cuma `samuraiCount == 0`. Snapshot Samurai berisi 22 pertandingan
        // kemarin (semua sudah selesai) tetap dianggap "cukup", sehingga fallback dinamis
        // (api.ppv.st / api.esportex.site) tidak pernah dipanggil. Semua baris basi itu lalu
        // disaring habis oleh filter waktu di ChannelRepository.loadGrid -> tab EV menampilkan
        // "No channels available" padahal ada puluhan event hidup di sumber dinamis.
        val nowSecFresh = System.currentTimeMillis() / 1000
        fun rowIsFresh(r: org.json.JSONObject): Boolean {
            val tag = r.optString("tagline", "").trim()
            if (tag.startsWith("LIVE 24/7", true)) return true
            val s = r.optString("s_stamp", "").toLongOrNull() ?: 0L
            val t = r.optString("t_stamp", "").toLongOrNull() ?: 0L
            return when {
                s > 0L -> s >= nowSecFresh - 6 * 3600
                t > 0L -> t >= nowSecFresh - 6 * 3600
                else -> false
            }
        }
        var freshSamurai = 0
        for (fi in 0 until out.length()) {
            if (rowIsFresh(out.getJSONObject(fi))) freshSamurai++
        }
        val useFallback = samuraiCount == 0 || freshSamurai == 0
        if (useFallback) {
            android.util.Log.d("KaTvFeed", "samurai basi/kosong (rows=$samuraiCount fresh=$freshSamurai) -> aktifkan PPW+EsportEx")
        }

        // --- 2. PPW (api.ppv.st) --- hanya kalau Samurai kosong
        if (useFallback) try {
            val ppw = org.json.JSONObject(fetchUrl(PPW_API))
            val cats = ppw.optJSONArray("streams")
            if (cats != null) for (i in 0 until cats.length()) {
                val cat = cats.getJSONObject(i)
                val catName = cat.optString("category", "")
                val arr = cat.optJSONArray("streams") ?: continue
                for (j in 0 until arr.length()) {
                    val s = arr.getJSONObject(j)
                    val name = s.optString("name", "")
                    val tag = s.optString("tag", "")
                    if (name.isBlank()) continue
                    val start = s.optLong("starts_at", 0)
                    val end = s.optLong("ends_at", 0)
                    val isAlways = s.optInt("always_live", 0) == 1
                    // Buang event basi: starts_at lama (>7 hari) dan bukan always_live.
                    val nowSec = System.currentTimeMillis() / 1000
                    if (!isAlways && start > 0 && start < nowSec - 7 * 86400) continue
                    if (!isAlways && start == 0L && end > 0 && end < nowSec - 7 * 86400) continue
                    val poster = s.optString("poster", "")
                    val iframe = s.optString("iframe", "")
                    val srcTag = s.optString("source_tag", "")
                    // Semua server: substreams (jika ada) + stream utama.
                    val servers = org.json.JSONArray()
                    if (iframe.isNotBlank()) {
                        val o = org.json.JSONObject(); o.put("name", srcTag.ifBlank { "HD" }); o.put("url", iframe); servers.put(o)
                    }
                    val subs = s.optJSONArray("substreams")
                    if (subs != null) for (k in 0 until subs.length()) {
                        val sub = subs.getJSONObject(k)
                        val u = sub.optString("iframe", "")
                        if (u.isBlank() || u == iframe) continue
                        val o = org.json.JSONObject(); o.put("name", sub.optString("source_tag", "SD")); o.put("url", u); servers.put(o)
                    }
                    val tStr = if (start > 0 && !isAlways) (start).toString() else ""
                    val sStr = if (end > 0 && !isAlways) (end).toString() else ""
                    // tagline = "<jam WIB> - <nama>". always_live pakai label
                    // "LIVE 24/7" (starts_at mereka bisa basi/Januari tapi tetap 24/7).
                    val jam = when {
                        isAlways -> "LIVE 24/7"
                        start > 0 -> epochToWib(start)
                        else -> "LIVE"
                    }
                    val row = org.json.JSONObject()
                    row.put("region", "EV")
                    row.put("region_name", "Events")
                    row.put("id", "ppw_" + s.optInt("id", j) + "_" + i)
                    row.put("name", name)
                    row.put("tagline", "$jam - $name")
                    row.put("hls", iframe)
                    row.put("servers", servers.toString())
                    row.put("logo", poster)
                    row.put("jenis", "hls")
                    row.put("namespace", if (tag.isNotBlank()) tag else catName)
                    row.put("subtitle", srcTag)
                    row.put("t_stamp", tStr)
                    row.put("s_stamp", sStr)
                    augmentServers(context, row, name + " " + tag + " " + catName)
                    add(row)
                }
            }
        } catch (e: Exception) { /* PPW gagal -> coba esportex */ }

        // --- 3. EsportEx --- hanya kalau Samurai kosong
        if (useFallback) try {
            val api = org.json.JSONObject(fetchUrl(EVENTS_API))
            val cats = api.keys()
            while (cats.hasNext()) {
                val cat = cats.next()
                if (cat == "success" || cat == "timestamp" || cat == "READ_ME") continue
                val arr = api.optJSONArray(cat) ?: continue
                for (i in 0 until arr.length()) {
                    val e = arr.getJSONObject(i)
                    val tag = e.optString("tag", "")
                    val kickoff = e.optString("kickoff", "")
                    if (tag.isBlank() || kickoff.isBlank()) continue
                    val iframes = e.optJSONArray("iframes")
                    var stream = ""
                    val servers = org.json.JSONArray()
                    if (iframes != null) for (k in 0 until iframes.length()) {
                        val fr = iframes.getJSONObject(k)
                        val u = fr.optString("url", "")
                        if (u.isBlank()) continue
                        if (k == 0) stream = u
                        val o = org.json.JSONObject(); o.put("name", fr.optString("server", "Server ${k + 1}")); o.put("url", u); servers.put(o)
                    }
                    val row = org.json.JSONObject()
                    row.put("region", "EV")
                    row.put("region_name", "Events")
                    row.put("id", e.optString("slug", "esx_$i"))
                    row.put("name", tag)
                    // kickoff dari API = UTC. Jangan tempel "WIB" ke string mentah
                    // (itu bikin jam tampil salah 7 jam); konversi epoch -> WIB.
                    val koEpoch = kickoffToEpoch(kickoff).toLongOrNull() ?: 0L
                    val jamWib = if (koEpoch > 0L) epochToWib(koEpoch) else "LIVE"
                    row.put("tagline", "$jamWib - $tag")
                    row.put("hls", stream)
                    row.put("servers", servers.toString())
                    row.put("logo", e.optString("poster", ""))
                    row.put("jenis", "hls")
                    row.put("namespace", e.optString("league", cat))
                    row.put("t_stamp", kickoffToEpoch(kickoff))
                    row.put("s_stamp", kickoffToEpoch(e.optString("endTime", "")))
                    augmentServers(context, row, tag + " " + e.optString("league", "") + " " + cat)
                    add(row)
                }
            }
        } catch (e: Exception) { /* esportex gagal */ }

        return if (out.length() > 0) out.toString() else null
    }

    /** epoch detik -> "22 Nov 21:00 WIB" */
    private fun epochToWib(epochSec: Long): String = try {
        java.text.SimpleDateFormat("d MMM HH:mm 'WIB'", java.util.Locale("id", "ID"))
            .apply { timeZone = java.util.TimeZone.getTimeZone("Asia/Jakarta") }
            .format(java.util.Date(epochSec * 1000))
    } catch (e: Exception) { "LIVE" }

    /**
     * Fetch + dekrip semua region, tulis channels.json ke cache app.
     * @return jumlah channel, atau -1 kalau gagal total.
     */
    suspend fun syncFeed(context: Context): Int = withContext(Dispatchers.IO) {
        // Sebelumnya "sekali per proses" membuat event baru tidak pernah masuk kalau
        // app dibiarkan terbuka berjam-jam. Sekarang sync diulang bila hasil terakhir
        // lebih tua dari 10 menit.
        if (synced && System.currentTimeMillis() - lastSyncAt < 10 * 60_000L) {
            return@withContext -2
        }
        val rows = StringBuilder("[")
        var count = 0
        val fields = arrayOf("region","region_name","id","name","tagline","hls","logo","jenis",
            "is_live","is_movie","premium","subtitle","namespace","alpha_2_code","country_name",
            "t_stamp","s_stamp","header_iptv","header_license","url_license","fake_event","servers","clearkeys")
        // EVENTS (EV): SamuraiTV + 2 API jadwal dinamis (PPW + EsportEx), dedup.
        // BitTV EV.json sudah basi -> dipakai hanya sbg fallback terakhir.
        val eventsJson = buildEventsJson(context)
        if (eventsJson != null) {
            val arr = org.json.JSONArray(eventsJson)
            for (i in 0 until arr.length()) {
                if (count > 0) rows.append(',')
                rows.append(arr.getJSONObject(i).toString())
                count++
            }
        } else {
            // Fallback: source BitTV lama (newalpha + duktek2)
            val payloads = mutableListOf<String>()
            decryptPayload(fetch("EV"))?.let { payloads.add(it) }
            try { decryptPayload(fetchUrl(SRC_EV_ALT))?.let { payloads.add(it) } } catch (e: Exception) {}
            val seenIds = mutableSetOf<String>()
            for (json in payloads) {
                val obj = org.json.JSONObject(json)
                val arr = obj.optJSONArray("info") ?: continue
                val regionName = obj.optString("country_name", "")
                for (i in 0 until arr.length()) {
                    val ch = arr.getJSONObject(i)
                    val chId = ch.optString("id", "")
                    if (chId.isNotBlank() && !seenIds.add(chId)) continue
                    if (count > 0) rows.append(',')
                    val sb = StringBuilder("{")
                    fields.forEachIndexed { fi, f ->
                        if (fi > 0) sb.append(',')
                        val v = when (f) {
                            "region" -> "EV"
                            "region_name" -> regionName
                            "logo" -> ch.optString("image", "")
                            else -> ch.optString(f, "")
                        }
                        sb.append(org.json.JSONObject.quote(f)).append(':')
                        sb.append(org.json.JSONObject.quote(v))
                    }
                    sb.append('}')
                    rows.append(sb)
                    count++
                }
            }
        }

        // === TAB REGION (ID/SP/… = "TV Nusantara" dkk) ===
        // Ini SATU-SATUNYA bagian yang masih bergantung pada repo GitHub payload
        // terenkripsi (SRC). Event TIDAK lewat sini: EV dibangun di blok eventsJson
        // di atas dari livesmrtv + player page Samurai, sehingga matinya VPS/cron
        // tidak membuat tab EVENT kosong atau basi.
        for (code in REGIONS) {
            if (code == "EV") continue  // EV sudah ditangani di atas
            try {
                val json = decryptPayload(fetch(code)) ?: continue
                val obj = org.json.JSONObject(json)
                val arr = obj.optJSONArray("info") ?: continue
                val regionName = obj.optString("country_name", "")
                for (i in 0 until arr.length()) {
                    val ch = arr.getJSONObject(i)
                    if (count > 0) rows.append(',')
                    val sb = StringBuilder("{")
                    fields.forEachIndexed { fi, f ->
                        if (fi > 0) sb.append(',')
                        val v = when (f) {
                            "region" -> code
                            "region_name" -> regionName
                            "logo" -> ch.optString("image", "")
                            else -> ch.optString(f, "")
                        }
                        sb.append(org.json.JSONObject.quote(f)).append(':')
                        sb.append(org.json.JSONObject.quote(v))
                    }
                    sb.append('}')
                    rows.append(sb)
                    count++
                }
            } catch (e: Exception) { /* region gagal -> lewati */ }
        }
        rows.append(']')
        if (count > 100) {
            File(context.filesDir, "channels.json").writeText(rows.toString())
            // Tandai versi cache supaya readSource() tahu data ini milik build sekarang.
            try {
                val vName = context.packageManager
                    .getPackageInfo(context.packageName, 0).versionName ?: "?"
                val assetLen = try {
                    context.assets.openFd("channels.json").length
                } catch (_: Exception) { 0L }
                File(context.filesDir, "cache_version.txt").writeText("$vName|$assetLen")
            } catch (_: Exception) { }
            synced = true
            lastSyncAt = System.currentTimeMillis()
            count
        } else -1
    }
}
