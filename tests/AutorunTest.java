package com.spd.mod.mechanics;

import com.badlogic.gdx.Application;
import com.badlogic.gdx.Gdx;
import com.shatteredpixel.shatteredpixeldungeon.Dungeon;
import com.shatteredpixel.shatteredpixeldungeon.actors.Char;
import com.shatteredpixel.shatteredpixeldungeon.actors.buffs.Buff;
import com.spd.mod.items.ModAnkh;
import com.watabou.utils.Callback;
import java.lang.reflect.Proxy;
import com.shatteredpixel.shatteredpixeldungeon.actors.hero.Hero;
import com.shatteredpixel.shatteredpixeldungeon.actors.hero.HeroAction;
import com.shatteredpixel.shatteredpixeldungeon.actors.mobs.Rat;
import com.shatteredpixel.shatteredpixeldungeon.items.Amulet;
import com.shatteredpixel.shatteredpixeldungeon.items.Heap;
import com.shatteredpixel.shatteredpixeldungeon.items.Item;
import com.shatteredpixel.shatteredpixeldungeon.items.keys.CrystalKey;
import com.shatteredpixel.shatteredpixeldungeon.items.keys.GoldenKey;
import com.shatteredpixel.shatteredpixeldungeon.items.keys.IronKey;
import com.shatteredpixel.shatteredpixeldungeon.journal.Notes;
import com.shatteredpixel.shatteredpixeldungeon.items.bags.Bag;
import com.shatteredpixel.shatteredpixeldungeon.items.potions.Potion;
import com.shatteredpixel.shatteredpixeldungeon.items.scrolls.Scroll;
import com.shatteredpixel.shatteredpixeldungeon.levels.Level;
import com.shatteredpixel.shatteredpixeldungeon.levels.SewerLevel;
import com.shatteredpixel.shatteredpixeldungeon.levels.Terrain;
import com.shatteredpixel.shatteredpixeldungeon.levels.features.LevelTransition;
import com.watabou.utils.Bundle;
import com.watabou.utils.SparseArray;

import java.util.*;

/** Run with assertions enabled against the patched SPD core or an injected SPD JAR. */
public class AutorunTest {
    private static final class Ability extends Buff implements ModAutoAttack {
        int strikes;
        int flashed = -1;
        int landing = -1;
        @Override public boolean assassinEnabled() { return true; }
        @Override public int landing(Char enemy) { return landing >= 0 ? landing : target.pos; }
        @Override public void strike(Char enemy, int landing, Callback finished) {
            strikes++;
            finished.call();
        }
        @Override public boolean flash(int cell) {
            flashed = cell;
            target.pos = cell;
            return true;
        }
    }

    private static void testDoorEntry(Level level, Hero hero) {
        int old = level.map[22];
        boolean passable = level.passable[22];
        boolean solid = level.solid[22];
        boolean avoid = level.avoid[22];
        hero.pos = 23;
        for (int mode = 0; mode < 4; mode++) {
            hero.pos = 23;
            Notes.reset();
            Level.set(22, mode == 2 ? Terrain.CRYSTAL_DOOR : Terrain.LOCKED_DOOR);
            if (mode == 0 || mode == 3) Notes.add(new IronKey(Dungeon.depth));
            if (mode == 2) Notes.add(new CrystalKey(Dungeon.depth));
            AutorunController controller = new AutorunController();
            assert controller.step(hero, level, false, false);
            if (mode != 1) {
                assert hero.curAction instanceof HeroAction.Unlock && hero.curAction.dst == 22;
                if (mode != 3) {
                    Level.set(22, mode == 2 ? Terrain.EMPTY : Terrain.DOOR);
                    Notes.reset();
                }
            } else {
                assert level.map[22] == Terrain.DOOR;
            }
            // A new loot target on the opposite side must not override successful entry.
            Heap loot = new Heap();
            loot.pos = 25;
            loot.items.add(new Item());
            level.heaps.put(25, loot);
            assert controller.step(hero, level, false, false);
            assert hero.curAction instanceof HeroAction.Move;
            assert hero.curAction.dst == (mode == 3 ? 24 : 22);
            level.heaps.remove(25);
        }
        Notes.reset();
        Level.set(22, old);
        level.passable[22] = passable;
        level.solid[22] = solid;
        level.avoid[22] = avoid;
        hero.pos = 24;
    }

    private static void testCrystalDoor(Level level, Hero hero, Ability ability) throws Exception {
        int door;
        try {
            door = Terrain.class.getField("CRYSTAL_DOOR").getInt(null);
        } catch (NoSuchFieldException absent) {
            return;
        }
        level.map[24] = door;
        level.passable[24] = false;
        Heap loot = new Heap();
        loot.pos = 25;
        loot.items.add(new Item());
        level.heaps.put(25, loot);
        Heap key = new Heap();
        key.pos = 22;
        key.items.add(new CrystalKey(2));
        level.heaps.put(22, key);
        assert new AutorunController().step(hero, level, false, false);
        assert hero.curAction instanceof HeroAction.Move && hero.curAction.dst == 22;
        level.heaps.remove(22);
        Notes.add(new CrystalKey(2));
        assert new AutorunController().step(hero, level, false, false);
        assert hero.curAction instanceof HeroAction.Unlock && hero.curAction.dst == 24;
        Notes.reset();
        ability.detach();
        assert new AutorunController().step(hero, level, false, false);
        assert ability.attachTo(hero);
        AutorunController controller = new AutorunController();
        loot.type = Heap.Type.CHEST;
        assert controller.step(hero, level, false, false) && hero.pos == 26;
        assert controller.step(hero, level, false, false) && hero.curAction instanceof HeroAction.OpenChest
                && hero.curAction.dst == 25 && hero.pos == 26;
        loot.type = Heap.Type.HEAP;
        assert controller.step(hero, level, false, false) && hero.curAction instanceof HeroAction.Move
                && hero.curAction.dst == 25;
        hero.pos = 25;
        assert controller.step(hero, level, false, false) && hero.curAction instanceof HeroAction.PickUp;
        level.heaps.remove(25);
        assert controller.step(hero, level, false, false) && hero.pos == 23;
        assert level.map[24] == door && controller.step(hero, level, false, false);
        level.map[24] = Terrain.EMPTY;
        level.passable[24] = true;
    }

    private static void testLootPreparation(Level level, Hero hero) {
        Bag pack = hero.belongings.backpack;
        Item artifact = new com.shatteredpixel.shatteredpixeldungeon.items.artifacts.HornOfPlenty() {
            @Override public Item identify(boolean byHero) { return super.identify(false); }
        };
        Item storedWand = new com.shatteredpixel.shatteredpixeldungeon.items.wands.WandOfLightning() {
            @Override public Item identify(boolean byHero) { return super.identify(false); }
        };
        Item groundWand = new com.shatteredpixel.shatteredpixeldungeon.items.wands.WandOfFireblast() {
            @Override public Item identify(boolean byHero) { return super.identify(false); }
        };
        Item cleanWand = new com.shatteredpixel.shatteredpixeldungeon.items.wands.WandOfLightning();
        cleanWand.cursed = cleanWand.levelKnown = cleanWand.cursedKnown = false;
        Item ordinary = new Item();
        for (Item item : Arrays.asList(artifact, storedWand, groundWand, ordinary)) {
            item.cursed = true;
            item.levelKnown = item.cursedKnown = false;
        }
        pack.items.add(artifact);
        pack.items.add(cleanWand);
        pack.items.add(ordinary);
        ModAnkh ankh = new ModAnkh() { @Override public void reset() {} };
        pack.items.add(ankh);
        ankh.storage().getStored().add(storedWand);
        Heap heap = new Heap();
        heap.pos = hero.pos;
        heap.items.add(groundWand);
        level.heaps.put(hero.pos, heap);

        AutorunController controller = new AutorunController();
        assert controller.step(hero, level, false, false);
        assert hero.curAction instanceof HeroAction.PickUp;
        assert artifact.isIdentified() && !artifact.cursed;
        assert !storedWand.isIdentified() && !storedWand.cursed && storedWand.cursedKnown;
        assert !storedWand.levelKnown;
        assert !cleanWand.levelKnown && !cleanWand.cursedKnown && !cleanWand.cursed;
        assert !groundWand.isIdentified() && groundWand.cursed;
        assert !ordinary.isIdentified() && ordinary.cursed;

        // Simulate successful native pickup before the next ready opportunity.
        level.heaps.remove(hero.pos);
        pack.items.add(groundWand);
        controller.step(hero, level, false, false);
        assert !groundWand.isIdentified() && !groundWand.cursed && groundWand.cursedKnown;
        assert !groundWand.levelKnown;
        assert !ordinary.isIdentified() && ordinary.cursed;
        pack.items.clear();
    }

    private static void testLootRescuePolicy(Level level, Hero hero) {
        Heap heap = new Heap();
        heap.pos = 22;
        Item ordinary = new Item();
        Item key = new IronKey(Dungeon.depth);
        assert !AutorunController.lootBlocker(hero, level, heap, ordinary, false);
        assert AutorunController.lootBlocker(hero, level, heap, key, false);
        assert !AutorunController.lootBlocker(hero, level, heap, key, true);
        heap.type = Heap.Type.LOCKED_CHEST;
        assert !AutorunController.lootBlocker(hero, level, heap, key, false);
        heap.type = Heap.Type.HEAP;
        heap.pos = level.exit();
        assert AutorunController.lootBlocker(hero, level, heap, ordinary, false);
        heap.pos = level.entrance();
        assert AutorunController.lootBlocker(hero, level, heap, ordinary, true);
        heap.type = Heap.Type.FOR_SALE;
        Bag stock = new Bag() { };
        heap.items.add(ordinary);
        heap.items.add(stock);
        assert AutorunController.lootBlocker(hero, level, heap, ordinary, false);
        assert !AutorunController.lootBlocker(hero, level, heap, stock, false);
    }

    private static void testShop(Level level, Hero hero) {
        int gold = Dungeon.gold;
        hero.pos = 24;
        Heap bag = new Heap();
        bag.pos = 26;
        bag.type = Heap.Type.FOR_SALE;
        bag.items.add(new Bag() { @Override public int value() { return 10; } });
        Heap potion = new Heap();
        potion.pos = 23;
        potion.type = Heap.Type.FOR_SALE;
        potion.items.add(new Potion() { @Override public int value() { return 2; } });
        level.heaps.put(bag.pos, bag);
        level.heaps.put(potion.pos, potion);
        AutorunPath path = new AutorunPath(level);
        path.prepare(hero);
        path.scan(hero.pos);
        AutorunShop shop = new AutorunShop();
        Dungeon.gold = 100;
        assert shop.target(hero, path) == bag;
        assert new AutorunController().step(hero, level, false, false);
        assert hero.curAction.dst == 25;
        Dungeon.gold = 20;
        assert shop.target(hero, path) == null;
        assert shop.pendingBag(hero, level);
        assert new AutorunController().step(hero, level, true, false);
        assert !(hero.curAction instanceof HeroAction.LvlTransition);
        level.heaps.remove(bag.pos);
        assert !shop.pendingBag(hero, level);
        assert shop.target(hero, path) == potion;
        assert AutorunShop.affordable(10, 60, 50);
        assert !AutorunShop.affordable(11, 60, 50);
        assert !AutorunShop.consumable(new Item());
        level.heaps.remove(potion.pos);
        Dungeon.gold = gold;
    }

    private static void testContainerApproach(Level level, Hero hero) {
        Heap heap = new Heap() {
            @Override public void open(Hero h) { type = Type.HEAP; }
        };
        heap.pos = 26;
        heap.items.add(new Item());
        level.heaps.put(heap.pos, heap);
        for (Heap.Type type : new Heap.Type[]{Heap.Type.CHEST, Heap.Type.TOMB,
                Heap.Type.SKELETON, Heap.Type.REMAINS, Heap.Type.LOCKED_CHEST,
                Heap.Type.CRYSTAL_CHEST}) {
            Notes.reset();
            if (type == Heap.Type.LOCKED_CHEST) Notes.add(new GoldenKey(Dungeon.depth));
            if (type == Heap.Type.CRYSTAL_CHEST) Notes.add(new CrystalKey(Dungeon.depth));
            heap.type = type;
            hero.pos = 22;
            AutorunController controller = new AutorunController();
            for (int p = 23; p <= 25; p++) {
                assert controller.step(hero, level, false, false)
                        && hero.curAction instanceof HeroAction.Move && hero.curAction.dst == p;
                hero.pos = p;
            }
            assert controller.step(hero, level, false, false)
                    && hero.curAction instanceof HeroAction.OpenChest
                    && hero.curAction.dst == heap.pos && hero.pos == 25;
            heap.type = Heap.Type.HEAP; // native completion
            assert controller.step(hero, level, false, false)
                    && hero.curAction instanceof HeroAction.Move && hero.curAction.dst == 26;
            hero.pos = 26;
            assert controller.step(hero, level, false, false)
                    && hero.curAction instanceof HeroAction.PickUp;
        }
        Notes.reset();
        hero.pos = 25;
        heap.type = Heap.Type.LOCKED_CHEST;
        assert new AutorunController().step(hero, level, false, false)
                && heap.type == Heap.Type.HEAP && hero.pos == 25;

        // With a key held, an open that never completes must defer the
        // actual container, not its adjacent interaction cell.
        Notes.add(new GoldenKey(Dungeon.depth));
        heap.type = Heap.Type.LOCKED_CHEST;
        AutorunController controller = new AutorunController();
        assert controller.step(hero, level, false, false)
                && hero.curAction instanceof HeroAction.OpenChest && hero.curAction.dst == 26;
        hero.curAction = null;
        assert controller.step(hero, level, false, false)
                && !(hero.curAction instanceof HeroAction.OpenChest);
        Notes.reset();
        level.heaps.remove(26);
        hero.pos = 24;
    }

    private static void testContainerFlash(Level level, Hero hero) {
        Heap heap = new Heap();
        heap.pos = 26;
        heap.type = Heap.Type.CHEST;
        heap.items.add(new Item());
        level.heaps.put(26, heap);
        int cell = 25;
        int old = level.map[cell];
        boolean passable = level.passable[cell], avoid = level.avoid[cell], solid = level.solid[cell];
        boolean pit = level.pit[cell];
        com.shatteredpixel.shatteredpixeldungeon.levels.traps.ShockingTrap trap =
                new com.shatteredpixel.shatteredpixeldungeon.levels.traps.ShockingTrap();
        trap.pos = cell;
        trap.active = true;
        level.passable[cell] = false;
        level.avoid[cell] = true;
        level.solid[cell] = false;
        Ability ability = new Ability();
        assert ability.attachTo(hero);
        for (boolean chasm : new boolean[]{false, true}) {
            level.pit[cell] = chasm;
            level.map[cell] = chasm ? Terrain.CHASM : Terrain.TRAP;
            if (chasm) level.traps.remove(cell);
            else level.traps.put(cell, trap);
            hero.pos = 24;
            ability.flashed = -1;
            AutorunController controller = new AutorunController();
            assert controller.step(hero, level, false, false) && ability.flashed == cell
                    && ability.strikes == 0 && hero.pos == cell;
            assert controller.step(hero, level, false, false)
                    && hero.curAction instanceof HeroAction.OpenChest
                    && hero.curAction.dst == heap.pos;
            Buff.detach(hero, com.shatteredpixel.shatteredpixeldungeon.actors.buffs.Levitation.class);
            Buff.detach(hero, com.shatteredpixel.shatteredpixeldungeon.actors.buffs.BlobImmunity.class);
        }
        ability.detach();
        level.traps.remove(cell);
        level.map[cell] = old;
        level.passable[cell] = passable;
        level.avoid[cell] = avoid;
        level.solid[cell] = solid;
        level.pit[cell] = pit;
        level.heaps.remove(26);
        hero.pos = 24;
    }

    private static void testMotion(Level level, Hero hero) {
        // Use a separate corridor without transitions, so a normal move can
        // be continued in the native turn rather than returning to ready().
        ArrayList<LevelTransition> transitions = new ArrayList<>(level.transitions);
        level.transitions.clear();
        boolean ready = hero.ready;
        Heap loot = new Heap();
        loot.pos = 26;
        loot.items.add(new Item());
        level.heaps.put(26, loot);
        hero.pos = 22;
        AutorunController controller = new AutorunController();
        assert controller.step(hero, level, false, false) && hero.curAction.dst == 23;
        assert controller.continueMotion(hero, level, false); // initial native turn
        hero.pos = 23;
        hero.ready = false;
        // Native FOV can mark another tile visited during a continuous walk.
        boolean visited = level.visited[21];
        level.visited[21] = !visited;
        assert controller.continueMotion(hero, level, false);
        level.visited[21] = visited;
        assert hero.curAction instanceof HeroAction.Move && hero.curAction.dst == 24;
        hero.pos = 24;
        HeroAction manual = new HeroAction.Move(22);
        hero.curAction = manual;
        assert !controller.continueMotion(hero, level, false) && hero.curAction == manual;

        hero.pos = 22;
        controller = new AutorunController();
        assert controller.step(hero, level, false, false);
        hero.pos = 23;
        level.pit[24] = true;
        assert !controller.continueMotion(hero, level, false);
        level.pit[24] = false;
        // Continuous motion can use the same cached route to a container,
        // but must yield at the interaction cell instead of entering it.
        loot.type = Heap.Type.CHEST;
        hero.pos = 22;
        hero.ready = true;
        controller = new AutorunController();
        assert controller.step(hero, level, false, false) && hero.curAction.dst == 23;
        assert controller.continueMotion(hero, level, false);
        hero.ready = false;
        hero.pos = 23;
        assert controller.continueMotion(hero, level, false) && hero.curAction.dst == 24;
        hero.pos = 24;
        assert controller.continueMotion(hero, level, false) && hero.curAction.dst == 25;
        hero.pos = 25;
        assert !controller.continueMotion(hero, level, false);
        hero.ready = true;
        assert controller.step(hero, level, false, false)
                && hero.curAction instanceof HeroAction.OpenChest && hero.curAction.dst == 26;

        level.heaps.remove(26);
        level.transitions.addAll(transitions);
        hero.pos = 24;
        hero.ready = ready;
    }

    private static void testPatrol(Level level, Hero hero) {
        hero.pos = 22;
        AutorunPath path = new AutorunPath(level);
        path.prepare(hero);
        path.scan(hero.pos);
        int goal = path.patrol(hero.pos, -1);
        assert goal == 25 || goal == 26;
        hero.pos = 23;
        path.prepare(hero);
        path.scan(hero.pos);
        assert path.patrol(hero.pos, goal) == goal;

        hero.pos = 22;
        AutorunController controller = new AutorunController();
        assert controller.step(hero, level, false, false);
        assert hero.curAction instanceof HeroAction.Move && hero.curAction.dst == 23;
        hero.pos = 23;
        Heap loot = new Heap();
        loot.pos = 22;
        loot.items.add(new IronKey(Dungeon.depth));
        level.heaps.put(22, loot);
        assert controller.step(hero, level, false, false);
        assert hero.curAction instanceof HeroAction.Move && hero.curAction.dst == 22;
        level.heaps.remove(22);
        hero.pos = 24;
        controller = new AutorunController();
        assert controller.step(hero, level, false, false);
        assert hero.curAction instanceof HeroAction.Move;
        assert controller.step(hero, level, true, false);
        assert hero.curAction instanceof HeroAction.Move && hero.curAction.dst == 25;

        hero.pos = 22;
        level.pit[23] = true;
        float cooldown = hero.cooldown();
        assert new AutorunController().step(hero, level, false, false);
        assert hero.curAction == null && hero.cooldown() > cooldown;
        level.pit[23] = false;
        hero.pos = 24;
    }

    private static void testRoute(Level level, Hero hero) {
        Heap loot = new Heap();
        loot.pos = 26;
        loot.items.add(new Item());
        level.heaps.put(26, loot);
        for (int scenario = 0; scenario < 4; scenario++) {
            hero.pos = 22;
            AutorunController controller = new AutorunController();
            assert controller.step(hero, level, false, false) && hero.curAction.dst == 23;
            hero.pos = 23;
            if (scenario == 0) {
                for (int p = 24; p <= 26; p++) {
                    assert controller.step(hero, level, false, false);
                    assert hero.curAction instanceof HeroAction.Move && hero.curAction.dst == p;
                    hero.pos = p;
                }
                assert controller.step(hero, level, false, false) && hero.curAction instanceof HeroAction.PickUp;
            } else if (scenario == 1) {
                level.pit[24] = true;
                assert controller.step(hero, level, false, false);
                level.pit[24] = false;
            } else if (scenario == 2) {
                Heap key = new Heap();
                key.pos = 22;
                key.items.add(new GoldenKey(2));
                level.heaps.put(22, key);
                assert controller.step(hero, level, false, false) && hero.curAction.dst == 22;
                level.heaps.remove(22);
            } else {
                Rat rat = new Rat();
                rat.pos = 22;
                rat.state = rat.HUNTING;
                level.mobs.add(rat);
                com.shatteredpixel.shatteredpixeldungeon.actors.Actor.add(rat);
                assert controller.step(hero, level, false, false) && hero.curAction instanceof HeroAction.Attack;
                level.mobs.remove(rat);
                com.shatteredpixel.shatteredpixeldungeon.actors.Actor.remove(rat);
            }
        }
        level.heaps.remove(26);
        hero.pos = 24;
    }

    private static void testAffect(Hero hero) throws Exception {
        new com.watabou.noosa.Game(null, null);
        Rat rat = new Rat();
        assert !new ModAutorun().attachTo(null);
        assert !new ModAutorun().attachTo(rat);
        Buff.affect(rat, ModAutorun.class);
        assert ModAutorun.find(rat) == null;

        java.lang.reflect.Method apply = ModDebug.class.getDeclaredMethod(
                "applyAffect", Char.class, Class.class, List.class);
        apply.setAccessible(true);
        try {
            apply.invoke(null, rat, ModAutorun.class, Collections.singletonList("toggleRun"));
            throw new AssertionError("Console accepted an unattached buff");
        } catch (java.lang.reflect.InvocationTargetException e) {
            assert e.getCause() instanceof IllegalStateException : e.getCause();
            assert e.getCause().getMessage().contains("Buff could not be attached");
        }
        assert ModAutorun.find(rat) == null;
        ModAutorun buff = (ModAutorun) apply.invoke(null, hero, ModAutorun.class,
                Collections.singletonList("toggleRun"));
        assert ModAutorun.find(hero) == buff && buff.runEnabled();
        buff.detach();
        assert ModAutorun.find(hero) == null;
    }

    private static void testAvoidance(Level level, Hero hero) {
        Rat invulnerable = new Rat() {
            @Override public boolean isInvulnerable(Class effect) { return true; }
        };
        invulnerable.pos = 23;
        invulnerable.state = invulnerable.HUNTING;
        level.mobs.add(invulnerable);
        hero.pos = 24;
        assert new AutorunController().step(hero, level, false, true);
        assert hero.curAction instanceof HeroAction.Move && hero.curAction.dst == 25;
        level.mobs.remove(invulnerable);

        Rat device = new Rat() {
            { alignment = Alignment.NEUTRAL; properties.add(Property.IMMOVABLE); }
            @Override public int defenseSkill(Char attacker) { return Char.INFINITE_EVASION; }
            @Override public int attackSkill(Char defender) { return 10; }
        };
        device.pos = 22;
        device.fieldOfView = new boolean[level.length()];
        device.fieldOfView[23] = true;
        int previous = level.map[23];
        level.map[23] = Terrain.EMPTY_SP;
        level.mobs.add(device);
        AutorunPath path = new AutorunPath(level);
        path.prepare(hero);
        assert path.dangerous(23) && !path.safe(23);
        assert path.escape(23) == 24;
        level.mobs.remove(device);
        level.map[23] = previous;
    }

    private static void testMobileInvulnerability(Level level, Hero hero) {
        boolean[] invulnerable = {true};
        Rat boss = new Rat() {
            @Override public boolean isInvulnerable(Class effect) { return invulnerable[0]; }
        };
        boss.HP = boss.HT = 10;
        boss.pos = 22;
        boss.state = boss.HUNTING;
        level.mobs.add(boss);
        hero.pos = 23;
        boolean locked = level.locked;
        level.locked = true;
        AutorunController controller = new AutorunController();
        assert controller.step(hero, level, true, false);
        assert hero.curAction instanceof HeroAction.Move && hero.curAction.dst == 24;
        hero.pos = 24;
        // No visible attackable enemy, but Clear must keep moving on the
        // locked floor even when the mobile threat has fallen out of sight.
        boolean visible = level.heroFOV[22];
        level.heroFOV[22] = false;
        assert controller.step(hero, level, true, false);
        assert hero.curAction instanceof HeroAction.Move && hero.curAction.dst == 25;
        // Destroying a pylon may make the offscreen boss vulnerable again.
        // Keep patrolling even when Run was just started in that phase.
        invulnerable[0] = false;
        assert new AutorunController().step(hero, level, true, false);
        assert hero.curAction instanceof HeroAction.Move && hero.curAction.dst == 25;
        invulnerable[0] = true;
        level.heroFOV[22] = visible;

        Rat objective = new Rat() {
            { properties.add(Property.IMMOVABLE); }
        };
        objective.HP = objective.HT = 10;
        objective.pos = 26;
        objective.state = objective.HUNTING;
        level.mobs.add(objective);
        boss.pos = 24;
        hero.pos = 25;
        controller = new AutorunController();
        assert controller.step(hero, level, true, false);
        assert hero.curAction instanceof HeroAction.Attack
                && ((HeroAction.Attack) hero.curAction).target == objective;
        level.mobs.remove(objective);
        level.mobs.remove(boss);
        // A sealed floor remains playable even with no mob to target.
        assert new AutorunController().step(hero, level, true, false);
        assert hero.curAction instanceof HeroAction.Move && hero.curAction.dst == 24;
        level.locked = locked;
        hero.pos = 24;
    }

    private static void testSurrounded(Level level, Hero hero) {
        Rat left = new Rat() {
            @Override public boolean isInvulnerable(Class effect) { return true; }
        };
        boolean[] shielded = {false};
        Rat right = new Rat() {
            @Override public boolean isInvulnerable(Class effect) { return shielded[0]; }
        };
        left.HP = left.HT = right.HP = right.HT = 10;
        left.pos = 23;
        right.pos = 25;
        left.state = left.HUNTING;
        right.state = right.HUNTING;
        level.mobs.add(left);
        level.mobs.add(right);
        hero.pos = 24;
        boolean locked = level.locked;
        level.locked = true;
        AutorunController controller = new AutorunController();
        assert controller.step(hero, level, true, false);
        assert hero.curAction instanceof HeroAction.Attack
                && ((HeroAction.Attack) hero.curAction).target == right;
        // Repeated misses or zero damage do not switch off or defer combat.
        for (int i = 0; i < 20; i++) {
            assert controller.step(hero, level, true, false);
            assert hero.curAction instanceof HeroAction.Attack
                    && ((HeroAction.Attack) hero.curAction).target == right;
        }
        shielded[0] = true;
        float cooldown = hero.cooldown();
        assert controller.step(hero, level, true, false);
        assert hero.curAction == null && hero.cooldown() > cooldown;

        Ability ability = new Ability();
        assert ability.attachTo(hero);
        // Both exits from the current cell are occupied; a nearby flash can
        // still leave one of the two threat ranges on this sealed floor.
        assert controller.step(hero, level, true, false);
        assert ability.flashed == 22 || ability.flashed == 26;
        ability.detach();

        // A disconnected but visible safe cell must not be selected on a
        // sealed floor, even though it is a better landing than either end.
        hero.pos = 24;
        int isolated = 10;
        boolean passable = level.passable[isolated];
        boolean solid = level.solid[isolated];
        int tile = level.map[isolated];
        level.passable[isolated] = true;
        level.solid[isolated] = false;
        level.map[isolated] = Terrain.EMPTY;
        AutorunPath path = new AutorunPath(level);
        path.prepare(hero);
        int landing = path.retreatLanding(hero.pos);
        assert landing == 22 || landing == 26;
        int beforeLeft = level.map[23], beforeRight = level.map[25];
        level.map[23] = level.map[25] = Terrain.LOCKED_DOOR;
        assert path.retreatLanding(hero.pos) == -1;
        level.map[23] = beforeLeft;
        level.map[25] = beforeRight;
        level.passable[isolated] = passable;
        level.solid[isolated] = solid;
        level.map[isolated] = tile;
        level.mobs.remove(left);
        level.mobs.remove(right);
        level.locked = locked;
        hero.pos = 24;
    }

    private static void testRepeatedAttacks(Level level, Hero hero) {
        Rat rat = new Rat();
        rat.pos = 23;
        rat.HP = rat.HT = 10;
        rat.state = rat.HUNTING;
        level.mobs.add(rat);
        hero.pos = 24;
        AutorunController controller = new AutorunController();
        for (int i = 0; i < 30; i++) {
            assert controller.step(hero, level, true, false);
            assert hero.curAction instanceof HeroAction.Attack
                    && ((HeroAction.Attack) hero.curAction).target == rat;
        }
        level.mobs.remove(rat);
    }

    private static void testTemporaryBlock(Level level, Hero hero) {
        hero.pos = 24;
        AutorunPath path = new AutorunPath(level);
        path.prepare(hero);
        path.failed(25);
        path.scan(hero.pos);
        assert !path.reached(25);
        path.prepare(hero);
        assert path.blocked(25);
        int old = level.map[25];
        level.map[25] = Terrain.OPEN_DOOR;
        path.prepare(hero);
        assert !path.blocked(25);
        path.scan(hero.pos);
        assert path.reached(25);
        level.map[25] = old;
    }

    private static void testFireCrossing(Level level, Hero hero) {
        com.shatteredpixel.shatteredpixeldungeon.actors.blobs.Fire fire =
                new com.shatteredpixel.shatteredpixeldungeon.actors.blobs.Fire();
        fire.cur = new int[level.length()];
        fire.cur[25] = 4;
        fire.volume = 4;
        level.blobs.put(fire.getClass(), fire);
        hero.pos = 24;
        AutorunPath path = new AutorunPath(level);
        path.prepare(hero);
        path.scan(hero.pos);
        assert !path.reached(26);
        path.allowBlobs(true);
        path.scan(hero.pos);
        assert path.reached(26);
        assert path.protect(hero, 25) && hero.isImmune(fire.getClass());
        Buff.detach(hero, com.shatteredpixel.shatteredpixeldungeon.actors.buffs.BlobImmunity.class);
        level.blobs.remove(fire.getClass());
    }

    private static void testUnreachableEnemy(Level level, Hero hero) {
        hero.pos = 22;
        level.pit[23] = true;
        Rat rat = new Rat();
        rat.pos = 26;
        rat.state = rat.HUNTING;
        level.mobs.add(rat);
        float cooldown = hero.cooldown();
        assert new AutorunController().step(hero, level, true, false);
        assert hero.curAction == null && hero.cooldown() > cooldown;
        Ability ability = new Ability();
        assert ability.attachTo(hero);
        assert new AutorunController().step(hero, level, false, false);
        assert ability.flashed == 25 && ability.strikes == 0;
        ability.detach();
        level.mobs.remove(rat);
        level.pit[23] = false;
        hero.pos = 24;
    }

    private static void testMimic(Level level, Hero hero) {
        com.shatteredpixel.shatteredpixeldungeon.actors.mobs.Mimic mimic =
                new com.shatteredpixel.shatteredpixeldungeon.actors.mobs.Mimic();
        mimic.HP = mimic.HT = 10;
        mimic.pos = 23;
        hero.pos = 24;
        level.mobs.add(mimic);
        assert mimic.alignment == Char.Alignment.NEUTRAL;
        assert new AutorunController().step(hero, level, false, false);
        assert hero.curAction instanceof HeroAction.Attack;
        level.mobs.remove(mimic);
    }

    private static void testTrapRoute(Level level, Hero hero) {
        int cell = 25;
        int old = level.map[cell];
        boolean passable = level.passable[cell], avoid = level.avoid[cell], solid = level.solid[cell];
        com.shatteredpixel.shatteredpixeldungeon.levels.traps.ShockingTrap trap =
                new com.shatteredpixel.shatteredpixeldungeon.levels.traps.ShockingTrap();
        trap.pos = cell;
        trap.active = true;
        level.traps.put(cell, trap);
        level.map[cell] = Terrain.TRAP;
        level.passable[cell] = false;
        level.avoid[cell] = true;
        level.solid[cell] = false;
        hero.pos = 24;
        AutorunPath path = new AutorunPath(level);
        path.prepare(hero);
        path.scan(hero.pos);
        assert !path.reached(26);
        path.allowTraps(true);
        path.scan(hero.pos);
        assert path.reached(26) && path.route(hero.pos, 26) == cell;
        assert path.trapLanding(cell) == 26;
        path.scan(hero.pos);
        assert path.route(hero.pos, cell) == cell;
        assert path.trapLanding(cell) == -1;
        assert path.protect(hero, cell);
        assert hero.flying && hero.isImmune(com.shatteredpixel.shatteredpixeldungeon.actors.blobs.Electricity.class);
        Buff.detach(hero, com.shatteredpixel.shatteredpixeldungeon.actors.buffs.Levitation.class);
        Buff.detach(hero, com.shatteredpixel.shatteredpixeldungeon.actors.buffs.BlobImmunity.class);
        level.traps.remove(cell);
        level.map[cell] = old;
        level.passable[cell] = passable;
        level.avoid[cell] = avoid;
        level.solid[cell] = solid;
    }

    private static void testTrapFlash(Level level, Hero hero) {
        int cell = 23;
        int old = level.map[cell];
        boolean passable = level.passable[cell], avoid = level.avoid[cell], solid = level.solid[cell];
        com.shatteredpixel.shatteredpixeldungeon.levels.traps.ShockingTrap trap =
                new com.shatteredpixel.shatteredpixeldungeon.levels.traps.ShockingTrap();
        trap.pos = cell;
        trap.active = true;
        level.traps.put(cell, trap);
        level.map[cell] = Terrain.TRAP;
        level.passable[cell] = false;
        level.avoid[cell] = true;
        level.solid[cell] = false;
        hero.pos = 22;
        Rat rat = new Rat();
        rat.pos = 26;
        rat.state = rat.HUNTING;
        level.mobs.add(rat);
        Ability ability = new Ability();
        assert ability.attachTo(hero);
        assert new AutorunController().step(hero, level, false, false);
        assert ability.flashed == 24 && hero.pos == 24 && ability.strikes == 0;
        assert hero.buff(com.shatteredpixel.shatteredpixeldungeon.actors.buffs.Levitation.class) == null;
        assert hero.buff(com.shatteredpixel.shatteredpixeldungeon.actors.buffs.BlobImmunity.class) == null;
        ability.detach();
        level.mobs.remove(rat);
        level.traps.remove(cell);
        level.map[cell] = old;
        level.passable[cell] = passable;
        level.avoid[cell] = avoid;
        level.solid[cell] = solid;
        hero.pos = 24;
    }

    private static void testExploredDoor(Level level, Hero hero) {
        int old = level.map[23];
        boolean seen = level.heroFOV[16], visited = level.visited[16], mapped = level.mapped[16];
        level.map[23] = Terrain.DOOR;
        level.heroFOV[16] = level.visited[16] = level.mapped[16] = false;
        AutorunPath path = new AutorunPath(level);
        hero.pos = 24;
        path.prepare(hero);
        path.scan(hero.pos);
        assert !path.frontier(23);
        assert new AutorunController().step(hero, level, true, false);
        assert hero.curAction.dst == 25;
        level.map[23] = old;
        level.heroFOV[16] = seen;
        level.visited[16] = visited;
        level.mapped[16] = mapped;
    }

    private static void testExitAfterFlash(Level level, Hero hero) {
        hero.pos = 22;
        level.pit[24] = true;
        Heap loot = new Heap();
        loot.pos = 26;
        loot.items.add(new Item());
        level.heaps.put(26, loot);
        Ability ability = new Ability();
        assert ability.attachTo(hero);
        AutorunController controller = new AutorunController();
        assert controller.step(hero, level, true, false);
        assert ability.flashed == 26;
        level.heaps.remove(26);
        assert controller.step(hero, level, true, false);
        assert hero.curAction instanceof HeroAction.Move && hero.curAction.dst == 25;
        assert ability.flashed == 26;
        ability.detach();
        level.pit[24] = false;
        hero.pos = 24;
    }

    private static void testSecretDoor(Level level, Hero hero) {
        int previous = level.map[26];
        boolean passable = level.passable[26];
        level.map[26] = Terrain.SECRET_DOOR;
        level.passable[26] = false;
        boolean visible = level.heroFOV[26], visited = level.visited[26], mapped = level.mapped[26];
        level.heroFOV[26] = level.visited[26] = level.mapped[26] = false;
        AutorunPath path = new AutorunPath(level);
        path.prepare(hero);
        path.scan(24);
        assert path.secretStand(24) == 25;
        assert path.searchHere(25);
        assert !path.searchHere(25);
        level.map[26] = previous;
        level.passable[26] = passable;
        level.heroFOV[26] = visible;
        level.visited[26] = visited;
        level.mapped[26] = mapped;
    }

    private static void testRemoteAttack(Level level, Hero hero) {
        hero.pos = 24;
        Rat remote = new Rat();
        remote.pos = 22;
        remote.state = remote.HUNTING;
        level.mobs.add(remote);
        boolean visible = level.heroFOV[22];
        level.heroFOV[22] = false;
        ModAutorun autorun = new ModAutorun();
        assert autorun.attachTo(hero);
        autorun.toggleRun();
        assert new AutorunController().step(hero, level, true, false);
        assert hero.curAction instanceof HeroAction.Move && hero.curAction.dst == 25;
        // Simulate a native ranged hit check, even if the attack misses.
        ModForceHit.forceHitCheck(remote, hero);
        assert new AutorunController().step(hero, level, true, false);
        assert hero.curAction instanceof HeroAction.Move && hero.curAction.dst == 23;
        Ability ability = new Ability();
        assert ability.attachTo(hero);
        ability.landing = 23;
        ModAutorun.recordAttack(remote, hero);
        assert new AutorunController().step(hero, level, true, false);
        assert ability.flashed == 23 && ability.strikes == 0;
        hero.pos = 24;
        ModAutorun.recordAttack(remote, hero);
        assert new AutorunController().step(hero, level, true, true);
        assert ability.strikes == 1;
        ability.detach();
        // An offscreen adjacent enemy is not a ranged-attack observation.
        remote.pos = 23;
        level.heroFOV[23] = false;
        ModAutorun.recordAttack(remote, hero);
        assert autorun.takeAttack() == null;
        level.heroFOV[23] = true;
        level.heroFOV[22] = visible;
        level.mobs.remove(remote);
        autorun.detach();
    }

    private static void testGas(Level level, Hero hero) {
        com.shatteredpixel.shatteredpixeldungeon.actors.blobs.ToxicGas gas =
                new com.shatteredpixel.shatteredpixeldungeon.actors.blobs.ToxicGas();
        gas.cur = new int[level.length()];
        gas.cur[25] = gas.cur[26] = 5;
        gas.volume = 10;
        level.blobs.put(gas.getClass(), gas);
        hero.pos = 24;
        Heap chest = new Heap();
        chest.pos = 26;
        chest.type = Heap.Type.CHEST;
        chest.items.add(new Item());
        level.heaps.put(26, chest);
        Heap safe = new Heap();
        safe.pos = 23;
        safe.items.add(new Item());
        level.heaps.put(23, safe);
        AutorunController controller = new AutorunController();
        assert controller.step(hero, level, false, false) && hero.curAction.dst == 23;
        assert hero.buff(com.shatteredpixel.shatteredpixeldungeon.actors.buffs.BlobImmunity.class) == null;
        level.heaps.remove(23);
        hero.pos = 23;
        assert controller.step(hero, level, false, false) && hero.curAction.dst == 24;
        hero.pos = 24;
        assert controller.step(hero, level, false, false) && hero.curAction.dst == 25;
        assert hero.isImmune(gas.getClass());
        hero.pos = 25;
        assert controller.step(hero, level, false, false) && hero.curAction instanceof HeroAction.OpenChest
                && hero.curAction.dst == 26 && hero.pos == 25;
        chest.type = Heap.Type.HEAP;
        assert controller.step(hero, level, false, false) && hero.curAction instanceof HeroAction.Move
                && hero.curAction.dst == 26;
        hero.pos = 26;
        assert controller.step(hero, level, false, false) && hero.curAction instanceof HeroAction.PickUp;
        level.heaps.remove(26);
        assert controller.step(hero, level, false, false) && hero.curAction.dst == 25;
        hero.pos = 25;
        assert controller.step(hero, level, false, false) && hero.curAction.dst == 24;
        hero.pos = 24;
        assert controller.step(hero, level, false, false);
        assert new AutorunController().step(hero, level, true, false) && hero.curAction.dst == 25;
        Buff.detach(hero, com.shatteredpixel.shatteredpixeldungeon.actors.buffs.BlobImmunity.class);
        level.blobs.clear();

        // Flash is independent of Combo, and the landing must be protected.
        hero.pos = 24;
        level.pit[25] = true;
        level.blobs.put(gas.getClass(), gas);
        chest.type = Heap.Type.CHEST;
        level.heaps.put(26, chest);
        Ability ability = new Ability();
        assert ability.attachTo(hero);
        assert new AutorunController().step(hero, level, false, false);
        assert ability.flashed == 25 && hero.isImmune(gas.getClass());
        assert ability.strikes == 0;
        ability.detach();
        Buff.detach(hero, com.shatteredpixel.shatteredpixeldungeon.actors.buffs.BlobImmunity.class);
        level.blobs.clear();
        level.pit[25] = false;

        // Optional inaccessible loot does not prevent descent; a known floor key does.
        hero.pos = 24;
        level.pit[26] = true;
        assert new AutorunController().step(hero, level, true, false) && hero.curAction.dst == 25;
        chest.type = Heap.Type.HEAP;
        chest.items.clear();
        chest.items.add(new IronKey(2));
        assert new AutorunController().step(hero, level, true, false);
        assert !(hero.curAction instanceof HeroAction.LvlTransition);
        level.pit[26] = false;
        level.heaps.remove(26);
    }

    public static final class FuelPotion extends Potion {
        @Override public boolean isIdentified() { return true; }
    }

    private static void testStrength(Hero hero) {
        final int[] drinks = {0};
        Potion strength = new com.shatteredpixel.shatteredpixeldungeon.items.potions.PotionOfStrength() {
            @Override public void execute(Hero user, String action) {
                assert user == hero && Potion.AC_DRINK.equals(action);
                drinks[0]++;
                hero.belongings.backpack.items.remove(this);
            }
        };
        hero.belongings.backpack.items.add(strength);
        AutorunConsumables consumables = new AutorunConsumables();
        assert consumables.drinkStrength(hero) && drinks[0] == 1;
        assert !consumables.drinkStrength(hero);
        ModLastStand stand = new ModLastStand();
        assert stand.attachTo(hero);
        stand.storage().getStored().add(strength);
        assert consumables.drinkStrength(hero) && drinks[0] == 2;
        assert stand.storage().size() == 0;
        ModAnkh ankh = new ModAnkh() { @Override public void reset() {} };
        hero.belongings.backpack.items.add(ankh);
        ankh.storage().getStored().add(strength);
        Bag pack = hero.belongings.backpack;
        while (pack.items.size() < pack.capacity()) pack.items.add(new Item());
        int full = pack.items.size();
        assert consumables.drinkStrength(hero) && drinks[0] == 3;
        assert ankh.storage().size() == 0 && pack.items.size() == full;
        pack.items.clear();
        stand.detach();
    }

    private static void testTrinketPolicy(Level level, Hero hero) throws Exception {
        Item fallback = new Item();
        Item lower = new com.shatteredpixel.shatteredpixeldungeon.items.trinkets.MimicTooth();
        Item higher = new com.shatteredpixel.shatteredpixeldungeon.items.trinkets.PetrifiedSeed();
        assert AutorunTrinket.choose(Arrays.asList(fallback, lower, higher)) == higher;
        assert AutorunTrinket.choose(Arrays.asList(fallback, lower)) == lower;
        assert AutorunTrinket.choose(Collections.singletonList(fallback)) == fallback;

        int old = level.map[22];
        boolean visible = level.heroFOV[22], visited = level.visited[22], mapped = level.mapped[22];
        level.map[22] = Terrain.ALCHEMY;
        level.heroFOV[22] = level.visited[22] = level.mapped[22] = false;
        assert !AutorunTrinket.knownPot(level, Terrain.ALCHEMY);
        level.mapped[22] = true;
        assert AutorunTrinket.knownPot(level, Terrain.ALCHEMY);
        // Reuse a catalyst's persisted native offers. No generator draws, extra fuel
        // or GUI interaction are needed to verify conversion and upgrade.
        com.shatteredpixel.shatteredpixeldungeon.items.trinkets.TrinketCatalyst catalyst =
                new com.shatteredpixel.shatteredpixeldungeon.items.trinkets.TrinketCatalyst();
        java.lang.reflect.Field offers = catalyst.getClass().getDeclaredField("rolledTrinkets");
        offers.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<Item> rolled = (List<Item>) offers.get(catalyst);
        rolled.add(lower);
        rolled.add(higher);
        rolled.add(new com.shatteredpixel.shatteredpixeldungeon.items.trinkets.SaltCube());
        rolled.add(new com.shatteredpixel.shatteredpixeldungeon.items.trinkets.FerretTuft());
        Bag pack = hero.belongings.backpack;
        pack.items.add(catalyst);
        int oldEnergy = Dungeon.energy;
        int oldCrafted = com.shatteredpixel.shatteredpixeldungeon.Statistics.itemsCrafted;
        Dungeon.energy = 5;
        AutorunTrinket operation = new AutorunTrinket();
        assert !operation.manage(hero, level);
        assert pack.contains(catalyst) && Dungeon.energy == 5;
        Item strength = new com.shatteredpixel.shatteredpixeldungeon.items.potions.PotionOfStrength();
        Item healing = new com.shatteredpixel.shatteredpixeldungeon.items.potions.PotionOfHealing();
        Item seed = new com.shatteredpixel.shatteredpixeldungeon.plants.Firebloom.Seed().quantity(2);
        Item potion = new FuelPotion().quantity(2);
        pack.items.add(strength);
        pack.items.add(healing);
        pack.items.add(seed);
        Dungeon.energy = 0;
        assert !operation.manage(hero, level); // four energy is not enough
        assert seed.quantity() == 2 && pack.contains(catalyst) && Dungeon.energy == 0;
        pack.items.add(potion);
        assert operation.manage(hero, level);
        assert !pack.contains(catalyst) && pack.contains(higher) && Dungeon.energy == 4;
        assert !pack.contains(seed) && potion.quantity() == 1 && higher.level() == 0;
        assert operation.manage(hero, level);
        Item upgraded = hero.belongings.getItem(higher.getClass());
        assert upgraded != null && upgraded.level() == 1 && Dungeon.energy == 4;
        assert !pack.contains(potion) && pack.contains(strength) && pack.contains(healing);
        assert !operation.manage(hero, level);
        assert com.shatteredpixel.shatteredpixeldungeon.Statistics.itemsCrafted == oldCrafted + 2;
        pack.items.clear();

        // A stored catalyst may use fuel from both independent storage owners.
        ModLastStand stand = new ModLastStand();
        assert stand.attachTo(hero);
        ModAnkh ankh = new ModAnkh() { @Override public void reset() {} };
        pack.items.add(ankh);
        stand.storage().getStored().add(catalyst);
        Item storedSeed = new com.shatteredpixel.shatteredpixeldungeon.plants.Firebloom.Seed().quantity(2);
        stand.storage().getStored().add(storedSeed);
        Item storedPotion = new FuelPotion().quantity(2);
        ankh.storage().getStored().add(storedPotion);
        Dungeon.energy = 0;
        assert operation.manage(hero, level);
        assert !stand.storage().getStored().contains(catalyst);
        assert !stand.storage().getStored().contains(storedSeed);
        assert storedPotion.quantity() == 1 && pack.contains(higher) && Dungeon.energy == 4;
        assert operation.manage(hero, level);
        assert hero.belongings.getItem(higher.getClass()).level() == 1;
        assert ankh.storage().size() == 0 && Dungeon.energy == 4;
        stand.detach();
        pack.items.clear();
        Dungeon.energy = oldEnergy;
        com.shatteredpixel.shatteredpixeldungeon.Statistics.itemsCrafted = oldCrafted;
        level.map[22] = old;
        level.heroFOV[22] = visible;
        level.visited[22] = visited;
        level.mapped[22] = mapped;
    }

    private static void testRing(Hero hero) {
        Item first = new com.shatteredpixel.shatteredpixeldungeon.items.rings.RingOfMight();
        Item higher = new com.shatteredpixel.shatteredpixeldungeon.items.rings.RingOfHaste();
        higher.level(2);
        Bag pack = hero.belongings.backpack;
        pack.items.add(first);
        pack.items.add(higher);
        assert AutorunRing.best(hero).item == higher;
        Item wealth = new com.shatteredpixel.shatteredpixeldungeon.items.rings.RingOfWealth();
        pack.items.add(wealth);
        assert AutorunRing.best(hero).item == wealth;
        assert AutorunRing.replace(wealth, first, higher) == first;
        first.cursed = true;
        assert AutorunRing.replace(wealth, first, higher) == higher;
        first.cursed = false;
        Item betterWealth = new com.shatteredpixel.shatteredpixeldungeon.items.rings.RingOfWealth();
        betterWealth.level(1);
        assert AutorunRing.replace(betterWealth, wealth, higher) == wealth;
        assert AutorunRing.replace(wealth, betterWealth, higher) == null;
        assert AutorunRing.replace(higher, wealth, first) == null;
        wealth.cursed = true;
        assert AutorunRing.best(hero).item == higher;
        pack.items.remove(wealth);
        higher.cursed = true;
        assert AutorunRing.best(hero).item == first;
        assert AutorunRing.available(null, null, null);
        assert !AutorunRing.available(first, higher, null);
        ModLastStand stand = new ModLastStand();
        assert stand.attachTo(hero);
        higher.cursed = false;
        pack.items.remove(higher);
        stand.storage().getStored().add(higher);
        assert AutorunRing.best(hero).item == higher;
        stand.detach();
        pack.items.remove(first);
    }

    private static void testSalePolicy(Hero hero) {
        com.shatteredpixel.shatteredpixeldungeon.items.weapon.melee.Dagger worn =
                new com.shatteredpixel.shatteredpixeldungeon.items.weapon.melee.Dagger();
        com.shatteredpixel.shatteredpixeldungeon.items.weapon.melee.Dagger spare =
                new com.shatteredpixel.shatteredpixeldungeon.items.weapon.melee.Dagger();
        worn.level(3);
        hero.belongings.weapon = worn;
        assert AutorunEquipment.weaker(hero, spare);
        spare.level(4);
        assert !AutorunEquipment.weaker(hero, spare);
        assert !AutorunEquipment.weaker(hero, worn);
        hero.belongings.weapon = null;
        com.shatteredpixel.shatteredpixeldungeon.items.armor.ClothArmor armor =
                new com.shatteredpixel.shatteredpixeldungeon.items.armor.ClothArmor();
        com.shatteredpixel.shatteredpixeldungeon.items.armor.ClothArmor spareArmor =
                new com.shatteredpixel.shatteredpixeldungeon.items.armor.ClothArmor();
        armor.level(3);
        hero.belongings.armor = armor;
        assert AutorunEquipment.weaker(hero, spareArmor);
        spareArmor.level(4);
        assert !AutorunEquipment.weaker(hero, spareArmor);
        hero.belongings.armor = null;
    }

    private static void testEquipment(Hero hero) {
        com.shatteredpixel.shatteredpixeldungeon.items.weapon.melee.Dagger dagger =
                new com.shatteredpixel.shatteredpixeldungeon.items.weapon.melee.Dagger();
        com.shatteredpixel.shatteredpixeldungeon.items.armor.ClothArmor armor =
                new com.shatteredpixel.shatteredpixeldungeon.items.armor.ClothArmor();
        double base = AutorunEquipment.weaponScore(dagger, 20);
        dagger.level(3);
        assert AutorunEquipment.weaponScore(dagger, 20) > base;
        assert AutorunEquipment.armorScore(armor, 3) > AutorunEquipment.armorScore(armor, 0);
        hero.belongings.backpack.items.add(dagger);
        hero.belongings.backpack.items.add(armor);
        assert new AutorunEquipment().bestWeapon(hero) == dagger;
        assert new AutorunEquipment().bestArmor(hero) == armor;
        dagger.cursed = armor.cursed = true;
        assert new AutorunEquipment().bestWeapon(hero) == null;
        assert new AutorunEquipment().bestArmor(hero) == null;
        hero.belongings.backpack.items.clear();
    }

    public static void main(String[] args) throws Exception {
        com.watabou.noosa.Game.version = "4.0.3";
        ModAutorun buff = new ModAutorun();
        assert !buff.runEnabled() && !buff.clearEnabled() && !buff.comboEnabled();
        assert buff.color() == 0xFFD15C;
        buff.toggleRun();
        assert buff.color() == 0xFFD15C;
        buff.toggleClear();
        assert buff.color() == 0xFF4444;
        buff.toggleCombo();
        Bundle save = new Bundle();
        buff.storeInBundle(save);
        buff = new ModAutorun();
        buff.restoreFromBundle(save);
        assert buff.runEnabled() && buff.clearEnabled() && buff.comboEnabled();
        buff.toggleRun();
        assert !buff.runEnabled() && buff.clearEnabled();
        assert buff.color() == 0xFF4444;
        buff.toggleClear();
        assert buff.color() == 0xFFD15C;

        Notes.reset();
        Dungeon.depth = 2;
        Hero hero = Dungeon.hero = new Hero();
        hero.pos = 24;
        Level level = Dungeon.level = new SewerLevel();
        level.setSize(7, 7);
        hero.fieldOfView = level.heroFOV;
        level.traps = new SparseArray<>();
        level.plants = new SparseArray<>();
        level.heaps = new SparseArray<>();
        level.blobs = new HashMap<>();
        level.mobs = new HashSet<>();
        level.transitions = new ArrayList<>();
        level.transitions.add(new LevelTransition(level, 23, LevelTransition.Type.REGULAR_ENTRANCE));
        level.transitions.add(new LevelTransition(level, 25, LevelTransition.Type.REGULAR_EXIT));
        Arrays.fill(level.visited, true);
        Arrays.fill(level.heroFOV, true);
        for (int i = 22; i <= 26; i++) level.passable[i] = true;
        Gdx.app = (Application) Proxy.newProxyInstance(Application.class.getClassLoader(),
                new Class<?>[]{Application.class}, (proxy, method, params) -> null);
        testAffect(hero);
        testLootPreparation(level, hero);
        testAvoidance(level, hero);
        testMobileInvulnerability(level, hero);
        testSurrounded(level, hero);
        testRepeatedAttacks(level, hero);
        testTemporaryBlock(level, hero);
        testFireCrossing(level, hero);
        testUnreachableEnemy(level, hero);
        testMimic(level, hero);
        testTrapRoute(level, hero);
        testTrapFlash(level, hero);
        testExploredDoor(level, hero);
        testExitAfterFlash(level, hero);
        testSecretDoor(level, hero);
        testRemoteAttack(level, hero);
        com.shatteredpixel.shatteredpixeldungeon.items.wands.WandOfLightning lightning =
                new com.shatteredpixel.shatteredpixeldungeon.items.wands.WandOfLightning();
        assert AutorunRanged.wand(lightning);
        lightning.cursed = true;
        assert !AutorunRanged.wand(lightning);
        assert !AutorunRanged.wand(new com.shatteredpixel.shatteredpixeldungeon.items.wands.WandOfRegrowth());
        Item thrown = new com.shatteredpixel.shatteredpixeldungeon.items.weapon.missiles.ForceCube();
        thrown.cursed = true;
        assert AutorunRanged.missile(thrown);
        assert !AutorunRanged.missile(new Item());
        assert AutorunRanged.aimCell(23, 24) == 23;
        assert AutorunRanged.aimCell(-1, 24) == 24;
        assert AutorunRanged.wand(new com.shatteredpixel.shatteredpixeldungeon.items.wands.WandOfFireblast());
        testRing(hero);
        testShop(level, hero);
        testLootRescuePolicy(level, hero);
        testEquipment(hero);
        testSalePolicy(hero);
        testStrength(hero);
        testTrinketPolicy(level, hero);
        testGas(level, hero);
        testRoute(level, hero);
        testMotion(level, hero);
        testContainerApproach(level, hero);
        testContainerFlash(level, hero);
        testPatrol(level, hero);
        assert new AutorunController().step(hero, level, true, false);
        assert hero.curAction instanceof HeroAction.Move && hero.curAction.dst == 25;

        level.map[22] = Terrain.HIGH_GRASS;
        assert new AutorunController().step(hero, level, false, false);
        assert hero.curAction.dst == 23;
        level.pit[23] = true;
        assert new AutorunController().step(hero, level, false, false);
        level.pit[23] = false;
        Heap heap = new Heap();
        heap.pos = 25;
        heap.items.add(new Item());
        level.heaps.put(25, heap);
        assert new AutorunController().step(hero, level, false, false);
        assert hero.curAction.dst == 25;
        Rat rat = new Rat();
        rat.pos = 23;
        level.mobs.add(rat);
        com.shatteredpixel.shatteredpixeldungeon.actors.Actor.add(rat);
        assert new AutorunController().step(hero, level, false, false);
        assert hero.curAction.dst == 25;
        rat.state = rat.HUNTING;
        assert new AutorunController().step(hero, level, false, false);
        assert hero.curAction instanceof HeroAction.Attack;
        Ability ability = new Ability();
        assert ability.attachTo(hero);
        assert new AutorunController().step(hero, level, false, false);
        assert ability.strikes == 0 && hero.curAction instanceof HeroAction.Attack;
        assert new AutorunController().step(hero, level, false, true);
        assert ability.strikes == 1;
        level.pit[hero.pos] = true;
        assert new AutorunController().step(hero, level, false, true);
        assert ability.strikes == 1 && hero.curAction instanceof HeroAction.Attack;
        level.pit[hero.pos] = false;
        level.mobs.clear();
        com.shatteredpixel.shatteredpixeldungeon.actors.Actor.remove(rat);
        hero.pos = 25;
        for (Heap.Type type : new Heap.Type[]{Heap.Type.CHEST, Heap.Type.SKELETON,
                Heap.Type.REMAINS, Heap.Type.TOMB}) {
            heap.type = type;
            assert new AutorunController().step(hero, level, false, false);
            assert hero.curAction instanceof HeroAction.OpenChest;
        }
        Heap locked = new Heap() {
            @Override public void open(Hero h) { type = Type.HEAP; }
        };
        locked.pos = hero.pos;
        locked.items.add(new Item());
        level.heaps.put(25, locked);
        for (Heap.Type type : new Heap.Type[]{Heap.Type.LOCKED_CHEST, Heap.Type.CRYSTAL_CHEST}) {
            locked.type = type;
            assert new AutorunController().step(hero, level, false, false);
            assert locked.type == Heap.Type.HEAP;
        }
        locked.type = Heap.Type.CRYSTAL_CHEST;
        Notes.add(new CrystalKey(2));
        assert new AutorunController().step(hero, level, false, false);
        assert hero.curAction instanceof HeroAction.OpenChest && Notes.keyCount(new CrystalKey(2)) == 1;
        assert locked.type == Heap.Type.CRYSTAL_CHEST;
        locked.type = Heap.Type.LOCKED_CHEST;
        assert new AutorunController().step(hero, level, false, false);
        assert locked.type == Heap.Type.HEAP;
        Notes.reset();
        locked.type = Heap.Type.LOCKED_CHEST;
        Heap key = new Heap();
        key.pos = 23;
        key.items.add(new GoldenKey(2));
        level.heaps.put(23, key);
        AutorunController controller = new AutorunController();
        assert controller.step(hero, level, false, false);
        assert hero.curAction instanceof HeroAction.Move && hero.curAction.dst == 24;
        assert locked.type == Heap.Type.LOCKED_CHEST;
        level.heaps.remove(23);
        Notes.add(new GoldenKey(2));
        assert controller.step(hero, level, false, false);
        assert hero.curAction instanceof HeroAction.OpenChest && locked.type == Heap.Type.LOCKED_CHEST;
        Notes.reset();
        Dungeon.branch = 1;
        controller = new AutorunController();
        assert controller.step(hero, level, false, false);
        assert hero.curAction instanceof HeroAction.OpenChest && locked.type == Heap.Type.LOCKED_CHEST;
        assert controller.step(hero, level, false, false) && hero.curAction instanceof HeroAction.Move;
        Dungeon.branch = 0;
        level.heaps.put(25, heap);
        heap.type = Heap.Type.HEAP;
        assert new AutorunController().step(hero, level, false, false);
        assert hero.curAction instanceof HeroAction.PickUp;
        level.heaps.clear();
        level.map[22] = Terrain.EMPTY;
        AutorunController transition = new AutorunController();
        assert transition.step(hero, level, true, false);
        assert hero.curAction instanceof HeroAction.LvlTransition;
        // Native input becoming ready again on the same floor is a real
        // transition refusal and still turns Run off.
        assert !transition.step(hero, level, true, false);
        hero.pos = 24;
        Bag pack = hero.belongings.backpack;
        pack.items.add(new Amulet());
        assert new AutorunController().step(hero, level, true, false);
        assert hero.curAction.dst == 23;
        hero.pos = 23;
        assert new AutorunController().step(hero, level, true, false);
        assert hero.curAction instanceof HeroAction.LvlTransition;
        pack.items.clear();

        level.map[22] = Terrain.LOCKED_DOOR;
        Notes.add(new IronKey(2));
        assert new AutorunController().step(hero, level, false, false);
        assert hero.curAction instanceof HeroAction.Unlock && hero.curAction.dst == 22;
        Notes.reset();
        Notes.add(new IronKey(3));
        assert new AutorunController().step(hero, level, false, false);
        assert level.map[22] == Terrain.DOOR;
        Notes.reset();
        level.map[22] = Terrain.EMPTY;
        testDoorEntry(level, hero);
        hero.pos = 23;
        testCrystalDoor(level, hero, ability);
        hero.pos = 24;
        level.visited[22] = level.heroFOV[22] = false;
        level.avoid[23] = true;
        AutorunPath path = new AutorunPath(level);
        path.scan(24);
        assert path.unexplored(24) == 22;
        assert new AutorunController().step(hero, level, true, false);
        assert ability.flashed == 22;
        level.pit[22] = true;
        assert path.unexplored(24) == -1;

        Dungeon.droppedItems = new SparseArray<>();
        pack.items.add(new Potion());
        pack.items.add(new Scroll() { public void doRead() {} });
        Item spare = new Item();
        pack.items.add(spare);
        while (pack.items.size() < pack.capacity()) pack.items.add(new Potion());
        Dungeon.quickslot.setSlot(0, spare);
        assert !AutorunInventory.makeRoom(hero, level, new Item());
        Dungeon.quickslot.clearSlot(0);
        assert AutorunInventory.makeRoom(hero, level, new Item());
        assert Dungeon.droppedItems.get(3).get(0) == spare && !pack.items.contains(spare);
        ModAnkh ankh = new ModAnkh() { @Override public void reset() {} };
        for (int i = 0; i < 2; i++) {
            pack.items.set(i, new Item() { @Override public String name() { return "Test"; } });
        }
        pack.items.add(ankh);
        assert AutorunInventory.makeRoom(hero, level, new Item());
        assert ankh.storage().size() == 1;
        pack.items.add(new Item());
        ModLastStand stand = new ModLastStand();
        assert stand.attachTo(hero);
        assert AutorunInventory.makeRoom(hero, level, new Item());
        assert ankh.storage().size() == 1 && stand.storage().size() == 1;
        System.out.println("Autorun tests passed");
    }
}
