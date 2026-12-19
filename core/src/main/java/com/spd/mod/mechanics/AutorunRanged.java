package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.Dungeon;
import com.shatteredpixel.shatteredpixeldungeon.actors.Char;
import com.shatteredpixel.shatteredpixeldungeon.actors.hero.Hero;
import com.shatteredpixel.shatteredpixeldungeon.actors.mobs.Mob;
import com.shatteredpixel.shatteredpixeldungeon.items.Item;
import com.shatteredpixel.shatteredpixeldungeon.scenes.CellSelector;
import com.shatteredpixel.shatteredpixeldungeon.scenes.GameScene;
import com.shatteredpixel.shatteredpixeldungeon.utils.GLog;
import com.shatteredpixel.shatteredpixeldungeon.ui.QuickSlotButton;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Optional native ranged actions. Never synthesize damage, ammo or charge costs. */
final class AutorunRanged {
    private boolean disabled;
    private boolean dispatching;
    private static final String ITEMS = Item.class.getName().substring(0,
            Item.class.getName().lastIndexOf('.') + 1);

    // Native category + action, not an enumeration of attack weapons.
    // The two known utility-only wands create terrain or summons rather
    // than attack the selected enemy.
    static boolean wand(Item item) {
        if (!ModItemKind.is(item, ModItemKind.WAND) || item.cursed) return false;
        String name = item.getClass().getName();
        return !name.equals(ITEMS + "wands.WandOfRegrowth")
                && !name.equals(ITEMS + "wands.WandOfWarding");
    }

    static boolean missile(Item item) {
        return ModItemKind.is(item, ModItemKind.MISSILE_WEAPON);
    }

    // A correct collision cell does not guarantee harmless splash effects.
    // Apply a generic local precaution without guessing fork-specific AOE.
    private static boolean clearImpact(Hero hero, Mob enemy) {
        com.shatteredpixel.shatteredpixeldungeon.levels.Level level =
                com.shatteredpixel.shatteredpixeldungeon.Dungeon.level;
        if (level.distance(hero.pos, enemy.pos) <= 2) return false;
        for (Mob mob : level.mobs) {
            if (mob != enemy && mob.isAlive()
                    && (mob.alignment != com.shatteredpixel.shatteredpixeldungeon.actors.Char.Alignment.ENEMY
                        || mob instanceof com.shatteredpixel.shatteredpixeldungeon.actors.mobs.npcs.NPC)
                    && level.distance(mob.pos, enemy.pos) <= 2) return false;
        }
        return true;
    }

    boolean attack(Hero hero, Mob enemy) {
        if (disabled || hero.sprite == null || hero.belongings.lostInventory()
                || !hero.ready || GameScene.interfaceBlockingHero()
                || enemy.pos == hero.pos || !enemy.isAlive() || !clearImpact(hero, enemy)) return false;
        try {
            if (!ModAutorun.MapInput.ready()) return false;
            // QuickSlot uses the same native dispatcher on old and new hosts.
            // Resolve it before opening the selector; it owns the select ABI.
            Method handleCell = GameScene.class.getMethod("handleCell", int.class);
            if (!Modifier.isStatic(handleCell.getModifiers()) || handleCell.getReturnType() != void.class)
                throw new NoSuchMethodException("GameScene.handleCell(int)");
            Method autoAim = QuickSlotButton.class.getMethod("autoAim", Char.class, Item.class);
            if (!Modifier.isStatic(autoAim.getModifiers()) || autoAim.getReturnType() != int.class)
                throw new NoSuchMethodException("autoAim");
            for (int pass = 0; pass < 2; pass++) {
                for (Item item : hero.belongings.backpack) {
                    if (item.quantity() <= 0) continue;
                    boolean wand = pass == 0;
                    if (wand ? !wand(item) : !missile(item)) continue;
                    if (use(hero, enemy, item, wand, handleCell, autoAim)) return true;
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

    // Match QuickSlot: an unsuccessful native auto-aim still permits
    // directly aiming at the target (e.g. cone and piercing wands).
    static int aimCell(int aimed, int target) {
        return aimed == -1 ? target : aimed;
    }

    private boolean use(Hero hero, Mob enemy, Item item, boolean wand, Method handleCell, Method autoAim)
            throws ReflectiveOperationException {
        Class<?> type = item.getClass();
        String action = wand ? "ZAP" : "THROW";
        if (!item.actions(hero).contains(action)) return false;
        if (wand) {
            Field charges = type.getField("curCharges");
            if (charges.getType() != int.class || charges.getInt(item) <= 0) return false;
        } else {
            Method strength = type.getMethod("STRReq");
            if (strength.getReturnType() != int.class
                    || (Integer) strength.invoke(item) > hero.STR()) return false;
        }
        int cell = aimCell((Integer) autoAim.invoke(null, enemy, item), enemy.pos);
        if (cell < 0 || cell >= Dungeon.level.length() || cell == hero.pos)
            return false;
        if (wand) {
            Method ready = type.getMethod("tryToZap", Hero.class, int.class);
            if (ready.getReturnType() != boolean.class)
                throw new NoSuchMethodException("tryToZap");
            if (!(Boolean) ready.invoke(item, hero, cell)) return false;
        }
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
            handleCell.invoke(null, cell);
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
