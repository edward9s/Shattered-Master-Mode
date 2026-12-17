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

import java.util.ArrayList;
import java.util.Arrays;

/** One breadth-first scan shared by all goals. No changes to SPD's global PathFinder. */
final class AutorunPath {
    final Level level;
    final int[] cells;
    private final int[] parent;
    private final boolean[] edges;
    private final int[] doors, stands;
    private final ArrayList<int[]> hazards = new ArrayList<>();
    private final int[] terrainSnapshot;
    private final boolean[] visitedSnapshot, mappedSnapshot;
    private int remaining;
    int doorCount;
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
        parent = new int[n];
        edges = new boolean[n];
        doors = new int[n];
        stands = new int[n];
        terrainSnapshot = new int[n];
        visitedSnapshot = new boolean[n];
        mappedSnapshot = new boolean[n];
        surveyed = new boolean[n];
        blocked = new boolean[n];
        occupied = new boolean[n];
        offsets = new int[]{-w, 1, w, -1, -w-1, -w+1, w-1, w+1};
    }

    boolean known(int p) {
        return level.visited[p] || level.mapped[p] || level.heroFOV[p];
    }

    void prepare() {
        hazards.clear();
        for (Blob blob : level.blobs.values()) {
            if ((blob instanceof Fire || blob instanceof ToxicGas || blob instanceof CorrosiveGas
                    || blob instanceof ParalyticGas) && blob.cur != null) hazards.add(blob.cur);
        }
    }

    boolean safe(int p) {
        return known(p) && safeTerrain(p);
    }

    private boolean safeTerrain(int p) {
        if (!level.passable[p] || level.avoid[p] || level.pit[p]
                || level.plants.get(p, null) != null) return false;
        Trap trap = level.traps.get(p, null);
        if (trap != null && trap.active) return false;
        for (int i = 0; i < hazards.size(); i++) {
            if (hazards.get(i)[p] > 0) return false;
        }
        return true;
    }

    void scan(int start) {
        remaining = doorCount = 0;
        Arrays.fill(parent, -1);
        Arrays.fill(occupied, false);
        for (Mob mob : level.mobs) occupied[mob.pos] = true;
        parent[start] = start;
        cells[0] = start;
        size = 1;
        surveyed[start] = true;
        for (int i = 0; i < size; i++) {
            int p = cells[i];
            boolean edge = !level.visited[p] || level.map[p] == DOOR;
            for (int offset : offsets) {
                int q = p + offset;
                if (q < 0 || q >= parent.length || parent[q] >= 0 || level.distance(p, q) != 1) continue;
                if (!known(q)) {
                    edge = true;
                    continue;
                }
                if (parent[q] < -1) continue;
                // A rejected cell is checked only once per search. Keep the
                // nearest stand for each lock in the same order as the BFS.
                if (locked(q)) {
                    stands[doorCount] = p;
                    doors[doorCount++] = q;
                    parent[q] = -2;
                    continue;
                }
                if (blocked[q] || occupied[q] || !safeTerrain(q)) {
                    parent[q] = -2;
                    continue;
                }
                parent[q] = p;
                cells[size++] = q;
            }
            edges[p] = !surveyed[p] && edge;
        }
    }

    boolean reached(int p) { return parent[p] >= 0; }
    int door(int index) { return doors[index]; }
    int stand(int index) { return stands[index]; }

    // The BFS queue is no longer needed once a goal has been selected.
    int route(int start, int goal) {
        if (start == goal || !reached(goal)) throw new IllegalArgumentException("Invalid route");
        remaining = 0;
        for (int p = goal; p != start; p = parent[p]) cells[remaining++] = p;
        if (remaining > 1) {
            System.arraycopy(level.map, 0, terrainSnapshot, 0, parent.length);
            System.arraycopy(level.visited, 0, visitedSnapshot, 0, parent.length);
            System.arraycopy(level.mapped, 0, mappedSnapshot, 0, parent.length);
        }
        return cells[--remaining];
    }

    boolean hasRoute() { return remaining > 0; }

    int resume(int start) {
        int p = cells[remaining-1];
        if (level.distance(start, p) != 1 || !safe(p)
                || !Arrays.equals(terrainSnapshot, level.map)
                || !Arrays.equals(visitedSnapshot, level.visited)
                || !Arrays.equals(mappedSnapshot, level.mapped)) return -1;
        for (Mob mob : level.mobs) if (mob.pos == p) return -1;
        remaining--;
        return p;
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

    int unexplored() {
        for (int p = 0; p < parent.length; p++) {
            if (!level.visited[p] && !surveyed[p] && !occupied[p] && level.insideMap(p)
                    && safeTerrain(p)) return p;
        }
        return -1;
    }

    boolean grass(int p) {
        return !surveyed[p] && (level.map[p] == HIGH_GRASS || level.map[p] == FURROWED_GRASS);
    }

    boolean frontier(int p) {
        if (reached(p)) return edges[p];
        if (surveyed[p]) return false;
        if (!level.visited[p] || level.map[p] == DOOR) return true;
        for (int offset : offsets) {
            int q = p + offset;
            if (q >= 0 && q < parent.length && level.distance(p, q) == 1 && !known(q)) return true;
        }
        return false;
    }
}
