package app.acorn

import android.net.Uri
import android.os.SystemClock
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.GET
import retrofit2.http.Path
import retrofit2.http.Query
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

data class GhRelease(
    @SerializedName("tag_name") val tagName: String?,
    val name: String?,
    val prerelease: Boolean = false,
    val draft: Boolean = false,
    val assets: List<GhAsset> = emptyList(),
)

data class GhAsset(
    val name: String,
    val size: Long = 0,
    @SerializedName("browser_download_url") val url: String,
)

data class GhTree(val tree: List<GhNode> = emptyList())
data class GhNode(val path: String, val type: String)

interface GithubApi {
    @GET("repos/CoreELEC/CoreELEC/releases")
    suspend fun releases(@Query("per_page") perPage: Int): List<GhRelease>

    @GET("repos/CoreELEC/remotes/git/trees/{ref}")
    suspend fun tree(@Path("ref") ref: String, @Query("recursive") recursive: Int): GhTree
}

class CoreElecRepository(private val cacheDir: File) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val b = chain.request().newBuilder().header("User-Agent", "Acorn-Android")
            if (chain.request().url.host == "api.github.com") b.header("Accept", "application/vnd.github+json")
            chain.proceed(b.build())
        }
        .build()

    private val api: GithubApi = Retrofit.Builder()
        .baseUrl("https://api.github.com/")
        .client(client)
        .addConverterFactory(GsonConverterFactory.create())
        .build()
        .create(GithubApi::class.java)

    private fun branchOf(name: String): String =
        Regex("""CoreELEC-(Amlogic-[A-Za-z0-9]+)""").find(name)?.groupValues?.get(1) ?: "Other"

    /** All CoreELEC .img.gz assets, newest release first. API first, HTML (Jsoup) fallback. */
    suspend fun loadAssets(): List<CoreElecAsset> = withContext(Dispatchers.IO) {
        try {
            val list = api.releases(30).filter { !it.draft }.flatMap { r ->
                r.assets.filter { it.name.endsWith(".img.gz", true) }.map { a ->
                    CoreElecAsset(a.name, a.url, a.size, branchOf(a.name), r.tagName ?: r.name ?: "", r.prerelease)
                }
            }
            if (list.isEmpty()) throw IOException("empty")
            list
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            loadAssetsFromHtml()
        }
    }

    private fun getString(url: String): String =
        client.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            r.body?.string() ?: throw IOException("Empty body")
        }

    private fun loadAssetsFromHtml(): List<CoreElecAsset> {
        val base = "https://github.com/CoreELEC/CoreELEC"
        val atom = Jsoup.parse(getString("$base/releases.atom"), "", Parser.xmlParser())
        val tags = atom.select("entry > link").mapNotNull { l ->
            l.attr("href").substringAfter("/releases/tag/", "").ifEmpty { null }
        }.take(8)
        val out = mutableListOf<CoreElecAsset>()
        for (tag in tags) {
            try {
                val html = Jsoup.parse(getString("$base/releases/expanded_assets/$tag"), "https://github.com")
                for (a in html.select("a[href\$=.img.gz]")) {
                    val url = a.absUrl("href")
                    if (url.isEmpty()) continue
                    val name = Uri.decode(url.substringAfterLast('/'))
                    out += CoreElecAsset(name, url, 0, branchOf(name), Uri.decode(tag), false)
                }
            } catch (e: IOException) {
                // skip this release
            }
        }
        if (out.isEmpty()) throw IOException("No CoreELEC images found")
        return out
    }

    /** All *.conf files of https://github.com/CoreELEC/remotes */
    suspend fun loadRemotes(): List<RemoteEntry> = withContext(Dispatchers.IO) {
        var last: Exception? = null
        for (ref in listOf("master", "main", "HEAD")) {
            try {
                val list = api.tree(ref, 1).tree
                    .filter { it.type == "blob" && it.path.endsWith(".conf", true) }
                    .map {
                        RemoteEntry(
                            it.path,
                            "https://raw.githubusercontent.com/CoreELEC/remotes/$ref/" + Uri.encode(it.path, "/")
                        )
                    }
                if (list.isNotEmpty()) return@withContext list.sortedBy { it.path.lowercase() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: IOException("No remote files found")
    }

    suspend fun downloadBytes(url: String): ByteArray = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            r.body?.bytes() ?: throw IOException("Empty body")
        }
    }

    suspend fun downloadFile(url: String, fileName: String, onProgress: (Long, Long) -> Unit): File =
        withContext(Dispatchers.IO) {
            val dir = File(cacheDir, "downloads").apply { deleteRecursively(); mkdirs() }
            val dest = File(dir, fileName.replace(Regex("[^A-Za-z0-9._-]"), "_"))
            val part = File(dir, dest.name + ".part")
            try {
                client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    val body = resp.body ?: throw IOException("Empty body")
                    val total = body.contentLength()
                    body.byteStream().use { input ->
                        part.outputStream().buffered(256 * 1024).use { out ->
                            val buf = ByteArray(128 * 1024)
                            var done = 0L
                            var last = 0L
                            while (true) {
                                ensureActive()
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done += n
                                val now = SystemClock.elapsedRealtime()
                                if (now - last > 200) { onProgress(done, total); last = now }
                            }
                        }
                    }
                }
                if (!part.renameTo(dest)) throw IOException("Cannot save file")
                dest
            } catch (t: Throwable) {
                part.delete()
                throw t
            }
        }
}
