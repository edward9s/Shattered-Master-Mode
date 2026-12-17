package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.Dungeon;
import com.shatteredpixel.shatteredpixeldungeon.actors.hero.Hero;
import com.shatteredpixel.shatteredpixeldungeon.items.BrokenSeal;
import com.shatteredpixel.shatteredpixeldungeon.items.Item;
import com.shatteredpixel.shatteredpixeldungeon.items.KindOfWeapon;
import com.shatteredpixel.shatteredpixeldungeon.items.armor.Armor;
import com.shatteredpixel.shatteredpixeldungeon.items.armor.ClassArmor;
import com.shatteredpixel.shatteredpixeldungeon.items.rings.RingOfForce;
import com.shatteredpixel.shatteredpixeldungeon.items.weapon.enchantments.Projecting;
import com.shatteredpixel.shatteredpixeldungeon.items.weapon.melee.MagesStaff;
import com.shatteredpixel.shatteredpixeldungeon.items.weapon.melee.MeleeWeapon;
import com.shatteredpixel.shatteredpixeldungeon.utils.GLog;

import java.util.HashSet;

/** Idle equipment upgrades; use native equip actions and actual unmodified levels. */
final class AutorunEquipment {
    private final HashSet<Item> rejected = new HashSet<>();
    private final AutorunRing rings = new AutorunRing();

    boolean manage(Hero hero) {
        if (hero.belongings.lostInventory()) return false;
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
        KindOfWeapon current = hero.belongings.weapon();
        if (current != null && (!(current instanceof MeleeWeapon) || current.cursed
                || ((MeleeWeapon) current).hasCurseEnchant())) return null;
        // Force and champion equipment have additional combat/slot rules.
        for (Item item : hero.belongings) {
            if (item instanceof RingOfForce && item.isEquipped(hero)) return null;
        }
        String subclass = hero.subClass.name();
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
            if (weapon.hasCurseEnchant() || weapon.STRReq(weapon.trueLevel()) > strength) continue;
            double candidate = weaponScore(weapon, strength);
            if (candidate > score) {
                best = weapon;
                score = candidate;
            }
        }
        return best;
    }

    static double weaponScore(MeleeWeapon weapon, int strength) {
        int level = weapon.trueLevel();
        double damage = (weapon.augment.damageFactor(weapon.min(level))
                + weapon.augment.damageFactor(weapon.max(level))) / 2.0
                + Math.max(0, strength - weapon.STRReq(level)) * 0.5;
        double accuracy = weapon.ACC;
        double hit = accuracy <= 1 ? accuracy / 2 : 1 - 0.5 / accuracy;
        int reach = Math.max(1, weapon.RCH) + (weapon.enchantment instanceof Projecting ? 1 : 0);
        double turns = 0.5 * 3 + 0.3 * (2 + Math.min(reach, 2))
                + 0.2 * (5 + Math.min(reach, 3));
        double delay = weapon.augment.delayFactor(weapon.DLY);
        if (delay <= 0 || accuracy <= 0) return -1;
        return damage * hit * turns / delay;
    }

    Armor bestArmor(Hero hero) {
        Armor current = hero.belongings.armor();
        if (current != null && (current.cursed || current.hasCurseGlyph()
                || current instanceof ClassArmor)) return null;
        BrokenSeal seal = current == null ? null : current.checkSeal();
        int strength = hero.STR();
        int score = current == null ? -1 : armorScore(current, current.trueLevel());
        Armor best = null;
        for (Item item : hero.belongings) {
            if (!(item instanceof Armor) || item instanceof ClassArmor || item.isEquipped(hero)
                    || item.cursed || rejected.contains(item)) continue;
            Armor armor = (Armor) item;
            if (armor.hasCurseGlyph() || (seal != null && armor.checkSeal() != null)) continue;
            int level = armor.trueLevel() + (seal != null && seal.level() > 0 ? 1 : 0);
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
        if (item == null || item.unique || item.cursed || item.quantity() != 1
                || item.isEquipped(hero) || Dungeon.quickslot.contains(item)) return false;
        int strength = hero.STR();
        if (item instanceof MeleeWeapon) {
            if (item instanceof MagesStaff || "CHAMPION".equals(hero.subClass.name())) return false;
            for (Item held : hero.belongings)
                if (held instanceof RingOfForce && held.isEquipped(hero)) return false;
            KindOfWeapon current = hero.belongings.weapon();
            if (!(current instanceof MeleeWeapon) || current.cursed) return false;
            MeleeWeapon spare = (MeleeWeapon) item, worn = (MeleeWeapon) current;
            return spare.enchantment == null && !worn.hasCurseEnchant()
                    && spare.trueLevel() <= worn.trueLevel()
                    && spare.STRReq(spare.trueLevel()) <= strength
                    && worn.STRReq(worn.trueLevel()) <= strength
                    && weaponScore(spare, strength) >= 0
                    && weaponScore(spare, strength) < weaponScore(worn, strength);
        }
        if (item instanceof Armor && !(item instanceof ClassArmor)) {
            Armor spare = (Armor) item, worn = hero.belongings.armor();
            return worn != null && !worn.cursed && !worn.hasCurseGlyph()
                    && spare.glyph == null && spare.checkSeal() == null
                    && spare.trueLevel() <= worn.trueLevel()
                    && spare.STRReq(spare.trueLevel()) <= strength
                    && worn.STRReq(worn.trueLevel()) <= strength
                    && armorScore(spare, spare.trueLevel()) < armorScore(worn, worn.trueLevel());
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
        Armor.Glyph sealGlyph = seal.getGlyph();
        Armor.Glyph oldGlyph = current.glyph;
        Armor.Glyph nextGlyph = next.glyph;
        boolean conflict = oldGlyph != null && nextGlyph != null
                && oldGlyph.getClass() != nextGlyph.getClass();
        if (conflict) seal.setGlyph(null);
        if (current.detachSeal() != seal) throw new IllegalStateException("Unexpected seal");
        next.affixSeal(seal);
        if (conflict) {
            next.inscribe(nextGlyph);
            if (current.glyph != oldGlyph || next.glyph != nextGlyph) {
                throw new IllegalStateException("Conflicting armor glyph was overwritten");
            }
        }
        if (next.doEquip(hero)) return true;
        if (next.detachSeal() != seal) throw new IllegalStateException("Cannot restore seal");
        next.inscribe(nextGlyph);
        seal.setGlyph(sealGlyph);
        current.affixSeal(seal);
        current.inscribe(oldGlyph);
        return false;
    }
}
