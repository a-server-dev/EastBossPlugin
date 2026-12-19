package com.eastcompany.eastsub.eastBossPlugin.wiki

import com.eastcompany.eastsub.eastBossPlugin.EastBossPlugin
import com.eastcompany.eastsub.eastBossPlugin.Names
import com.eastcompany.eastsub.eastBossPlugin.boss.BossSettings
import com.eastcompany.eastsub.eastBossPlugin.boss.BossType
import com.eastcompany.eastsub.eastBossPlugin.record.RecordManager
import com.eastcompany.eastsub.eastBossPlugin.record.TimeFormat
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import com.eastcompany.eastsub.eastBossPlugin.location.LocationManager
import com.eastcompany.eastsub.eastBossPlugin.location.PointType
import org.bukkit.Material
import org.bukkit.World
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * PlugWiki に EastBossPlugin のページを送る。
 *
 * - 説明のページ（遊び方・ボス戦の決まり・ボス紹介・更新履歴）は resources/wiki/ の .md。起動時に [PlugWikiClient.publishResources] で送る
 * - リアルタイムのページはここで作る。データが変わったら [request] で頼み、次の tick にまとめて 1 回だけ作り直して送る
 *   （記録をまとめて消すなどで何度も変わっても、送るのは 1 回）
 *   - ボス一覧（解放の順・HP・制限時間と、ボス戦の数字）: 起動時・/eb reload・/eb config
 *   - 部品「受付の場所」（旅商人の座標。トップページに #part で入る）: 起動時・/eb location set trader・/eb reload
 *   - 部品「ボス選択メニュー」（旅商人のメニューのインベントリの絵。トップページに #part で入る）: ボス一覧と同じとき
 *   - クリアタイム記録: 起動時・記録の更新・/eb record reset
 *   - 討伐状況: 起動時・討伐・/eb progress grant / revoke
 *
 * 管理者だけのコマンド・権限・設定の手順は載せない（Wiki は誰でも見られるため）。
 */
class WikiPublisher(private val plugin: EastBossPlugin) {

    /** 作り直すページ */
    enum class Page { BOSS_LIST, RECORDS, PROGRESS, RECEPTION }

    private val config get() = plugin.configManager.main
    private var client: PlugWikiClient? = null
    private val dirty = mutableSetOf<Page>()
    private var scheduled = false

    /** 起動時に呼ぶ。説明のページと、リアルタイムのページの最初の内容を送る */
    fun start() {
        if (!config.boolean(Names.Config.WIKI_ENABLED, true)) return
        val root = config.string(Names.Config.WIKI_ROOT, plugin.name).ifBlank { plugin.name }
        val wiki = PlugWikiClient(plugin, root)
        client = wiki
        wiki.publishResources()
        request(*Page.entries.toTypedArray())
    }

    /** onDisable で呼ぶ */
    fun close() {
        client?.close()
        client = null
    }

    /** ページを作り直して送るよう頼む（メインスレッドから。次の tick にまとめて送る） */
    fun request(vararg pages: Page) {
        if (client == null) return
        dirty += pages
        if (scheduled) return
        scheduled = true
        plugin.server.scheduler.runTask(plugin, Runnable {
            scheduled = false
            val todo = dirty.toList()
            dirty.clear()
            todo.forEach(::send)
        })
    }

    private fun send(page: Page) {
        val wiki = client ?: return
        when (page) {
            Page.BOSS_LIST -> {
                wiki.putPage(Names.WikiPage.BOSS_LIST, bossListPage())
                wiki.putPart(Names.WikiPage.MENU_PART, "旅商人を右クリックすると開くボス選択メニュー", menuPart())
            }
            Page.RECORDS -> wiki.putPage(Names.WikiPage.RECORDS, recordsPage())
            Page.PROGRESS -> wiki.putPage(Names.WikiPage.PROGRESS, progressPage())
            Page.RECEPTION -> wiki.putPart(Names.WikiPage.RECEPTION_PART, "旅商人（ボス戦の受付）がいる場所の座標", receptionPart())
        }
    }

    // ---- 部品: 受付の場所 ----

    /** 旅商人を立たせる位置（/eb location set trader で決めた座標）。ブロックの座標で出す */
    private fun receptionPart(): String = buildString {
        when (val result = plugin.locationManager.get(PointType.TRADER)) {
            is LocationManager.Result.Found -> {
                val loc = result.location
                appendLine("| ワールド | X | Y | Z |")
                appendLine("|:--|--:|--:|--:|")
                appendLine("| ${cell(worldLabel(loc.world))} | ${loc.blockX} | ${loc.blockY} | ${loc.blockZ} |")
            }
            else -> appendLine("受付の場所はまだ決まっていません。")
        }
    }

    /** ワールドの名前（ネザー・エンドなら書き添える） */
    private fun worldLabel(world: World): String = when (world.environment) {
        World.Environment.NETHER -> "${world.name}（ネザー）"
        World.Environment.THE_END -> "${world.name}（エンド）"
        else -> world.name
    }

    // ---- 部品: ボス選択メニュー ----

    /**
     * 旅商人のボス選択メニュー（menu/BossSelectMenu）と同じ並びのインベントリの絵。
     * ボスを全部解放していて、ボス戦が進んでいるときの見た目（最後のマスに「ボス戦をやめる」）。
     * 番号 1 はボス、2 は中止のボタン（番号ごとの説明はページの方に書く）
     */
    private fun menuPart(): String = buildString {
        val types = orderedBosses()
        val rows = ((types.size + 1 + 8) / 9).coerceIn(1, 6)
        val cells = MutableList(rows * 9) { "" }
        types.take(rows * 9).forEachIndexed { slot, type ->
            cells[slot] = "${type.icon.type.key.key}#1「${slotName(name(settings(type)))}」"
        }
        val cancel = plain(plugin.messages.component(Names.Message.MENU_CANCEL_NAME))
        cells[rows * 9 - 1] = "barrier#2「${slotName(cancel)}」"
        val title = slotName(plain(config.component(Names.Config.MENU_TITLE, def = "ボスを選ぶ")))
        appendLine("```inventory チェスト ${rows}段 「$title」")
        cells.chunked(9).forEach { appendLine(it.joinToString("|")) }
        appendLine("```")
    }

    private fun plain(component: net.kyori.adventure.text.Component): String =
        PlainTextComponentSerializer.plainText().serialize(component)

    /** インベントリの絵のマスに入れる名前（区切りの | と「」を消す） */
    private fun slotName(text: String): String =
        text.replace("|", "｜").replace("「", "").replace("」", "")

    // ---- ボス一覧 ----

    private fun bossListPage(): String = buildString {
        val progress = plugin.progressManager
        appendLine("# ボス一覧")
        appendLine()
        if (progress.enabled) {
            appendLine("上から順に挑みます。前のボスを倒すと、次のボスのボス戦を始められるようになります（ほかの人が始めたボス戦に参加するのは自由です）。")
        } else {
            appendLine("今はどのボスにも最初から挑めます。")
        }
        appendLine()
        appendLine("| 順番 | ボス | HP（1人） | 2人 | 3人 | 4人 | 制限時間 | 攻撃 |")
        appendLine("|--:|:--|--:|--:|--:|--:|--:|:--|")
        val ordered = orderedBosses()
        val order = progress.order()
        for (type in ordered) {
            val s = settings(type)
            val index = order.indexOf(type.id.lowercase())
            val no = if (progress.enabled && index >= 0) "${index + 1}" else "-"
            val hp = (1..4).map { "%,d".format(Math.round(s.scaledMaxHealth(it))) }
            val time = if (s.lifetimeTicks > 0) minutes(s.lifetimeTicks) else "なし"
            val attack = if (s.percentDamage) "防具を無視（体力の割合）" else "ふつう"
            appendLine("| $no | ${emoji(type.icon.type)}${name(s)} | ${hp.joinToString(" | ")} | $time | $attack |")
        }
        appendLine()
        appendLine("- HP は参加人数で増えます。ボスの紹介は [[ボス紹介>{{root}}/ボス紹介]] へ")
        appendLine("- 制限時間を過ぎると、ボスは去っていきます")
        appendLine()

        appendLine("## ボス戦の数字")
        appendLine()
        appendLine("決まりの中身は [[ボス戦の決まり>{{root}}/ボス戦の決まり]] へ。")
        appendLine()
        appendLine("| 項目 | 値 |")
        appendLine("|:--|--:|")
        appendLine("| 募集を始めてからボスが出てくるまで | ${config.int(Names.Config.BATTLE_COUNTDOWN_SECONDS, 5)} 秒 |")
        appendLine("| 1人が倒れてよい回数（この回数で脱落） | ${config.int(Names.Config.BATTLE_DEATH_LIMIT, 2)} 回 |")
        appendLine("| 参加者が誰もいないとボスが去るまで | ${config.int(Names.Config.BATTLE_ABSENT_SECONDS, 15)} 秒 |")
        appendLine("| 「いない」扱いになる召喚地点からの距離 | ${config.int(Names.Config.BATTLE_LEAVE_RADIUS, 64)} ブロック |")
        appendLine("| ボスの攻撃が当たった後の回復不可 | ${seconds(config.int(Names.Config.STATUS_HEAL_LOCK_TICKS, 100))} |")
        appendLine("| リスポーン直後の保護 | ${seconds(config.int(Names.Config.STATUS_RESPAWN_PROTECTION_TICKS, 60))} |")
        appendLine("| ジャストガードの受付（盾を構えてから） | ${ticks(config.int(Names.Config.JUST_GUARD_WINDOW_TICKS, 6))} |")
        appendLine("| 構え直しても受付が開かない時間 | ${ticks(config.int(Names.Config.JUST_GUARD_LOCKOUT_TICKS, 16))} |")
        appendLine("| ジャストガードできる向き（ボスの方から） | ${config.int(Names.Config.JUST_GUARD_FACING_DEGREES, 90)} 度以内 |")
        val maxHit = config.double(Names.Config.BOSS_MAX_DAMAGE_PER_HIT, 30.0)
        appendLine("| 1回の攻撃でボスに与えられるダメージの上限 | ${if (maxHit > 0) number(maxHit) else "なし"} |")
        appendLine("| 飛び道具でボスに与えるダメージ | ×${number(config.double(Names.Config.BOSS_PROJECTILE_DAMAGE_MULTIPLIER, 0.5))} |")
        appendLine("| ランキングに残る件数 | ${config.int(Names.Config.RECORD_RANKING_SIZE, 10)} 件 |")
        val exceptions = ordered.mapNotNull { type ->
            val s = settings(type)
            when {
                s.immuneToProjectile -> "${name(s)}（すり抜ける）"
                s.projectileDamageMultiplier != null -> "${name(s)}（×${number(s.projectileDamageMultiplier)}）"
                else -> null
            }
        }
        if (exceptions.isNotEmpty()) {
            appendLine()
            appendLine("飛び道具の効き方が違うボス: ${exceptions.joinToString("、")}")
        }
    }

    // ---- クリアタイム記録 ----

    private fun recordsPage(): String = buildString {
        val records = plugin.recordManager
        appendLine("# クリアタイム記録")
        appendLine()
        appendLine("1人で倒すとソロ記録、2人以上で倒すと集団討伐の記録に残ります。ゲーム内では `/eb ranking <ボスID>` でも見られます。")
        appendLine()
        appendLine("#contents")
        for (type in orderedBosses()) {
            val s = settings(type)
            appendLine()
            appendLine("## ${name(s)}")
            appendLine()
            appendLine("### ソロ記録")
            appendLine()
            val solo = records.ranking(type.id, RecordManager.Kind.SOLO)
            if (solo.isEmpty()) {
                appendLine("まだ記録がありません。")
            } else {
                appendLine("| 順位 | タイム | プレイヤー | 日付 |")
                appendLine("|--:|--:|:--|:--|")
                solo.forEachIndexed { i, r ->
                    appendLine("| ${i + 1} | ${TimeFormat.format(r.ticks)} | ${cell(r.players.joinToString("、"))} | ${date(r.date)} |")
                }
            }
            appendLine()
            appendLine("### 集団討伐")
            appendLine()
            val group = records.ranking(type.id, RecordManager.Kind.GROUP)
            if (group.isEmpty()) {
                appendLine("まだ記録がありません。")
            } else {
                appendLine("| 順位 | タイム | メンバー | 人数 | 日付 |")
                appendLine("|--:|--:|:--|--:|:--|")
                group.forEachIndexed { i, r ->
                    appendLine("| ${i + 1} | ${TimeFormat.format(r.ticks)} | ${cell(r.players.joinToString("、"))} | ${r.players.size} | ${date(r.date)} |")
                }
            }
        }
    }

    // ---- 討伐状況 ----

    private fun progressPage(): String = buildString {
        val progress = plugin.progressManager
        val order = progress.order()
        val types = orderedBosses()
        val players = progress.players()
            .map { uuid -> Triple(uuid, playerName(uuid), progress.cleared(uuid)) }
            .filter { it.third.isNotEmpty() }

        appendLine("# 討伐状況")
        appendLine()
        appendLine("旅商人からのボス戦で勝つと、参加して最後まで脱落しなかった全員が、そのボスを倒したことになります。")
        appendLine()

        appendLine("## ボスごとの討伐人数")
        appendLine()
        appendLine("| ボス | 倒した人数 |")
        appendLine("|:--|--:|")
        for (type in types) {
            val count = players.count { type.id.lowercase() in it.third }
            appendLine("| ${emoji(type.icon.type)}${name(settings(type))} | $count 人 |")
        }
        appendLine()

        if (order.isNotEmpty()) {
            val complete = players.filter { p -> order.all { it in p.third } }.map { it.second }.sorted()
            appendLine("## 全制覇した人")
            appendLine()
            appendLine(if (complete.isEmpty()) "まだいません。" else complete.joinToString("、") { cell(it) })
            appendLine()
        }

        appendLine("## プレイヤーごと")
        appendLine()
        if (players.isEmpty()) {
            appendLine("まだ誰もボスを倒していません。")
            return@buildString
        }
        appendLine("| プレイヤー | 倒したボス | 次に挑むボス |")
        appendLine("|:--|--:|:--|")
        val rows = players.map { (_, name, cleared) ->
            val count = if (order.isEmpty()) cleared.size else order.count { it in cleared }
            val next = order.firstOrNull { it !in cleared }
                ?.let { id -> plugin.bossRegistry.get(id)?.let { name(settings(it)) } }
                ?: if (order.isEmpty()) "-" else "全制覇"
            Triple(name, count, next)
        }.sortedWith(compareByDescending<Triple<String, Int, String>> { it.second }.thenBy { it.first.lowercase() })
        val total = if (order.isEmpty()) types.size else order.size
        for ((name, count, next) in rows) {
            appendLine("| ${cell(name)} | $count / $total | $next |")
        }
    }

    // ---- 部品 ----

    /** 解放の順に並べたボス（順番に無いボスは後ろ） */
    private fun orderedBosses(): List<BossType> {
        val registry = plugin.bossRegistry
        val inOrder = plugin.progressManager.order().mapNotNull { registry.get(it) }
        return inOrder + registry.all().filter { it !in inOrder }
    }

    private fun settings(type: BossType): BossSettings = BossSettings.load(plugin.configManager.file(type.configPath))

    private fun name(s: BossSettings): String = cell(PlainTextComponentSerializer.plainText().serialize(s.displayName))

    private fun playerName(uuid: UUID): String = plugin.server.getOfflinePlayer(uuid).name ?: "（名前不明）"

    /** Minecraft の絵文字（:diamond_sword: のような形）。頭・旗・盾・看板などは絵文字にならないので付けない */
    private fun emoji(material: Material): String {
        val key = material.key.key
        if (NO_EMOJI_SUFFIXES.any { key.endsWith(it) } || key in NO_EMOJI) return ""
        return ":$key: "
    }

    /** 表のセルに入れる文字（| を消す） */
    private fun cell(text: String): String = text.replace("|", "｜")

    private fun minutes(ticks: Int): String {
        val sec = ticks / 20
        return if (sec % 60 == 0) "${sec / 60} 分" else "${sec / 60} 分 ${sec % 60} 秒"
    }

    private fun seconds(ticks: Int): String = "${number(ticks / 20.0)} 秒"

    private fun ticks(ticks: Int): String = "$ticks tick（約 ${number(ticks / 20.0)} 秒）"

    private fun number(value: Double): String =
        if (value == Math.floor(value)) value.toLong().toString() else "%.2f".format(value).trimEnd('0').trimEnd('.')

    private fun date(millis: Long): String =
        if (millis <= 0) "-" else DATE.format(Instant.ofEpochMilli(millis))

    companion object {
        private val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneId.systemDefault())
        private val NO_EMOJI_SUFFIXES = listOf("_head", "_skull", "_banner", "_sign")
        private val NO_EMOJI = setOf("shield", "decorated_pot", "conduit")
    }
}
