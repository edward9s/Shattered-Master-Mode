package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.Dungeon;
import com.shatteredpixel.shatteredpixeldungeon.actors.Actor;
import com.shatteredpixel.shatteredpixeldungeon.utils.GLog;
import com.watabou.utils.SparseArray;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;

/** Optional native telegraph registry; no dependency on specific enemies or UI groups. */
final class AutorunWarnings {
    private static final Access ACCESS = resolve();
    private static volatile boolean failed;

    private static final class Access {
        final Field cells, position, time;
        final Method now;

        Access(Field cells, Field position, Field time, Method now) {
            this.cells = cells;
            this.position = position;
            this.time = time;
            this.now = now;
        }
    }

    private static Access resolve() {
        try {
            String name = Dungeon.class.getName();
            String base = name.substring(0, name.lastIndexOf('.') + 1);
            Class<?> type = Class.forName(base + "effects.TargetedCell", false, Dungeon.class.getClassLoader());
            Field cells = type.getDeclaredField("cells");
            Field position = type.getDeclaredField("pos");
            Field time = type.getDeclaredField("time");
            Method now = Actor.class.getMethod("now");
            if (!Modifier.isStatic(cells.getModifiers()) || !SparseArray.class.isAssignableFrom(cells.getType())
                    || Modifier.isStatic(position.getModifiers()) || position.getType() != int.class
                    || Modifier.isStatic(time.getModifiers()) || time.getType() != float.class
                    || !Modifier.isStatic(now.getModifiers()) || now.getReturnType() != float.class) return null;
            cells.setAccessible(true);
            position.setAccessible(true);
            time.setAccessible(true);
            return new Access(cells, position, time, now);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            // Older hosts have only visual markers, or no registry at all.
            return null;
        }
    }

    static boolean available() {
        return ACCESS != null && !failed;
    }

    static void read(boolean[] marked) {
        Arrays.fill(marked, false);
        if (!available()) return;
        try {
            // The native registry is replaced or cleared on floor changes.
            // Read the current reference rather than retain a scene's data.
            SparseArray<?> cells = (SparseArray<?>) ACCESS.cells.get(null);
            if (cells == null) return;
            // Read Actor.now before locking the registry: native fixTime can
            // take the actor lock before the same registry lock.
            float now = (Float) ACCESS.now.invoke(null);
            if (Float.isNaN(now) || Float.isInfinite(now)) throw new IllegalStateException("Invalid actor time");
            synchronized (cells) {
                // Same lock as native targetedCell/reset/fixTime. Copy only
                // positions and actor deadlines; never inspect UI members.
                for (Object cell : cells.valueList()) {
                    int pos = ACCESS.position.getInt(cell);
                    float time = ACCESS.time.getFloat(cell);
                    // At the deadline the attack may still resolve after the
                    // hero. Ignore markers which only persist for an animation.
                    if (pos >= 0 && pos < marked.length && time >= now && !Float.isInfinite(time)) {
                        marked[pos] = true;
                    }
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Arrays.fill(marked, false);
            failed = true;
            GLog.w("Autorun: native attack warnings unavailable; warning avoidance disabled: " + e);
        }
    }

    private AutorunWarnings() {}
}
