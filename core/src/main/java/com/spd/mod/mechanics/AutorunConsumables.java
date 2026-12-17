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
        for (Item item : hero.belongings) {
            if (!isStrength(item) || item.quantity() <= 0
                    || !hero.belongings.backpack.contains(item)) continue;
            if (!item.actions(hero).contains(Potion.AC_DRINK)) {
                strengthFailed = true;
                GLog.w("Autorun: native strength potion drink action unavailable.");
                return false;
            }
            int before = item.quantity();
            item.execute(hero, Potion.AC_DRINK);
            if (hero.belongings.backpack.contains(item) && item.quantity() >= before) {
                strengthFailed = true;
                GLog.w("Autorun: strength potion was not consumed; automatic drinking disabled until Run resets.");
            }
            return true;
        }
        return false;
    }
}
