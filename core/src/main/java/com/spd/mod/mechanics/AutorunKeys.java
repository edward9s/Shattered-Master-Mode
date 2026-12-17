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
import java.util.List;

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

    private List<Heap> heaps;
    private boolean indexed;
    private final EnumMap<Kind, State> locations = new EnumMap<>(Kind.class);

    void reset() {
        states.clear();
        heaps = null;
        locations.clear();
        indexed = false;
    }

    List<Heap> heaps(Level level) {
        if (heaps == null) heaps = level.heaps.valueList();
        return heaps;
    }

    private static final Kind[] KINDS = Kind.values();

    private void record(Item item, State state) {
        if (!(item instanceof Key)) return;
        for (Kind kind : KINDS) {
            if (kind.constructor != null && kind.constructor.getDeclaringClass().isInstance(item)
                    && !locations.containsKey(kind)) locations.put(kind, state);
        }
    }

    State state(Hero hero, Level level, Kind kind) {
        if (kind == null) return State.UNKNOWN;
        State result = states.get(kind);
        if (result != null) return result;
        result = held(kind);
        if (result == State.EMPTY) {
            if (!indexed) {
                indexed = true;
                for (Item item : hero.belongings.backpack) record(item, State.UNKNOWN);
                for (Heap heap : heaps(level)) {
                    if (heap.type == Heap.Type.FOR_SALE) continue;
                    for (Item item : heap.items) {
                        if (item instanceof Key && ((Key) item).depth == Dungeon.depth) {
                            record(item, State.ON_FLOOR);
                        }
                    }
                }
            }
            if (locations.containsKey(kind)) result = locations.get(kind);
        }
        states.put(kind, result);
        return result;
    }

    private State held(Kind kind) {
        if (Dungeon.branch != 0 || COUNT == null || kind.constructor == null) return State.UNKNOWN;
        try {
            int count = (Integer) COUNT.invoke(null, kind.constructor.newInstance(Dungeon.depth));
            return count > 0 ? State.HELD : count == 0 ? State.EMPTY : State.UNKNOWN;
        } catch (ReflectiveOperationException | LinkageError e) {
            return State.UNKNOWN;
        }
    }
}
