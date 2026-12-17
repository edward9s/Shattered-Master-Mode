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
        @Override public boolean assassinEnabled() { return true; }
        @Override public int landing(Char enemy) { return target.pos; }
        @Override public void strike(Char enemy, int landing, Callback finished) {
            strikes++;
            finished.call();
        }
        @Override public boolean flash(int cell) {
            flashed = cell;
            return true;
        }
    }

    public static void main(String[] args) {
        com.watabou.noosa.Game.version = "4.0.3";
        ModAutorun buff = new ModAutorun();
        assert !buff.runEnabled() && !buff.clearEnabled();
        buff.toggleRun();
        buff.toggleClear();
        Bundle save = new Bundle();
        buff.storeInBundle(save);
        buff = new ModAutorun();
        buff.restoreFromBundle(save);
        assert buff.runEnabled() && buff.clearEnabled();
        buff.toggleRun();
        assert !buff.runEnabled() && buff.clearEnabled();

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
        assert !new AutorunController().step(hero, level, false);
        assert new AutorunController().step(hero, level, true);
        assert hero.curAction instanceof HeroAction.Move && hero.curAction.dst == 25;

        level.map[22] = Terrain.HIGH_GRASS;
        assert new AutorunController().step(hero, level, false);
        assert hero.curAction.dst == 23;
        level.pit[23] = true;
        assert !new AutorunController().step(hero, level, false);
        level.pit[23] = false;
        Heap heap = new Heap();
        heap.pos = 25;
        heap.items.add(new Item());
        level.heaps.put(25, heap);
        assert new AutorunController().step(hero, level, false);
        assert hero.curAction.dst == 25;
        Rat rat = new Rat();
        rat.pos = 23;
        level.mobs.add(rat);
        com.shatteredpixel.shatteredpixeldungeon.actors.Actor.add(rat);
        assert new AutorunController().step(hero, level, false);
        assert hero.curAction.dst == 25;
        rat.state = rat.HUNTING;
        assert new AutorunController().step(hero, level, false);
        assert hero.curAction instanceof HeroAction.Attack;
        Ability ability = new Ability();
        assert ability.attachTo(hero);
        assert new AutorunController().step(hero, level, false);
        assert ability.strikes == 1;
        level.pit[hero.pos] = true;
        assert new AutorunController().step(hero, level, false);
        assert ability.strikes == 1 && hero.curAction instanceof HeroAction.Attack;
        level.pit[hero.pos] = false;
        level.mobs.clear();
        com.shatteredpixel.shatteredpixeldungeon.actors.Actor.remove(rat);
        hero.pos = 25;
        for (Heap.Type type : new Heap.Type[]{Heap.Type.CHEST, Heap.Type.SKELETON,
                Heap.Type.REMAINS, Heap.Type.TOMB}) {
            heap.type = type;
            assert new AutorunController().step(hero, level, false);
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
            assert new AutorunController().step(hero, level, false);
            assert locked.type == Heap.Type.HEAP;
        }
        level.heaps.put(25, heap);
        heap.type = Heap.Type.HEAP;
        assert new AutorunController().step(hero, level, false);
        assert hero.curAction instanceof HeroAction.PickUp;
        level.heaps.clear();
        level.map[22] = Terrain.EMPTY;
        assert new AutorunController().step(hero, level, true);
        assert hero.curAction instanceof HeroAction.LvlTransition;
        hero.pos = 24;
        Bag pack = hero.belongings.backpack;
        pack.items.add(new Amulet());
        assert new AutorunController().step(hero, level, true);
        assert hero.curAction.dst == 23;
        hero.pos = 23;
        assert new AutorunController().step(hero, level, true);
        assert hero.curAction instanceof HeroAction.LvlTransition;
        pack.items.clear();

        level.map[22] = Terrain.LOCKED_DOOR;
        assert new AutorunPath(level).adjacentDoor(23) == 22;
        assert new AutorunController().step(hero, level, false);
        assert level.map[22] == Terrain.DOOR;
        level.map[22] = Terrain.CRYSTAL_DOOR;
        assert new AutorunController().step(hero, level, false);
        assert level.map[22] == Terrain.EMPTY;
        hero.pos = 24;
        level.visited[22] = level.heroFOV[22] = false;
        level.avoid[23] = true;
        AutorunPath path = new AutorunPath(level);
        path.scan(24);
        assert path.unexplored() == 22;
        assert new AutorunController().step(hero, level, true);
        assert ability.flashed == 22;
        level.pit[22] = true;
        assert path.unexplored() == -1;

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
        Gdx.app = (Application) Proxy.newProxyInstance(Application.class.getClassLoader(),
                new Class<?>[]{Application.class}, (proxy, method, params) -> null);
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
