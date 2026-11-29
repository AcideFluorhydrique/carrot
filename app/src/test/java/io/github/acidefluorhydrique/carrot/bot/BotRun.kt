// SPDX-FileCopyrightText: 2026 AcideFluorhydrique
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.acidefluorhydrique.carrot.bot

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

/**
 * 機器人玩家的入口，由 .github/workflows/bot.yml 呼叫：
 *
 *     ./gradlew :app:testDebugUnitTest --tests '*.BotRun' -Pbot.target=hard-12 -Pbot.minutes=15
 *
 * 沒給 bot.target 時跳過，所以一般的 `testDebugUnitTest` 不會跑它。
 *
 * 輸出到 bot.out（預設 app/build/bot）：
 * - `<target>.md`：結果、最終佈局、手速測試、逐步操作紀錄。
 * - `<target>.plan.txt`：計畫本身，放進 tools/bot/plans/ 就會成為下一次搜尋的起點之一。
 * - `<target>.row.md`：給總表用的一列。
 */
class BotRun {

    @Test
    fun run() {
        val name = System.getProperty("bot.target").orEmpty()
        assumeTrue("pass -Pbot.target=normal-N, hard-N or endless", name.isNotBlank())
        val minutes = System.getProperty("bot.minutes")?.toDoubleOrNull() ?: 10.0
        val out = File(System.getProperty("bot.out") ?: "build/bot").apply { mkdirs() }

        val target = Target.parse(name)
        val geo = Geometry(target.level)
        val started = System.currentTimeMillis()
        val deadline = started + (minutes * 60_000).toLong()

        val seeds = ArrayList<Plan>()
        // bot.yml 的 from_run 會把上一輪的計畫放成 <target>.plan.txt，原本提交的那份改名成 .committed，兩份都當起點
        for (suffix in listOf("plan.txt", "committed.plan.txt")) {
            val saved = File("../tools/bot/plans/${target.name}.$suffix")
            if (saved.isFile) seeds += Plan.parse(saved.readText())
        }
        val layout = target.layout
        if (layout == null) {
            seeds += Seeder.seeds(geo, target.endless)
            // 賣塔只用在一般關卡的最後一波；每個起點都給一份開著的，讓搜尋兩邊都看得到
            if (!target.endless) seeds += seeds.toList().map { it.copy(salvage = !it.salvage) }
        } else {
            val base = Seeder.fromLayout(geo, layout, nukeAt = 0.85f)
            seeds += base
            seeds += base.copy(call = CallPolicy.WHEN_CLEAR)
        }
        // 冰彈：每個還沒用冰彈的起點都給一份會用的，讓搜尋從兩邊出發
        if (target.endless) seeds += seeds.filter { it.freezeAt >= 1f }.map { it.copy(freezeAt = 0.6f) }

        // 每次執行換一組亂數，重跑同一關才會走不同的路，而不是把上次走過的路再走一遍
        val seed = System.getProperty("bot.seed")?.toLongOrNull() ?: 0L
        val search = Search(target, geo, Random(target.name.hashCode().toLong() xor seed)) { println("[${target.name}] $it") }
        val (plan, outcome) = search.run(seeds, deadline)
        val seconds = (System.currentTimeMillis() - started) / 1000

        // Keep the geometry-first heuristic separate so the search gain can be compared to a simple baseline.
        val baselinePlan = if (target.endless) null else Seeder.coverageBaseline(geo, endless = false)
        val baseline = baselinePlan?.let { baseline ->
            listOf(60, 120).map { reaction ->
                reaction to Bot(baseline, reaction).play(target, record = reaction == 120)
            }
        }.orEmpty()

        // 同一份計畫換成較慢的反應重跑：60 影格是 1x 速度下的一秒
        // 無盡模式的重播用評分種子裡最差的那一個，和上面的成績是同一局
        val replay = if (target.endless) {
            Search.ENDLESS_SEEDS.map { target.copy(seed = it) }.minByOrNull { Bot(plan).play(it).score }!!
        } else target
        val reactions = listOf(1, 15, 30, 60, 120)
        val robustness = reactions.map { it to Bot(plan, it).play(replay) }
        val recorded = Bot(plan, if (target.endless) 1 else 120).play(replay, record = true)

        File(out, "${target.name}.plan.txt").writeText(
            "# ${target.name}: ${search.describe(outcome)}; search seed $seed\n" + plan.text()
        )
        File(out, "${target.name}.md").writeText(
            report(target, plan, outcome, recorded, robustness, baselinePlan, baseline, search.evaluations, search.restartCount, seed, seconds)
        )
        File(out, "${target.name}.row.md").writeText(
            "| ${target.name} | ${baseline.firstOrNull { it.first == 120 }?.let { short(it.second, target) } ?: "—"} " +
                "| ${robustness.firstOrNull { it.first == 120 }?.let { short(it.second, target) } ?: result(outcome, target)} " +
                "| ${robustness.joinToString(" / ") { short(it.second, target) }} " +
                "| ${recorded.layout.sumOf { row -> row.count { it.isDigit() } }} | ${search.evaluations} |\n"
        )
        println("[${target.name}] done: ${search.describe(outcome)} after ${search.evaluations} evaluations in ${seconds}s")
    }

    private fun result(o: Outcome, target: Target): String = when {
        o.won -> "✅ win, carrot ${o.carrotHp}/${o.maxCarrotHp} " + "★".repeat(o.stars)
        target.endless -> "died in wave ${o.wave} (${o.nukes} nukes, ${o.freezes} freezes)"
        o.bossDamage > 0f -> "❌ lost in wave ${o.wave}/${target.level.waves.size}, leaked ${o.leaked}/${o.maxCarrotHp}, boss took ${"%.0f".format(o.bossDamage * 100)}%"
        else -> "❌ lost in wave ${o.wave}/${target.level.waves.size}, leaked ${o.leaked}/${o.maxCarrotHp}"
    }

    private fun short(o: Outcome, target: Target): String = when {
        o.won -> "${o.stars}★ ${o.carrotHp}/${o.maxCarrotHp}"
        target.endless -> "w${o.wave}"
        else -> "✗w${o.wave} -${o.leaked}"
    }

    private fun report(
        target: Target,
        plan: Plan,
        best: Outcome,
        recorded: Outcome,
        robustness: List<Pair<Int, Outcome>>,
        baselinePlan: Plan?,
        baseline: List<Pair<Int, Outcome>>,
        evaluations: Int,
        restarts: Int,
        searchSeed: Long,
        seconds: Long
    ): String = buildString {
        appendLine("## ${target.name}")
        appendLine()
        appendLine("**Best found: ${result(best, target)}** · ${evaluations} games simulated, $restarts diversified restarts, ${seconds / 60} min · search seed `$searchSeed`")
        appendLine()
        appendLine("This is the best result found within the search budget, not a proof that no better plan exists.")
        if (!target.endless) {
            appendLine("Search ranks plans by their worse result at 1- and 2-second decision intervals.")
        }
        if (target.endless) {
            appendLine()
            appendLine("Endless waves are shuffled per run; every plan is played on seeds ${Search.ENDLESS_SEEDS} and scored by the worst. The replays below use that seed.")
        }
        appendLine()
        appendLine("### Heuristic baseline vs searched plan")
        appendLine()
        if (baselinePlan != null) {
            appendLine("The baseline is a deterministic, precomputed geometry-first coverage plan. It is a transparent heuristic reference, not a live model of how a human reacts to the wave.")
            appendLine()
            appendLine("| Decisions every | Coverage heuristic | Search plan |")
            appendLine("|---|---|---|")
            for (reaction in listOf(60, 120)) {
                val baselineResult = baseline.first { it.first == reaction }.second
                val searchResult = robustness.first { it.first == reaction }.second
                appendLine("| ${reaction / 60}s | ${result(baselineResult, target)} | ${result(searchResult, target)} |")
            }
            appendLine()
            appendLine("<details><summary>Coverage heuristic layout and actions (2-second decisions)</summary>")
            appendLine()
            appendLine("Layout:")
            appendLine()
            appendLine("```")
            baseline.first { it.first == 120 }.second.layout.forEach { appendLine(it) }
            appendLine("```")
            appendLine()
            appendLine("Action log:")
            appendLine()
            appendLine("```")
            baseline.first { it.first == 120 }.second.log.forEach { appendLine(it) }
            appendLine("```")
            appendLine("</details>")
        } else {
            appendLine("No finite-level coverage baseline is run for endless mode.")
        }
        appendLine()
        appendLine("### Search plan across decision intervals")
        appendLine()
        appendLine("One decision interval is the time between checks for the next planned action; 60 frames equal 1 second at 1x speed.")
        appendLine()
        appendLine("| Decisions every | Result | Carrot | Kills | Gold left |")
        appendLine("|---|---|---|---|---|")
        for ((reaction, o) in robustness) {
            appendLine("| $reaction frames (${"%.1f".format(reaction / 60f)}s) | ${result(o, target)} | ${o.carrotHp}/${o.maxCarrotHp} | ${o.kills} | ${o.gold} |")
        }
        appendLine()
        appendLine("Final layout (`--` path, `##` permanent, `()` obstacle left, letter + level = tower; ${Codes.legend}):")
        appendLine()
        appendLine("```")
        recorded.layout.forEach { appendLine(it) }
        appendLine("```")
        appendLine()
        appendLine("Early wave calls: ${plan.call}" + if (target.endless) ", nuke when an enemy has walked ${"%.0f".format(plan.nukeAt * 100)}% of the path, freeze at ${"%.0f".format(plan.freezeAt * 100)}%" else ", sell passed towers in the last wave: ${plan.salvage}")
        appendLine()
        val leaks = recorded.log.filter { "LEAK " in it }
        if (leaks.isNotEmpty()) {
            appendLine("Leaks (${recorded.leaked} carrot HP in all):")
            appendLine()
            appendLine("```")
            leaks.forEach { appendLine(it) }
            appendLine("```")
            appendLine()
        }
        appendLine("<details><summary>Every action, in order</summary>")
        appendLine()
        appendLine("```")
        recorded.log.forEach { appendLine(it) }
        appendLine("```")
        appendLine("</details>")
        appendLine()
    }
}
