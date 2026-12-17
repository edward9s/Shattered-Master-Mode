package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.actors.hero.Hero;
import com.shatteredpixel.shatteredpixeldungeon.items.Item;
import com.shatteredpixel.shatteredpixeldungeon.items.potions.Potion;
import com.shatteredpixel.shatteredpixeldungeon.items.potions.PotionOfStrength;

final class AutorunConsumables {
    private AutorunConsumables() {}

    static boolean drinkStrength(Hero hero) {
        if (hero.belongings.lostInventory()) return false;
        for (Item item : hero.belongings) {
            if (item instanceof PotionOfStrength && item.quantity() > 0
                    && hero.belongings.backpack.contains(item)) {
                item.execute(hero, Potion.AC_DRINK);
                return true;
            }
        }
        return false;
    }
}
