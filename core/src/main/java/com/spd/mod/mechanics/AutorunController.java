package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.Dungeon;
import com.shatteredpixel.shatteredpixeldungeon.actors.Char;
import com.shatteredpixel.shatteredpixeldungeon.actors.buffs.Buff;
import com.shatteredpixel.shatteredpixeldungeon.actors.hero.Hero;
import com.shatteredpixel.shatteredpixeldungeon.actors.hero.HeroAction;
import com.shatteredpixel.shatteredpixeldungeon.actors.mobs.Mob;
import com.shatteredpixel.shatteredpixeldungeon.actors.mobs.npcs.NPC;
import com.shatteredpixel.shatteredpixeldungeon.items.Amulet;
import com.shatteredpixel.shatteredpixeldungeon.items.Heap;
import com.shatteredpixel.shatteredpixeldungeon.items.Item;
import com.shatteredpixel.shatteredpixeldungeon.items.keys.Key;
import com.shatteredpixel.shatteredpixeldungeon.levels.Level;
import com.shatteredpixel.shatteredpixeldungeon.levels.features.LevelTransition;
import com.shatteredpixel.shatteredpixeldungeon.scenes.GameScene;
import com.shatteredpixel.shatteredpixeldungeon.utils.GLog;
import com.watabou.utils.Callback;

import java.util.HashSet;

/** One decision per native input opportunity. A new scene or Run resets all deferrals. */
final class AutorunController implements Callback {
    private AutorunPath path;
    private final HashSet<Item> skipped = new HashSet<>();
    private Item pickup;
    private boolean retried;
    private int chest = -1;
    private int destination = -1;
    private int from = -1, next = -1;
    private boolean transitioning;
    private boolean animating;
    private long started;
    private Mob opponent;
    private int hp, misses;

    @Override public void call() { animating = false; }

    boolean step(Hero hero, Level level, boolean clear) {
        if (animating) {
            if (System.nanoTime() - started < 3_000_000_000L) return true;
            GLog.w("Autorun stopped: attack animation interrupted.");
            return false;
        }
        if (path == null) path = new AutorunPath(level);
        if (path.level != level || transitioning) return false;
        if (hero.pos == from) path.blocked[next] = true;
        from = -1;

        ModAutoAttack ability = null;
        for (Buff buff : hero.buffs(Buff.class)) {
            if (buff instanceof ModAutoAttack && ((ModAutoAttack) buff).assassinEnabled()) {
                ability = (ModAutoAttack) buff;
                break;
            }
        }
        Mob enemy = target(hero, level);
        if (enemy != null) {
            if (enemy != opponent || enemy.HP != hp) misses = 0;
            opponent = enemy;
            hp = enemy.HP;
            if (misses >= 12) {
                GLog.w("Autorun stopped: attacks are not making progress.");
                return false;
            }
            if (ability != null) {
                int landing = ability.landing(enemy);
                if (landing >= 0 && path.safe(landing)) {
                    misses++;
                    animating = true;
                    started = System.nanoTime();
                    ability.strike(enemy, landing, this);
                    return true;
                }
            }
            if (hero.canAttack(enemy)) {
                misses++;
                return submit(hero, new HeroAction.Attack(enemy));
            }
        } else {
            opponent = null;
        }

        path.scan(hero.pos);
        if (enemy != null) {
            for (int i = 1; i < path.size; i++) {
                int p = path.cells[i];
                if (level.distance(p, enemy.pos) == 1) return move(hero, p);
            }
            GLog.w("Autorun stopped: no safe approach to enemy.");
            return false;
        }

        boolean returning = clear && hero.belongings.getItem(Amulet.class) != null;
        if (returning && !level.locked && stairs(hero, level, true, ability)) return true;

        Heap here = level.heaps.get(hero.pos, null);
        if (pickup != null && here != null && here.peek() == pickup) {
            if (!retried && AutorunInventory.makeRoom(hero, level, pickup)) {
                retried = true;
                return submit(hero, new HeroAction.PickUp(hero.pos));
            }
            skipped.add(pickup);
        }
        pickup = null;
        retried = false;

        int loot = -1, grass = -1, frontier = -1, door = -1, stand = -1;
        for (int i = 0; i < path.size; i++) {
            int p = path.cells[i];
            if (door == -1) {
                door = path.adjacentDoor(p);
                stand = p;
            }
            Heap heap = level.heaps.get(p, null);
            if (heap != null && (heap.seen || level.heroFOV[p]) && heap.peek() != null
                    && !skipped.contains(heap.peek())
                    && collectable(heap.type)) {
                if (p == chest && heap.type != Heap.Type.HEAP) {
                    skipped.add(heap.peek());
                    continue;
                }
                if (loot == -1 || p == destination) loot = p;
            }
            if (i > 0 && path.grass(p) && (grass == -1 || p == destination)) grass = p;
            if (path.frontier(p) && (frontier == -1 || p == destination)) frontier = p;
        }
        chest = -1;
        if (loot != -1) {
            if (loot != hero.pos) return move(hero, loot);
            if (here.type == Heap.Type.LOCKED_CHEST || here.type == Heap.Type.CRYSTAL_CHEST) {
                // Preserve the real heap type for native effects. No synthetic keys.
                chest = loot;
                here.open(hero);
                hero.spendAndNext(Key.TIME_TO_UNLOCK);
                return true;
            }
            if (here.type != Heap.Type.HEAP) {
                chest = loot;
                return submit(hero, new HeroAction.OpenChest(loot));
            }
            pickup = here.peek();
            return submit(hero, new HeroAction.PickUp(loot));
        }
        if (door != -1) {
            if (stand != hero.pos) return move(hero, stand);
            Level.set(door, path.door(door));
            GameScene.updateMap(door);
            hero.spendAndNext(Key.TIME_TO_UNLOCK);
            return true;
        }
        if (grass != -1) return move(hero, grass);
        if (frontier != -1) return move(hero, frontier);
        if (!clear || level.locked) return false;
        if (ability != null) {
            int unseen = path.unexplored();
            if (unseen >= 0 && ability.flash(unseen)) {
                path.surveyed[unseen] = true;
                return true;
            }
        }
        return !returning && stairs(hero, level, false, ability);
    }

    static boolean collectable(Heap.Type type) {
        return type == Heap.Type.HEAP || type == Heap.Type.CHEST || type == Heap.Type.LOCKED_CHEST
                || type == Heap.Type.CRYSTAL_CHEST || type == Heap.Type.SKELETON
                || type == Heap.Type.REMAINS || type == Heap.Type.TOMB;
    }

    private boolean stairs(Hero hero, Level level, boolean up, ModAutoAttack ability) {
        int cell = up ? level.entrance() : level.exit();
        if (cell <= 0 || cell >= level.length()) return false;
        if (up) {
            LevelTransition t = level.getTransition(cell);
            if (t == null || t.destDepth != Dungeon.depth-1 || t.destBranch != Dungeon.branch
                    || (t.type != LevelTransition.Type.REGULAR_ENTRANCE
                    && !(Dungeon.depth == 1 && "SURFACE".equals(t.type.name())))) return false;
        } else if (!AutorunInventory.ordinaryExit(level, cell)) return false;
        if (hero.pos != cell) {
            if (path.first[cell] >= 0) return move(hero, cell);
            return ability != null && path.safe(cell) && ability.flash(cell);
        }
        if (level.heaps.get(cell, null) != null || !hero.handle(cell)) return false;
        transitioning = true;
        hero.next();
        return true;
    }

    private Mob target(Hero hero, Level level) {
        Mob nearest = null;
        int distance = Integer.MAX_VALUE;
        for (Mob mob : level.mobs) {
            if (mob.alignment != Char.Alignment.ENEMY || mob instanceof NPC || !mob.isAlive()
                    || !level.heroFOV[mob.pos] || mob.invisible > 0 || mob.state == mob.SLEEPING
                    || hero.isCharmedBy(mob) || mob.isInvulnerable(hero.getClass())) continue;
            int d = level.distance(hero.pos, mob.pos);
            if (d < distance || (d == distance && mob == opponent)) {
                nearest = mob;
                distance = d;
            }
        }
        return nearest;
    }

    private boolean move(Hero hero, int goal) {
        destination = goal;
        from = hero.pos;
        next = path.first[goal];
        return submit(hero, new HeroAction.Move(next));
    }

    private boolean submit(Hero hero, HeroAction action) {
        hero.curAction = action;
        hero.next();
        return true;
    }
}
