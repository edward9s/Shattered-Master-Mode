package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.Dungeon;
import com.shatteredpixel.shatteredpixeldungeon.actors.hero.Hero;
import com.shatteredpixel.shatteredpixeldungeon.items.Item;
import com.shatteredpixel.shatteredpixeldungeon.items.bags.Bag;
import com.shatteredpixel.shatteredpixeldungeon.items.keys.Key;
import com.shatteredpixel.shatteredpixeldungeon.items.potions.Potion;
import com.shatteredpixel.shatteredpixeldungeon.items.scrolls.Scroll;
import com.shatteredpixel.shatteredpixeldungeon.levels.Level;
import com.shatteredpixel.shatteredpixeldungeon.levels.features.LevelTransition;
import com.spd.mod.items.ModAnkh;

final class AutorunInventory {
    private AutorunInventory() {}

    static boolean ordinaryExit(Level level, int cell) {
        if (cell <= 0 || cell >= level.length() || level.locked) return false;
        LevelTransition exit = level.getTransition(cell);
        return exit != null && exit.type == LevelTransition.Type.REGULAR_EXIT
                && exit.destDepth == Dungeon.depth + 1 && exit.destBranch == Dungeon.branch;
    }

    // Called only after the native pickup failed. Gold, keys, stacks and
    // specialty bags therefore get a chance before we move anything.
    static boolean makeRoom(Hero hero, Level level, Item incoming) {
        Bag pack = hero.belongings.backpack;
        if (pack.items.size() < pack.capacity() || pack.canHold(incoming)) return false;
        ModLastStand stand = ModLastStand.find(hero);
        ModAnkh ankh = hero.belongings.getItem(ModAnkh.class);
        ModLootStorage storage = stand != null ? stand.storage() : ankh != null ? ankh.storage() : null;
        if (storage == null && (Dungeon.branch != 0 || !ordinaryExit(level, level.exit()))) return false;

        // Only a top-level item actually frees a backpack slot.
        for (Item item : pack.items) {
            if (item instanceof Bag || item instanceof ModAnkh || item instanceof Key
                    || item.unique || item.isEquipped(hero) || Dungeon.quickslot.contains(item)) continue;
            if (storage != null) return storage.putSingle(hero, item);
            if (item instanceof Potion || item instanceof Scroll) continue;
            Dungeon.dropToChasm(item.detachAll(pack));
            return true;
        }
        return false;
    }
}
