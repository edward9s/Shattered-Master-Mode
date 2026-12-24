package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.Dungeon;
import com.shatteredpixel.shatteredpixeldungeon.actors.Char;
import com.shatteredpixel.shatteredpixeldungeon.utils.GLog;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Optional bridge from existing combat hooks. Neither combat feature links Autorun. */
final class ModAttackObserver {
    private static boolean resolved;
    private static Method record;

    private static synchronized Method resolve() {
        if (!resolved) {
            resolved = true;
            try {
                String name = ModAttackObserver.class.getName();
                Class<?> owner = Class.forName(name.substring(0, name.lastIndexOf('.') + 1)
                        + "ModAutorun", false, ModAttackObserver.class.getClassLoader());
                Method method = owner.getMethod("recordAttack", Char.class, Char.class);
                if (!Modifier.isStatic(method.getModifiers()) || method.getReturnType() != void.class)
                    throw new NoSuchMethodException("recordAttack");
                record = method;
            } catch (ClassNotFoundException absent) {
                // Autorun is independently optional in injected hosts.
            } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
                GLog.w("Autorun attack observation unavailable: " + e);
            }
        }
        return record;
    }

    static void observe(Char attacker, Char defender) {
        if (attacker == null || defender == null || defender != Dungeon.hero) return;
        Method method = resolve();
        if (method == null) return;
        try {
            method.invoke(null, attacker, defender);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            synchronized (ModAttackObserver.class) {
                record = null;
            }
            GLog.w("Autorun attack observation disabled: " + e);
        }
    }
}
