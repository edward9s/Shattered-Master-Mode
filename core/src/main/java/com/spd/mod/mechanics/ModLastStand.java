package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.Assets;
import com.shatteredpixel.shatteredpixeldungeon.Dungeon;
import com.shatteredpixel.shatteredpixeldungeon.actors.Char;
import com.shatteredpixel.shatteredpixeldungeon.actors.buffs.Buff;
import com.shatteredpixel.shatteredpixeldungeon.actors.buffs.Invulnerability;
import com.shatteredpixel.shatteredpixeldungeon.actors.buffs.ShieldBuff;
import com.shatteredpixel.shatteredpixeldungeon.actors.hero.Hero;
import com.shatteredpixel.shatteredpixeldungeon.effects.SpellSprite;
import com.shatteredpixel.shatteredpixeldungeon.items.potions.PotionOfHealing;
import com.shatteredpixel.shatteredpixeldungeon.scenes.GameScene;
import com.shatteredpixel.shatteredpixeldungeon.ui.BuffIndicator;
import com.shatteredpixel.shatteredpixeldungeon.windows.WndInfoBuff;
import com.spd.mod.ModVersion;
import com.spd.mod.items.WndModLoot;
import com.watabou.noosa.Image;
import com.watabou.noosa.audio.Sample;
import com.watabou.utils.Bundle;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Permanent Master Mode survival buff with built-in Loot storage and UI.
 *
 * The hero's injected die entry intercepts death before native cleanup and
 * recovers like a blessed Ankh: restore 25% HP, cure ailments, grant temporary
 * invulnerability, and play the blessed-Ankh recovery effects.
 *
 * A hidden ShieldBuff hook remains only for non-hero bearers. It limits lethal
 * shield-handled damage to 1 HP and schedules the same recovery. Any living
 * bearer reaching exactly 1 HP also recovers.
 *
 * When attached to the Hero, the same buff also owns shared Loot storage.
 * Binary injectors patch the target BuffIndicator so tapping this buff opens the
 * Loot / Put / Take / Console panel. Full SMM may also expose an optional edge Tag.
 *
 * The hero death guard works even for damage which bypasses shields.
 */
public class ModLastStand extends Buff {

    private static final String STORAGE = "storage";

    private ModLootStorage storage = new ModLootStorage();

    {
        type = buffType.POSITIVE;
        // These metadata fields do not exist in some older SPD-family Buff APIs.
        // Disable announcement text so legacy targets do not try to resolve an
        // injected message key and show "no text found" above the Hero.
        setOptionalBooleanField("announced", false);
        setOptionalBooleanField("revivePersists", true);
        actPriority = VFX_PRIO;
    }

    private void setOptionalBooleanField(String name, boolean value) {
        for (Class<?> cls = getClass(); cls != null; cls = cls.getSuperclass()) {
            try {
                Field field = cls.getDeclaredField(name);
                if (field.getType() != Boolean.TYPE) {
                    return;
                }
                field.setAccessible(true);
                field.setBoolean(this, value);
                return;
            } catch (NoSuchFieldException ignored) {
                // Keep walking the inherited target hierarchy.
            } catch (ReflectiveOperationException | SecurityException ignored) {
                return;
            }
        }
    }

    /**
     * Uses Char.buffs(Class), whose erased return type is stable across the
     * supported SPD forks. Injectable code must not rely on Char.buff(Class),
     * whose compiled return descriptor differs in older forks.
     */
    public static ModLastStand find(Char ch) {
        if (ch == null) {
            return null;
        }
        for (ModLastStand lastStand : ch.buffs(ModLastStand.class)) {
            return lastStand;
        }
        return null;
    }

    private static LethalShieldHook findHook(Char ch) {
        if (ch == null) {
            return null;
        }
        for (LethalShieldHook hook : ch.buffs(LethalShieldHook.class)) {
            return hook;
        }
        return null;
    }

    @Override
    public boolean attachTo(Char target) {
        try {
            return super.attachTo(target);
        } catch (RuntimeException | Error failure) {
            // Older Buff.attachTo implementations add the buff before calling
            // fx(true). If an injected compatibility call fails from fx(), the
            // half-attached buff would otherwise be serialized into the save.
            try {
                super.detach();
            } catch (Throwable ignored) {
                // Preserve the original failure; detach is only rollback.
            }
            throw failure;
        }
    }

    public boolean isAttached() {
        return target != null && find(target) == this;
    }

    public ModLootStorage storage() {
        return storage;
    }

    public void open() {
        if (target instanceof Hero && target == Dungeon.hero) {
            Hero hero = (Hero) target;
            storage.reclaimPending(hero);
            ModLegacyCompat.centerNextWindowOnInventoryPane();
            GameScene.show(new WndModLoot(storage, name(), WndModLoot.Mode.USE));
        } else if (isAttached()) {
            GameScene.show(new WndInfoBuff(this));
        }
    }

    /**
     * The edge Tag is presentation-only and loaded reflectively so gameplay does
     * not hard-link its UI. Binary --ankh-only injectors include the Tag and its
     * runtime layout helper in the guaranteed Last Stand core.
     */
    private static void ensureOptionalTag() {
        try {
            String className = ModLastStand.class.getName().replace(
                    ".mechanics.ModLastStand", ".journal.ModLastStandTag");
            Class<?> tag = Class.forName(
                    className, false, ModLastStand.class.getClassLoader());
            Method method = tag.getDeclaredMethod("ensureInstalled");
            method.setAccessible(true);
            method.invoke(null);
        } catch (ReflectiveOperationException | LinkageError ignored) {
            // Source/fork builds may intentionally omit this presentation layer.
        }
    }

    /**
     * Equivalent to newer Actor.timeToNow(), but uses spend()/cooldown(), which
     * already existed in the original Pixel Dungeon Actor API.
     */
    private void scheduleNow() {
        spend(-cooldown());
    }

    @Override
    public void fx(boolean on) {
        if (on) {
            ensureOptionalTag();

            // Char.updateSpriteState() iterates the buff set while calling fx().
            // Do not attach another buff here; just schedule Last Stand to run
            // immediately once actor processing resumes.
            scheduleNow();
        }
    }

    private void ensureLethalHook() {
        if (target != null && findHook(target) == null) {
            LethalShieldHook.attachRuntime(target);
        }
    }

    private void armRecovery() {
        if (target == null || !target.isAlive()) {
            return;
        }

        // Schedule recovery to happen as soon as actors can run again, after
        // the lethal hit has been limited to leave the target at 1 HP.
        scheduleNow();
    }

    /** Called before native Hero.die() performs any death or inventory cleanup. */
    public static boolean preventDeath(Hero hero) {
        ModLastStand stand = find(hero);
        if (stand == null) return false;
        stand.recover();
        return true;
    }

    private void recover() {
        // Match blessed-Ankh resurrection semantics: recover to 25% max HP,
        // cure ailments, then grant the same temporary invulnerability.
        target.HP = Math.max(1, target.HT / 4);
        PotionOfHealing.cure(target);
        Buff.prolong(target, Invulnerability.class, Invulnerability.DURATION);

        // Reuse the blessed-Ankh visual/audio feedback. Do not increment Ankh
        // usage statistics or catalog counters because no Ankh is consumed here.
        SpellSprite.show(target, SpellSprite.ANKH);
        GameScene.flash(0x80FFFF40);
        Sample.INSTANCE.play(Assets.Sounds.TELEPORT);
    }

    @Override
    public boolean act() {
        // Heroes use the injected death entry, without a synthetic shield.
        // Other bearers retain their original shield-based protection.
        if (!(target instanceof Hero)) ensureLethalHook();
        ensureOptionalTag();

        if (target != null && target.isAlive() && target.HP == 1) {
            recover();
        }

        spend(TICK);
        return true;
    }

    @Override
    public void detach() {
        if (target instanceof Hero && target.HP > 0 && isAttached()) {
            // A live detach is unusual outside an explicit user removal.
            // Log the caller before touching the stored loot or shield hook.
            new Throwable("SMM Last Stand detached while alive (HP="
                    + target.HP + "/" + target.HT + ")").printStackTrace();
        }
        if (target instanceof Hero && Dungeon.level != null) {
            Hero hero = (Hero) target;
            storage.reclaimPending(hero);
            storage.dump(hero);
        }
        if (target != null) {
            Buff.detach(target, LethalShieldHook.class);
        }
        super.detach();
        BuffIndicator.refreshHero();
    }

    @Override
    public int icon() {
        return ModBuffIconCompat.get("HEART");
    }

    @Override
    public void tintIcon(Image icon) {
        // The float overload permits channels above 1.0, so this genuinely
        // brightens the older, relatively dim HEART sprite instead of merely
        // multiplying it by an in-range RGB tint.
        icon.hardlight(2f, 1.55f, 0.15f);
    }

    @Override
    public String iconTextDisplay() {
        return "L";
    }

    @Override
    public String name() {
        return "Last Stand";
    }

    @Override
    public String toString() {
        return name();
    }

    @Override
    public String desc() {
        return "Intercepts hero death before native cleanup. For other bearers, prevents lethal damage "
                + "handled by normal shielding. Restores 25% HP, cures ailments, and grants blessed-Ankh invulnerability. "
                + "Tap to open Loot storage."
                + "\n\nSMM v" + ModVersion.VERSION;
    }

    @Override
    public void storeInBundle(Bundle bundle) {
        super.storeInBundle(bundle);
        bundle.put(STORAGE, storage);
    }

    @Override
    public void restoreFromBundle(Bundle bundle) {
        super.restoreFromBundle(bundle);
        Object restored = bundle.get(STORAGE);
        if (restored instanceof ModLootStorage) {
            storage = (ModLootStorage) restored;
        } else {
            // Old Last Stand saves predate Loot storage; treat a missing payload as empty storage.
            storage = new ModLootStorage();
        }
    }

    /** Hidden ShieldBuff bridge; restored copies refuse to attach. */
    public static class LethalShieldHook extends ShieldBuff {

        private boolean restoredFromBundle;

        {
            try {
                Field field = ShieldBuff.class.getDeclaredField("shieldUsePriority");
                field.setAccessible(true);
                field.setInt(this, -1000);
            } catch (ReflectiveOperationException | SecurityException ignored) {
                // Older forks such as RKA do not expose shield-use priority.
            }
        }

        static void attachRuntime(Char target) {
            new LethalShieldHook().attachTo(target);
        }

        @Override
        public boolean attachTo(Char target) {
            if (restoredFromBundle) {
                restoredFromBundle = false;
                return false;
            }
            return super.attachTo(target);
        }

        @Override
        public void restoreFromBundle(Bundle bundle) {
            super.restoreFromBundle(bundle);
            restoredFromBundle = true;
        }

        @Override
        public int shielding() {
            return target != null
                    && target.isAlive()
                    && ModLastStand.find(target) != null
                    ? 1
                    : 0;
        }

        @Override
        public int absorbDamage(int dmg) {
            ModLastStand lastStand = ModLastStand.find(target);

            if (lastStand == null
                    || !target.isAlive()
                    || target.HP <= 0
                    || dmg < target.HP) {
                return dmg;
            }

            lastStand.armRecovery();
            return Math.max(0, target.HP - 1);
        }

        @Override
        public int icon() {
            return ModBuffIconCompat.get("NONE");
        }
    }
}
