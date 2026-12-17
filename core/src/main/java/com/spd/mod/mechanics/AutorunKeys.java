package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.Dungeon;
import com.shatteredpixel.shatteredpixeldungeon.actors.hero.Hero;
import com.shatteredpixel.shatteredpixeldungeon.items.Heap;
import com.shatteredpixel.shatteredpixeldungeon.items.Item;
import com.shatteredpixel.shatteredpixeldungeon.items.keys.Key;
import com.shatteredpixel.shatteredpixeldungeon.levels.Level;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.EnumMap;

/** Only cache API lookups across turns. Key ownership can change after every action. */
final class AutorunKeys {
    enum State { HELD, ON_FLOOR, EMPTY, UNKNOWN }

    enum Kind {
        GOLD("GoldenKey"), CRYSTAL("CrystalKey"), IRON("IronKey");

        final Constructor<? extends Key> constructor;

        Kind(String name) {
            Constructor<? extends Key> found;
            try {
                String prefix = Key.class.getName();
                found = Class.forName(prefix.substring(0, prefix.lastIndexOf('.') + 1) + name,
                        false, Key.class.getClassLoader()).asSubclass(Key.class).getConstructor(int.class);
            } catch (ReflectiveOperationException | ClassCastException | SecurityException | LinkageError e) {
                found = null;
            }
            constructor = found;
        }
    }

    private static final Method COUNT = keyCount();
    private final EnumMap<Kind, State> states = new EnumMap<>(Kind.class);

    private static Method keyCount() {
        try {
            String root = Dungeon.class.getName();
            Class<?> notes = Class.forName(root.substring(0, root.lastIndexOf('.') + 1) + "journal.Notes",
                    false, Dungeon.class.getClassLoader());
            Method method = notes.getMethod("keyCount", Key.class);
            if (Modifier.isStatic(method.getModifiers()) && method.getReturnType() == int.class) return method;
        } catch (ReflectiveOperationException | SecurityException | LinkageError e) {
            // Unknown forks must still be able to use native lock actions.
        }
        return null;
    }

    void reset() { states.clear(); }

    State state(Hero hero, Level level, Kind kind) {
        if (kind == null) return State.UNKNOWN;
        State state = states.get(kind);
        if (state == null) {
            state = inspect(hero, level, kind);
            states.put(kind, state);
        }
        return state;
    }

    private State inspect(Hero hero, Level level, Kind kind) {
        if (Dungeon.branch != 0 || COUNT == null || kind.constructor == null) return State.UNKNOWN;
        try {
            Key key = kind.constructor.newInstance(Dungeon.depth);
            int count = (Integer) COUNT.invoke(null, key);
            if (count > 0) return State.HELD;
            if (count < 0) return State.UNKNOWN;
            Class<?> type = key.getClass();
            for (Item item : hero.belongings.backpack) {
                if (type.isInstance(item)) return State.UNKNOWN;
            }
            for (Heap heap : level.heaps.valueList()) {
                if (heap.type == Heap.Type.FOR_SALE) continue;
                for (Item item : heap.items) {
                    if (type.isInstance(item) && ((Key) item).depth == Dungeon.depth) return State.ON_FLOOR;
                }
            }
            return State.EMPTY;
        } catch (ReflectiveOperationException | LinkageError e) {
            return State.UNKNOWN;
        }
    }
}
