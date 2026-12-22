package com.eastcompany.eastsub.eastBossPlugin.wiki

import org.bukkit.Bukkit
import org.bukkit.plugin.Plugin
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.net.URLDecoder
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.function.Consumer
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.jar.JarFile
import java.util.logging.Level

/**
 * PlugWiki に自分のプラグインのページを送る。
 * PlugWiki 配布の PlugWikiClient.java（版 8。http://alphabbs.net:8080/download/PlugWikiClient.java）を、
 * 同じ動きのまま Kotlin に書き直したもの（このプロジェクトは Kotlin だけで書くため）。
 *
 * - 同じサーバーの PlugWiki に渡すだけなので、API キーも Wiki の URL も要らない
 *   （PlugWiki が中継モードなら、PlugWiki がメインの Wiki へ送る）
 * - PlugWiki のクラスを直接参照しない（サービスを名前で探して、リフレクションで呼ぶ）。
 *   PlugWiki が入っていないサーバーではエラーにならず、何もしない
 * - 書き込みは専用のスレッドで順番に行うので、メインスレッドから呼んでよい
 * - ページ名は root からの相対名。"" は root のページそのもの。本文の {{root}} は root に置き換わる
 * - zip（リソースパックなど）を PlugWiki に配ってもらえる（[putDownload]。PlugWiki 1.2.3 から）
 * - Wiki の /app/名前/ にプラグインの画面を出せる（[registerApp]。PlugWiki 1.2.3 から）
 *
 * PlugWiki: https://github.com/a-server-dev/PlugWiki
 */
class PlugWikiClient(private val plugin: Plugin, root: String) : AutoCloseable {

    /** このプラグインのページを置く階層 */
    val root: String = trimSlashes(root).also {
        require(it.isNotEmpty()) { "root を指定してください（例: プラグイン名）" }
    }

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "${plugin.name}-PlugWiki").apply { isDaemon = true }
    }

    @Volatile
    private var warnedMissing = false

    /** 同じサーバーに PlugWiki があり、使えるか */
    val isAvailable: Boolean get() = provider() != null

    /** root からの相対名を Wiki のページ名にする（"" → root、"ショップ" → root/ショップ） */
    fun fullName(name: String): String {
        val n = trimSlashes(name)
        return if (n.isEmpty()) root else "$root/$n"
    }

    /** コマンドのページ名にする（"eb" → commands/root/eb、"eb/ranking" → commands/root/eb/ranking） */
    fun commandName(command: String): String {
        val n = trimSlashes(command)
        require(n.isNotEmpty()) { "コマンド名を指定してください（例: \"shop\"）" }
        return "commands/$root/$n"
    }

    // ---- 書き込み（裏で順番に送る。すぐ戻る） ----

    /** ページを作る、または丸ごと置き換える。中身が前回と同じなら PlugWiki は書き込まない */
    fun putPage(name: String, markdown: String) {
        val path = fullName(name)
        val text = markdown.replace(ROOT_TAG, root)
        submit { invoke("putPage", arrayOf(String::class.java, String::class.java), path, text) }
    }

    /**
     * コマンドの説明ページを作る、または丸ごと置き換える（commands/root/コマンド）。Wiki の「コマンド一覧」に、
     * タイトルと、タイトルのすぐ下の 1 段落目（短い説明）が載る。同梱するなら jar の wiki/commands/コマンド.md に置く
     */
    fun putCommandPage(command: String, markdown: String) {
        val path = commandName(command)
        val text = markdown.replace(ROOT_TAG, root)
        submit { invoke("putPage", arrayOf(String::class.java, String::class.java), path, text) }
    }

    /**
     * 部品を作る、または丸ごと置き換える（root/_parts/名前）。部品は Web では編集できず、いつもプラグインの内容になる。
     * ページに #part({{root}}/名前) と書くと、そこに入る。バージョンでしか変わらない部品は jar の wiki/_parts/名前.md に置く
     *
     * @param summary 概要（必須）。Wiki の編集画面で部品を選ぶときに出る一言
     */
    fun putPart(name: String, summary: String, markdown: String) {
        val n = trimSlashes(name)
        require(n.isNotEmpty()) { "部品の名前を指定してください（例: \"在庫\"）" }
        val s = summary.replace('\r', ' ').replace('\n', ' ').trim()
        require(s.isNotEmpty()) { "部品の概要を指定してください" }
        putPage(PARTS_DIR + n, "---\nsummary: $s\n---\n$markdown")
    }

    fun deletePart(name: String) = deletePage(PARTS_DIR + trimSlashes(name))

    fun deleteCommandPage(command: String) {
        val path = commandName(command)
        submit { invoke("deletePage", arrayOf(String::class.java), path) }
    }

    fun deletePage(name: String) {
        val path = fullName(name)
        submit { invoke("deletePage", arrayOf(String::class.java), path) }
    }

    /** 画像を送る（png / jpg / gif / webp）。ページには ![説明](/files/{{root}}/ファイル名) と書く */
    fun putFile(name: String, data: ByteArray) {
        val path = fullName(name)
        val copy = data.clone()
        submit { invoke("putFile", arrayOf(String::class.java, ByteArray::class.java), path, copy) }
    }

    /**
     * jar の中の wiki/ フォルダにあるページ（.md）と画像を、まとめて送る。
     * Wiki で人が編集したページは上書きされない（人の編集を .md に取り込み、「取り込み済み」の印を書くと、また更新されるようになる）。
     * 他のプラグインの読み込みが終わってから送るよう、サーバーの最初のティックまで待つ。
     * wiki/index.md → root、wiki/更新履歴.md → root/更新履歴、wiki/images/a.png → 画像 root/images/a.png、
     * wiki/commands/eb.md → commands/root/eb（コマンド一覧に載る）、
     * wiki/_parts/名前.md → 部品 root/_parts/名前（いつもプラグインの内容で置き換える。先頭に ---（改行）summary: 概要（改行）--- を書く）
     */
    fun publishResources() {
        Bukkit.getScheduler().runTask(plugin, Runnable { submit(::publishResourcesNow) })
    }

    // ---- 読み取り（その場で問い合わせる。中継モードではネットワーク越しなので、メインスレッドで呼ばない） ----

    /** 今の本文。無い・PlugWiki が無いときは null */
    fun getPage(name: String): String? =
        invoke("getPage", arrayOf(String::class.java), fullName(name)) as? String

    /** ページの URL（ゲーム内でクリックできるリンクを出すときに）。PlugWiki が無いときは null */
    fun pageUrl(name: String): String? =
        invoke("pageUrl", arrayOf(String::class.java), fullName(name)) as? String

    /** 画像の URL。PlugWiki が無いときは null */
    fun fileUrl(name: String): String? =
        invoke("fileUrl", arrayOf(String::class.java), fullName(name)) as? String

    // ---- zip の配布（PlugWiki 1.2.3 から） ----

    /**
     * PlugWiki が配っている zip。
     *
     * @property server 送ったサーバーの ID（PlugWiki の config.yml の server-id）
     * @property name プラグイン名/ファイル名.zip
     * @property url 署名の無い URL（既定ではこの URL では落とせない。プレイヤーには [downloadUrl] を渡す）
     * @property sha1 SHA-1（16 進 40 文字）。リソースパックを送るときのハッシュに使う
     * @property size バイト数
     * @property updatedAt 置いた日時
     */
    data class Download(val server: String, val name: String, val url: String, val sha1: String, val size: Long, val updatedAt: Instant)

    /**
     * プレイヤー用の URL で、このプラグインの zip が落とされた。
     *
     * @property player URL を出したプレイヤー（使ったのが本人とは限らない）
     * @property file ファイル名（例: "pack.zip"）
     * @property sha1 落とした版の SHA-1
     * @property completed 最後まで送れたか（false なら途中で切れた）
     * @property bytes 送ったバイト数
     * @property at 送り終えた（切れた）日時
     */
    data class DownloadUsed(val player: UUID, val file: String, val sha1: String, val completed: Boolean, val bytes: Long, val at: Instant)

    private val downloadListeners = CopyOnWriteArrayList<Consumer<Any>>()

    /** PlugWiki があり、zip の配布に対応しているか（古い PlugWiki なら false） */
    val isDownloadAvailable: Boolean
        get() {
            val p = provider() ?: return false
            return try {
                p.javaClass.getMethod("putDownload", String::class.java, Path::class.java)
                true
            } catch (_: NoSuchMethodException) {
                false
            }
        }

    /**
     * zip を PlugWiki に渡して配ってもらう。同じ名前なら入れ替える。裏のスレッドで行い、すぐ戻る。
     * 渡したファイルは、終わるまで消したり書き換えたりしない。
     *
     * @param file ファイル名（例: "pack.zip"）。英数字と . _ - で、.zip で終わるもの。頭に自分のプラグイン名が付く
     * @return 終わると [Download] になる（PlugWiki が無ければ null）。名前が悪い・zip でない・大きすぎるときは
     *   IllegalArgumentException、PlugWiki が古い・メインの Wiki に届かないときは IllegalStateException で失敗する
     */
    fun putDownload(file: String, zip: Path): CompletableFuture<Download?> {
        val name = downloadName(file)
        val result = CompletableFuture<Download?>()
        if (worker.isShutdown) {
            result.completeExceptionally(IllegalStateException("PlugWikiClient は閉じています"))
            return result
        }
        worker.execute {
            try {
                result.complete(toDownload(invoke("putDownload", arrayOf(String::class.java, Path::class.java), name, zip)))
            } catch (e: RuntimeException) {
                result.completeExceptionally(e)
            }
        }
        return result
    }

    /**
     * プレイヤーに渡す、一時的なダウンロードの URL（既定は 3 回まで・30 分の間）。PlugWiki は既定でこの URL でしか配らない。
     * [player] を付けると、その人がこの URL で落としたときに [onDownloaded] に届く。通信しないのでメインスレッドでよい。
     *
     * @param maxUses 落とせる回数（1〜100）。マイクラは失敗すると取り直すことがあるので、2〜3 がよい
     * @param validFor 期限（1 秒〜1 日）
     * @return URL。PlugWiki が無い・古いときは null（自分で配る）
     */
    @JvmOverloads
    fun downloadUrl(file: String, maxUses: Int = 3, validFor: Duration = Duration.ofMinutes(30), player: UUID? = null): String? {
        val name = downloadName(file)
        return try {
            val r = if (player == null) {
                invoke("downloadUrl", arrayOf(String::class.java, INT, Duration::class.java), name, maxUses, validFor)
            } else {
                invoke("downloadUrl", arrayOf(String::class.java, INT, Duration::class.java, UUID::class.java),
                    name, maxUses, validFor, player)
            }
            r as? String
        } catch (e: IllegalStateException) {
            if (e.cause is NoSuchMethodException) null else throw e // PlugWiki が古い
        }
    }

    /** [player] 用の一時的な URL（3 回まで、30 分の間） */
    fun downloadUrl(file: String, player: UUID): String? = downloadUrl(file, 3, Duration.ofMinutes(30), player)

    /**
     * プレイヤー用の URL で、このプラグインの zip が落とされたら [listener] を呼ぶ。
     * PlugWiki のスレッドから呼ぶので、プレイヤーに何かするときはメインスレッドに移す。
     *
     * @return 受け取れるようになったら true。PlugWiki が無い・古いときは false
     */
    fun onDownloaded(listener: (DownloadUsed) -> Unit): Boolean {
        val prefix = "${plugin.name}/"
        val raw = Consumer<Any> { event ->
            try {
                val name = call(event, "getName") as String
                if (!name.startsWith(prefix)) return@Consumer
                listener(DownloadUsed(
                    call(event, "getPlayer") as UUID,
                    name.substring(prefix.length),
                    call(event, "getSha1") as String,
                    call(event, "getCompleted") as Boolean,
                    (call(event, "getBytes") as Number).toLong(),
                    call(event, "getAt") as Instant,
                ))
            } catch (e: ReflectiveOperationException) {
                plugin.logger.log(Level.WARNING, "[PlugWiki] ダウンロードの知らせを読めません（PlugWiki と版が合っていない可能性があります）", e)
            } catch (e: ClassCastException) {
                plugin.logger.log(Level.WARNING, "[PlugWiki] ダウンロードの知らせを読めません（PlugWiki と版が合っていない可能性があります）", e)
            }
        }
        return try {
            if (provider() == null) return false
            invoke("addDownloadListener", arrayOf(Consumer::class.java), raw)
            downloadListeners += raw
            true
        } catch (e: IllegalStateException) {
            if (e.cause is NoSuchMethodException) false else throw e // PlugWiki が古い
        }
    }

    /** このサーバーが配っている zip。無い・PlugWiki が無いときは null（中継モードではネットワーク越しなので、メインスレッドで呼ばない） */
    fun getDownload(file: String): Download? =
        toDownload(invoke("getDownload", arrayOf(String::class.java), downloadName(file)))

    /** 配布をやめて消す（裏で行う。前に頼んだ putDownload が終わってから消す） */
    fun deleteDownload(file: String) {
        val name = downloadName(file)
        submit { invoke("deleteDownload", arrayOf(String::class.java), name) }
    }

    /** "pack.zip" → "プラグイン名/pack.zip" */
    private fun downloadName(file: String): String {
        val f = trimSlashes(file)
        require(f.isNotEmpty() && '/' !in f) { "ファイル名だけを指定してください（例: \"pack.zip\"）: $file" }
        return "${plugin.name}/$f"
    }

    // ---- 画面（Wiki の /app/<名前>/ に、プラグインの画面を出す。PlugWiki 1.2.3 から） ----

    /** 画面を見ている人（ゲームの /wiki edit のリンクを開いたブラウザーだけ）。admin は plugwiki.admin を持っているか */
    data class Viewer(val name: String, val uuid: UUID, val admin: Boolean)

    /** 画面へのアクセス。path は /app/名前 より後ろ（"/" で始まる）。viewer は分からなければ null */
    class Request(
        val method: String,
        val path: String,
        val query: String,
        val headers: Map<String, String>,
        val body: ByteArray,
        val viewer: Viewer?,
    ) {
        fun bodyText(): String = String(body, Charsets.UTF_8)

        /** ?a=1&b=2 と、フォームの中身（a=1&b=2） */
        fun params(): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            val form = headers.getOrDefault("content-type", "").startsWith("application/x-www-form-urlencoded")
            val sources = if (form) listOf(query, bodyText()) else listOf(query)
            for (s in sources) {
                for (pair in s.split('&')) {
                    if (pair.isEmpty()) continue
                    val i = pair.indexOf('=')
                    val key = URLDecoder.decode(if (i < 0) pair else pair.substring(0, i), Charsets.UTF_8)
                    out[key] = if (i < 0) "" else URLDecoder.decode(pair.substring(i + 1), Charsets.UTF_8)
                }
            }
            return out
        }
    }

    /** 画面の答え */
    class Response(val status: Int, val contentType: String, val body: ByteArray, val headers: Map<String, String> = emptyMap()) {
        companion object {
            private fun of(type: String, s: String) = Response(200, type, s.toByteArray(Charsets.UTF_8))
            fun html(s: String) = of("text/html; charset=utf-8", s)
            fun text(s: String) = of("text/plain; charset=utf-8", s)
            fun json(s: String) = of("application/json; charset=utf-8", s)
            fun css(s: String) = of("text/css; charset=utf-8", s)
            fun js(s: String) = of("text/javascript; charset=utf-8", s)
            fun bytes(contentType: String, data: ByteArray) = Response(200, contentType, data)
            fun notFound() = Response(404, "text/plain; charset=utf-8", "見つかりません".toByteArray(Charsets.UTF_8))
        }
    }

    /** 画面の JavaScript とつないだ WebSocket（文字だけ） */
    interface Socket {
        val path: String
        val query: String
        val viewer: Viewer?
        val isOpen: Boolean

        /** どのスレッドから呼んでもよい */
        fun send(text: String)
        fun close()

        /** 届いた順に 1 つずつ、PlugWiki のスレッドで呼ぶ */
        fun onMessage(listener: (String) -> Unit)
        fun onClose(listener: () -> Unit)
    }

    /**
     * プラグインの画面。handle と onSocket は PlugWiki のスレッドから呼ぶ（プレイヤーに触るときはメインスレッドへ）。
     * 画面の中の URL は相対パス（"api/save"、"./style.css"、new WebSocket("live") の形）で書く
     */
    interface App {
        fun handle(request: Request): Response?

        /** 画面の JavaScript が WebSocket をつないできた。受け付けないなら閉じる（既定） */
        fun onSocket(socket: Socket) = socket.close()
    }

    private val apps: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Wiki の /app/[name]/ に画面を出す。Wiki のページには #app(name) と書くと埋め込める。
     * name は英数字と _ - だけ。プラグイン名を使うとぶつからない。
     * @return 出せたら true。PlugWiki が無い・古いときは false
     */
    fun registerApp(name: String, app: App): Boolean {
        val provider = provider() ?: return false
        return try {
            val cl = provider.javaClass.classLoader
            val appType = Class.forName("com.eastcompany.eastsub.plugWiki.api.WikiApp", false, cl)
            val resType = Class.forName("com.eastcompany.eastsub.plugWiki.api.AppResponse", false, cl)
            val res = resType.getConstructor(INT, String::class.java, ByteArray::class.java, Map::class.java)
            val proxy = Proxy.newProxyInstance(cl, arrayOf(appType)) { self, m, args ->
                when (m.name) {
                    "handle" -> {
                        val r = app.handle(toRequest(args[0])) ?: Response.notFound()
                        res.newInstance(r.status, r.contentType, r.body, r.headers)
                    }
                    "onSocket" -> {
                        app.onSocket(toSocket(args[0]))
                        null
                    }
                    "hashCode" -> System.identityHashCode(self)
                    "equals" -> self === args[0]
                    "toString" -> "${plugin.name} の画面 $name"
                    else -> null
                }
            }
            invoke("registerApp", arrayOf(String::class.java, appType), name, proxy)
            apps += name
            true
        } catch (_: ClassNotFoundException) {
            plugin.logger.warning("[PlugWiki] PlugWiki が古いので、画面を出せません（PlugWiki 1.2.3 から）")
            false
        } catch (_: NoSuchMethodException) {
            plugin.logger.warning("[PlugWiki] PlugWiki が古いので、画面を出せません（PlugWiki 1.2.3 から）")
            false
        } catch (e: IllegalStateException) {
            plugin.logger.warning("[PlugWiki] 画面を出せません: ${e.message}")
            false
        }
    }

    /** registerApp した画面をやめる */
    fun unregisterApp(name: String) {
        apps -= name
        try {
            invoke("unregisterApp", arrayOf(String::class.java), name)
        } catch (_: RuntimeException) {
            // PlugWiki が先に止まっていても構わない
        }
    }

    /** 画面の URL（PlugWiki が無い・古いときは null） */
    fun appUrl(name: String): String? = try {
        invoke("appUrl", arrayOf(String::class.java), name) as? String
    } catch (_: RuntimeException) {
        null
    }

    /** onDisable で呼ぶ。送信待ちを最大 5 秒待ってから止める（出した画面・ダウンロードの知らせもやめる） */
    override fun close() {
        apps.toList().forEach(::unregisterApp)
        for (l in downloadListeners) {
            try {
                invoke("removeDownloadListener", arrayOf(Consumer::class.java), l)
            } catch (_: RuntimeException) {
                // PlugWiki が先に止まっていても構わない
            }
        }
        downloadListeners.clear()
        worker.shutdown()
        try {
            worker.awaitTermination(5, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    // ---- 中身 ----

    private fun publishResourcesNow() {
        val jar = try {
            Path.of(plugin.javaClass.protectionDomain.codeSource.location.toURI())
        } catch (e: Exception) {
            plugin.logger.log(Level.WARNING, "[PlugWiki] jar の場所が分からないので wiki/ を送れません", e)
            return
        }
        var pages = 0
        var files = 0
        try {
            JarFile(jar.toFile()).use { file ->
                for (entry in file.entries()) {
                    val name = entry.name
                    if (entry.isDirectory || !name.startsWith(RESOURCE_DIR)) continue
                    val rel = name.substring(RESOURCE_DIR.length)
                    val ext = rel.substringAfterLast('.').lowercase(Locale.ROOT)
                    val bytes = file.getInputStream(entry).use { it.readAllBytes() }
                    if (ext == "md") {
                        val page = rel.removeSuffix(".md").let { if (it == "index") "" else it }
                        val text = String(bytes, Charsets.UTF_8).removePrefix("﻿")
                        val path = if (page.startsWith(COMMANDS_DIR)) {
                            commandName(page.substring(COMMANDS_DIR.length))
                        } else {
                            fullName(page)
                        }
                        if (page.startsWith(PARTS_DIR)) {
                            if (!PART_SUMMARY.containsMatchIn(text)) {
                                plugin.logger.warning("[PlugWiki] 部品 wiki/$rel に概要がありません。先頭に ---（改行）summary: 概要（改行）--- を書いてください")
                            }
                            // 部品は人が編集しないので、いつもプラグインの内容で置き換える
                            invoke("putPage", arrayOf(String::class.java, String::class.java), path, text.replace(ROOT_TAG, root))
                        } else {
                            publishPage(path, text.replace(ROOT_TAG, root))
                        }
                        pages++
                    } else if (ext in IMAGE_EXTENSIONS) {
                        invoke("putFile", arrayOf(String::class.java, ByteArray::class.java), fullName(rel), bytes)
                        files++
                    }
                }
            }
        } catch (e: IOException) {
            plugin.logger.log(Level.WARNING, "[PlugWiki] wiki/ を読めませんでした", e)
            return
        }
        if (isAvailable) plugin.logger.info("[PlugWiki] $root に $pages ページ・画像 $files 枚を送りました")
    }

    /**
     * 説明ページは publishPage で送る（Wiki で人が編集していれば、そちらが優先される）。
     * publishPage が無い古い PlugWiki には putPage で送る。
     */
    private fun publishPage(path: String, text: String) {
        try {
            invoke("publishPage", arrayOf(String::class.java, String::class.java), path, text)
        } catch (e: IllegalStateException) {
            if (e.cause !is NoSuchMethodException) throw e
            invoke("putPage", arrayOf(String::class.java, String::class.java), path, text)
        }
    }

    private fun submit(task: () -> Unit) {
        if (worker.isShutdown) return
        worker.execute {
            try {
                task()
            } catch (e: RuntimeException) {
                plugin.logger.log(Level.WARNING, "[PlugWiki] Wiki への書き込みに失敗しました: ${e.message}", e)
            }
        }
    }

    /** PlugWiki の PlugWikiApi を、クラスを参照せずに探す（プラグインの形式に関係なく見つかる） */
    private fun provider(): Any? {
        val services = Bukkit.getServicesManager()
        for (service in services.knownServices) {
            if (service.name != API) continue
            services.getRegistration(service)?.let { return it.provider }
        }
        return null
    }

    private fun invoke(method: String, types: Array<Class<*>>, vararg args: Any?): Any? {
        val provider = provider()
        if (provider == null) {
            if (!warnedMissing) {
                warnedMissing = true
                plugin.logger.info("[PlugWiki] PlugWiki が見つからないので、Wiki には送りません")
            }
            return null
        }
        warnedMissing = false
        try {
            return provider.javaClass.getMethod(method, *types).invoke(provider, *args)
        } catch (e: InvocationTargetException) {
            val cause = e.cause
            if (cause is RuntimeException) throw cause
            throw IllegalStateException(cause)
        } catch (e: ReflectiveOperationException) {
            throw IllegalStateException("PlugWiki の $method を呼べません（PlugWiki が古い可能性があります）", e)
        }
    }

    companion object {
        /** 元にした PlugWikiClient.java の版。PlugWiki の /download/PlugWikiClient.java と比べて古ければ直す */
        const val VERSION = "8"

        private const val API = "com.eastcompany.eastsub.plugWiki.api.PlugWikiApi"
        private const val RESOURCE_DIR = "wiki/"
        private const val ROOT_TAG = "{{root}}"

        /** jar の wiki/commands/ は、Wiki の commands/root/ に置く（コマンド一覧に載る） */
        private const val COMMANDS_DIR = "commands/"

        /** jar の wiki/_parts/ は部品（Web では編集できない。いつもプラグインの内容で置き換える） */
        private const val PARTS_DIR = "_parts/"

        /** 部品の先頭の概要（---（改行）summary: 概要（改行）---） */
        private val PART_SUMMARY = Regex("""\A\s*---[ \t]*\r?\n(?:.*\r?\n)*?\s*(?:summary|概要)\s*[:：]\s*\S""")
        private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp")

        private val INT: Class<*> = Int::class.javaPrimitiveType!!

        private fun trimSlashes(s: String?): String = s.orEmpty().trim().trim('/')

        private fun call(target: Any, method: String): Any? = target.javaClass.getMethod(method).invoke(target)

        /** PlugWiki の DownloadInfo を、クラスを参照せずに読む */
        private fun toDownload(info: Any?): Download? {
            if (info == null) return null
            return try {
                Download(
                    call(info, "getServer") as String,
                    call(info, "getName") as String,
                    call(info, "getUrl") as String,
                    call(info, "getSha1") as String,
                    (call(info, "getSize") as Number).toLong(),
                    call(info, "getUpdatedAt") as Instant,
                )
            } catch (e: ReflectiveOperationException) {
                throw IllegalStateException("PlugWiki の DownloadInfo を読めません（PlugWiki と版が合っていない可能性があります）", e)
            } catch (e: ClassCastException) {
                throw IllegalStateException("PlugWiki の DownloadInfo を読めません（PlugWiki と版が合っていない可能性があります）", e)
            }
        }

        private fun toViewer(v: Any?): Viewer? {
            if (v == null) return null
            return Viewer(call(v, "getName") as String, call(v, "getUuid") as UUID, call(v, "getAdmin") as Boolean)
        }

        @Suppress("UNCHECKED_CAST")
        private fun toRequest(r: Any): Request = Request(
            call(r, "getMethod") as String,
            call(r, "getPath") as String,
            call(r, "getQuery") as String,
            call(r, "getHeaders") as Map<String, String>,
            call(r, "getBody") as ByteArray,
            toViewer(call(r, "getViewer")),
        )

        private fun toSocket(s: Any): Socket {
            val c = s.javaClass
            val send = c.getMethod("send", String::class.java)
            val close = c.getMethod("close")
            val isOpen = c.getMethod("isOpen")
            val onMessage = c.getMethod("onMessage", Consumer::class.java)
            val onClose = c.getMethod("onClose", Runnable::class.java)
            val path = call(s, "getPath") as String
            val query = call(s, "getQuery") as String
            val viewer = toViewer(call(s, "getViewer"))

            fun run(m: Method, vararg args: Any?): Any? = try {
                m.invoke(s, *args)
            } catch (e: InvocationTargetException) {
                val cause = e.cause
                if (cause is RuntimeException) throw cause
                throw IllegalStateException(cause)
            } catch (e: IllegalAccessException) {
                throw IllegalStateException(e)
            }

            return object : Socket {
                override val path = path
                override val query = query
                override val viewer = viewer
                override val isOpen: Boolean get() = run(isOpen) as Boolean
                override fun send(text: String) { run(send, text) }
                override fun close() { run(close) }
                override fun onMessage(listener: (String) -> Unit) { run(onMessage, Consumer<String> { listener(it) }) }
                override fun onClose(listener: () -> Unit) { run(onClose, Runnable { listener() }) }
            }
        }
    }
}
