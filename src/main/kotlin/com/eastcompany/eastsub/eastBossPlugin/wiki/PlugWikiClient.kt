package com.eastcompany.eastsub.eastBossPlugin.wiki

import org.bukkit.Bukkit
import org.bukkit.plugin.Plugin
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.jar.JarFile
import java.util.logging.Level

/**
 * PlugWiki に自分のプラグインのページを送る。
 * PlugWiki 配布の PlugWikiClient.java（版 4。http://alphabbs.net:8080/download/PlugWikiClient.java）を、
 * 同じ動きのまま Kotlin に書き直したもの（このプロジェクトは Kotlin だけで書くため）。
 *
 * - 同じサーバーの PlugWiki に渡すだけなので、API キーも Wiki の URL も要らない
 *   （PlugWiki が中継モードなら、PlugWiki がメインの Wiki へ送る）
 * - PlugWiki のクラスを直接参照しない（サービスを名前で探して、リフレクションで呼ぶ）。
 *   PlugWiki が入っていないサーバーではエラーにならず、何もしない
 * - 書き込みは専用のスレッドで順番に行うので、メインスレッドから呼んでよい
 * - ページ名は root からの相対名。"" は root のページそのもの。本文の {{root}} は root に置き換わる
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

    /** onDisable で呼ぶ。送信待ちを最大 5 秒待ってから止める */
    override fun close() {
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
        const val VERSION = "4"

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

        private fun trimSlashes(s: String?): String = s.orEmpty().trim().trim('/')
    }
}
