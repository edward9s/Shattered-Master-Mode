package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.actors.hero.Hero;
import com.shatteredpixel.shatteredpixeldungeon.items.Item;
import com.shatteredpixel.shatteredpixeldungeon.items.potions.Potion;
import com.shatteredpixel.shatteredpixeldungeon.utils.GLog;

final class AutorunConsumables {
    private static final String STRENGTH = Potion.class.getName() + "OfStrength";
    private boolean strengthFailed;

    // Class identity through the native name avoids an extra injected ABI
    // dependency on a particular potion subtype.
    static boolean isStrength(Item item) {
        if (!(item instanceof Potion)) return false;
        for (Class<?> type = item.getClass(); type != null; type = type.getSuperclass()) {
            if (STRENGTH.equals(type.getName())) return true;
        }
        return false;
    }

    boolean drinkStrength(Hero hero) {
        if (strengthFailed || hero.belongings.lostInventory()) return false;
        for (AutorunInventory.Entry entry : AutorunInventory.items(hero)) {
            Item item = entry.item;
            if (!isStrength(item) || item.quantity() <= 0) continue;
            if (!item.actions(hero).contains(Potion.AC_DRINK)) {
                strengthFailed = true;
                GLog.w("Autorun: native strength potion drink action unavailable.");
                return false;
            }
            if (entry.origin != null) {
                // The native drink action requires a real backpack item. Lend just
                // one bottle, even if the backpack is full; no merge or reclaim cap.
                item = entry.take(1);
                hero.belongings.backpack.items.add(item);
            }
            int before = item.quantity();
            item.execute(hero, Potion.AC_DRINK);
            if (hero.belongings.backpack.contains(item) && item.quantity() >= before) {
                if (entry.origin != null) {
                    item.detachAll(hero.belongings.backpack);
                    entry.origin.storeExtracted(item);
                }
                strengthFailed = true;
                GLog.w("Autorun: strength potion was not consumed; automatic drinking disabled until Run resets.");
            }
            return true;
        }
        return false;
    }
}
