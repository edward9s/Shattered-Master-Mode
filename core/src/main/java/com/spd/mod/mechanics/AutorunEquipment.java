package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.Dungeon;
import com.shatteredpixel.shatteredpixeldungeon.actors.hero.Hero;
import com.shatteredpixel.shatteredpixeldungeon.items.BrokenSeal;
import com.shatteredpixel.shatteredpixeldungeon.items.Item;
import com.shatteredpixel.shatteredpixeldungeon.items.KindOfWeapon;
import com.shatteredpixel.shatteredpixeldungeon.items.armor.Armor;
import com.shatteredpixel.shatteredpixeldungeon.items.armor.ClassArmor;
import com.shatteredpixel.shatteredpixeldungeon.items.rings.RingOfForce;
import com.shatteredpixel.shatteredpixeldungeon.items.weapon.Weapon;
import com.shatteredpixel.shatteredpixeldungeon.items.weapon.enchantments.Projecting;
import com.shatteredpixel.shatteredpixeldungeon.items.weapon.melee.MagesStaff;
import com.shatteredpixel.shatteredpixeldungeon.items.weapon.melee.MeleeWeapon;
import com.shatteredpixel.shatteredpixeldungeon.utils.GLog;

import java.util.HashSet;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Idle equipment upgrades; use native equip actions and actual unmodified levels. */
final class AutorunEquipment {
    private static final Method TRUE_LEVEL = method(Item.class, "trueLevel", int.class);
    // Older SPD-family hosts expose only the actual stored upgrade field.
    // Item.level() is virtual and can include curse infusion or other bonuses.
    private static final Field RAW_LEVEL = TRUE_LEVEL == null ? rawLevelField() : null;
    private static final Method DETACH_SEAL = method(Armor.class, "detachSeal", BrokenSeal.class);

    // The same native fields may be public, protected or private in different
    // SPD hosts. Resolve their exact instance types once instead of emitting
    // direct member accesses which can fail after binary injection.
    private static final Field ACCURACY = field(MeleeWeapon.class, "ACC", float.class);
    private static final Field DELAY = field(MeleeWeapon.class, "DLY", float.class);
    private static final Field REACH = field(MeleeWeapon.class, "RCH", int.class);
    private static final Field AUGMENT = field(MeleeWeapon.class, "augment", Weapon.Augment.class);
    private static final Field ENCHANTMENT = field(MeleeWeapon.class, "enchantment", Weapon.Enchantment.class);
    private static final Field GLYPH = field(Armor.class, "glyph", Armor.Glyph.class);

    private static Field field(Class<?> owner, String name, Class<?> type) {
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            try {
                Field field = c.getDeclaredField(name);
                if (field.getType() != type || Modifier.isStatic(field.getModifiers())) return null;
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException e) {
                // The declaration may belong to a parent class.
            } catch (SecurityException e) {
                return null;
            }
        }
        return null;
    }

    private static Object read(Field field, Item item) {
        try {
            return field.get(item);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Cannot read native equipment field " + field.getName(), e);
        }
    }

    private static boolean weaponsAvailable() {
        return ACCURACY != null && DELAY != null && REACH != null
                && AUGMENT != null && ENCHANTMENT != null;
    }

    private static Armor.Glyph glyph(Armor armor) {
        return (Armor.Glyph) read(GLYPH, armor);
    }

    private static Method method(Class<?> owner, String name, Class<?> result) {
        try {
            Method method = owner.getMethod(name);
            return method.getReturnType() == result && !Modifier.isStatic(method.getModifiers()) ? method : null;
        } catch (NoSuchMethodException | SecurityException e) {
            return null;
        }
    }

    private static Field rawLevelField() {
        try {
            Field field = Item.class.getDeclaredField("level");
            if (field.getType() != int.class || Modifier.isStatic(field.getModifiers())) return null;
            field.setAccessible(true);
            return field;
        } catch (NoSuchFieldException | SecurityException e) {
            return null;
        }
    }

    static boolean levelsAvailable() {
        return TRUE_LEVEL != null || RAW_LEVEL != null;
    }

    static int level(Item item) {
        try {
            if (TRUE_LEVEL != null) return (Integer) TRUE_LEVEL.invoke(item);
            if (RAW_LEVEL != null) return RAW_LEVEL.getInt(item);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot read actual item level", e);
        }
        throw new IllegalStateException("Actual item level API unavailable");
    }

    private static BrokenSeal detach(Armor armor) {
        try {
            return (BrokenSeal) DETACH_SEAL.invoke(armor);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot detach armor seal", e);
        }
    }

    private final HashSet<Item> rejected = new HashSet<>();
    private final AutorunRing rings = new AutorunRing();
    private boolean warnedLevels, warnedWeapons, warnedGlyph;

    boolean manage(Hero hero) {
        if (hero.belongings.lostInventory()) return false;
        if (!levelsAvailable()) {
            if (!warnedLevels) {
                warnedLevels = true;
                GLog.w("Autorun: actual item level unavailable; automatic equipment disabled.");
            }
            return false;
        }
        if (!weaponsAvailable() && !warnedWeapons) {
            warnedWeapons = true;
            GLog.w("Autorun: native weapon stats unavailable; weapon comparison and sale disabled.");
        }
        if (GLYPH == null && !warnedGlyph) {
            warnedGlyph = true;
            GLog.w("Autorun: native armor glyph unavailable; seal transfer and armor sale disabled.");
        }
        if (rings.manage(hero)) return true;
        MeleeWeapon weapon = bestWeapon(hero);
        if (weapon != null) {
            if (weapon.doEquip(hero)) return true;
            reject(weapon);
        }
        Armor armor = bestArmor(hero);
        if (armor != null) {
            if (equipArmor(hero, hero.belongings.armor(), armor)) return true;
            reject(armor);
        }
        return false;
    }

    private void reject(Item item) {
        rejected.add(item);
        GLog.w("Autorun: equipment change rejected; skipping this item until Run is reset.");
    }

    MeleeWeapon bestWeapon(Hero hero) {
        if (!levelsAvailable() || !weaponsAvailable()) return null;
        KindOfWeapon current = hero.belongings.weapon();
        if (current != null && (!(current instanceof MeleeWeapon) || current.cursed
                || ((MeleeWeapon) current).hasCurseEnchant())) return null;
        // Force and champion equipment have additional combat/slot rules.
        for (Item item : hero.belongings) {
            if (item instanceof RingOfForce && item.isEquipped(hero)) return null;
        }
        String subclass = ((Enum<?>) hero.subClass).name();
        if ("CHAMPION".equals(subclass)) return null;
        boolean staffOnly = "BATTLEMAGE".equals(subclass);
        int strength = hero.STR();
        MeleeWeapon best = null;
        double score = current == null || (staffOnly && !(current instanceof MagesStaff))
                ? -1 : weaponScore((MeleeWeapon) current, strength);
        for (Item item : hero.belongings) {
            if (!(item instanceof MeleeWeapon) || item.isEquipped(hero) || item.cursed
                    || rejected.contains(item) || (staffOnly && !(item instanceof MagesStaff))) continue;
            MeleeWeapon weapon = (MeleeWeapon) item;
            if (weapon.hasCurseEnchant() || weapon.STRReq(level(weapon)) > strength) continue;
            double candidate = weaponScore(weapon, strength);
            if (candidate > score) {
                best = weapon;
                score = candidate;
            }
        }
        return best;
    }

    static double weaponScore(MeleeWeapon weapon, int strength) {
        if (!weaponsAvailable()) throw new IllegalStateException("Native weapon stats unavailable");
        int level = level(weapon);
        Weapon.Augment augment = (Weapon.Augment) read(AUGMENT, weapon);
        double damage = (augment.damageFactor(weapon.min(level))
                + augment.damageFactor(weapon.max(level))) / 2.0
                + Math.max(0, strength - weapon.STRReq(level)) * 0.5;
        double accuracy = (Float) read(ACCURACY, weapon);
        double hit = accuracy <= 1 ? accuracy / 2 : 1 - 0.5 / accuracy;
        int reach = Math.max(1, (Integer) read(REACH, weapon))
                + (read(ENCHANTMENT, weapon) instanceof Projecting ? 1 : 0);
        double turns = 0.5 * 3 + 0.3 * (2 + Math.min(reach, 2))
                + 0.2 * (5 + Math.min(reach, 3));
        double delay = augment.delayFactor((Float) read(DELAY, weapon));
        if (delay <= 0 || accuracy <= 0) return -1;
        return damage * hit * turns / delay;
    }

    Armor bestArmor(Hero hero) {
        if (!levelsAvailable()) return null;
        Armor current = hero.belongings.armor();
        if (current != null && (current.cursed || current.hasCurseGlyph()
                || current instanceof ClassArmor)) return null;
        BrokenSeal seal = current == null ? null : current.checkSeal();
        int strength = hero.STR();
        if (seal != null && (DETACH_SEAL == null || GLYPH == null)) return null;
        int score = current == null ? -1 : armorScore(current, level(current));
        Armor best = null;
        for (Item item : hero.belongings) {
            if (!(item instanceof Armor) || item instanceof ClassArmor || item.isEquipped(hero)
                    || item.cursed || rejected.contains(item)) continue;
            Armor armor = (Armor) item;
            if (armor.hasCurseGlyph() || (seal != null && armor.checkSeal() != null)) continue;
            int level = level(armor) + (seal != null && seal.level() > 0 ? 1 : 0);
            if (armor.STRReq(level) > strength) continue;
            int candidate = armorScore(armor, level);
            if (candidate > score) {
                score = candidate;
                best = armor;
            }
        }
        return best;
    }

    /** Sell only an unambiguously inferior spare, using the same scores as equip. */
    static boolean weaker(Hero hero, Item item) {
        if (!levelsAvailable()) return false;
        if (item == null || item.unique || item.cursed || item.quantity() != 1
                || item.isEquipped(hero) || Dungeon.quickslot.contains(item)) return false;
        int strength = hero.STR();
        if (item instanceof MeleeWeapon) {
            if (!weaponsAvailable()) return false;
            if (item instanceof MagesStaff || "CHAMPION".equals(((Enum<?>) hero.subClass).name())) return false;
            for (Item held : hero.belongings)
                if (held instanceof RingOfForce && held.isEquipped(hero)) return false;
            KindOfWeapon current = hero.belongings.weapon();
            if (!(current instanceof MeleeWeapon) || current.cursed) return false;
            MeleeWeapon spare = (MeleeWeapon) item, worn = (MeleeWeapon) current;
            return read(ENCHANTMENT, spare) == null && !worn.hasCurseEnchant()
                    && level(spare) <= level(worn)
                    && spare.STRReq(level(spare)) <= strength
                    && worn.STRReq(level(worn)) <= strength
                    && weaponScore(spare, strength) >= 0
                    && weaponScore(spare, strength) < weaponScore(worn, strength);
        }
        if (item instanceof Armor && !(item instanceof ClassArmor)) {
            if (GLYPH == null) return false;
            Armor spare = (Armor) item, worn = hero.belongings.armor();
            return worn != null && !worn.cursed && !worn.hasCurseGlyph()
                    && glyph(spare) == null && spare.checkSeal() == null
                    && level(spare) <= level(worn)
                    && spare.STRReq(level(spare)) <= strength
                    && worn.STRReq(level(worn)) <= strength
                    && armorScore(spare, level(spare)) < armorScore(worn, level(worn));
        }
        return false;
    }

    static int armorScore(Armor armor, int level) {
        return armor.DRMin(level) + armor.DRMax(level);
    }

    // Transfer the warrior seal without opening the native confirmation window.
    // Preserve conflicting glyphs and roll back if native equipping fails.
    private static boolean equipArmor(Hero hero, Armor current, Armor next) {
        BrokenSeal seal = current == null ? null : current.checkSeal();
        if (seal == null) return next.doEquip(hero);
        if (DETACH_SEAL == null || GLYPH == null) return false;
        Armor.Glyph sealGlyph = seal.getGlyph();
        Armor.Glyph oldGlyph = glyph(current);
        Armor.Glyph nextGlyph = glyph(next);
        boolean conflict = oldGlyph != null && nextGlyph != null
                && oldGlyph.getClass() != nextGlyph.getClass();
        if (conflict) seal.setGlyph(null);
        if (detach(current) != seal) throw new IllegalStateException("Unexpected seal");
        next.affixSeal(seal);
        if (conflict) {
            next.inscribe(nextGlyph);
            if (glyph(current) != oldGlyph || glyph(next) != nextGlyph) {
                throw new IllegalStateException("Conflicting armor glyph was overwritten");
            }
        }
        if (next.doEquip(hero)) return true;
        if (detach(next) != seal) throw new IllegalStateException("Cannot restore seal");
        next.inscribe(nextGlyph);
        seal.setGlyph(sealGlyph);
        current.affixSeal(seal);
        current.inscribe(oldGlyph);
        return false;
    }
}
