package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.Dungeon;
import com.shatteredpixel.shatteredpixeldungeon.actors.Char;
import com.shatteredpixel.shatteredpixeldungeon.actors.Actor;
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
import java.util.HashMap;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** One decision per native input opportunity. A new scene or Run resets all deferrals. */
final class AutorunController implements Callback {
    private AutorunPath path;
    private int patrol = -1;
    private final HashSet<Item> skipped = new HashSet<>();
    private final Set<Item> rescueTried = Collections.newSetFromMap(new IdentityHashMap<Item, Boolean>());
    private Item pickup;
    private boolean retried;
    private boolean lootChanged = true;
    private final AutorunKeys keys = new AutorunKeys();
    private final AutorunEquipment equipment = new AutorunEquipment();
    private final AutorunConsumables consumables = new AutorunConsumables();
    private final AutorunTrinket trinket = new AutorunTrinket();
    private final AutorunRanged ranged = new AutorunRanged();
    private final AutorunShop shop = new AutorunShop();
    private boolean[] deferred;
    private int attempted = -1;
    private int entryDoor = -1, entryStand = -1;
    private int returnCell = -1;
    private int destination = -1;
    private int from = -1, next = -1;
    private volatile HeroAction.Move motion;
    private boolean motionContinued;
    private boolean transitioning;
    private boolean routeClear, routeReturning, routeLocked;
    private Item routeItem;
    private Heap.Type routeType;
    private boolean animating;
    private long started;
    private Mob opponent;
    private final HashMap<Mob, Integer> deferredEnemies = new HashMap<>();
    private boolean retreatWaiting, hazardWaiting, transitionRejected;
    private String obstruction;
    private ModAutorun.Attack remote;
    private int pursuit;

    @Override public void call() { animating = false; }

    boolean step(Hero hero, Level level, boolean clear, boolean combo) {
        if (!level.locked && !clear) obstruction = null;
        if (clear && !level.locked && obstruction == null) patrol = -1;
        if (animating) {
            if (System.nanoTime() - started < 3_000_000_000L) return true;
            GLog.w("Autorun stopped: attack animation interrupted.");
            return false;
        }
        if (path == null) {
            path = new AutorunPath(level);
            deferred = new boolean[level.length()];
        }
        if (path.level != level) return false;
        if (transitioning) {
            // RunTag only calls step when native input is ready again.
            // If the same floor is still active, the transition was refused.
            transitioning = false;
            GLog.w("Autorun stopped: native floor transition did not complete.");
            return false;
        }
        transitionRejected = false;
        if (lootChanged && !hero.belongings.lostInventory()) {
            lootChanged = false;
            prepareLoot(hero);
        }
        boolean continuing = opponent == null && from >= 0 && hero.pos == next && path.hasRoute();
        path.prepare(hero);
        if (hero.pos == from) {
            // A native interruption can cancel a continuation before it moves.
            // Retry through the ordinary controller before blocking the tile.
            if (motionContinued) path.discardRoute();
            else path.failed(next);
        }
        motion = null;
        motionContinued = false;
        from = -1;
        if (!protect(hero, hero.pos)) return false;
        if (!path.hazard(hero.pos) && !level.pit[hero.pos]) hazardWaiting = false;
        // On a locked floor, an attackable stationary objective may be the
        // only way to end a faster mobile foe's invulnerability. Once in
        // reach, allow ordinary combat rather than fleeing it forever.
        boolean warned = path.warned(hero.pos);
        Mob objective = path.mobileDanger(hero.pos) ? target(hero, level) : null;
        boolean fightObjective = level.locked && objective != null
                && Char.hasProp(objective, Char.Property.IMMOVABLE)
                && hero.canAttack(objective) && !path.hazard(hero.pos);
        boolean endangered = path.dangerous(hero.pos);
        if (endangered && !fightObjective) {
            path.discardRoute();
            path.allowTraps(false);
            path.allowBlobs(false);
            int escape = evade(hero, objective);
            if (escape < 0 && path.hasBlobs()) {
                path.allowBlobs(true);
                escape = evade(hero, objective);
            }
            if (escape < 0) {
                path.allowTraps(true);
                escape = evade(hero, objective);
            }
            if (escape >= 0 && !hero.rooted) {
                opponent = null;
                retreatWaiting = false;
                return walk(hero, escape);
            }
            // A warning can resolve on the next turn. If walking cannot
            // leave its area, flash before trying ordinary combat.
            if (warned && flashRetreat(hero)) {
                opponent = null;
                retreatWaiting = false;
                return true;
            }
            // Boxed in: combat below may clear an occupied escape route.
            // Only try native attacks that can be made from this position.
        }
        if (!endangered) retreatWaiting = false;
        Mob enemy;
        while ((enemy = target(hero, level, endangered)) != null) {
            opponent = enemy;
            retreatWaiting = false;
            ModAutoAttack ability = combo ? ability(hero) : null;
            path.allowTraps(false);
            if (ability != null) {
                int landing = ability.landing(enemy);
                if (landing >= 0 && path.safe(landing) && protect(hero, landing)) {
                    animating = true;
                    started = System.nanoTime();
                    ability.strike(enemy, landing, this);
                    return true;
                }
            }
            if (hero.canAttack(enemy)) {
                return submit(hero, new HeroAction.Attack(enemy));
            }
            if (!executableSentry(hero, enemy) && ranged.attack(hero, enemy)) {
                return true;
            }
            path.allowTraps(false);
            path.allowBlobs(false);
            int approach = approach(hero, level, enemy);
            if (approach < 0 && path.hasBlobs()) {
                path.allowBlobs(true);
                approach = approach(hero, level, enemy);
            }
            if (approach < 0) {
                path.allowTraps(true);
                approach = approach(hero, level, enemy);
            }
            if (approach >= 0) return move(hero, approach);
            if (flashNear(hero, enemy)) return true;
            // Do not retry the same unreachable enemy until it moves or
            // becomes attackable from a new position.
            deferredEnemies.put(enemy, enemy.pos);
            GLog.w("Autorun: deferring unreachable enemy at " + enemy.pos);
        }
        opponent = null;
        if (endangered) {
            if (!warned && flashRetreat(hero)) {
                retreatWaiting = false;
                return true;
            }
            if (!retreatWaiting) {
                GLog.w("Autorun: no safe retreat or attack; waiting for an opening.");
                retreatWaiting = true;
            }
            // Native time advances, allowing mobs, roots and hazards to
            // change. Never spin on a render frame or keep stale blocked cells.
            return waitTurn(hero);
        }

        if (pursueAttack(hero, level, combo)) return true;
        if (enterUnlockedDoor(hero)) return true;
        path.surveyed[hero.pos] = true;
        if (!path.inBlob(hero.pos) && path.safe(hero.pos)
                && consumables.drinkStrength(hero)) return true;
        if (equipment.manage(hero)) return true;
        keys.reset();
        if (attempted >= 0) {
            Heap opened = level.heaps.get(attempted, null);
            if (path.locked(attempted) || (opened != null && opened.type != Heap.Type.HEAP)) {
                deferred[attempted] = true;
            }
            attempted = -1;
        }
        boolean returning = clear && hero.belongings.getItem(Amulet.class) != null;

        Heap here = level.heaps.get(hero.pos, null);
        if (pickup != null && here != null && here.peek() == pickup) {
            if (!retried && AutorunInventory.makeRoom(hero, level, pickup)) {
                retried = true;
                lootChanged |= needsPreparation(pickup);
                return submit(hero, new HeroAction.PickUp(hero.pos));
            }
            skipped.add(pickup);
        } else if (pickup instanceof Key) {
            java.util.Arrays.fill(deferred, false);
        }
        pickup = null;
        retried = false;

        if (!returning && !level.locked && !path.inBlob(hero.pos) && path.safe(hero.pos)
                && trinket.manage(hero, level)) return true;

        if (continuing && path.hasRoute() && clear == routeClear && returning == routeReturning && level.locked == routeLocked
                && unchangedLoot(hero, level)) {
            int step = path.resume(hero.pos);
            if (step >= 0) return walk(hero, step);
        }
        routeClear = clear;
        routeReturning = returning;
        routeLocked = level.locked;

        // An item on this cell wins unless a key, a previous loot target
        // or the return stairs could take precedence.
        if (!returning && available(hero, level, hero.pos, here)
                && (here.peek() instanceof Key && here.type == Heap.Type.HEAP
                || !otherPriority(hero, level, hero.pos))) {
            return collect(hero, level, here);
        }
        // Exhaust ordinary routes before considering protected crossings.
        path.allowTraps(false);
        path.allowBlobs(false);
        if (explore(hero, level, clear, returning)) return true;
        if (transitionRejected) return false;
        if (path.hasBlobs()) {
            path.allowBlobs(true);
            if (explore(hero, level, clear, returning)) return true;
            if (transitionRejected) return false;
        }
        if (path.hasTraps()) {
            path.allowBlobs(path.hasBlobs());
            path.allowTraps(true);
            if (explore(hero, level, clear, returning)) return true;
            if (transitionRejected) return false;
        }
        if (!clear || level.locked || returning) {
            if (returnFromFlash(hero, level)) return true;
            if (leaveHazard(hero)) return true;
            if (clear && !level.locked && returning && rescueLoot(hero, level, true)) return true;
            if (level.locked) return retry(hero, "floor remains locked");
            if (!clear) return patrol(hero);
            return retry(hero, "no usable route to the up stairs");
        }
        if (pendingKey(level)) {
            if (returnFromFlash(hero, level)) return true;
            if (leaveHazard(hero)) return true;
            if (rescueLoot(hero, level, false)) return true;
            return retry(hero, "a floor key could not be collected");
        }
        if (shop.pendingBag(hero, level)) {
            if (returnFromFlash(hero, level)) return true;
            if (leaveHazard(hero)) return true;
            if (rescueLoot(hero, level, false)) return true;
            return retry(hero, "a shop bag must be purchased before descending");
        }
        ModAutoAttack ability = ability(hero);
        // Prefer an ordinary exit route; do not return to a previous
        // teleport origin if the exit can already be reached.
        path.allowTraps(false);
        path.allowBlobs(false);
        path.scan(hero.pos);
        if (stairs(hero, level, false, ability)) return true;
        if (transitionRejected) return false;
        if (path.hasBlobs()) {
            path.allowBlobs(true);
            path.scan(hero.pos);
            if (stairs(hero, level, false, ability)) return true;
            if (transitionRejected) return false;
        }
        if (path.hasTraps()) {
            path.allowBlobs(path.hasBlobs());
            path.allowTraps(true);
            path.scan(hero.pos);
            if (stairs(hero, level, false, ability)) return true;
            if (transitionRejected) return false;
        }
        if (returnFromFlash(hero, level)) return true;
        if (leaveHazard(hero)) return true;
        if (rescueLoot(hero, level, false)) return true;
        return retry(hero, "no usable route to the down stairs");
    }

    private boolean retry(Hero hero, String reason) {
        if (!reason.equals(obstruction)) {
            obstruction = reason;
            GLog.i("Autorun: " + reason + "; continuing patrol and retrying.");
        }
        return patrol(hero);
    }

    private int evade(Hero hero, Mob objective) {
        if (path.warned(hero.pos)) return path.warningEscape(hero.pos);
        if (path.mobileDanger(hero.pos)) {
            int step = path.evade(hero.pos, objective);
            if (step >= 0) return step;
        }
        return path.escape(hero.pos);
    }

    // Explore and collect first; with Clear disabled, farm on the current
    // floor afterwards. Retain a reachable patrol goal rather than picking
    // a new direction at every step.
    private boolean patrol(Hero hero) {
        path.allowTraps(false);
        path.allowBlobs(false);
        path.scan(hero.pos);
        patrol = path.patrol(hero.pos, patrol);
        if (patrol >= 0 && !hero.rooted) return move(hero, patrol);
        if ((path.hazard(hero.pos) || path.level.pit[hero.pos]) && !hazardWaiting) {
            // No ordinary retreat is available; the current tile's native
            // protection was already checked this turn.
            hazardWaiting = true;
            GLog.w("Autorun: no safe retreat from protected hazard; waiting.");
        }
        return waitTurn(hero);
    }

    private boolean waitTurn(Hero hero) {
        // A protected trap/blob may be occupied while boxed in, but never
        // deliberately wait on a chasm after native flight has expired.
        if (path.level.pit[hero.pos] && !hero.flying) {
            GLog.w("Autorun stopped: native hazard protection is unavailable.");
            return false;
        }
        path.retryBlocked();
        hero.curAction = null;
        hero.spendAndNext(Actor.TICK);
        return true;
    }

    /** Called inside Hero.act, before native observation and action dispatch.
     * Only replace our own completed adjacent Move; never execute actions here. */
    boolean continueMotion(Hero hero, Level level, boolean clear) {
        HeroAction.Move previous = motion;
        if (previous == null || hero.curAction != previous || path == null || path.level != level
                || transitioning || hero.rooted || hero.paralysed > 0 || hero.resting) return false;
        if (hero.pos == from) {
            // A new native warning can arrive between render submission
            // and the first actor turn. Cancel only this owned Move.
            if (path.newlyWarned(next)) {
                hero.curAction = null;
                motion = null;
                from = next = -1;
                motionContinued = false;
                path.discardRoute();
                return false;
            }
            return true;
        }
        if (hero.pos != next || hero.ready || !path.hasRoute() || opponent != null
                || remote != null || clear != routeClear || level.locked != routeLocked
                || (clear && hero.belongings.getItem(Amulet.class) != null) != routeReturning)
            return false;

        // Return to the full controller at an interaction tile. Otherwise
        // validate only the live next step, mobs and loot priority.
        if (level.heaps.get(hero.pos, null) != null || level.getTransition(hero.pos) != null)
            return false;
        int cell = path.motionStep(hero);
        if (cell < 0 || level.getTransition(cell) != null) return false;
        // Native FOV refresh follows this hook and can still interrupt a Move.
        for (Mob mob : level.mobs) {
            if (mob.pos == cell || (mob.isAlive() && (mob.alignment == Char.Alignment.ENEMY
                    || (mob.alignment == Char.Alignment.NEUTRAL && mimic(mob))
                    || executableSentry(hero, mob))
                    && (level.heroFOV[mob.pos] || level.distance(hero.pos, mob.pos) <= 2)))
                return false;
        }
        keys.reset();
        if (!unchangedLoot(hero, level)) return false;
        Heap heap = level.heaps.get(cell, null);
        // It is safe to arrive at the selected ordinary loot pile directly;
        // the next turn will return to the controller for native PickUp.
        // Containers and incidental heaps still require a full decision.
        if (heap != null && (cell != destination || heap.type != Heap.Type.HEAP
                || heap.peek() != routeItem)) return false;
        path.consumeMotionStep(hero.pos);
        path.surveyed[hero.pos] = true;
        from = hero.pos;
        next = cell;
        motionContinued = true;
        motion = new HeroAction.Move(cell);
        hero.curAction = motion;
        return true;
    }

    private boolean returnFromFlash(Hero hero, Level level) {
        if (returnCell < 0 || level.locked) return false;
        ModAutoAttack ability = ability(hero);
        if (ability == null) return false;
        path.scan(hero.pos);
        int back = returnCell;
        if (path.reached(back)) {
            returnCell = -1;
            return false;
        }
        if (path.canFlash(back) && protect(hero, back) && ability.flash(back)) {
            returnCell = -1;
            return true;
        }
        return false;
    }

    // Do not idle on a protected trap or in a harmful blob.
    private boolean leaveHazard(Hero hero) {
        if (!path.hazard(hero.pos) && !path.level.pit[hero.pos]) return false;
        path.allowBlobs(true);
        path.allowTraps(true);
        path.scan(hero.pos);
        for (int i = 1; i < path.size; i++) {
            int p = path.cells[i];
            if (!path.hazard(p)) return move(hero, p);
        }
        ModAutoAttack ability = path.level.locked ? null : ability(hero);
        if (ability != null) {
            for (int p = 0; p < path.level.length(); p++) {
                if (!path.hazard(p) && path.canFlash(p) && protect(hero, p) && ability.flash(p)) return true;
            }
        }
        return false;
    }

    /** Pursue only an observed ranged attack, never a mob's hidden movement.
     * At most six steps per observation; an unreachable attacker cannot block Clear. */
    private boolean pursueAttack(Hero hero, Level level, boolean combo) {
        ModAutorun buff = ModAutorun.find(hero);
        ModAutorun.Attack attack = buff == null ? null : buff.takeAttack();
        if (attack != null) {
            remote = attack;
            pursuit = 6;
        }
        if (remote == null) return false;
        if (remote.level != level || !remote.mob.isAlive() || !level.mobs.contains(remote.mob)
                || remote.mob.alignment != Char.Alignment.ENEMY || hero.isCharmedBy(remote.mob)
                || cannotFight(hero, remote.mob) || pursuit <= 0
                || level.heroFOV[remote.cell]) {
            remote = null;
            return false;
        }
        path.allowTraps(false);
        path.allowBlobs(false);
        // Never aim at the mob's new hidden position. A fresh attack is
        // evidence only for the cell from which it was actually launched.
        Mob source = remote.mob;
        if (source.pos == remote.cell && source.invisible <= 0 && source.state != source.SLEEPING) {
            ModAutoAttack ability = ability(hero);
            if (ability != null) {
                int landing = ability.landing(source);
                if (combo && path.attackLanding(landing) && protect(hero, landing)) {
                    remote = null;
                    animating = true;
                    started = System.nanoTime();
                    ability.strike(source, landing, this);
                    return true;
                }
                if (!hero.canAttack(source) && landing != hero.pos && path.attackLanding(landing)
                        && level.distance(landing, source.pos) < level.distance(hero.pos, source.pos)) {
                    if (flash(hero, ability, landing)) {
                        remote = null;
                        return true;
                    }
                }
                // The assassin path may not exist through walls. A safe
                // adjacent landing is enough for native combat next turn.
                for (int cell = 0; !hero.canAttack(source) && cell < level.length(); cell++) {
                    if (cell != hero.pos && level.distance(cell, remote.cell) == 1
                            && path.attackLanding(cell) && flash(hero, ability, cell)) {
                        remote = null;
                        return true;
                    }
                }
            }
            if (hero.canAttack(source)) {
                remote = null;
                return submit(hero, new HeroAction.Attack(source));
            }
            if (ranged.attack(hero, source)) {
                remote = null;
                return true;
            }
        }
        path.scan(hero.pos);
        int best = -1, distance = level.distance(hero.pos, remote.cell);
        for (int i = 1; i < path.size; i++) {
            int p = path.cells[i];
            int d = level.distance(p, remote.cell);
            if (d < distance) {
                best = p;
                distance = d;
            }
        }
        if (best < 0) {
            remote = null;
            return false;
        }
        pursuit--;
        return move(hero, best);
    }

    private boolean flashNear(Hero hero, Mob enemy) {
        ModAutoAttack ability = path.level.locked ? null : ability(hero);
        if (ability == null) return false;
        path.allowTraps(false);
        path.allowBlobs(false);
        int best = -1, distance = Integer.MAX_VALUE;
        for (int cell = 0; cell < path.level.length(); cell++) {
            if (cell == hero.pos || path.level.distance(cell, enemy.pos) != 1
                    || !path.canFlash(cell)) continue;
            int d = path.level.distance(hero.pos, cell);
            if (d < distance) { best = cell; distance = d; }
        }
        if (best < 0 || !ability.flash(best)) return false;
        path.discardRoute();
        path.surveyed[best] = true;
        return true;
    }

    private boolean flashRetreat(Hero hero) {
        ModAutoAttack ability = ability(hero);
        if (ability == null) return false;
        path.allowTraps(false);
        path.allowBlobs(false);
        int best = path.retreatLanding(hero.pos);
        if (best < 0 || !ability.flash(best)) return false;
        path.discardRoute();
        path.surveyed[best] = true;
        return true;
    }

    private int approach(Hero hero, Level level, Mob enemy) {
        path.scan(hero.pos);
        for (int i = 1; i < path.size; i++) {
            int p = path.cells[i];
            if (level.distance(p, enemy.pos) == 1) return p;
        }
        return -1;
    }

    // Resume an automatic unlock on the next safe native input opportunity.
    // An iron lock becomes DOOR, a crystal lock normally becomes EMPTY.
    // Consume the intent once, even if combat, a failed unlock or a changed
    // doorway prevents entry. No host unlock callback patch is needed.
    private boolean enterUnlockedDoor(Hero hero) {
        int door = entryDoor;
        int stand = entryStand;
        entryDoor = entryStand = -1;
        if (door < 0 || hero.pos != stand || hero.rooted
                || path.level.distance(hero.pos, door) != 1 || !path.openedDoor(door)
                || Actor.findChar(door) != null) return false;
        path.allowTraps(false);
        path.allowBlobs(false);
        if (!path.canFlash(door) || !path.safe(hero.pos)) return false;
        path.discardRoute();
        destination = -1;
        routeItem = null;
        routeType = null;
        return walk(hero, door);
    }

    private boolean explore(Hero hero, Level level, boolean clear, boolean returning) {
        path.scan(hero.pos);
        if (returning && !level.locked && stairs(hero, level, true, ability(hero))) return true;
        if (transitionRejected) return false;
        if (path.searchHere(hero.pos)) {
            hero.search(true);
            return true;
        }

        Heap loot = null;
        int lootStand = -1, priority = Integer.MAX_VALUE;
        for (Heap heap : keys.heaps(level)) {
            if (!available(hero, level, heap.pos, heap)) continue;
            int stand = lootStand(hero, heap);
            if (stand < 0) continue;
            int rank = keyHeap(heap) ? 0 : heap.pos == destination ? 1 : 2;
            if (rank < priority || (rank == priority && path.steps(stand) < path.steps(lootStand))) {
                loot = heap;
                lootStand = stand;
                priority = rank;
            }
        }
        if (loot != null) return lootStand == hero.pos
                ? collect(hero, level, loot) : moveLoot(hero, loot, lootStand);

        int grass = -1, frontier = -1;
        for (int i = 0; i < path.size; i++) {
            int p = path.cells[i];
            if (i > 0 && path.grass(p) && (grass == -1 || p == destination)) grass = p;
            if (path.frontier(p) && (frontier == -1 || p == destination)) frontier = p;
        }
        if (!returning) {
            Heap offer = shop.target(hero, path);
            if (offer != null) {
                if (offer.pos != hero.pos) return move(hero, offer.pos);
                if (shop.buy(hero, offer)) return true;
            }
            AutorunShop.Sale sale = shop.funding(hero, path);
            if (sale != null) {
                if (sale.stand != hero.pos) return move(hero, sale.stand);
                if (shop.sell(hero, sale)) return true;
            }
        }
        for (int i = 0; i < path.doorCount; i++) {
            int door = path.door(i);
            if (deferred[door]) continue;
            Kind kind = path.key(door);
            State state = keys.state(hero, level, kind);
            if (state == State.ON_FLOOR || (kind == Kind.CRYSTAL && state == State.EMPTY)) continue;
            int stand = path.stand(i);
            if (stand != hero.pos) return move(hero, stand);
            if (kind != null) {
                entryDoor = door;
                entryStand = hero.pos;
                path.discardRoute();
            }
            if (kind == Kind.IRON && AutorunPath.DOOR >= 0 && state == State.EMPTY) {
                Level.set(door, AutorunPath.DOOR);
                GameScene.updateMap(door);
                hero.spendAndNext(Key.TIME_TO_UNLOCK);
                return true;
            }
            attempted = door;
            return submit(hero, new HeroAction.Unlock(door));
        }
        ModAutoAttack ability = level.locked ? null : ability(hero);
        if (ability != null) {
            // Any unreachable loot may use the existing flash ability, even
            // when the only interaction cells are active traps or chasms.
            Heap remote = null;
            int landing = -1;
            for (Heap heap : keys.heaps(level)) {
                if (!available(hero, level, heap.pos, heap) || lootStand(hero, heap) >= 0) continue;
                int cell = heap.type == Heap.Type.HEAP
                        ? (path.lootLanding(heap.pos) ? heap.pos : -1)
                        : path.containerLanding(hero.pos, heap.pos);
                if (cell < 0) continue;
                remote = heap;
                landing = cell;
                if (keyHeap(heap)) break;
            }
            if (remote != null && flash(hero, ability, landing)) {
                rememberLoot(remote);
                return true;
            }
        }
        int stand = path.secretStand(hero.pos);
        if (stand >= 0) return move(hero, stand);
        if (grass != -1) return move(hero, grass);
        if (frontier != -1) return move(hero, frontier);
        if (ability != null) {
            for (int p = 0; p < level.length(); p++) {
                if (!path.reached(p) && path.known(p) && (path.grass(p) || path.frontier(p))
                        && path.canFlash(p) && flash(hero, ability, p)) return true;
            }
            if (clear) {
                int unseen = path.unexplored(hero.pos);
                if (unseen >= 0 && flash(hero, ability, unseen)) return true;
            }
        }
        return false;
    }

    // The ordinary Loot implementation deliberately leaves shop stock and
    // locked containers untouched. Only consider items it can actually remove
    // and that obstruct a required objective, not arbitrary leftover loot.
    static boolean lootBlocker(Hero hero, Level level, Heap heap, Item item, boolean up) {
        if (item == null || !(heap.seen || level.heroFOV[heap.pos])) return false;
        int stairs = up ? level.entrance() : level.exit();
        if (heap.type == Heap.Type.FOR_SALE) {
            Item stock = heap.items.peekLast();
            return item != stock && !up && AutorunShop.missingBag(hero, stock);
        }
        if (!ModLoot.Collect.isCollectable(heap.type)) return false;
        return heap.pos == stairs || (!up && item instanceof Key
                && ((Key) item).depth == Dungeon.depth);
    }

    private boolean rescueLoot(Hero hero, Level level, boolean up) {
        ModLootStorage storage = AutorunInventory.preferredStorage(hero);
        if (storage == null) return false;
        boolean fresh = false;
        for (Heap heap : level.heaps.valueList()) {
            for (Item item : heap.items) {
                if (lootBlocker(hero, level, heap, item, up) && rescueTried.add(item))
                    fresh = true;
            }
        }
        if (!fresh) return false;

        GLog.i("Autorun: using Loot as a last resort for blocked floor objectives.");
        storage.loot(hero);
        lootChanged = true;
        // Keys picked by Loot bypass the ordinary pickup bookkeeping.
        keys.reset();
        java.util.Arrays.fill(deferred, false);
        path.discardRoute();
        pickup = null;
        retried = false;
        attempted = -1;
        // Native Loot may have issued pickup actions; re-evaluate on the next
        // ready opportunity. The same remaining blocker cannot trigger again.
        return true;
    }

    private boolean pendingKey(Level level) {
        for (Heap heap : keys.heaps(level)) {
            if (heap.type == Heap.Type.FOR_SALE || !(heap.seen || level.heroFOV[heap.pos])) continue;
            for (Item item : heap.items) {
                if (item instanceof Key && ((Key) item).depth == Dungeon.depth) return true;
            }
        }
        return false;
    }

    private boolean protect(Hero hero, int cell) {
        if (path.protect(hero, cell)) return true;
        GLog.w("Autorun stopped: native hazard protection is unavailable.");
        return false;
    }

    private ModAutoAttack ability(Hero hero) {
        for (Buff buff : hero.buffs(Buff.class)) {
            if (buff instanceof ModAutoAttack && ((ModAutoAttack) buff).assassinEnabled()) {
                return (ModAutoAttack) buff;
            }
        }
        return null;
    }

    private boolean otherPriority(Hero hero, Level level, int here) {
        for (Heap heap : keys.heaps(level)) {
            if (heap.pos != here && (heap.pos == destination
                    || (heap.type == Heap.Type.HEAP && heap.peek() instanceof Key))
                    && available(hero, level, heap.pos, heap)) return true;
        }
        return false;
    }

    private boolean unchangedLoot(Hero hero, Level level) {
        if (routeReturning && destination == level.entrance()) return true;
        if (routeItem != null) {
            Heap heap = level.heaps.get(destination, null);
            return heap != null && heap.type == routeType && heap.peek() == routeItem
                    && available(hero, level, destination, heap) && !otherPriority(hero, level, destination);
        }
        for (Heap heap : keys.heaps(level)) {
            if (available(hero, level, heap.pos, heap)) return false;
        }
        return true;
    }

    private static boolean needsPreparation(Item item) {
        if (ModItemKind.is(item, ModItemKind.WAND)) return item.cursed;
        return ModItemKind.is(item, "artifacts.Artifact")
                && (item.cursed || !item.isIdentified());
    }

    // Only prepare owned items, including specialty bags and Loot overflow.
    // Artifacts are identified and cleansed; wands are only cleansed.
    // Preserve wand level and charge knowledge, and spend no scrolls.
    private static void prepareLoot(Hero hero) {
        for (AutorunInventory.Entry entry : AutorunInventory.items(hero)) {
            Item item = entry.item;
            if (!needsPreparation(item)) continue;
            item.cursed = false;
            if (ModItemKind.is(item, ModItemKind.WAND)) {
                item.cursedKnown = true;
                Item.updateQuickslot();
            } else {
                item.identify();
            }
        }
    }

    private static boolean keyHeap(Heap heap) {
        return heap.type == Heap.Type.HEAP && heap.peek() instanceof Key;
    }

    private int lootStand(Hero hero, Heap heap) {
        // Native opening is also valid if the hero was already standing on
        // a container (manual movement or a loaded save). Never route there
        // merely to open one.
        if (heap.pos == hero.pos) return hero.pos;
        return heap.type == Heap.Type.HEAP
                ? (path.reached(heap.pos) ? heap.pos : -1) : path.containerStand(heap.pos);
    }

    private void rememberLoot(Heap heap) {
        destination = heap.pos;
        routeItem = heap.peek();
        routeType = heap.type;
    }

    private boolean moveLoot(Hero hero, Heap heap, int stand) {
        rememberLoot(heap);
        return walk(hero, path.route(hero.pos, stand));
    }

    private boolean collect(Hero hero, Level level, Heap heap) {
        if (heap.type == Heap.Type.HEAP) {
            pickup = heap.peek();
            lootChanged |= needsPreparation(pickup);
            return submit(hero, new HeroAction.PickUp(hero.pos));
        }
        attempted = heap.pos;
        if (keys.state(hero, level, chestKey(heap)) == State.EMPTY) {
            heap.open(hero);
            hero.spendAndNext(Key.TIME_TO_UNLOCK);
            return true;
        }
        return submit(hero, new HeroAction.OpenChest(heap.pos));
    }

    private boolean flash(Hero hero, ModAutoAttack ability, int cell) {
        int origin = hero.pos;
        if (!protect(hero, cell) || !ability.flash(cell)) return false;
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

    private static boolean floorAction(HeroAction action, boolean up) {
        if (action == null) return false;
        String name = action.getClass().getName();
        String prefix = HeroAction.class.getName() + "$";
        return name.equals(prefix + "LvlTransition")
                || name.equals(prefix + (up ? "Ascend" : "Descend"));
    }

    private boolean stairs(Hero hero, Level level, boolean up, ModAutoAttack ability) {
        int cell = up ? level.entrance() : level.exit();
        if (cell <= 0 || cell >= level.length()) return false;
        if (up) {
            LevelTransition t = level.getTransition(cell);
            if (t == null || t.destDepth != Dungeon.depth-1 || t.destBranch != Dungeon.branch
                    || (t.type != LevelTransition.Type.REGULAR_ENTRANCE
                    && !(Dungeon.depth == 1 && "SURFACE".equals(((Enum<?>) t.type).name())))) return false;
        } else if (!AutorunInventory.ordinaryExit(level, cell)) return false;
        if (hero.pos != cell) {
            if (path.reached(cell)) return move(hero, cell);
            return ability != null && path.canFlash(cell) && protect(hero, cell) && ability.flash(cell);
        }
        if (level.heaps.get(cell, null) != null || hero.rooted) return false;
        if (!hero.handle(cell) || !(floorAction(hero.curAction, up))) {
            hero.curAction = null;
            transitionRejected = true;
            GLog.w("Autorun stopped: native stairs action was not a floor transition.");
            return false;
        }
        transitioning = true;
        if (!up) AutorunTransition.watch();
        hero.next();
        return true;
    }

    private Mob target(Hero hero, Level level) {
        return target(hero, level, false);
    }

    private Mob target(Hero hero, Level level, boolean emergency) {
        Mob nearest = null;
        int distance = Integer.MAX_VALUE;
        for (Mob mob : level.mobs) {
            boolean mimic = mimic(mob);
            boolean sentry = executableSentry(hero, mob);
            if ((!sentry && !ordinaryHostile(mob)) || !mob.isAlive()
                    || !level.heroFOV[mob.pos] || mob.invisible > 0
                    || (!emergency && !sentry && !mimic && mob.state == mob.SLEEPING)
                    || hero.isCharmedBy(mob) || (emergency && !hero.canAttack(mob))
                    || (cannotFight(hero, mob) && !(emergency && forcedKillEnabled(hero)))) continue;
            Integer deferredCell = deferredEnemies.get(mob);
            if (deferredCell != null) {
                if (deferredCell == mob.pos && !hero.canAttack(mob)) continue;
                deferredEnemies.remove(mob);
            }
            int d = level.distance(hero.pos, mob.pos);
            if (d < distance || (d == distance && mob == opponent)) {
                nearest = mob;
                distance = d;
            }
        }
        return nearest;
    }

    static boolean mimic(Mob mob) {
        String name = Mob.class.getName();
        String base = name.substring(0, name.lastIndexOf('.') + 1) + "Mimic";
        for (Class<?> type = mob.getClass(); type != null; type = type.getSuperclass())
            if (base.equals(type.getName())) return true;
        return false;
    }

    private static boolean ordinaryHostile(Mob mob) {
        return !(mob instanceof NPC) && (mob.alignment == Char.Alignment.ENEMY
                || (mob.alignment == Char.Alignment.NEUTRAL && mimic(mob)));
    }

    private static final CombatEffect FORCE_HIT = new CombatEffect("ModForceHit", "isForceHitEnabled");
    private static final CombatEffect FORCED_KILL = new CombatEffect("ModInstantKill", "forcedKillEnabled");

    // Optional combat buffs must not become hard dependencies of Autorun's
    // injection closure. Cache only the API, never the live toggle state.
    private static final class CombatEffect {
        private final String typeName, methodName;
        private boolean resolved;
        private java.lang.reflect.Method method;

        CombatEffect(String typeName, String methodName) {
            this.typeName = typeName;
            this.methodName = methodName;
        }

        synchronized boolean enabled(Hero hero) {
            if (!resolved) {
                resolved = true;
                try {
                    String name = AutorunController.class.getName();
                    Class<?> type = Class.forName(name.substring(0, name.lastIndexOf('.') + 1)
                            + typeName, false, AutorunController.class.getClassLoader());
                    java.lang.reflect.Method found = type.getMethod(methodName, Char.class);
                    if (found.getReturnType() != boolean.class
                            || !java.lang.reflect.Modifier.isStatic(found.getModifiers()))
                        throw new NoSuchMethodException(methodName);
                    method = found;
                } catch (ClassNotFoundException absent) {
                    // Each combat buff is independently optional.
                } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
                    GLog.w("Autorun " + typeName + " capability unavailable: " + e);
                }
            }
            if (method == null) return false;
            try {
                return Boolean.TRUE.equals(method.invoke(null, hero));
            } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
                method = null;
                GLog.w("Autorun " + typeName + " capability disabled: " + e);
                return false;
            }
        }
    }

    // Neutral NPCs are normally never targets. Recognize only the two
    // known hostile sentry families, without linking fork-specific classes.
    static boolean executableSentry(Hero hero, Mob mob) {
        if (mob.alignment == Char.Alignment.ALLY || !(mob instanceof NPC)
                || !Char.hasProp(mob, Char.Property.IMMOVABLE)) return false;
        String name = Mob.class.getName();
        int split = name.lastIndexOf(".actors.mobs.");
        if (split < 0) return false;
        String base = name.substring(0, split);
        boolean sentry = false;
        for (Class<?> type = mob.getClass(); type != null; type = type.getSuperclass()) {
            String n = type.getName();
            if (n.equals(base + ".actors.mobs.npcs.VaultSentry")
                    || n.equals(base + ".levels.rooms.special.SentryRoom$Sentry")) {
                sentry = true;
                break;
            }
        }
        return sentry && forcedKillEnabled(hero);
    }

    private static boolean forcedKillEnabled(Hero hero) {
        return FORCED_KILL.enabled(hero);
    }

    static boolean cannotFight(Hero hero, Mob mob) {
        if (executableSentry(hero, mob)) return false;
        if (mob.isInvulnerable(hero.getClass())) return true;
        // Force Hit bypasses native evasion, not invulnerability. Only apply
        // it to enemies we can actually target; passive NPC hazards remain
        // dangerous unless the separate execution policy permits them.
        return mob.defenseSkill(hero) >= Char.INFINITE_EVASION
                && (!ordinaryHostile(mob) || !FORCE_HIT.enabled(hero));
    }

    private boolean move(Hero hero, int goal) {
        destination = goal;
        Heap heap = path.level.heaps.get(goal, null);
        routeItem = heap == null ? null : heap.peek();
        routeType = heap == null ? null : heap.type;
        return walk(hero, path.route(hero.pos, goal));
    }

    private boolean walk(Hero hero, int cell) {
        // Ordinary routing already had priority. If the chosen protected
        // route enters a trap, try flashing over it before applying buffs.
        // This is movement, independent of Combo, not a remote excursion.
        if (!path.level.locked && path.trapped(cell)) {
            ModAutoAttack ability = ability(hero);
            int landing = ability == null ? -1 : path.trapLanding(cell);
            if (landing >= 0 && ability.flash(landing)) {
                path.discardRoute();
                path.surveyed[landing] = true;
                return true;
            }
        }
        if (!protect(hero, cell)) return false;
        from = hero.pos;
        next = cell;
        motionContinued = false;
        motion = new HeroAction.Move(next);
        if ((path.hasRoute() && opponent == null) || AutorunWarnings.available()) {
            ModAutorun owner = ModAutorun.find(hero);
            if (owner != null) owner.installMotion(hero, this);
        }
        return submit(hero, motion);
    }

    private boolean submit(Hero hero, HeroAction action) {
        hero.curAction = action;
        hero.next();
        return true;
    }
}
