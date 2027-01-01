package ir.joje.vpn2.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** GitHub release/project downloader section: paste repo/release link,
 *  list releases+assets with sizes, download with progress, share file.
 *  Public API, no token. (Bridge chunking for national net lives outside app.) */
object GhDownloader {
    data class Asset(val name: String, val size: Long, val url: String, val tag: String)
    data class Release(val tag: String, val name: String, val assets: List<Asset>)

    fun parseRepo(link: String): String? {
        val m = Regex("""github\.com[/:]([\w.-]+)/([\w.-]+)""").find(link.trim()) ?: return null
        return "${m.groupValues[1]}/${m.groupValues[2].removeSuffix(".git")}"
    }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "JojeVPN2")
        c.connectTimeout = 15000; c.readTimeout = 30000
        if (c.responseCode == 403) throw Exception("محدودیت نرخ گیت‌هاب؛ چند دقیقه دیگر دوباره بزن")
        if (c.responseCode != 200) throw Exception("گیت‌هاب جواب ${c.responseCode} داد")
        return c.inputStream.bufferedReader().readText()
    }

    /** Blocking; IO dispatcher. */
    fun releases(repo: String): List<Release> {
        val arr = JSONArray(get("https://api.github.com/repos/$repo/releases?per_page=10"))
        return (0 until arr.length()).map { i ->
            val r = arr.getJSONObject(i); val tag = r.optString("tag_name")
            val assets = r.optJSONArray("assets") ?: JSONArray()
            Release(tag, r.optString("name", tag), (0 until assets.length()).map { j ->
                val a: JSONObject = assets.getJSONObject(j)
                Asset(a.getString("name"), a.optLong("size"), a.getString("browser_download_url"), tag)
            })
        }
    }

    fun sourceZip(repo: String) = Asset("سورس کل پروژه (zip)", 0,
        "https://api.github.com/repos/$repo/zipball", "source")

    /** Blocking download with progress 0..1 (-1 unknown). Returns file. */
    fun download(asset: Asset, dir: File, onProgress: (Float) -> Unit): File {
        dir.mkdirs()
        val out = File(dir, asset.name.replace(Regex("[^\\w.\\- ]"), "_"))
        var url = asset.url; var hops = 0
        while (true) {
            val c = URL(url).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "JojeVPN2")
            c.connectTimeout = 15000; c.readTimeout = 60000
            if (c.responseCode in 301..308 && hops++ < 5) {
                url = c.getHeaderField("Location") ?: throw Exception("ریدایرکت بدون آدرس"); continue
            }
            if (c.responseCode != 200) throw Exception("دانلود نشد: HTTP ${c.responseCode}")
            val total = c.contentLengthLong
            c.inputStream.use { input ->
                out.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024); var done = 0L
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        output.write(buf, 0, n); done += n
                        onProgress(if (total > 0) done.toFloat() / total else -1f)
                    }
                }
            }
            return out
        }
    }
}
