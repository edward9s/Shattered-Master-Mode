package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.Dungeon;
import com.shatteredpixel.shatteredpixeldungeon.actors.Char;
import com.shatteredpixel.shatteredpixeldungeon.actors.buffs.Buff;
import com.shatteredpixel.shatteredpixeldungeon.actors.hero.Hero;
import com.shatteredpixel.shatteredpixeldungeon.actors.mobs.Mob;
import com.shatteredpixel.shatteredpixeldungeon.scenes.CellSelector;
import com.shatteredpixel.shatteredpixeldungeon.scenes.GameScene;
import com.shatteredpixel.shatteredpixeldungeon.scenes.PixelScene;
import com.shatteredpixel.shatteredpixeldungeon.tiles.DungeonTilemap;
import com.shatteredpixel.shatteredpixeldungeon.ui.BuffIndicator;
import com.shatteredpixel.shatteredpixeldungeon.ui.Icons;
import com.shatteredpixel.shatteredpixeldungeon.ui.QuickSlotButton;
import com.shatteredpixel.shatteredpixeldungeon.ui.Tag;
import com.spd.mod.journal.ModRuntimeTagStack;
import com.spd.mod.journal.WndAssassinBuffInfo;
import com.watabou.input.PointerEvent;
import com.watabou.noosa.Camera;
import com.watabou.noosa.Game;
import com.watabou.noosa.Gizmo;
import com.watabou.noosa.Group;
import com.watabou.noosa.Image;
import com.watabou.noosa.PointerArea;
import com.watabou.utils.Bundle;
import com.watabou.utils.Callback;
import com.watabou.utils.PointF;
import com.watabou.utils.Signal;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * Permanent Char buff carrying Assassinate configuration.
 *
 * When attached to Dungeon.hero, it also exposes Assassinate through an edge
 * Tag and an optional map long-press gesture. Non-Hero bearers own only their
 * buff state and never install or remove the player's runtime UI.
 */
public class ModAssassinate extends Buff implements ModAutoAttack {

    private static final String ASSASSIN_ENABLED = "assassin_enabled";
    private static final String MAP_LONG_PRESS_ENABLED = "map_long_press_enabled";
    private static final int ASSASSIN_PURPLE = 0xB06CFF;

    private static LongPressLayer inputLayer;
    private static boolean installPending;

    private static Field cellSelectorField;
    private static Field defaultCellListenerField;
    private static Field selectorEventField;

    private boolean assassinEnabled = true;
    private boolean mapLongPressEnabled = true;

    {
        type = buffType.POSITIVE;
        announced = true;
        revivePersists = true;
    }

    /** Stable across supported SPD forks; avoids Char.buff(Class) ABI variance. */
    public static ModAssassinate find(Char ch) {
        if (ch == null) {
            return null;
        }
        for (ModAssassinate buff : ch.buffs(ModAssassinate.class)) {
            return buff;
        }
        return null;
    }

    @Override
    public boolean assassinEnabled() {
        return assassinEnabled;
    }

    @Override
    public boolean flash(int cell) {
        return assassinEnabled && ModFlash.perform(target, cell);
    }

    @Override
    public int landing(Char enemy) {
        return assassinEnabled ? ModAssassin.findBestPos(target, enemy) : -1;
    }

    @Override
    public void strike(Char enemy, int landing, Callback finished) {
        ModAssassin.performAt(target, enemy, landing, finished);
    }

    public boolean mapLongPressEnabled() {
        return mapLongPressEnabled;
    }

    public void toggleAssassin() {
        assassinEnabled = !assassinEnabled;
        if (ownsPlayerUi()) {
            if (assassinEnabled) {
                refreshRuntimeUi();
            } else {
                AssassinateTag.disable();
                removeInputLayer();
            }
        }
        BuffIndicator.refreshHero();
    }

    public void toggleMapLongPress() {
        mapLongPressEnabled = !mapLongPressEnabled;
        if (!ownsPlayerUi()) {
            return;
        }
        if (assassinEnabled && mapLongPressEnabled) {
            ensureInputLayer();
        } else {
            removeInputLayer();
        }
    }

    public void openInfo() {
        if (target != null && find(target) == this) {
            GameScene.show(new WndAssassinBuffInfo(this));
        }
    }

    private boolean ownsPlayerUi() {
        return target != null && target == Dungeon.hero;
    }

    private void refreshRuntimeUi() {
        if (!ownsPlayerUi() || !assassinEnabled) {
            return;
        }

        AssassinateTag.ensureInstalled();
        if (mapLongPressEnabled) {
            ensureInputLayer();
        }
    }

    @Override
    public boolean attachTo(Char target) {
        if (!super.attachTo(target)) {
            return false;
        }
        refreshRuntimeUi();
        return true;
    }

    @Override
    public void fx(boolean on) {
        if (on) {
            refreshRuntimeUi();
        }
    }

    @Override
    public boolean act() {
        refreshRuntimeUi();
        spend(TICK);
        return true;
    }

    @Override
    public void detach() {
        boolean ownedPlayerUi = ownsPlayerUi();
        super.detach();
        if (ownedPlayerUi) {
            AssassinateTag.disable();
            removeInputLayer();
        }
        BuffIndicator.refreshHero();
    }

    @Override
    public int icon() {
        return ModBuffIconCompat.get("PREPARATION");
    }

    @Override
    public void tintIcon(Image icon) {
        icon.hardlight(assassinEnabled ? ASSASSIN_PURPLE : 0xAAAAAA);
    }

    @Override
    public String iconTextDisplay() {
        return "A";
    }

    @Override
    public String name() {
        return "Assassinate";
    }

    @Override
    public String toString() {
        return name();
    }

    @Override
    public String desc() {
        return "Enables Assassinate for this character. When attached to the player Hero, "
                + "the edge target button enters Assassinate targeting; press it again to use the current "
                + "crosshair target, or cancel targeting if no target is selected. Map long-press is optional "
                + "and disabled by default. Attacks follow SPD's normal surprise-attack and weapon accuracy rules. "
                + "Tap to configure.";
    }

    private static boolean assassinEnabledForHero() {
        if (!(Game.scene() instanceof GameScene) || Dungeon.hero == null) {
            return false;
        }
        ModAssassinate buff = find(Dungeon.hero);
        return buff != null && buff.assassinEnabled;
    }

    private static boolean mapLongPressEnabledForHero() {
        if (!assassinEnabledForHero()) {
            return false;
        }
        ModAssassinate buff = find(Dungeon.hero);
        return buff != null && buff.mapLongPressEnabled;
    }

    private static void ensureInputLayer() {
        if (!mapLongPressEnabledForHero()) {
            return;
        }

        if (inputLayer != null
                && inputLayer.exists
                && inputLayer.parent == Game.scene()) {
            return;
        }

        if (installPending) {
            return;
        }
        installPending = true;

        Game.runOnRenderThread(new Callback() {
            @Override
            public void call() {
                installPending = false;
                if (!mapLongPressEnabledForHero()) {
                    return;
                }

                CellSelector selector = currentCellSelector();
                if (selector == null) {
                    return;
                }

                Group scene = (Group) Game.scene();
                if (inputLayer == null || !inputLayer.exists || inputLayer.parent != scene) {
                    inputLayer = new LongPressLayer(selector);
                    scene.addToFront(inputLayer);
                }
            }
        });
    }

    private static void removeInputLayer() {
        final LongPressLayer layer = inputLayer;
        if (layer == null) {
            return;
        }

        Game.runOnRenderThread(new Callback() {
            @Override
            public void call() {
                if (inputLayer == layer) {
                    inputLayer = null;
                }
                if (layer.exists) {
                    layer.killAndErase();
                }
            }
        });
    }

    private static CellSelector currentCellSelector() {
        try {
            if (cellSelectorField == null) {
                cellSelectorField = GameScene.class.getDeclaredField("cellSelector");
                cellSelectorField.setAccessible(true);
            }
            return (CellSelector) cellSelectorField.get(null);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static Object defaultCellListener() {
        try {
            if (defaultCellListenerField == null) {
                defaultCellListenerField = GameScene.class.getDeclaredField("defaultCellListener");
                defaultCellListenerField.setAccessible(true);
            }
            return defaultCellListenerField.get(null);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static PointerEvent selectorEvent(CellSelector selector) {
        try {
            if (selectorEventField == null) {
                selectorEventField = PointerArea.class.getDeclaredField("curEvent");
                selectorEventField.setAccessible(true);
            }
            return (PointerEvent) selectorEventField.get(selector);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean normalMapMode(CellSelector selector) {
        Object defaultListener = defaultCellListener();
        return selector != null
                && selector.enabled
                && defaultListener != null
                && selector.listener == defaultListener;
    }

    private static boolean isCancelEvent(PointerEvent event) {
        // CANCEL does not exist in some older SPD-family PointerEvent.Type enums.
        // Compare its runtime enum text instead of linking the payload against
        // PointerEvent.Type.CANCEL as a mandatory target field.
        return event != null && "CANCEL".equals(String.valueOf(event.type));
    }

    private static class LongPressLayer extends Gizmo implements Signal.Listener<PointerEvent> {

        private final CellSelector selector;
        private final float dragThreshold;

        private PointerEvent press;
        private float heldTime;
        private boolean cancelled;

        LongPressLayer(CellSelector selector) {
            this.selector = selector;
            dragThreshold = PixelScene.defaultZoom * DungeonTilemap.SIZE / 2f;
            PointerEvent.addPointerListener(this);
        }

        @Override
        public boolean onSignal(PointerEvent event) {
            if (!mapLongPressEnabledForHero()) {
                return false;
            }

            if (event == null) {
                if (press != null && movedTooFar()) {
                    cancelled = true;
                }
                return false;
            }

            if (event.type == PointerEvent.Type.DOWN) {
                if (press != null) {
                    // A second pointer means pinch/gesture input, never Assassinate.
                    cancelled = true;
                    return false;
                }

                if (event.button == PointerEvent.RIGHT
                        || event.button == PointerEvent.MIDDLE
                        || event.button == PointerEvent.BACK
                        || event.button == PointerEvent.FORWARD
                        || !normalMapMode(selector)
                        || selector.target == null
                        || !selector.target.overlapsScreenPoint(
                                (int) event.current.x, (int) event.current.y)) {
                    return false;
                }

                press = event;
                heldTime = 0f;
                cancelled = false;
                return false;
            }

            if (press != null && event == press
                    && (event.type == PointerEvent.Type.UP || isCancelEvent(event))) {
                clearPress();
            }

            return false;
        }

        @Override
        public void update() {
            super.update();

            if (!mapLongPressEnabledForHero()
                    || parent != Game.scene()
                    || currentCellSelector() != selector) {
                killAndErase();
                return;
            }

            if (press == null) {
                return;
            }

            if (cancelled || movedTooFar()) {
                clearPress();
                return;
            }

            heldTime += Game.elapsed;
            if (heldTime < ModLegacyCompat.longClickThreshold()) {
                return;
            }

            Hero hero = Dungeon.hero;
            if (!normalMapMode(selector)
                    || selectorEvent(selector) != press
                    || hero == null
                    || !hero.ready
                    || GameScene.interfaceBlockingHero()) {
                clearPress();
                return;
            }

            int cell = resolveCell(press.current);
            if (cell == -1) {
                clearPress();
                return;
            }

            // Cancel the ordinary CellSelector click before invoking Assassinate.
            selector.reset();
            clearPress();

            // Reuse the exact dispatcher already used by ModAssassin.cast().
            // All combat handling belongs to ModAssassin.perform(); this layer
            // is intentionally input-only so one long press can never hit twice.
            new ModAssassin.Selector(hero).onSelect(cell);
            GameScene.ready();
        }

        private boolean movedTooFar() {
            return press != null
                    && PointF.distance(press.current, press.start) > dragThreshold;
        }

        private int resolveCell(PointF screenPos) {
            if (screenPos == null || Dungeon.level == null || Dungeon.hero == null) {
                return -1;
            }

            PointF p = Camera.main.screenToCamera((int) screenPos.x, (int) screenPos.y);
            Hero hero = Dungeon.hero;

            if (hero.sprite != null && hero.sprite.overlapsPoint(p.x, p.y)) {
                PointF center = DungeonTilemap.tileCenterToWorld(hero.pos);
                if (Math.abs(p.x - center.x) <= 12 && Math.abs(p.y - center.y) <= 12) {
                    return hero.pos;
                }
            }

            for (Mob mob : Dungeon.level.mobs.toArray(new Mob[0])) {
                if (mob.sprite != null && mob.sprite.overlapsPoint(p.x, p.y)) {
                    PointF center = DungeonTilemap.tileCenterToWorld(mob.pos);
                    if (Math.abs(p.x - center.x) <= 12 && Math.abs(p.y - center.y) <= 12) {
                        return mob.pos;
                    }
                }
            }

            if (selector.target instanceof DungeonTilemap) {
                return ((DungeonTilemap) selector.target).screenToTile(
                        (int) screenPos.x, (int) screenPos.y, true);
            }

            return -1;
        }

        private void clearPress() {
            press = null;
            heldTime = 0f;
            cancelled = false;
        }

        @Override
        public void destroy() {
            PointerEvent.removePointerListener(this);
            clearPress();
            if (inputLayer == this) {
                inputLayer = null;
            }
            super.destroy();
        }
    }


    /**
     * Injection-safe edge Tag. It attaches itself to the active GameScene at
     * runtime instead of requiring a source or bytecode patch to GameScene.
     */
    private static class AssassinateTag extends Tag {

        private static final int COLOR = 0x444444;

        private static AssassinateTag instance;
        private static AssassinateSelector selector;
        private static Char aimedTarget;
        private static boolean installPending;

        private static Field quickSlotLastTargetField;

        private final Image icon;
        private final Image crosshair;

        AssassinateTag() {
            super(COLOR);

            // Match Preparation's action-indicator treatment: a neutral dark
            // background with the action color carried by the icon itself.
            // Component constructs Tag chrome before Tag(int) assigns RGB, so
            // re-apply the intended background color after super(...) returns.
            setColor(COLOR);

            icon = preparationActionIcon();
            add(icon);

            crosshair = Icons.TARGET.get();

            setSize(SIZE, SIZE);
        }

        private static Image preparationActionIcon() {
            // Official Preparation's action button uses HeroIcon.PREPARATION,
            // not BuffIndicator.PREPARATION. Resolve it reflectively so binary
            // injection can still fall back cleanly on older SPD-family forks.
            try {
                String uiPackage = Tag.class.getPackage().getName();
                Class<?> heroIconClass = Class.forName(uiPackage + ".HeroIcon");
                Field preparationField = heroIconClass.getField("PREPARATION");
                final int preparationIcon = preparationField.getInt(null);

                for (Constructor<?> constructor : heroIconClass.getConstructors()) {
                    Class<?>[] params = constructor.getParameterTypes();
                    if (params.length != 1
                            || !params[0].isInterface()
                            || !params[0].getName().endsWith("ActionIndicator$Action")) {
                        continue;
                    }

                    Object action = Proxy.newProxyInstance(
                            params[0].getClassLoader(),
                            new Class<?>[]{params[0]},
                            (proxy, method, args) -> {
                                if ("actionIcon".equals(method.getName())) {
                                    return preparationIcon;
                                }
                                Class<?> type = method.getReturnType();
                                if (type == boolean.class) return false;
                                if (type == byte.class) return (byte) 0;
                                if (type == short.class) return (short) 0;
                                if (type == int.class) return 0;
                                if (type == long.class) return 0L;
                                if (type == float.class) return 0f;
                                if (type == double.class) return 0d;
                                if (type == char.class) return (char) 0;
                                return null;
                            });

                    Object value = constructor.newInstance(action);
                    if (value instanceof Image) {
                        Image result = (Image) value;
                        result.hardlight(ASSASSIN_PURPLE);
                        return result;
                    }
                }
            } catch (Exception ignored) {
                // Old or heavily modified forks may lack the action-specific
                // HeroIcon frame. Fall back to the already-required target icon.
            }

            Image fallback = Icons.TARGET.get();
            fallback.hardlight(ASSASSIN_PURPLE);
            return fallback;
        }

        static void ensureInstalled() {
            if (!assassinEnabledForHero() || ModRuntimeTagStack.hasOpenWindow()) {
                return;
            }

            if (instance != null
                    && instance.exists
                    && instance.parent == Game.scene()) {
                return;
            }

            if (installPending) {
                return;
            }
            installPending = true;

            Game.runOnRenderThread(new Callback() {
                @Override
                public void call() {
                    installPending = false;
                    if (!assassinEnabledForHero() || ModRuntimeTagStack.hasOpenWindow()) {
                        return;
                    }

                    Group scene = (Group) Game.scene();
                    if (instance == null || !instance.exists || instance.parent != scene) {
                        instance = new AssassinateTag();
                        instance.camera = PixelScene.uiCamera;
                        scene.addToFront(instance);
                        ModRuntimeTagStack.register(instance, 20);
                    }
                }
            });
        }

        static void disable() {
            Game.runOnRenderThread(new Callback() {
                @Override
                public void call() {
                    AssassinateTag tag = instance;
                    if (tag == null) {
                        clearSelectionState(null);
                        return;
                    }

                    if (tag.parent == Game.scene()) {
                        cancelSelection();
                    } else {
                        clearSelectionState(null);
                    }

                    ModRuntimeTagStack.unregister(tag);
                    if (tag.exists) {
                        tag.killAndErase();
                    }
                    if (instance == tag) {
                        instance = null;
                    }
                }
            });
        }

        @Override
        public void update() {
            if (!assassinEnabledForHero()
                    || parent != Game.scene()
                    || PixelScene.uiCamera == null) {
                if (parent == Game.scene()) {
                    cancelSelection();
                } else {
                    clearSelectionState(null);
                }
                ModRuntimeTagStack.unregister(this);
                killAndErase();
                if (instance == this) {
                    instance = null;
                }
                return;
            }

            ModRuntimeTagStack.layout();
            refreshCrosshair();

            Hero hero = Dungeon.hero;
            boolean available = hero != null && hero.ready;
            icon.alpha(available ? 1f : 0.4f);

            super.update();
            if (!ModRuntimeTagStack.hasOpenWindow()) {
                ModRuntimeTagStack.givePointerPriority(this);
            }
        }

        @Override
        protected void onClick() {
            super.onClick();

            Hero hero = Dungeon.hero;
            if (!assassinEnabledForHero()
                    || hero == null
                    || !hero.ready
                    || GameScene.interfaceBlockingHero()) {
                return;
            }

            if (selector != null && !ownsCellSelector(selector)) {
                clearSelectionState(selector);
            }

            if (selector != null) {
                if (validAimTarget(aimedTarget)) {
                    GameScene.handleCell(aimedTarget.pos);
                } else {
                    cancelSelection();
                }
                return;
            }

            if (GameScene.cancel()) {
                return;
            }

            AssassinateSelector newSelector = new AssassinateSelector(hero);
            selector = newSelector;
            GameScene.selectCell(newSelector);
            setAimTarget(preferredTarget());
            flash();
        }

        @Override
        protected String hoverText() {
            return "Assassinate";
        }

        @Override
        protected void layout() {
            super.layout();

            if (!flipped) {
                icon.x = x + (SIZE - icon.width()) / 2f + 1f;
            } else {
                icon.x = x + width - (SIZE + icon.width()) / 2f - 1f;
            }
            icon.y = y + (height - icon.height()) / 2f;
            PixelScene.align(icon);

        }

        @Override
        public void destroy() {
            ModRuntimeTagStack.unregister(this);
            if (instance == this) {
                instance = null;
            }
            super.destroy();
        }

        private void refreshCrosshair() {
            if (selector == null) {
                removeCrosshair();
                return;
            }

            if (!ownsCellSelector(selector)) {
                clearSelectionState(selector);
                return;
            }

            if (!validAimTarget(aimedTarget)) {
                setAimTarget(preferredTarget());
            } else {
                positionCrosshair();
            }
        }

        private static boolean ownsCellSelector(AssassinateSelector expected) {
            CellSelector cellSelector = currentCellSelector();
            return cellSelector != null && cellSelector.listener == expected;
        }

        private static Char preferredTarget() {
            Char lastTarget = quickSlotLastTarget();
            if (validAimTarget(lastTarget)) {
                return lastTarget;
            }

            Hero hero = Dungeon.hero;
            if (hero != null) {
                int visibleEnemies = hero.visibleEnemies();
                for (int i = 0; i < visibleEnemies; i++) {
                    Char target = hero.visibleEnemy(i);
                    if (validAimTarget(target)) {
                        return target;
                    }
                }
            }
            return null;
        }

        private static Char quickSlotLastTarget() {
            try {
                if (quickSlotLastTargetField == null) {
                    quickSlotLastTargetField =
                            QuickSlotButton.class.getDeclaredField("lastTarget");
                    quickSlotLastTargetField.setAccessible(true);
                }
                Object target = quickSlotLastTargetField.get(null);
                return target instanceof Char ? (Char) target : null;
            } catch (Exception ignored) {
                return null;
            }
        }

        private static Char.Property objectProperty;
        private static boolean objectPropertyResolved;

        private static boolean hasObjectProperty(Char target) {
            if (!objectPropertyResolved) {
                objectPropertyResolved = true;
                try {
                    objectProperty = Enum.valueOf(Char.Property.class, "OBJECT");
                } catch (IllegalArgumentException ignored) {
                    // Older SPD-family forks do not define Property.OBJECT.
                    objectProperty = null;
                }
            }
            return objectProperty != null && Char.hasProp(target, objectProperty);
        }

        private static boolean validAimTarget(Char target) {
            if (target == null
                    || target == Dungeon.hero
                    || !target.isAlive()
                    || target.alignment == Char.Alignment.ALLY
                    || hasObjectProperty(target)
                    || Dungeon.level == null
                    || target.pos < 0
                    || target.pos >= Dungeon.level.heroFOV.length
                    || !Dungeon.level.heroFOV[target.pos]
                    || target.sprite == null
                    || target.sprite.parent == null) {
                return false;
            }
            return true;
        }

        private static void setAimTarget(Char target) {
            aimedTarget = target;
            if (instance == null) {
                return;
            }

            instance.removeCrosshair();
            if (validAimTarget(target)) {
                target.sprite.parent.addToFront(instance.crosshair);
                instance.positionCrosshair();
            }
        }

        private void positionCrosshair() {
            if (validAimTarget(aimedTarget)) {
                crosshair.point(aimedTarget.sprite.center(crosshair));
            }
        }

        private void removeCrosshair() {
            if (crosshair.parent != null) {
                crosshair.remove();
            }
        }

        private static void cancelSelection() {
            AssassinateSelector current = selector;
            if (current == null) {
                if (instance != null) {
                    instance.removeCrosshair();
                }
                aimedTarget = null;
                return;
            }

            CellSelector cellSelector = currentCellSelector();
            if (cellSelector != null && cellSelector.listener == current) {
                cellSelector.cancel();
            } else {
                clearSelectionState(current);
            }
        }

        private static void clearSelectionState(AssassinateSelector expected) {
            if (expected != null && selector != expected) {
                return;
            }
            selector = null;
            aimedTarget = null;
            if (instance != null) {
                instance.removeCrosshair();
            }
        }

        private static class AssassinateSelector extends ModAssassin.Selector {

            AssassinateSelector(Hero hero) {
                super(hero);
            }

            @Override
            public void onSelect(Integer pos) {
                try {
                    super.onSelect(pos);
                } finally {
                    clearSelectionState(this);
                }
            }
        }
    }

    @Override
    public void storeInBundle(Bundle bundle) {
        super.storeInBundle(bundle);
        bundle.put(ASSASSIN_ENABLED, assassinEnabled);
        bundle.put(MAP_LONG_PRESS_ENABLED, mapLongPressEnabled);
    }

    @Override
    public void restoreFromBundle(Bundle bundle) {
        super.restoreFromBundle(bundle);
        assassinEnabled = !bundle.contains(ASSASSIN_ENABLED)
                || bundle.getBoolean(ASSASSIN_ENABLED);
        mapLongPressEnabled = bundle.contains(MAP_LONG_PRESS_ENABLED)
                && bundle.getBoolean(MAP_LONG_PRESS_ENABLED);
    }
}
