package com.vdl.app

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

object Engine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ready = CompletableDeferred<Unit>()
    val tasks = MutableStateFlow<List<Task>>(emptyList())
    val state = MutableStateFlow(0) // 0 = تجهيز، 1 = جاهز، 2 = فشل
    var initError = ""
    private lateinit var appCtx: Application
    private var updated = false
    private val clients = listOf<String?>(null, "android_vr", "tv", "web_safari", "mweb")

    private val ttClients = listOf<String?>(null, "tt_ua", "tt_api")
    private const val MOBILE_UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private fun isTt(u: String) = Regex("tiktok\\.com").containsMatchIn(u)

    /** يضبط خيارات yt-dlp حسب المحاولة: عميل يوتيوب أو بدائل تيك توك */
    private fun applyClient(r: YoutubeDLRequest, c: String?) {
        when {
            c == null -> {}
            c == "tt_ua" -> r.addOption("--add-header", "User-Agent:$MOBILE_UA")
            c == "tt_api" -> {
                r.addOption("--add-header", "User-Agent:$MOBILE_UA")
                r.addOption("--extractor-args", "tiktok:api_hostname=api22-normal-c-alisg.tiktokv.com")
            }
            else -> r.addOption("--extractor-args", "youtube:player_client=$c")
        }
    }

    /** يحوّل روابط تيك توك القصيرة (vt/vm/t) إلى الرابط الكامل للفيديو */
    private fun resolveShort(u: String): String {
        val uri = Uri.parse(u)
        val host = uri.host ?: return u
        val short = host == "vt.tiktok.com" || host == "vm.tiktok.com" || (host.endsWith("tiktok.com") && (uri.path ?: "").startsWith("/t/"))
        if (!short) return u
        return try {
            val con = URL(u).openConnection() as HttpURLConnection
            con.instanceFollowRedirects = true
            con.connectTimeout = 6000
            con.readTimeout = 6000
            con.setRequestProperty("User-Agent", MOBILE_UA)
            con.responseCode
            val f = con.url.toString()
            con.disconnect()
            if (f.contains("/video/") || f.contains("/photo/")) f.substringBefore('?') else u
        } catch (e: Throwable) { u }
    }

    private fun isYt(u: String) = Regex("youtube\\.com|youtu\\.be|youtube-nocookie\\.com").containsMatchIn(u)

    private fun addCookies(r: YoutubeDLRequest, c: String?) {
        val f = File(appCtx.filesDir, "cookies.txt")
        if (f.exists() && (c == null || c in setOf("web_safari", "mweb", "tv"))) r.addOption("--cookies", f.absolutePath)
    }

    fun saveCookies(ctx: Context): Int {
        val cm = android.webkit.CookieManager.getInstance()
        cm.flush()
        val exp = System.currentTimeMillis() / 1000 + 31536000
        val seen = HashSet<String>()
        val sb = StringBuilder("# Netscape HTTP Cookie File\n")
        for ((url, dom) in listOf("https://www.youtube.com" to ".youtube.com", "https://accounts.google.com" to ".google.com", "https://www.google.com" to ".google.com")) {
            cm.getCookie(url)?.split(";")?.forEach { kv ->
                val t = kv.trim()
                val i = t.indexOf('=')
                if (i > 0 && seen.add(dom + t.substring(0, i)))
                    sb.append("$dom\tTRUE\t/\tTRUE\t$exp\t${t.substring(0, i)}\t${t.substring(i + 1)}\n")
            }
        }
        val f = File(ctx.filesDir, "cookies.txt")
        if (!sb.contains("\tSID\t") && !sb.contains("\t__Secure-3PSID\t")) { f.delete(); return 0 }
        f.writeText(sb.toString())
        return seen.size
    }

    fun clearCookies(ctx: Context) { File(ctx.filesDir, "cookies.txt").delete() }

    private fun retriable(e: Throwable): Boolean {
        val m = (e.message ?: "").lowercase()
        return listOf("sign in", "not a bot", "po token", "http error 403", "format is not available", "unavailable", "confirm your age", "429")
            .any { it in m }
    }

    private suspend fun <T> withClients(url: String, stop: () -> Boolean = { false }, block: (String?) -> T): T {
        var last: Throwable? = null
        for (round in 0..1) {
            for (c in if (isYt(url)) clients else if (isTt(url)) ttClients else listOf<String?>(null)) {
                try { return block(c) } catch (e: Throwable) { last = e; if (stop() || !retriable(e)) throw e }
            }
            if (round == 0 && isYt(url) && !updated) { updated = true; doUpdate(appCtx) } else break
        }
        throw last ?: IllegalStateException("فشل غير معروف")
    }

    fun init(app: Application) {
        appCtx = app
        scope.launch {
            try {
                YoutubeDL.getInstance().init(app)
                FFmpeg.getInstance().init(app)
                if (online(app)) withTimeoutOrNull(25_000) { doUpdate(app) }
                state.value = 1
                ready.complete(Unit)
            } catch (e: Throwable) {
                initError = e.message ?: e.toString()
                state.value = 2
                ready.completeExceptionally(e)
            }
        }
    }

    fun online(ctx: Context): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val c = cm.getNetworkCapabilities(cm.activeNetwork)
        return c?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    /** المساحة الحرة على الهاتف بالبايت */
    fun freeBytes(ctx: Context): Long = (ctx.getExternalFilesDir(null) ?: ctx.cacheDir).usableSpace

    // ───────────── تحليل الرابط + حساب حجم كل جودة ─────────────

    private fun JSONObject.sizeInfo(dur: Long): Pair<Long, Boolean> {
        val exact = optLong("filesize", 0L)
        if (exact > 0) return exact to false
        val ap = optLong("filesize_approx", 0L)
        if (ap > 0) return ap to true
        var rate = optDouble("tbr", Double.NaN)
        if (rate.isNaN() || rate <= 0) rate = optDouble("vbr", Double.NaN)
        if (rate.isNaN() || rate <= 0) rate = optDouble("abr", Double.NaN)
        if (!rate.isNaN() && rate > 0 && dur > 0) return (rate * 1000 / 8 * dur).toLong() to true
        return 0L to true
    }

    /** المدة بالثواني: من duration ثم duration_string ثم استنتاجًا من (الحجم ÷ معدل البت) */
    private fun findDuration(e: JSONObject, j: JSONObject, fs: JSONArray?): Long {
        for (o in listOf(e, j)) {
            val d = o.optDouble("duration", 0.0)
            if (!d.isNaN() && d > 0) return d.toLong()
        }
        for (o in listOf(e, j)) {
            val str = o.optString("duration_string", "")
            if (str.isNotBlank() && str != "null") {
                val raw = str.split(":")
                val nums = raw.mapNotNull { it.trim().toLongOrNull() }
                if (nums.isNotEmpty() && nums.size == raw.size) return nums.fold(0L) { acc, x -> acc * 60 + x }
            }
        }
        if (fs != null) for (k in 0 until fs.length()) {
            val f = fs.optJSONObject(k) ?: continue
            val size = maxOf(f.optLong("filesize", 0L), f.optLong("filesize_approx", 0L))
            val tbr = f.optDouble("tbr", Double.NaN)
            if (size > 0 && !tbr.isNaN() && tbr > 0) return (size * 8 / (tbr * 1000)).toLong()
        }
        return 0L
    }

    private class Cand(
        val q: Int, var bytes: Long, var approx: Boolean, val needsAudio: Boolean,
        val score: Int, val rate: Double, val url: String, val headers: Map<String, String>, val http: Boolean, var src: String = ""
    )

    private val candOrder = compareBy<Cand>({ it.score }, { it.rate }, { it.bytes })

    /** متوسط معدل البت (kbps) كتقدير أخير لو الموقع ما أعطانا أي معلومة عن الحجم */
    private fun guessKbps(q: Int): Long = when {
        q >= 4300 -> 40000L
        q >= 2100 -> 18000L
        q >= 1400 -> 9000L
        q >= 1000 -> 4500L
        q >= 700 -> 2500L
        q >= 450 -> 1200L
        q >= 300 -> 700L
        q >= 220 -> 400L
        else -> 200L
    }

    /** يسأل السيرفر عن الحجم الحقيقي (HEAD ثم Range) — يعمل مع روابط http المباشرة فقط */
    private fun probeSize(c: Cand): Long {
        if (!c.http || c.url.isBlank()) return 0L
        fun conn(method: String, range: Boolean): HttpURLConnection {
            val con = URL(c.url).openConnection() as HttpURLConnection
            con.requestMethod = method
            con.connectTimeout = 5000
            con.readTimeout = 5000
            con.instanceFollowRedirects = true
            c.headers.forEach { (k, v) -> if (!k.equals("Accept-Encoding", true)) con.setRequestProperty(k, v) }
            if (range) con.setRequestProperty("Range", "bytes=0-0")
            return con
        }
        try {
            val h = conn("HEAD", false)
            val code = h.responseCode
            val len = h.contentLengthLong
            h.disconnect()
            if (code in 200..299 && len > 0) return len
        } catch (e: Throwable) { }
        return try {
            val g = conn("GET", true)
            val cr = g.getHeaderField("Content-Range")
            g.disconnect()
            cr?.substringAfter('/', "")?.trim()?.toLongOrNull() ?: 0L
        } catch (e: Throwable) { 0L }
    }

    suspend fun analyze(url0: String): Info = withContext(Dispatchers.IO) {
        ready.await()
        val url = resolveShort(url0)
        val out = withClients(url) { c ->
            val r = YoutubeDLRequest(url)
            r.addOption("--dump-single-json")
            r.addOption("--no-playlist")
            r.addOption("--playlist-items", "1")
            r.addOption("--no-warnings")
            applyClient(r, c)
            addCookies(r, c)
            YoutubeDL.getInstance().execute(r).out
        }
        val line = out.lineSequence().firstOrNull { it.trimStart().startsWith("{") }
            ?: throw IllegalStateException("لم يتم العثور على معلومات الفيديو.")
        val j = JSONObject(line)
        val e = if (j.optString("_type") == "playlist") j.optJSONArray("entries")?.optJSONObject(0) ?: j else j
        val fs = e.optJSONArray("formats")
        val dur = findDuration(e, j, fs)

        val vids = HashMap<Int, MutableList<Cand>>()
        val auds = ArrayList<Cand>()
        var hasVideo = fs == null || fs.length() == 0
        if (fs != null) for (k in 0 until fs.length()) {
            val f = fs.optJSONObject(k) ?: continue
            val v = f.optString("vcodec", "")
            val a = f.optString("acodec", "")
            val hasA = a != "none" && a.isNotBlank()
            val w = f.optInt("width", 0)
            val h = f.optInt("height", 0)
            val q = if (w > 0 && h > 0) minOf(w, h) else h
            val (bytes, approx) = f.sizeInfo(dur)
            val hdr = HashMap<String, String>()
            f.optJSONObject("http_headers")?.let { o -> o.keys().forEach { key -> hdr[key] = o.optString(key) } }
            val src = when {
                f.optLong("filesize", 0L) > 0 -> "api"
                f.optLong("filesize_approx", 0L) > 0 -> "approx"
                bytes > 0 -> "bitrate"
                else -> "none"
            }
            val http = f.optString("protocol").let { it == "https" || it == "http" }
            val furl = f.optString("url").takeIf { it != "null" } ?: ""
            if (v != "none") {
                hasVideo = true
                if (q > 0) {
                    val score = (if (v.startsWith("avc1")) 2 else 0) + (if (f.optString("ext") == "mp4") 1 else 0)
                    val tbr = f.optDouble("tbr", 0.0).let { if (it.isNaN()) 0.0 else it }
                    vids.getOrPut(q) { ArrayList() }.add(Cand(q, bytes, approx, a == "none", score, tbr, furl, hdr, http, src))
                }
            } else if (hasA) {
                val score = if (a.startsWith("mp4a")) 2 else 0
                val abr = f.optDouble("abr", f.optDouble("tbr", 0.0)).let { if (it.isNaN()) 0.0 else it }
                auds.add(Cand(0, bytes, approx, false, score, abr, furl, hdr, http, src))
            }
        }

        val vBest = vids.mapValues { (_, l) -> l.maxWithOrNull(candOrder)!! }
        val aBest = auds.maxWithOrNull(candOrder)

        // 1) الحجم الحقيقي من السيرفر لكل جودة (بالتوازي) بدل التقدير
        coroutineScope {
            (vBest.values + listOfNotNull(aBest)).filter { it.bytes <= 0 || it.approx }.map { cd ->
                async { val n = probeSize(cd); if (n > 0) { cd.bytes = n; cd.approx = false; cd.src = "server" }; Unit }
            }.awaitAll()
        }
        // 2) لو لسه مجهول: حجم صيغة أخرى بنفس الجودة
        for ((q, l) in vids) {
            val b = vBest.getValue(q)
            if (b.bytes <= 0) l.filter { it.bytes > 0 }.maxWithOrNull(candOrder)?.let { b.bytes = it.bytes; b.approx = true; b.src = "same-quality" }
        }
        // 3) آخر حل: تقدير من المدة ومتوسط معدل البت للجودة
        if (dur > 0) for (b in vBest.values) if (b.bytes <= 0) { b.bytes = guessKbps(b.q) * 1000 / 8 * dur; b.approx = true; b.src = "guess" }

        val aBytes = if (aBest != null && aBest.bytes > 0) aBest.bytes else dur * 16_000L
        val aApprox = aBest == null || aBest.approx || aBest.bytes <= 0

        val opts = vBest.values.sortedByDescending { it.q }.map {
            val total = if (it.bytes > 0) it.bytes + (if (it.needsAudio) aBytes else 0L) else 0L
            QOpt(it.q, total, it.approx || (it.needsAudio && aApprox), it.needsAudio)
        }

        val report = buildString {
            appendLine("site=" + Uri.parse(url).host + " extractor=" + e.optString("extractor_key"))
            appendLine("duration=" + dur + "s formats=" + (fs?.length() ?: 0) + " videoQualities=" + vids.size + " audioFormats=" + auds.size)
            vBest.values.sortedByDescending { it.q }.forEach {
                appendLine(it.q.toString() + "p: " + it.bytes + " B src=" + it.src + " needsAudio=" + it.needsAudio + " http=" + it.http)
            }
            appendLine("audio: " + (aBest?.bytes ?: 0L) + " B src=" + (aBest?.src ?: "none") + " used=" + aBytes + " mp3Est=" + (dur * 245_000L / 8))
        }

        fun s(key: String) = e.optString(key).takeIf { it.isNotBlank() && it != "null" }
        Info(
            url = url,
            title = s("title") ?: url,
            thumb = s("thumbnail")?.takeIf { it.startsWith("http") },
            by = s("uploader") ?: "",
            dur = dur,
            site = Uri.parse(url).host?.removePrefix("www.")?.removePrefix("m.") ?: "",
            opts = opts,
            audioBytes = aBytes, audioApprox = aApprox,
            hasVideo = hasVideo,
            report = report
        )
    }

    // ───────────── التنزيل ─────────────

    private fun upd(id: String, f: (Task) -> Task) = tasks.update { l -> l.map { if (it.id == id) f(it) else it } }
    private fun Context.nm() = getSystemService(NotificationManager::class.java)

    fun notif(c: Context, text: String, p: Int = -1, ongoing: Boolean = true, open: Intent? = null): Notification {
        val intent = open ?: Intent(c, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pi = PendingIntent.getActivity(
            c, if (open == null) 0 else text.hashCode(), intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(c, "dl")
            .setSmallIcon(if (ongoing) android.R.drawable.stat_sys_download else android.R.drawable.stat_sys_download_done)
            .setContentTitle(if (ongoing) "جارٍ التحميل" else "اكتمل التحميل ✅")
            .setContentText(text)
            .setContentIntent(pi)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .apply { if (ongoing) setProgress(100, p.coerceAtLeast(0), p < 0) }
            .build()
    }

    private val pctRe = Regex("""\[download]\s+(\d+(?:\.\d+)?)%""")
    private val speedRe = Regex("""at\s+(\S+/s)""")
    private val etaRe = Regex("""ETA\s+(\S+)""")

    fun download(ctx: Context, req: Req) {
        val app = ctx.applicationContext
        val i = req.info
        val id = UUID.randomUUID().toString()
        val opt = if (req.audio) null else (req.q?.let { q -> i.opts.firstOrNull { it.q == q } } ?: i.opts.firstOrNull())
        val quality = opt?.q ?: req.q
        val label = when {
            req.audio -> "صوت " + req.afmt.uppercase()
            quality != null -> qLabel(quality)
            else -> "الأفضل"
        }
        val total = when {
            req.audio -> if (req.afmt == "mp3") i.mp3Bytes() else i.audioBytes
            else -> opt?.bytes ?: 0L
        }
        tasks.update { it + Task(id, i.title, i.thumb, label, req, total = total) }
        ContextCompat.startForegroundService(app, Intent(app, KeepAlive::class.java))

        scope.launch {
            val dir = File(app.getExternalFilesDir(null) ?: app.cacheDir, "tmp/$id").apply { mkdirs() }
            try {
                ready.await()
                // نحتاج مساحة للملف المؤقت + نسخته النهائية
                if (total > 0 && dir.usableSpace < total * 2.1) throw NoSpace(total, dir.usableSpace)

                val stages = if (req.audio) 1 else if (opt?.needsAudio ?: true) 2 else 1
                withClients(i.url, { tasks.value.firstOrNull { it.id == id }?.st == St.CANCELED }) { c ->
                    val r = YoutubeDLRequest(i.url)
                    r.addOption("--no-playlist")
                    r.addOption("--playlist-items", "1")
                    r.addOption("--no-mtime")
                    r.addOption("--newline")
                    applyClient(r, c)
                    addCookies(r, c)
                    r.addOption("--retries", "5")
                    r.addOption("-N", "4")
                    if (req.audio) {
                        r.addOption("-o", dir.absolutePath + "/%(title).80s.%(ext)s")
                        r.addOption("-f", if (req.afmt == "m4a") "ba[ext=m4a]/ba/b" else "ba/b")
                        r.addOption("-x")
                        r.addOption("--audio-format", req.afmt)
                        r.addOption("--audio-quality", "0")
                        r.addOption("--embed-metadata")
                    } else {
                        r.addOption("-o", dir.absolutePath + "/%(title).80s [$label].%(ext)s")
                        r.addOption("-f", "bv*+ba/b")
                        r.addOption("-S", (if (quality != null) "res:$quality," else "res,") + "vcodec:h264,acodec:aac")
                        r.addOption("--merge-output-format", "mp4")
                    }

                    var dests = 0
                    var lastP = -1f
                    var lastSpeed = ""
                    YoutubeDL.getInstance().execute(r, id) { _, _, line ->
                        when {
                            line.contains("Destination:") -> dests++
                            line.startsWith("[Merger]") || line.startsWith("[VideoRemuxer]") ->
                                upd(id) { if (it.st == St.RUNNING) it.copy(phase = "جارٍ دمج الصوت والفيديو…", speed = "", eta = "") else it }
                            line.startsWith("[ExtractAudio]") ->
                                upd(id) { if (it.st == St.RUNNING) it.copy(phase = "جارٍ تحويل الصوت…", speed = "", eta = "") else it }
                        }
                        val m = pctRe.find(line)
                        if (m != null) {
                            val pct = m.groupValues[1].toFloat().coerceIn(0f, 100f)
                            val done = (dests - 1).coerceIn(0, stages - 1)
                            val overall = ((done * 100f + pct) / stages).coerceAtMost(99f)
                            val sp = speedRe.find(line)?.groupValues?.get(1).orEmpty()
                            val eta = etaRe.find(line)?.groupValues?.get(1).orEmpty()
                            if (overall - lastP >= 0.5f || sp != lastSpeed) {
                                lastP = overall; lastSpeed = sp
                                upd(id) {
                                    if (it.st == St.RUNNING) it.copy(p = maxOf(it.p, overall), speed = sp, eta = eta, phase = "جارٍ التنزيل") else it
                                }
                                app.nm().notify(1, notif(app, "${i.title} • ${overall.toInt()}%" + (if (sp.isNotEmpty()) " • $sp" else ""), overall.toInt()))
                            }
                        }
                    }
                }
                if (tasks.value.firstOrNull { it.id == id }?.st == St.CANCELED) return@launch
                upd(id) { it.copy(p = 100f, speed = "", eta = "", phase = "جارٍ الحفظ في مجلد التنزيلات…") }

                val skip = setOf("part", "ytdl", "temp", "json", "jpg", "jpeg", "webp", "png", "vtt", "srt")
                val f = dir.listFiles()?.filter { it.isFile && it.extension.lowercase() !in skip }
                    ?.maxByOrNull { it.length() }
                    ?: throw IllegalStateException("لم يتم العثور على الملف الناتج.")
                val size = f.length()
                val (uri, mime) = save(app, f)
                val thumb = fetchThumb(app, i.thumb, id) ?: i.thumb

                // حفظ في الذاكرة الداخلية ثم إزالة المهمة من قائمة "قيد التنزيل"
                Store.add(Item(id, i.title, thumb, uri.toString(), mime, size, label, req.audio, i.dur, System.currentTimeMillis(), i.site))
                tasks.update { l -> l.filterNot { it.id == id } }

                val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                app.nm().notify(id.hashCode(), notif(app, "${i.title} • ${fmtSize(size)}", ongoing = false, open = view))
            } catch (e: Throwable) {
                upd(id) { if (it.st == St.CANCELED) it else it.copy(st = St.ERROR, msg = friendly(e), speed = "", eta = "") }
            } finally {
                dir.deleteRecursively()
                if (tasks.value.none { it.st == St.RUNNING }) app.stopService(Intent(app, KeepAlive::class.java))
            }
        }
    }

    fun cancel(id: String) {
        upd(id) { it.copy(st = St.CANCELED, msg = "أُلغي", speed = "", eta = "") }
        scope.launch { YoutubeDL.getInstance().destroyProcessById(id) }
    }

    fun retry(ctx: Context, id: String) {
        val t = tasks.value.firstOrNull { it.id == id } ?: return
        remove(id)
        download(ctx, t.req)
    }

    fun remove(id: String) = tasks.update { l -> l.filterNot { it.id == id } }

    private fun mimeOf(e: String) = when (e.lowercase()) {
        "mp4" -> "video/mp4"; "mkv" -> "video/x-matroska"; "webm" -> "video/webm"
        "mp3" -> "audio/mpeg"; "m4a" -> "audio/mp4"; "opus", "ogg" -> "audio/ogg"
        else -> "application/octet-stream"
    }

    private fun save(ctx: Context, f: File): Pair<Uri, String> {
        val mime = mimeOf(f.extension)
        val res = ctx.contentResolver
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = res.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
            ?: throw IllegalStateException("تعذّر إنشاء الملف في مجلد التنزيلات.")
        try {
            res.openOutputStream(uri)!!.use { o -> f.inputStream().use { it.copyTo(o) } }
        } catch (e: Throwable) {
            try { res.delete(uri, null, null) } catch (_: Throwable) { }
            throw e
        }
        val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        res.update(uri, done, null, null)
        return uri to mime
    }

    /** نسخة محلية من الصورة المصغّرة لتظهر في المكتبة حتى بدون إنترنت */
    private fun fetchThumb(ctx: Context, url: String?, id: String): String? {
        if (url == null) return null
        return try {
            val dir = File(ctx.filesDir, "thumbs").apply { mkdirs() }
            val f = File(dir, "$id.img")
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 8000
            c.readTimeout = 8000
            c.inputStream.use { ins -> f.outputStream().use { ins.copyTo(it) } }
            if (f.length() > 0) f.absolutePath else { f.delete(); null }
        } catch (e: Throwable) { null }
    }

    var lastRaw = ""

    fun friendly(e: Throwable): String {
        if (e is NoSpace) return "لا توجد مساحة كافية: المطلوب ~${fmtSize(e.need * 2)} والمتاح ${fmtSize(e.free)}."
        val raw = e.message ?: ""
        lastRaw = raw
        val m = raw.lowercase()
        val tail = raw.lines().lastOrNull { it.isNotBlank() }?.take(140) ?: ""
        return when {
            "unsupported url" in m -> "الرابط غير مدعوم أو لا يحتوي على فيديو."
            "private video" in m -> "الفيديو خاص ولا يمكن تحميله."
            "sign in" in m || "not a bot" in m || "po token" in m ->
                "يوتيوب رفض الطلب (فحص الحماية). جرّب مرة أخرى بعد دقيقة، أو بدّل الشبكة (واي فاي/بيانات).\n(" + tail + ")"
            "http error 403" in m || "forbidden" in m ->
                "الموقع (مثل تيك توك) رفض الطلب 403. جرّب: ⟳ تحديث المحرّك، ثم افتح الرابط في المتصفح وانسخ الرابط الكامل، أو بدّل الشبكة (واي فاي ↔ بيانات)."
            "log in" in m || "login" in m || "cookies" in m -> "هذا الموقع يطلب تسجيل دخول، ولا يمكن التحميل منه بدون حساب."
            "unable to resolve host" in m || "network is unreachable" in m || "timed out" in m || "connection" in m ->
                "تعذّر الاتصال بالإنترنت. تأكد من الاتصال وأعد المحاولة."
            "geo" in m && "restrict" in m || "not available in your country" in m -> "الفيديو غير متاح في بلدك."
            "no space" in m -> "لا توجد مساحة كافية على الجهاز."
            else -> "حدث خطأ: " + (raw.lines().lastOrNull { it.isNotBlank() }?.take(160) ?: "غير معروف") +
                "\nجرّب تحديث المحرّك من زر ⟳ بالأعلى."
        }
    }

    suspend fun update(ctx: Context): String {
        try { ready.await() } catch (e: Throwable) { return friendly(e) }
        return doUpdate(ctx)
    }

    private suspend fun doUpdate(ctx: Context): String = withContext(Dispatchers.IO) {
        try {
            val yd = YoutubeDL.getInstance()
            val m = yd.javaClass.methods.filter { it.name == "updateYoutubeDL" }.maxByOrNull { it.parameterCount }
                ?: return@withContext "ميزة التحديث غير متاحة في هذا الإصدار."
            val a = arrayOfNulls<Any>(m.parameterCount)
            a[0] = ctx.applicationContext
            if (a.size > 1) a[1] = channel(m.parameterTypes[1])
            val r = m.invoke(yd, *a)?.toString().orEmpty()
            if (r.contains("ALREADY", true)) "المحرّك محدّث بالفعل ✅" else "تم تحديث المحرّك ✅"
        } catch (e: Throwable) {
            friendly((e as? InvocationTargetException)?.targetException ?: e)
        }
    }

    private fun channel(t: Class<*>): Any? {
        t.enumConstants?.let { c -> return c.firstOrNull { it.toString().contains("stable", true) } ?: c.firstOrNull() }
        t.declaredFields.firstOrNull { Modifier.isStatic(it.modifiers) && t.isAssignableFrom(it.type) && it.name.contains("stable", true) }
            ?.let { it.isAccessible = true; return it.get(null) }
        t.declaredClasses.firstOrNull { it.simpleName.contains("stable", true) }
            ?.let { return it.getField("INSTANCE").get(null) }
        val comp = t.declaredFields.firstOrNull { it.name == "Companion" }?.let { it.isAccessible = true; it.get(null) }
        comp?.javaClass?.methods?.firstOrNull { it.name.contains("stable", true) && it.parameterCount == 0 }
            ?.let { return it.invoke(comp) }
        return null
    }
}
