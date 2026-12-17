package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.actors.hero.Hero;
import com.shatteredpixel.shatteredpixeldungeon.actors.mobs.Mob;
import com.shatteredpixel.shatteredpixeldungeon.items.Item;
import com.shatteredpixel.shatteredpixeldungeon.scenes.CellSelector;
import com.shatteredpixel.shatteredpixeldungeon.scenes.GameScene;
import com.shatteredpixel.shatteredpixeldungeon.utils.GLog;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Optional native ranged actions. Never synthesize damage, ammo or charge costs. */
final class AutorunRanged {
    private boolean disabled;
    private boolean dispatching;
    private static final String ITEMS = Item.class.getName().substring(0,
            Item.class.getName().lastIndexOf('.') + 1);

    // Exact, audited single-target types only. Unknown variants may have
    // splash damage, special aiming or non-combat effects.
    static boolean directWand(String name) {
        return name.equals(ITEMS + "wands.WandOfMagicMissile")
                || name.equals(ITEMS + "wands.WandOfFrost")
                || name.equals(ITEMS + "wands.WandOfPrismaticLight");
    }

    static boolean directMissile(String name) {
        String prefix = ITEMS + "weapon.missiles.";
        if (!name.startsWith(prefix)) return false;
        switch (name.substring(prefix.length())) {
            case "ThrowingStone": case "ThrowingKnife": case "Shuriken":
            case "ThrowingSpear": case "FishingSpear": case "ThrowingClub":
            case "ThrowingHammer": case "Tomahawk": case "Javelin":
            case "Trident": case "Kunai": case "Bolas": case "ThrowingSpike":
                return true;
            default: return false;
        }
    }

    boolean attack(Hero hero, Mob enemy) {
        if (disabled || hero.sprite == null || hero.belongings.lostInventory()
                || !hero.ready || GameScene.interfaceBlockingHero()
                || enemy.pos == hero.pos || !enemy.isAlive()) return false;
        try {
            if (!ModAutorun.MapInput.ready()) return false;
            // Resolve the native selector entry point before opening anything.
            Method select = CellSelector.class.getMethod("select", int.class, int.class);
            if (select.getReturnType() != void.class) throw new NoSuchMethodException("select");
            for (int pass = 0; pass < 2; pass++) {
                for (Item item : hero.belongings.backpack) {
                    if (item.quantity() <= 0 || item.cursed) continue;
                    String name = item.getClass().getName();
                    boolean wand = pass == 0;
                    if (wand ? !directWand(name) : !directMissile(name)) continue;
                    if (use(hero, enemy, item, wand, select)) return true;
                }
            }
            return false;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            disabled = true;
            if (dispatching) {
                // The native item action may already have consumed time or
                // started animation. Never submit a second action this turn.
                throw new IllegalStateException("Autorun native ranged dispatch failed", e);
            }
            GLog.w("Autorun: native ranged actions unavailable until Run resets: " + e);
            return false;
        }
    }

    private boolean use(Hero hero, Mob enemy, Item item, boolean wand, Method select)
            throws ReflectiveOperationException {
        int cell = enemy.pos;
        Class<?> type = item.getClass();
        String action = wand ? "ZAP" : "THROW";
        if (!item.actions(hero).contains(action)) return false;
        if (wand) {
            Field charges = type.getField("curCharges");
            if (charges.getType() != int.class || charges.getInt(item) <= 0) return false;
            Method ready = type.getMethod("tryToZap", Hero.class, int.class);
            if (ready.getReturnType() != boolean.class
                    || !(Boolean) ready.invoke(item, hero, cell)) return false;
        } else {
            Method strength = type.getMethod("STRReq");
            if (strength.getReturnType() != int.class
                    || (Integer) strength.invoke(item) > hero.STR()) return false;
        }
        Method aim = type.getMethod(wand ? "targetingPos" : "throwPos", Hero.class, int.class);
        if (aim.getReturnType() != int.class || (Integer) aim.invoke(item, hero, cell) != cell)
            return false;
        Class<?> owner = wand ? Class.forName(ITEMS + "wands.Wand", false, Item.class.getClassLoader())
                : Item.class;
        Field field = owner.getDeclaredField(wand ? "zapper" : "thrower");
        if (!Modifier.isStatic(field.getModifiers())) throw new NoSuchFieldException(field.getName());
        field.setAccessible(true);
        Object listener = field.get(null);
        if (!(listener instanceof CellSelector.Listener)) throw new IllegalStateException("Native selector missing");

        // Let execute establish the actual native item/user and selector.
        // The normal selector entry point owns aiming, animation, charge and time.
        dispatching = true;
        item.execute(hero, action);
        CellSelector map = ModAutorun.MapInput.map();
        if (map == null || map.listener != listener || !map.enabled || !hero.ready) {
            if (map != null && map.listener == listener) GameScene.cancelCellSelector();
            throw new IllegalStateException("Unexpected native ranged selector");
        }
        try {
            select.invoke(map, cell, 0);
        } catch (ReflectiveOperationException | RuntimeException e) {
            if (map.listener == listener) GameScene.cancelCellSelector();
            // Do not try another weapon after a possibly committed native cast.
            throw new IllegalStateException("Native ranged action failed", e);
        }
        if (hero.ready) {
            if (map.listener == listener) GameScene.cancelCellSelector();
            disabled = true;
            GLog.w("Autorun: ranged action did not start; disabled until Run resets.");
        }
        dispatching = false;
        return true;
    }
}
