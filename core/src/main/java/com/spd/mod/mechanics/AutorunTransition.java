package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.Dungeon;
import com.shatteredpixel.shatteredpixeldungeon.scenes.InterlevelScene;
import com.shatteredpixel.shatteredpixeldungeon.utils.GLog;
import com.watabou.noosa.Game;
import com.watabou.noosa.ui.Component;
import com.watabou.utils.Callback;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Follow only an autorun-requested descent, invoking the native story Continue
 * action when loading has enabled it. Never dismiss arbitrary windows or errors. */
final class AutorunTransition implements Callback {
    private final Object origin = Game.scene();
    private final long started = System.nanoTime();
    private Object transition;
    private Field button;

    static void watch() {
        if (Game.scene() != null) Game.runOnRenderThread(new AutorunTransition());
    }

    @Override public void call() {
        if (System.nanoTime() - started > 60_000_000_000L) return;
        Object scene = Game.scene();
        if (scene instanceof InterlevelScene) {
            if (transition != null && transition != scene) return;
            transition = scene;
            try {
                if (button == null) {
                    button = InterlevelScene.class.getDeclaredField("btnContinue");
                    button.setAccessible(true);
                }
                Object control = button.get(scene);
                if (control instanceof Component && ((Component) control).visible
                        && ((Component) control).isActive()) {
                    ModAutorun buff = ModAutorun.find(Dungeon.hero);
                    if (buff == null || !buff.runEnabled()) return;
                    Method click = control.getClass().getDeclaredMethod("onClick");
                    click.setAccessible(true);
                    click.invoke(control);
                    return;
                }
            } catch (ReflectiveOperationException | SecurityException e) {
                GLog.w("Autorun: region Continue action unavailable; close it manually.");
                return;
            }
        } else if (scene != origin || transition != null) {
            return;
        }
        Game.runOnRenderThread(this);
    }
}
