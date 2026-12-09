// SPDX-FileCopyrightText: 2026 AcideFluorhydrique
// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.acidefluorhydrique.carrot

import io.github.acidefluorhydrique.carrot.bot.Sim
import io.github.acidefluorhydrique.carrot.bot.Target
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 毒不疊加。射程裡先挑「這發能把每跳加深」的人：有護甲的優先，
 * 沒有才輪到其他人。同一層裡仍是玩家選的最前／最血／最近。
 * 大家都已經不比這座塔淺時，退回原本的目標模式去續時間。
 */
class PoisonTargetTest {

    @Test
    fun anArmoredEnemyWithAShallowerDoseBeatsWhoeverIsFurtherAlong() {
        val (sim, tower) = place(TargetMode.FIRST)
        val hit = shot(
            sim, tower,
            foe(tower, EnemyKind.TANK, travelled = 10f, hp = 80),
            foe(tower, EnemyKind.GRUNT, travelled = 500f, hp = 40)
        )
        assertEquals(EnemyKind.TANK, hit.kind)
    }

    @Test
    fun aShallowerDoseBeatsAFullyDosedLeader() {
        val (sim, tower) = place(TargetMode.FIRST)
        val hit = shot(
            sim, tower,
            foe(tower, EnemyKind.TANK, travelled = 900f, hp = 80, poison = tower.poisonDamage, timer = 30),
            foe(tower, EnemyKind.GRUNT, travelled = 10f, hp = 40)
        )
        assertEquals(EnemyKind.GRUNT, hit.kind)
    }

    @Test
    fun aStrongerTowerStillUpgradesAWeakerDoseOnTheArmoredEnemy() {
        val (sim, tower) = place(TargetMode.FIRST, level = 3)
        val hit = shot(
            sim, tower,
            foe(tower, EnemyKind.TANK, travelled = 10f, hp = 80, poison = 2, timer = 30),
            foe(tower, EnemyKind.GRUNT, travelled = 800f, hp = 40, poison = tower.poisonDamage, timer = 30)
        )
        assertEquals(EnemyKind.TANK, hit.kind)
        assertEquals(tower.poisonDamage, hit.poisonPerTick)
    }

    @Test
    fun firstStrongestAndClosestStillDecideInsideOneTier() {
        val furthest = shot(
            place(TargetMode.FIRST),
            foeTravelled(10f, hp = 40),
            foeTravelled(500f, hp = 41)
        )
        assertEquals(41, furthest.maxHp)

        val strongest = shot(
            place(TargetMode.STRONGEST),
            foeHp(20),
            foeHp(90)
        )
        assertEquals(90, strongest.maxHp)

        val closest = shot(
            place(TargetMode.CLOSEST),
            foeAt(0.8f, hp = 40),
            foeAt(0.2f, hp = 41)
        )
        assertEquals(41, closest.maxHp)
    }

    @Test
    fun insideTheArmoredTierTheTargetModeStillDecides() {
        val (sim, tower) = place(TargetMode.FIRST)
        val hit = shot(
            sim, tower,
            foe(tower, EnemyKind.TANK, travelled = 10f, hp = 80),
            foe(tower, EnemyKind.BOSS, travelled = 400f, hp = 200)
        )
        assertEquals(EnemyKind.BOSS, hit.kind)
    }

    @Test
    fun aFullyDosedWaveFallsBackToTheTargetMode() {
        val (sim, tower) = place(TargetMode.FIRST)
        val dose = tower.poisonDamage
        val hit = shot(
            sim, tower,
            foe(tower, EnemyKind.GRUNT, travelled = 10f, hp = 40, poison = dose, timer = 30),
            foe(tower, EnemyKind.GRUNT, travelled = 500f, hp = 41, poison = dose, timer = 30),
            foe(tower, EnemyKind.TANK, travelled = 9_000f, hp = 80, dx = tower.range * 3f)
        )
        assertEquals(41, hit.maxHp)
        assertEquals(tower.poisonDuration, hit.snapshot().poisonTimer)
        val trail = sim.enemyManager.enemies.first { it.maxHp == 40 }
        val outOfRange = sim.enemyManager.enemies.first { it.kind == EnemyKind.TANK }
        assertEquals(30, trail.snapshot().poisonTimer)
        assertEquals(0, outOfRange.poisonPerTick)
    }

    @Test
    fun arrowStillFollowsTheTargetModeWhenPoisonWouldHaveSwitched() {
        val (sim, tower) = place(TargetMode.STRONGEST, TowerType.ARROW)
        val hit = shot(
            sim, tower,
            foe(tower, EnemyKind.TANK, travelled = 500f, hp = 30),
            foe(tower, EnemyKind.GRUNT, travelled = 10f, hp = 200)
        )
        assertEquals(EnemyKind.GRUNT, hit.kind)
    }

    private fun foeTravelled(travelled: Float, hp: Int): (Tower) -> EnemySnapshot =
        { tower -> foe(tower, EnemyKind.GRUNT, travelled, hp) }

    private fun foeHp(hp: Int): (Tower) -> EnemySnapshot =
        { tower -> foe(tower, EnemyKind.GRUNT, travelled = 10f, hp = hp) }

    private fun foeAt(fraction: Float, hp: Int): (Tower) -> EnemySnapshot =
        { tower -> foe(tower, EnemyKind.GRUNT, travelled = 10f, hp = hp, dx = tower.range * fraction) }

    private fun shot(placed: Pair<Sim, Tower>, vararg foes: (Tower) -> EnemySnapshot): Enemy {
        val (sim, tower) = placed
        return shot(sim, tower, *foes.map { it(tower) }.toTypedArray())
    }

    private fun shot(sim: Sim, tower: Tower, vararg foes: EnemySnapshot): Enemy {
        sim.enemyManager.restore(
            sim.level,
            EnemyManagerSnapshot(
                phase = EnemyManager.PHASE_RESTING,
                waveIndex = 0,
                groupIndex = 0,
                spawnedInGroup = 0,
                spawnTimer = 0,
                restTimer = 9_999,
                enemies = foes.toList()
            )
        )
        val before = sim.enemyManager.enemies.associateWith { it.hp to it.snapshot().poisonTimer }
        tower.cooldown = 0
        val enemies = sim.enemyManager.enemies
        sim.towerManager.update(enemies, sim.obstacleManager)
        // 目標不在塔心上時子彈還在飛。冷卻拉滿，避免飛到之前又打出第二發。
        tower.cooldown = 10_000
        repeat(80) { sim.towerManager.update(enemies, sim.obstacleManager) }
        val hit = enemies.filter { enemy ->
            val (hp, timer) = before.getValue(enemy)
            enemy.hp != hp || enemy.snapshot().poisonTimer != timer
        }
        assertEquals(hit.joinToString { it.kind.name }, 1, hit.size)
        return hit.single()
    }

    private fun place(mode: TargetMode, type: TowerType = TowerType.POISON, level: Int = 1): Pair<Sim, Tower> {
        val sim = Sim(Target.parse("normal-9"))
        GameState.gold = 500
        for (row in 0 until GameMap.ROWS) {
            for (col in 0 until GameMap.COLS) {
                val tower = sim.build(col, row, type, mode) ?: continue
                tower.level = level
                return sim to tower
            }
        }
        error("nowhere to build")
    }

    private fun foe(
        tower: Tower,
        kind: EnemyKind,
        travelled: Float,
        hp: Int,
        dx: Float = 0f,
        poison: Int = 0,
        timer: Int = 0
    ) = EnemySnapshot(
        kind = kind.name,
        pathIndex = 0,
        distanceTravelled = travelled,
        x = tower.centerX + dx,
        y = tower.centerY,
        hp = hp,
        maxHp = hp,
        baseSpeed = 1f,
        goldReward = 1,
        slowFactor = 1f,
        slowTimer = 0,
        poisonDamage = poison,
        poisonTimer = timer
    )
}
