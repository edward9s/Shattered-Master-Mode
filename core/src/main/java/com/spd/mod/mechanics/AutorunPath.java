package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.actors.blobs.Blob;
import com.shatteredpixel.shatteredpixeldungeon.actors.blobs.CorrosiveGas;
import com.shatteredpixel.shatteredpixeldungeon.actors.blobs.Fire;
import com.shatteredpixel.shatteredpixeldungeon.actors.blobs.ParalyticGas;
import com.shatteredpixel.shatteredpixeldungeon.actors.blobs.ToxicGas;
import com.shatteredpixel.shatteredpixeldungeon.actors.mobs.Mob;
import com.shatteredpixel.shatteredpixeldungeon.levels.Level;
import com.shatteredpixel.shatteredpixeldungeon.levels.Terrain;
import com.shatteredpixel.shatteredpixeldungeon.levels.traps.Trap;

import java.util.Arrays;

/** One breadth-first scan shared by all goals. No changes to SPD's global PathFinder. */
final class AutorunPath {
    final Level level;
    final int[] cells;
    final int[] first;
    final boolean[] surveyed;
    final boolean[] blocked;
    private final boolean[] occupied;
    private final int[] offsets;
    int size;

    // Terrain constants would otherwise be inlined from the donor APK.
    private static final int HIGH_GRASS = terrain("HIGH_GRASS");
    private static final int FURROWED_GRASS = terrain("FURROWED_GRASS");
    private static final int LOCKED_EXIT = terrain("LOCKED_EXIT");
    private static final int LOCKED_DOOR = terrain("LOCKED_DOOR");
    private static final int HERO_LOCK = terrain("HERO_LKD_DR");
    private static final int CRYSTAL_DOOR = terrain("CRYSTAL_DOOR");
    static final int DOOR = terrain("DOOR");

    private static int terrain(String name) {
        try {
            return Terrain.class.getField(name).getInt(null);
        } catch (ReflectiveOperationException | SecurityException e) {
            return -1;
        }
    }

    AutorunPath(Level level) {
        this.level = level;
        int n = level.length(), w = level.width();
        cells = new int[n];
        first = new int[n];
        surveyed = new boolean[n];
        blocked = new boolean[n];
        occupied = new boolean[n];
        offsets = new int[]{-w, 1, w, -1, -w-1, -w+1, w-1, w+1};
    }

    boolean known(int p) {
        return level.visited[p] || level.mapped[p] || level.heroFOV[p];
    }

    boolean safe(int p) {
        return known(p) && safeTerrain(p);
    }

    private boolean safeTerrain(int p) {
        if (!level.passable[p] || level.avoid[p] || level.pit[p]
                || level.plants.get(p, null) != null) return false;
        Trap trap = level.traps.get(p, null);
        if (trap != null && trap.active) return false;
        for (Blob blob : level.blobs.values()) {
            if ((blob instanceof Fire || blob instanceof ToxicGas || blob instanceof CorrosiveGas
                    || blob instanceof ParalyticGas) && blob.cur != null && blob.cur[p] > 0) return false;
        }
        return true;
    }

    void scan(int start) {
        Arrays.fill(first, -1);
        Arrays.fill(occupied, false);
        for (Mob mob : level.mobs) occupied[mob.pos] = true;
        first[start] = start;
        cells[0] = start;
        size = 1;
        surveyed[start] = true;
        for (int i = 0; i < size; i++) {
            int p = cells[i];
            for (int offset : offsets) {
                int q = p + offset;
                if (q < 0 || q >= first.length || first[q] != -1 || blocked[q] || occupied[q]
                        || level.distance(p, q) != 1 || !safe(q)) continue;
                first[q] = p == start ? q : first[p];
                cells[size++] = q;
            }
        }
    }

    AutorunKeys.Kind key(int p) {
        if (level.map[p] == CRYSTAL_DOOR) return AutorunKeys.Kind.CRYSTAL;
        if (level.map[p] == LOCKED_DOOR) return AutorunKeys.Kind.IRON;
        return null;
    }

    boolean locked(int p) {
        return key(p) != null || level.map[p] == HERO_LOCK
                || (!level.locked && level.map[p] == LOCKED_EXIT);
    }

    boolean canFlash(int p) {
        return !occupied[p] && level.insideMap(p) && safe(p);
    }

    int adjacentDoor(int p, boolean[] deferred) {
        for (int offset : offsets) {
            int q = p + offset;
            if (q >= 0 && q < first.length && !deferred[q] && known(q)
                    && level.distance(p, q) == 1 && locked(q)) return q;
        }
        return -1;
    }

    int unexplored() {
        for (int p = 0; p < first.length; p++) {
            if (!level.visited[p] && !surveyed[p] && !occupied[p] && level.insideMap(p)
                    && safeTerrain(p)) return p;
        }
        return -1;
    }

    boolean grass(int p) {
        return !surveyed[p] && (level.map[p] == HIGH_GRASS || level.map[p] == FURROWED_GRASS);
    }

    boolean frontier(int p) {
        if (surveyed[p]) return false;
        if (!level.visited[p] || level.map[p] == DOOR) return true;
        for (int offset : offsets) {
            int q = p + offset;
            if (q >= 0 && q < first.length && level.distance(p, q) == 1 && !known(q)) return true;
        }
        return false;
    }
}
