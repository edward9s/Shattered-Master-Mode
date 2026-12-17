package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.Dungeon;
import com.shatteredpixel.shatteredpixeldungeon.actors.hero.Hero;
import com.shatteredpixel.shatteredpixeldungeon.actors.mobs.Mob;
import com.shatteredpixel.shatteredpixeldungeon.levels.Level;
import com.shatteredpixel.shatteredpixeldungeon.items.Heap;
import com.shatteredpixel.shatteredpixeldungeon.items.Item;
import com.shatteredpixel.shatteredpixeldungeon.items.Gold;
import com.shatteredpixel.shatteredpixeldungeon.items.bags.Bag;
import com.shatteredpixel.shatteredpixeldungeon.utils.GLog;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashSet;

/** Native shop transactions; no dependency on a particular shop room. */
final class AutorunShop {
    private boolean disabled;
    private Method price, countUses;
    private Method canSell, sell;
    private Class<?> merchantType;
    private boolean sellingDisabled;
    private final HashSet<Item> rejected = new HashSet<>();

    static boolean consumable(Item item) {
        if (item == null || item.unique) return false;
        for (String type : new String[]{"potions.Potion", "scrolls.Scroll", "food.Food",
                "stones.Runestone", "bombs.Bomb", "spells.Spell", "Torch", ModItemKind.MISSILE_WEAPON}) {
            if (ModItemKind.is(item, type)) return true;
        }
        return false;
    }

    static boolean canHold(Bag bag, Item item) {
        for (Item child : bag.items)
            if (child instanceof Bag && canHold((Bag) child, item)) return true;
        return bag.canHold(item);
    }

    static boolean missingBag(Hero hero, Item item) {
        if (!(item instanceof Bag)) return false;
        for (Item held : hero.belongings.backpack)
            if (held instanceof Bag && held.getClass() == item.getClass()) return false;
        return true;
    }

    private boolean init() {
        if (disabled) return false;
        if (price != null) return true;
        try {
            String name = Dungeon.class.getName();
            String root = name.substring(0, name.lastIndexOf('.') + 1);
            Method method = Class.forName(root + "actors.mobs.npcs.Shopkeeper")
                    .getMethod("sellPrice", Item.class);
            if (!Modifier.isStatic(method.getModifiers()) || method.getReturnType() != int.class)
                throw new NoSuchMethodException("sellPrice");
            try {
                countUses = Class.forName(root + "journal.Catalog")
                        .getMethod("countUses", Class.class, int.class);
                if (!Modifier.isStatic(countUses.getModifiers()) || countUses.getReturnType() != void.class)
                    throw new NoSuchMethodException("countUses");
            } catch (ClassNotFoundException | NoSuchMethodException absent) {
                // Older hosts do not have this journal statistic.
                countUses = null;
            }
            price = method;
            return true;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            disabled = true;
            GLog.w("Autorun: native shop pricing unavailable: " + e);
            return false;
        }
    }

    private int cost(Item item) throws ReflectiveOperationException {
        return (Integer) price.invoke(null, item);
    }

    static boolean affordable(int cost, int gold, long reserve) {
        return cost > 0 && (long) gold - cost >= reserve;
    }

    Heap target(Hero hero, AutorunPath path) {
        if (disabled || hero.belongings.lostInventory() || path.level.locked) return null;
        // Do not resolve optional shop APIs on floors without relevant stock.
        boolean stock = false;
        for (Heap heap : path.level.heaps.valueList()) {
            if (heap.type == Heap.Type.FOR_SALE && heap.size() == 1
                    && (heap.seen || path.level.heroFOV[heap.pos])) { stock = true; break; }
        }
        if (!stock || !init()) return null;
        try {
            long reserve = 0;
            Heap bag = null;
            int nearest = Integer.MAX_VALUE;
            for (Heap heap : path.level.heaps.valueList()) {
                if (heap.type != Heap.Type.FOR_SALE || heap.size() != 1
                        || !(heap.seen || path.level.heroFOV[heap.pos])) continue;
                Item item = heap.peek();
                if (!missingBag(hero, item)) continue;
                int cost = cost(item);
                if (cost <= 0) continue;
                reserve += cost;
                if (rejected.contains(item) || !path.reached(heap.pos) || path.hazard(heap.pos)
                        || !affordable(cost, Dungeon.gold, 0)
                        || !canHold(hero.belongings.backpack, item)) continue;
                int distance = path.level.distance(hero.pos, heap.pos);
                if (distance < nearest) { bag = heap; nearest = distance; }
            }
            if (bag != null) return bag;
            // BFS order gives the nearest reachable consumable. Reserve
            // every visible missing bag before spending on optional stock.
            for (int i = 0; i < path.size; i++) {
                int cell = path.cells[i];
                Heap heap = path.level.heaps.get(cell, null);
                if (heap == null || heap.type != Heap.Type.FOR_SALE || heap.size() != 1
                        || !(heap.seen || path.level.heroFOV[cell]) || path.hazard(cell)) continue;
                Item item = heap.peek();
                if (!rejected.contains(item) && consumable(item)
                        && affordable(cost(item), Dungeon.gold, reserve)
                        && canHold(hero.belongings.backpack, item)) return heap;
            }
            return null;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            disabled = true;
            GLog.w("Autorun: shop planning disabled: " + e);
            return null;
        }
    }

    // A known missing bag is a required floor objective, even if its heap
    // is mixed, unreachable, unaffordable or the native shop API is absent.
    boolean pendingBag(Hero hero, Level level) {
        for (Heap heap : level.heaps.valueList()) {
            if (heap.type != Heap.Type.FOR_SALE
                    || !(heap.seen || level.heroFOV[heap.pos])) continue;
            for (Item item : heap.items)
                if (missingBag(hero, item)) return true;
        }
        return false;
    }

    private boolean initSelling() {
        if (sellingDisabled || !init()) return false;
        if (sell != null) return true;
        try {
            String name = Dungeon.class.getName();
            String root = name.substring(0, name.lastIndexOf('.') + 1);
            Class<?> type = Class.forName(root + "actors.mobs.npcs.Shopkeeper");
            Method check = type.getMethod("canSell", Item.class);
            Method method = Class.forName(root + "windows.WndTradeItem")
                    .getMethod("sell", Item.class, type);
            if (!Modifier.isStatic(check.getModifiers()) || check.getReturnType() != boolean.class
                    || !Modifier.isStatic(method.getModifiers()) || method.getReturnType() != void.class)
                throw new NoSuchMethodException("native shop sell");
            merchantType = type;
            canSell = check;
            sell = method;
            return true;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            sellingDisabled = true;
            GLog.w("Autorun: native shop selling unavailable: " + e);
            return false;
        }
    }

    static final class Sale {
        final AutorunInventory.Entry entry;
        final Mob merchant;
        final int stand;
        Sale(AutorunInventory.Entry entry, Mob merchant, int stand) {
            this.entry = entry;
            this.merchant = merchant;
            this.stand = stand;
        }
    }

    Sale funding(Hero hero, AutorunPath path) {
        if (hero.belongings.lostInventory() || path.level.locked
                || !pendingBag(hero, path.level) || !initSelling()) return null;
        try {
            Heap bag = null;
            for (Heap heap : path.level.heaps.valueList()) {
                if (heap.type != Heap.Type.FOR_SALE || heap.size() != 1
                        || !(heap.seen || path.level.heroFOV[heap.pos])
                        || !path.reached(heap.pos) || path.hazard(heap.pos)
                        || !missingBag(hero, heap.peek())) continue;
                int cost = cost(heap.peek());
                if (cost > Dungeon.gold && !rejected.contains(heap.peek())
                        && canHold(hero.belongings.backpack, heap.peek())) {
                    bag = heap;
                    break;
                }
            }
            if (bag == null) return null;

            // Require an actual live shopkeeper, and approach a safe adjacent
            // tile through the same path scan before using the native sale.
            Mob merchant = null;
            int distance = Integer.MAX_VALUE;
            for (Mob mob : path.level.mobs) {
                if (!merchantType.isInstance(mob) || !mob.isAlive() || !path.known(mob.pos)) continue;
                int d = path.level.distance(bag.pos, mob.pos);
                if (d < distance) { merchant = mob; distance = d; }
            }
            if (merchant == null) return null;
            int stand = -1;
            for (int i = 0; i < path.size; i++) {
                int cell = path.cells[i];
                if (!path.hazard(cell) && !path.dangerous(cell)
                        && path.level.distance(cell, merchant.pos) == 1) {
                    stand = cell;
                    break;
                }
            }
            if (stand < 0) return null;

            AutorunInventory.Entry best = null;
            int value = Integer.MAX_VALUE;
            for (AutorunInventory.Entry entry : AutorunInventory.items(hero)) {
                Item item = entry.item;
                if (!AutorunEquipment.weaker(hero, item)
                        || !(Boolean) canSell.invoke(null, item)) continue;
                int amount = item.value();
                if (amount > 0 && amount < value) { best = entry; value = amount; }
            }
            return best == null ? null : new Sale(best, merchant, stand);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            sellingDisabled = true;
            GLog.w("Autorun: shop funding unavailable: " + e);
            return null;
        }
    }

    boolean sell(Hero hero, Sale sale) {
        if (sellingDisabled || hero.pos != sale.stand || !sale.merchant.isAlive()
                || !Dungeon.level.mobs.contains(sale.merchant)
                || Dungeon.level.distance(hero.pos, sale.merchant.pos) != 1
                || !sale.entry.present() || !AutorunEquipment.weaker(hero, sale.entry.item)) return false;
        Item item = sale.entry.item;
        try {
            if (!(Boolean) canSell.invoke(null, item)) return false;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            sellingDisabled = true;
            GLog.w("Autorun: native sale validation failed: " + e);
            return false;
        }
        if (sale.entry.origin != null) {
            item = sale.entry.take(1);
            hero.belongings.backpack.items.add(item);
        }
        int gold = Dungeon.gold;
        int value = item.value();
        try {
            sell.invoke(null, item, sale.merchant);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            throw new IllegalStateException("Autorun native sale failed", e);
        }
        if (hero.belongings.backpack.contains(item) || (long) Dungeon.gold != (long) gold + value)
            throw new IllegalStateException("Unexpected native sale result");
        return true;
    }

    boolean buy(Hero hero, Heap heap) {
        if (!init() || heap.type != Heap.Type.FOR_SALE || heap.size() != 1
                || hero.pos != heap.pos || Dungeon.level.heaps.get(heap.pos, null) != heap)
            return false;
        Item item = heap.peek();
        if (item == null || rejected.contains(item) || !canHold(hero.belongings.backpack, item))
            return false;
        int cost;
        try {
            cost = cost(item);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            disabled = true;
            GLog.w("Autorun: shop price unavailable: " + e);
            return false;
        }
        if (!affordable(cost, Dungeon.gold, 0)) return false;

        // Same transaction as native WndTradeItem.buy: remove stock, debit
        // native price, record spend, native pickup (or paid ground drop).
        // Its method is private in upstream SPD; no window or patch needed.
        if (heap.pickUp() != item) throw new IllegalStateException("Shop stock changed");
        Dungeon.gold -= cost;
        try {
            if (countUses != null) countUses.invoke(null, Gold.class, cost);
        } catch (ReflectiveOperationException | LinkageError e) {
            throw new IllegalStateException("Shop spend recording failed", e);
        }
        if (!item.doPickUp(hero)) {
            rejected.add(item);
            Dungeon.level.drop(item, heap.pos).sprite.drop();
            hero.spendAndNext(1f);
        }
        return true;
    }
}
