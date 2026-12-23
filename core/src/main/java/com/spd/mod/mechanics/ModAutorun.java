package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.Dungeon;
import com.shatteredpixel.shatteredpixeldungeon.actors.Char;
import com.shatteredpixel.shatteredpixeldungeon.actors.buffs.Buff;
import com.shatteredpixel.shatteredpixeldungeon.actors.hero.Hero;
import com.shatteredpixel.shatteredpixeldungeon.actors.mobs.Mob;
import com.shatteredpixel.shatteredpixeldungeon.actors.mobs.npcs.NPC;
import com.shatteredpixel.shatteredpixeldungeon.levels.Level;
import com.shatteredpixel.shatteredpixeldungeon.scenes.CellSelector;
import com.shatteredpixel.shatteredpixeldungeon.scenes.GameScene;
import com.shatteredpixel.shatteredpixeldungeon.scenes.PixelScene;
import com.shatteredpixel.shatteredpixeldungeon.ui.Tag;
import com.shatteredpixel.shatteredpixeldungeon.ui.BuffIndicator;
import com.watabou.noosa.Image;
import com.shatteredpixel.shatteredpixeldungeon.utils.GLog;
import com.spd.mod.journal.ModRuntimeTagStack;
import com.spd.mod.journal.WndAutorunInfo;
import com.watabou.noosa.ColorBlock;
import com.watabou.noosa.Game;
import com.watabou.utils.Bundle;
import com.watabou.utils.Callback;

import java.lang.reflect.Field;
import java.lang.reflect.Constructor;

/** Only the user choices survive a reload. The scene owns the controller. */
public class ModAutorun extends Buff {
    private volatile boolean run;
    private Attack attack;
    private volatile boolean clear;
    private volatile boolean combo;
    private volatile RunTag tag;
    private volatile boolean pending;

    {
        type = buffType.POSITIVE;
        announced = true;
        revivePersists = true;
    }

    public static ModAutorun find(Char ch) {
        if (ch != null) {
            for (ModAutorun buff : ch.buffs(ModAutorun.class)) return buff;
        }
        return null;
    }

    static final class Attack {
        final Mob mob;
        final Level level;
        final int cell;
        Attack(Mob mob, Level level) {
            this.mob = mob;
            this.level = level;
            this.cell = mob.pos;
        }
    }

    /** Called only by native attack-resolution hooks, including misses. */
    public static void recordAttack(Char attacker, Char defender) {
        if (defender == null || defender != Dungeon.hero || !(attacker instanceof Mob)
                || attacker instanceof NPC || attacker.alignment != Char.Alignment.ENEMY) return;
        Level level = Dungeon.level;
        if (level == null || !attacker.isAlive() || attacker.pos < 0 || attacker.pos >= level.length()
                || level.heroFOV[attacker.pos] || level.distance(defender.pos, attacker.pos) <= 1) return;
        ModAutorun buff = find(defender);
        if (buff == null || !buff.run) return;
        synchronized (buff) {
            if (buff.run) buff.attack = new Attack((Mob) attacker, level);
        }
    }

    synchronized boolean hasAttack() { return attack != null; }

    synchronized Attack takeAttack() {
        Attack result = attack;
        attack = null;
        return result;
    }

    @Override public int icon() { return ModBuffIconCompat.get("HASTE"); }
    int color() { return clear ? 0xFF4444 : 0xFFD15C; }
    @Override public void tintIcon(Image icon) { icon.hardlight(color()); }
    public String name() { return "Autorun"; }
    @Override public String toString() { return name(); }
    @Override public String desc() {
        return "Hero only. Run fights, explores, tramples grass and uses keys first. "
                + "Chests can open for free once their keys run out. "
                + "Clear descends after exploration or ascends with the Amulet. "
                + "With Clear off, Run patrols the current floor after exploration. "
                + "Combo enables automatic Assassinate strikes. Enabled Assassinate can still flash to unreachable loot. "
                + "Overflow goes to Last Stand, then ModAnkh, "
                + "or to the next floor if neither is held. Use the side button to toggle Run.";
    }

    public boolean runEnabled() { return run; }
    public boolean clearEnabled() { return clear; }
    public boolean comboEnabled() { return combo; }
    public void toggleCombo() { combo = !combo; }

    public void toggleRun() {
        RunTag current = tag;
        if (current != null) {
            current.motionAllowed = false;
            current.controller = null;
        }
        run = !run;
        takeAttack();
        if (target != null) BuffIndicator.refreshHero();
    }

    public void toggleClear() {
        clear = !clear;
        if (target != null) BuffIndicator.refreshHero();
    }

    public void openInfo() {
        if (find(target) == this) {
            RunTag current = tag;
            if (current != null) current.motionAllowed = false;
            GameScene.show(new WndAutorunInfo(this));
        }
    }

    @Override public void storeInBundle(Bundle bundle) {
        super.storeInBundle(bundle);
        bundle.put("run", run);
        bundle.put("clear", clear);
        bundle.put("combo", combo);
    }

    @Override public void restoreFromBundle(Bundle bundle) {
        super.restoreFromBundle(bundle);
        run = bundle.getBoolean("run");
        clear = bundle.getBoolean("clear");
        combo = bundle.getBoolean("combo");
    }

    @Override public boolean attachTo(Char ch) {
        if (!(ch instanceof Hero) || !super.attachTo(ch)) return false;
        install();
        return true;
    }

    @Override public void fx(boolean on) {
        if (on) install();
    }

    @Override public void detach() {
        tag = null;
        super.detach();
    }

    @Override public boolean act() {
        install();
        spend(TICK);
        return true;
    }

    private void install() {
        RunTag current = tag;
        if (pending || !(Game.scene() instanceof GameScene) || target != Dungeon.hero
                || (current != null && current.parent == Game.scene() && current.exists)) return;
        pending = true;
        Game.runOnRenderThread(new Callback() {
            @Override public void call() {
                pending = false;
                if (!(Game.scene() instanceof GameScene) || find(Dungeon.hero) != ModAutorun.this
                        || (tag != null && tag.parent == Game.scene() && tag.exists)) return;
                tag = new RunTag();
                tag.camera = PixelScene.uiCamera;
                Game.scene().addToFront(tag);
                ModRuntimeTagStack.register(tag, 30);
            }
        });
    }

    // Load the optional subclass only on hosts that supply it. The normal
    // controller never links to TargetActTriggerBuff or AutorunMotion.
    private static final class Motion {
        static final Constructor<? extends Buff> constructor = resolve();
        private static Constructor<? extends Buff> resolve() {
            try {
                return Class.forName("com.spd.mod.mechanics.AutorunMotion")
                        .asSubclass(Buff.class).getConstructor();
            } catch (ReflectiveOperationException | LinkageError | SecurityException e) {
                return null;
            }
        }
    }

    void installMotion(Hero hero, AutorunController controller) {
        RunTag current = tag;
        if (!run || target != hero || current == null || current.controller != controller
                || Motion.constructor == null) return;
        Class<? extends Buff> type = Motion.constructor.getDeclaringClass();
        for (Buff buff : hero.buffs(Buff.class)) if (type.isInstance(buff)) return;
        try {
            Motion.constructor.newInstance().attachTo(hero);
        } catch (ReflectiveOperationException | LinkageError e) {
            GLog.w("Autorun: continuous motion hook unavailable: " + e);
        }
    }

    /** Shared entry for the native trigger and legacy binary Hero.act hook. */
    public static boolean onHeroAct(Hero hero) {
        ModAutorun owner = find(hero);
        return owner != null && owner.continueMotion(hero);
    }

    boolean continueMotion(Hero hero) {
        RunTag current = tag;
        if (!run || target != hero || hero != Dungeon.hero || current == null
                || current.scene != Game.scene() || !current.motionAllowed
                || hero.sprite == null || hero.sprite.isMoving
                || !hero.isAlive() || hasAttack()) return false;
        AutorunController controller = current.controller;
        return controller != null && controller.continueMotion(hero, Dungeon.level, clear);
    }

    // A targeting cursor also accepts map input. Never submit an action to it.
    static final class MapInput {
        static final Field selector = field("cellSelector");
        static final Field listener = field("defaultCellListener");

        private static Field field(String name) {
            try {
                Field f = GameScene.class.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (ReflectiveOperationException | SecurityException e) {
                return null;
            }
        }

        static CellSelector map() throws IllegalAccessException {
            if (selector == null || listener == null) throw new IllegalAccessException();
            return (CellSelector) selector.get(null);
        }

        static boolean normal() throws IllegalAccessException {
            CellSelector map = map();
            return map != null && map.listener != null && map.listener == listener.get(null);
        }

        static boolean ready() throws IllegalAccessException {
            CellSelector map = map();
            return map != null && map.enabled && map.listener != null
                    && map.listener == listener.get(null);
        }
    }

    private final class RunTag extends Tag {
        private final ColorBlock[] play = new ColorBlock[5];
        private final ColorBlock[] pause = new ColorBlock[2];
        private final Object scene = Game.scene();
        // Publish UI state from the render update; Hero.act must not inspect
        // the scene member list or CellSelector from the actor thread.
        private volatile boolean motionAllowed;
        private volatile AutorunController controller;
        private int shownColor = -1;

        RunTag() {
            super(ModAutorun.this.color());
            shownColor = color();
            setColor(shownColor);
            for (int i = 0; i < play.length; i++) add(play[i] = new ColorBlock(2, 11-2*i, 0xFFFFFFFF));
            for (int i = 0; i < pause.length; i++) add(pause[i] = new ColorBlock(3, 11, 0xFFFFFFFF));
            setSize(SIZE, SIZE);
        }

        @Override protected void layout() {
            super.layout();
            for (int i = 0; i < play.length; i++) {
                play[i].x = x + (width-10)/2 + 2*i;
                play[i].y = y + (height-play[i].height())/2;
                PixelScene.align(play[i]);
            }
            for (int i = 0; i < pause.length; i++) {
                pause[i].x = x + (width-9)/2 + 6*i;
                pause[i].y = y + (height-11)/2;
                PixelScene.align(pause[i]);
            }
        }

        @Override protected void onClick() {
            super.onClick();
            toggleRun();
        }

        @Override public void update() {
            Hero hero = Dungeon.hero;
            if (target != hero || hero == null || parent != Game.scene() || tag != this) {
                motionAllowed = false;
                ModRuntimeTagStack.unregister(this);
                killAndErase();
                return;
            }
            ModRuntimeTagStack.layout();
            int color = color();
            if (color != shownColor) {
                shownColor = color;
                setColor(color);
            }
            for (ColorBlock bar : play) bar.visible = !run;
            for (ColorBlock bar : pause) bar.visible = run;
            super.update();
            if (ModRuntimeTagStack.hasOpenWindow()) {
                motionAllowed = false;
                return;
            }
            ModRuntimeTagStack.givePointerPriority(this);
            if (!run || !hero.isAlive() || Dungeon.level == null
                    || GameScene.interfaceBlockingHero()) {
                motionAllowed = false;
                return;
            }
            try {
                // Also refresh while the hero is moving or not ready. Only
                // starting a new action needs the selector to be enabled.
                motionAllowed = MapInput.normal();
                if (!motionAllowed || !hero.ready || hero.curAction != null || !MapInput.ready()) return;
            } catch (IllegalAccessException e) {
                motionAllowed = false;
                toggleRun();
                GLog.w("Autorun stopped: cannot verify map input.");
                return;
            }
            if (controller == null) controller = new AutorunController();
            if (!controller.step(hero, Dungeon.level, clear, combo)) toggleRun();
        }

        @Override public void destroy() {
            motionAllowed = false;
            ModRuntimeTagStack.unregister(this);
            if (tag == this) tag = null;
            super.destroy();
        }
    }
}
