package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.actors.hero.Hero;
import com.shatteredpixel.shatteredpixeldungeon.items.Item;
import com.shatteredpixel.shatteredpixeldungeon.utils.GLog;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Native ring slots, with Wealth as the only cross-type replacement priority. */
final class AutorunRing {
    private boolean disabled;

    static boolean ring(Item item) {
        return ModItemKind.is(item, "rings.Ring");
    }

    static boolean wealth(Item item) {
        return ModItemKind.is(item, "rings.RingOfWealth");
    }

    static boolean better(Item candidate, Item current) {
        if (wealth(candidate) != wealth(current)) return wealth(candidate);
        return AutorunEquipment.level(candidate) > AutorunEquipment.level(current);
    }

    // Reserve at least one useful Wealth ring. Once equipped, only a stronger
    // Wealth ring may displace an existing Wealth ring; keep the other ring.
    static Item replace(Item candidate, Item ring, Item misc) {
        if (!wealth(candidate)) return null;
        boolean hasWealth = (wealth(ring) && !ring.cursed && AutorunEquipment.level(ring) >= 0)
                || (wealth(misc) && !misc.cursed && AutorunEquipment.level(misc) >= 0);
        Item weakest = null;
        for (Item worn : new Item[]{ring, misc}) {
            if (!ring(worn) || worn.cursed) continue;
            if (hasWealth) {
                if (!wealth(worn) || AutorunEquipment.level(candidate) <= AutorunEquipment.level(worn)) continue;
            } else if (wealth(worn) && AutorunEquipment.level(candidate) <= AutorunEquipment.level(worn)) {
                continue;
            }
            if (weakest == null || AutorunEquipment.level(worn) < AutorunEquipment.level(weakest)) weakest = worn;
        }
        return weakest;
    }

    static boolean available(Item ring, Item misc, Item artifact) {
        // Mirrors the native KindofMisc no-prompt case; an artifact in
        // misc can move to its own empty slot without being removed.
        return ring == null || misc == null
                || (artifact == null && ModItemKind.is(misc, "artifacts.Artifact"));
    }

    static AutorunInventory.Entry best(Hero hero) {
        if (!AutorunEquipment.levelsAvailable()) return null;
        AutorunInventory.Entry best = null;
        for (AutorunInventory.Entry entry : AutorunInventory.items(hero)) {
            Item item = entry.item;
            if (!ring(item) || item.cursed || item.quantity() != 1
                    || item.isEquipped(hero) || AutorunEquipment.level(item) < 0) continue;
            if (best == null || better(item, best.item)) best = entry;
        }
        return best;
    }

    private static Item slot(Hero hero, String name) throws ReflectiveOperationException {
        Field field = hero.belongings.getClass().getField(name);
        if (!Item.class.isAssignableFrom(field.getType()))
            throw new NoSuchFieldException(name);
        return (Item) field.get(hero.belongings);
    }

    boolean manage(Hero hero) {
        if (disabled || !AutorunEquipment.levelsAvailable() || hero.belongings.lostInventory()) return false;
        AutorunInventory.Entry entry;
        Item item;
        Method equip, unequip = null;
        Item worn = null;
        try {
            Item ring = slot(hero, "ring"), misc = slot(hero, "misc"), artifact = slot(hero, "artifact");
            entry = best(hero);
            if (entry == null) return false;
            item = entry.item;
            if (!available(ring, misc, artifact)) {
                worn = replace(item, ring, misc);
                if (worn == null) return false;
                unequip = worn.getClass().getMethod("doUnequip", Hero.class, boolean.class, boolean.class);
                if (unequip.getReturnType() != boolean.class)
                    throw new NoSuchMethodException("doUnequip");
            }
            equip = item.getClass().getMethod("doEquip", Hero.class);
            if (equip.getReturnType() != boolean.class)
                throw new NoSuchMethodException("doEquip");
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            disabled = true;
            GLog.w("Autorun: native ring slots unavailable; ring equip disabled: " + e);
            return false;
        }
        try {
            if (worn != null) {
                // Native non-final unequip spends time but does not advance
                // actors; preserve the removed item before final equip.
                if (!(Boolean) unequip.invoke(worn, hero, false, false)) {
                    disabled = true;
                    GLog.w("Autorun: native ring unequip rejected.");
                    return true;
                }
                if (worn.isEquipped(hero)) throw new IllegalStateException("Ring still equipped");
                if (!worn.collect(hero.belongings.backpack)) {
                    ModLootStorage storage = entry.origin != null ? entry.origin
                            : AutorunInventory.preferredStorage(hero);
                    if (storage != null) storage.storeExtracted(worn);
                    else hero.belongings.backpack.items.add(worn);
                }
            }
            if (entry.origin != null) {
                // Native equip removes the candidate from the backpack. A
                // temporary single-item transfer is safe even at full capacity.
                item = entry.take(1);
                hero.belongings.backpack.items.add(item);
            }
            boolean equipped = (Boolean) equip.invoke(item, hero);
            if (equipped && item.isEquipped(hero)
                    && !hero.belongings.backpack.contains(item)) return true;
            if (!item.isEquipped(hero) && entry.origin != null
                    && hero.belongings.backpack.contains(item)) {
                item.detachAll(hero.belongings.backpack);
                entry.origin.storeExtracted(item);
            }
            disabled = true;
            GLog.w("Autorun: native ring equip rejected; disabled until Run resets.");
            return true;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            disabled = true;
            throw new IllegalStateException("Autorun native ring equip failed", e);
        }
    }
}
