package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.actors.hero.Hero;
import com.shatteredpixel.shatteredpixeldungeon.items.Item;
import com.shatteredpixel.shatteredpixeldungeon.utils.GLog;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Conservative accessory policy: native empty slots, no artifact replacement. */
final class AutorunRing {
    private boolean disabled;

    static boolean ring(Item item) {
        return ModItemKind.is(item, "rings.Ring");
    }

    static boolean available(Item ring, Item misc, Item artifact) {
        // Mirrors the native KindofMisc no-prompt case; an artifact in
        // misc can move to its own empty slot without being removed.
        return ring == null || misc == null
                || (artifact == null && ModItemKind.is(misc, "artifacts.Artifact"));
    }

    static AutorunInventory.Entry best(Hero hero) {
        AutorunInventory.Entry best = null;
        for (AutorunInventory.Entry entry : AutorunInventory.items(hero)) {
            Item item = entry.item;
            if (!ring(item) || item.cursed || item.quantity() != 1
                    || item.isEquipped(hero) || item.trueLevel() < 0) continue;
            if (best == null || item.trueLevel() > best.item.trueLevel()) best = entry;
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
        if (disabled || hero.belongings.lostInventory()) return false;
        AutorunInventory.Entry entry;
        Item item;
        Method equip;
        try {
            if (!available(slot(hero, "ring"), slot(hero, "misc"), slot(hero, "artifact")))
                return false;
            entry = best(hero);
            if (entry == null) return false;
            item = entry.item;
            equip = item.getClass().getMethod("doEquip", Hero.class);
            if (equip.getReturnType() != boolean.class)
                throw new NoSuchMethodException("doEquip");
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            disabled = true;
            GLog.w("Autorun: native ring slots unavailable; ring equip disabled: " + e);
            return false;
        }
        if (entry.origin != null) {
            // Native equip removes the candidate from the backpack. A
            // temporary single-item transfer is safe even at full capacity.
            item = entry.take(1);
            hero.belongings.backpack.items.add(item);
        }
        try {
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
