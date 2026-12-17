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
import com.spd.mod.mechanics.AutorunKeys.Kind;
import com.spd.mod.mechanics.AutorunKeys.State;
import com.shatteredpixel.shatteredpixeldungeon.utils.GLog;
import com.watabou.utils.Callback;

import java.util.HashSet;

/** One decision per native input opportunity. A new scene or Run resets all deferrals. */
final class AutorunController implements Callback {
    private AutorunPath path;
    private final HashSet<Item> skipped = new HashSet<>();
    private Item pickup;
    private boolean retried;
    private final AutorunKeys keys = new AutorunKeys();
    private boolean[] deferred;
    private int attempted = -1;
    private int returnCell = -1;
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
        if (path == null) {
            path = new AutorunPath(level);
            deferred = new boolean[level.length()];
        }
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

        keys.reset();
        if (attempted >= 0) {
            Heap opened = level.heaps.get(attempted, null);
            if (path.locked(attempted) || (opened != null && opened.type != Heap.Type.HEAP)) {
                deferred[attempted] = true;
            }
            attempted = -1;
        }
        boolean returning = clear && hero.belongings.getItem(Amulet.class) != null;
        if (returning && !level.locked && stairs(hero, level, true, null)) return true;

        Heap here = level.heaps.get(hero.pos, null);
        if (pickup != null && here != null && here.peek() == pickup) {
            if (!retried && AutorunInventory.makeRoom(hero, level, pickup)) {
                retried = true;
                return submit(hero, new HeroAction.PickUp(hero.pos));
            }
            skipped.add(pickup);
        } else if (pickup instanceof Key) {
            java.util.Arrays.fill(deferred, false);
        }
        pickup = null;
        retried = false;

        int loot = -1, grass = -1, frontier = -1, door = -1, stand = -1;
        for (int i = 0; i < path.size; i++) {
            int p = path.cells[i];
            if (door == -1) {
                door = path.adjacentDoor(p, deferred);
                while (door != -1) {
                    Kind kind = path.key(door);
                    State state = keys.state(hero, level, kind);
                    if (state != State.ON_FLOOR && !(kind == Kind.CRYSTAL && state == State.EMPTY)) break;
                    deferred[door] = true;
                    door = path.adjacentDoor(p, deferred);
                }
                stand = p;
            }
            Heap heap = level.heaps.get(p, null);
            if (available(hero, level, p, heap)) {
                if (heap.type == Heap.Type.HEAP && heap.peek() instanceof Key) {
                    loot = p;
                    break;
                }
                if (loot == -1 || p == destination) loot = p;
            }
            if (i > 0 && path.grass(p) && (grass == -1 || p == destination)) grass = p;
            if (path.frontier(p) && (frontier == -1 || p == destination)) frontier = p;
        }
        if (loot != -1) {
            if (loot != hero.pos) return move(hero, loot);
            if (here.type != Heap.Type.HEAP) {
                attempted = loot;
                if (keys.state(hero, level, chestKey(here)) == State.EMPTY) {
                    here.open(hero);
                    hero.spendAndNext(Key.TIME_TO_UNLOCK);
                    return true;
                }
                return submit(hero, new HeroAction.OpenChest(loot));
            }
            pickup = here.peek();
            return submit(hero, new HeroAction.PickUp(loot));
        }
        if (door != -1) {
            if (stand != hero.pos) return move(hero, stand);
            if (path.key(door) == Kind.IRON && AutorunPath.DOOR >= 0
                    && keys.state(hero, level, Kind.IRON) == State.EMPTY) {
                Level.set(door, AutorunPath.DOOR);
                GameScene.updateMap(door);
                hero.spendAndNext(Key.TIME_TO_UNLOCK);
                return true;
            }
            attempted = door;
            return submit(hero, new HeroAction.Unlock(door));
        }
        if (ability != null && !level.locked) {
            if (returning && stairs(hero, level, true, ability)) return true;
            // A transparent door can leave a fully visible but unreachable room.
            int remote = -1;
            for (Heap heap : level.heaps.valueList()) {
                int p = heap.pos;
                if (path.first[p] >= 0 || !available(hero, level, p, heap) || !path.canFlash(p)) continue;
                remote = p;
                if (heap.type == Heap.Type.HEAP && heap.peek() instanceof Key) break;
            }
            if (remote >= 0 && flash(hero, ability, remote)) return true;
        }
        if (grass != -1) return move(hero, grass);
        if (frontier != -1) return move(hero, frontier);
        if (ability != null && !level.locked) {
            for (int p = 0; p < level.length(); p++) {
                if (path.first[p] < 0 && path.known(p) && (path.grass(p) || path.frontier(p))
                        && path.canFlash(p) && flash(hero, ability, p)) return true;
            }
            if (clear) {
                int unseen = path.unexplored();
                if (unseen >= 0 && flash(hero, ability, unseen)) return true;
            }
            if (returnCell >= 0) {
                int back = returnCell;
                returnCell = -1;
                if (path.first[back] < 0 && path.canFlash(back) && ability.flash(back)) return true;
            }
        }
        return clear && !level.locked && !returning && stairs(hero, level, false, ability);
    }

    private boolean flash(Hero hero, ModAutoAttack ability, int cell) {
        int origin = hero.pos;
        if (!ability.flash(cell)) return false;
        if (returnCell < 0) returnCell = origin;
        path.surveyed[cell] = true;
        return true;
    }

    private static Kind chestKey(Heap heap) {
        if (heap.type == Heap.Type.LOCKED_CHEST) return Kind.GOLD;
        if (heap.type == Heap.Type.CRYSTAL_CHEST) return Kind.CRYSTAL;
        return null;
    }

    private boolean available(Hero hero, Level level, int p, Heap heap) {
        return heap != null && !deferred[p] && (heap.seen || level.heroFOV[p])
                && heap.peek() != null && !skipped.contains(heap.peek()) && collectable(heap.type)
                && keys.state(hero, level, chestKey(heap)) != State.ON_FLOOR;
    }

    private static boolean collectable(Heap.Type type) {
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
            return ability != null && path.canFlash(cell) && ability.flash(cell);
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
