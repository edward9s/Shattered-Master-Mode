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

import java.util.ArrayList;
import java.util.IdentityHashMap;

final class AutorunInventory {
    private AutorunInventory() {}

    /** A snapshot entry remembers the actual owner, not just the item type. */
    static final class Entry {
        final Item item;
        final Bag bag;
        final ModLootStorage storage, origin;

        Entry(Item item, Bag bag, ModLootStorage storage, ModLootStorage origin) {
            this.item = item;
            this.bag = bag;
            this.storage = storage;
            this.origin = origin;
        }

        boolean present() {
            return storage != null ? storage.getStored().contains(item) : bag.contains(item);
        }

        Item take(int quantity) {
            int before = item.quantity();
            if (!present() || quantity <= 0 || quantity > before)
                throw new IllegalStateException("Automatic item source changed");
            Item result = storage != null ? storage.extract(item, quantity)
                    : quantity == before ? item.detachAll(bag) : item.split(quantity);
            if (result == null || result.quantity() != quantity
                    || (quantity == before ? present() : item.quantity() != before - quantity))
                throw new IllegalStateException("Automatic item extraction failed");
            return result;
        }
    }

    static ArrayList<Entry> items(Hero hero) {
        ArrayList<Entry> result = new ArrayList<>();
        IdentityHashMap<Item, Boolean> seen = new IdentityHashMap<>();
        IdentityHashMap<ModLootStorage, Boolean> stores = new IdentityHashMap<>();
        ArrayList<ModAnkh> ankhs = new ArrayList<>();
        // Backpack items first, then Last Stand, then each carried Ankh.
        scanBag(hero.belongings.backpack, hero.belongings.backpack, null, result, seen, ankhs);
        ModLastStand stand = ModLastStand.find(hero);
        if (stand != null) scanStorage(stand.storage(), result, seen, stores, ankhs);
        for (int i = 0; i < ankhs.size(); i++)
            scanStorage(ankhs.get(i).storage(), result, seen, stores, ankhs);
        return result;
    }

    private static void scanBag(Bag bag, Bag root, ModLootStorage origin, ArrayList<Entry> result,
            IdentityHashMap<Item, Boolean> seen, ArrayList<ModAnkh> ankhs) {
        for (Item item : bag.items)
            scanItem(item, root, null, origin, result, seen, ankhs);
    }

    private static void scanStorage(ModLootStorage storage, ArrayList<Entry> result,
            IdentityHashMap<Item, Boolean> seen, IdentityHashMap<ModLootStorage, Boolean> stores,
            ArrayList<ModAnkh> ankhs) {
        if (stores.put(storage, true) != null) return;
        for (Item item : storage.getStored())
            scanItem(item, null, storage, storage, result, seen, ankhs);
    }

    private static void scanItem(Item item, Bag bag, ModLootStorage storage, ModLootStorage origin,
            ArrayList<Entry> result, IdentityHashMap<Item, Boolean> seen, ArrayList<ModAnkh> ankhs) {
        if (seen.put(item, true) != null) return;
        if (item instanceof Bag) scanBag((Bag) item, bag == null ? (Bag) item : bag, origin, result, seen, ankhs);
        else {
            result.add(new Entry(item, bag, storage, origin));
            if (item instanceof ModAnkh) ankhs.add((ModAnkh) item);
        }
    }

    static ModLootStorage preferredStorage(Hero hero) {
        ModLastStand stand = ModLastStand.find(hero);
        if (stand != null) return stand.storage();
        ModAnkh ankh = hero.belongings.getItem(ModAnkh.class);
        return ankh == null ? null : ankh.storage();
    }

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
        ModLootStorage storage = preferredStorage(hero);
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
