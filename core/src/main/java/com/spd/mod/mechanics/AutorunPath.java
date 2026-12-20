package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.actors.Char;
import com.shatteredpixel.shatteredpixeldungeon.actors.buffs.BlobImmunity;
import com.shatteredpixel.shatteredpixeldungeon.actors.buffs.Buff;
import com.shatteredpixel.shatteredpixeldungeon.actors.buffs.Levitation;
import com.shatteredpixel.shatteredpixeldungeon.actors.hero.Hero;
import com.shatteredpixel.shatteredpixeldungeon.actors.mobs.npcs.NPC;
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
import com.watabou.utils.Random;

/** One breadth-first scan shared by all goals. No changes to SPD's global PathFinder. */
final class AutorunPath {
    final Level level;
    final int[] cells;
    private final int[] parent, distance;
    private final boolean[] edges;
    private final int[] doors, stands;
    private final ArrayList<Blob> hazards = new ArrayList<>();
    private boolean allowBlobs;
    private boolean hasBlobs;
    private boolean allowTraps;
    private boolean hasTraps;
    private int remaining;
    int doorCount;
    final boolean[] surveyed;
    private final boolean[] blocked;
    private final int[] blockedTerrain, blockedAt, blockedFlags;
    private final boolean[] blockedOccupied;
    private boolean wasRooted;
    private int progress, lastPosition = -1;
    private final boolean[] occupied;
    private final boolean[] danger, fixedDanger, warned, searched;
    private final int[] escapeQueue, escapeFirst;
    private int evadeGoal = -1;
    private final ArrayList<Mob> threats = new ArrayList<>();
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
    private static final int OPEN_DOOR = terrain("OPEN_DOOR");
    private static final int EMPTY = terrain("EMPTY");
    private static final int SECRET_DOOR = terrain("SECRET_DOOR");
    private static final int EMPTY_SP = terrain("EMPTY_SP");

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
        distance = new int[n];
        edges = new boolean[n];
        doors = new int[n];
        stands = new int[n];
        surveyed = new boolean[n];
        blocked = new boolean[n];
        blockedTerrain = new int[n];
        blockedAt = new int[n];
        blockedFlags = new int[n];
        blockedOccupied = new boolean[n];
        occupied = new boolean[n];
        danger = new boolean[n];
        fixedDanger = new boolean[n];
        warned = new boolean[n];
        searched = new boolean[n];
        escapeQueue = new int[n];
        escapeFirst = new int[n];
        offsets = new int[]{-w, 1, w, -1, -w-1, -w+1, w-1, w+1};
    }

    boolean known(int p) {
        return level.visited[p] || level.mapped[p] || level.heroFOV[p];
    }

    void prepare(Hero hero) {
        hazards.clear();
        hasBlobs = false;
        hasTraps = false;
        for (Trap trap : level.traps.valueList()) {
            if (trap.active) { hasTraps = true; break; }
        }
        Arrays.fill(danger, false);
        Arrays.fill(fixedDanger, false);
        AutorunWarnings.read(warned);
        for (int p = 0; p < warned.length; p++) {
            if (warned[p]) danger[p] = fixedDanger[p] = true;
        }
        Arrays.fill(occupied, false);
        threats.clear();
        for (Blob blob : level.blobs.values()) {
            if (hazardBlob(blob)) {
                hazards.add(blob);
                if (protectedBlob(blob) && blob.volume > 0) hasBlobs = true;
            }
        }
        for (Mob mob : level.mobs) {
            occupied[mob.pos] = true;
            if (!mob.isAlive() || mob.invisible > 0 || !level.heroFOV[mob.pos]
                    || mob.alignment == Char.Alignment.ALLY
                    || !AutorunController.cannotFight(hero, mob)) continue;
            if (mob instanceof NPC || mob.alignment != Char.Alignment.ENEMY) {
                // Passive immovable devices with an attack and native vision
                // can threaten special floors despite their neutral alignment.
                if (EMPTY_SP < 0 || !Char.hasProp(mob, Char.Property.IMMOVABLE)
                        || mob.attackSkill(hero) <= 0 || mob.fieldOfView == null
                        || mob.fieldOfView.length != danger.length) continue;
                for (int p = 0; p < danger.length; p++) {
                    if (level.map[p] == EMPTY_SP && mob.fieldOfView[p]) danger[p] = fixedDanger[p] = true;
                }
            } else if (mob.state != mob.SLEEPING) {
                threats.add(mob);
                for (int offset : offsets) {
                    int p = mob.pos + offset;
                    if (p >= 0 && p < danger.length && level.distance(p, mob.pos) == 1) {
                        danger[p] = true;
                        if (Char.hasProp(mob, Char.Property.IMMOVABLE)) fixedDanger[p] = true;
                    }
                }
            }
        }
        boolean mobileDanger = false;
        for (Mob threat : threats) {
            if (!Char.hasProp(threat, Char.Property.IMMOVABLE)) {
                mobileDanger = true;
                break;
            }
        }
        if (!mobileDanger) evadeGoal = -1;
        recordPosition(hero.pos);
        for (int cell = 0; cell < blocked.length; cell++) {
            if (blocked[cell] && (blockedTerrain[cell] != level.map[cell]
                    || blockedOccupied[cell] != occupied[cell] || blockedFlags[cell] != cellFlags(cell)
                    || wasRooted != hero.rooted || progress - blockedAt[cell] >= 8)) {
                // The cached route excluded this blocked cell when planned.
                // Making it usable again does not invalidate the chosen route.
                blocked[cell] = false;
            }
        }
        wasRooted = hero.rooted;
    }

    private void recordPosition(int cell) {
        if (lastPosition >= 0 && cell != lastPosition) progress++;
        lastPosition = cell;
    }

    void failed(int cell) {
        blocked[cell] = true;
        blockedTerrain[cell] = level.map[cell];
        blockedOccupied[cell] = occupied[cell];
        blockedAt[cell] = progress;
        blockedFlags[cell] = cellFlags(cell);
        discardRoute();
    }

    boolean blocked(int cell) { return blocked[cell]; }

    void retryBlocked() {
        Arrays.fill(blocked, false);
        discardRoute();
    }

    private int cellFlags(int cell) {
        return (level.passable[cell] ? 1 : 0) | (level.avoid[cell] ? 2 : 0)
                | (level.pit[cell] ? 4 : 0) | (level.solid[cell] ? 8 : 0)
                | (hazard(cell) ? 16 : 0) | (danger[cell] ? 32 : 0)
                | (level.plants.get(cell, null) != null ? 64 : 0);
    }

    private static boolean hazardBlob(Blob blob) {
        return (blob instanceof Fire || protectedBlob(blob)) && blob.cur != null;
    }

    private static boolean protectedBlob(Blob blob) {
        return blob instanceof ToxicGas || blob instanceof CorrosiveGas || blob instanceof ParalyticGas
                || electricity(blob) || blob.getClass() == Fire.class;
    }

    // Avoid linking a newer Electricity class in older hosts.
    private static boolean electricity(Blob blob) {
        String name = Blob.class.getName();
        String type = name.substring(0, name.lastIndexOf('.') + 1) + "Electricity";
        for (Class<?> c = blob.getClass(); c != null; c = c.getSuperclass())
            if (type.equals(c.getName())) return true;
        return false;
    }

    boolean hasBlobs() { return hasBlobs; }
    boolean hasTraps() { return hasTraps; }

    boolean trapped(int cell) {
        Trap trap = level.traps.get(cell, null);
        return trap != null && trap.active;
    }

    boolean hazard(int cell) { return trapped(cell) || inBlob(cell); }

    void allowTraps(boolean allow) {
        if (allowTraps != allow) discardRoute();
        allowTraps = allow;
    }

    boolean inBlob(int p) {
        for (Blob blob : hazards) {
            if (protectedBlob(blob) && blob.cur[p] > 0) return true;
        }
        return false;
    }

    void allowBlobs(boolean allow) {
        if (allowBlobs != allow) discardRoute();
        allowBlobs = allow;
    }

    // Refresh only for actual protected blob exposure, never merely for planning.
    // Check the host game's native immunity before issuing the action.
    boolean protect(Hero hero, int p) {
        // Floating avoids the native floor press, including shock traps.
        // Refresh on the current and destination trap, so we can leave
        // before the protection expires. Blob immunity covers spawned gas/electricity.
        boolean needed = trapped(p);
        if (needed || (p == hero.pos && level.pit[p] && hero.flying)) {
            Buff.prolong(hero, Levitation.class, 5f);
            if (!hero.flying) return false;
        }
        for (Blob blob : hazards) {
            if (protectedBlob(blob) && blob.cur[p] > 0
                    && (!hero.isImmune(blob.getClass()) || hero.buff(BlobImmunity.class) != null)) {
                needed = true;
                break;
            }
        }
        if (needed) Buff.prolong(hero, BlobImmunity.class, 5f);
        for (Blob blob : hazards) {
            if (protectedBlob(blob) && blob.cur[p] > 0 && !hero.isImmune(blob.getClass())) return false;
        }
        return true;
    }

    boolean dangerous(int p) { return danger[p]; }
    boolean warned(int p) { return warned[p]; }

    // Recheck a submitted but not yet executed adjacent Move. Do not scan
    // native mobs or mutate the other path state merely to refresh warnings.
    boolean newlyWarned(int p) {
        if (!AutorunWarnings.available()) return false;
        AutorunWarnings.read(warned);
        return warned[p];
    }

    // A telegraph can resolve on the very next native turn. Prioritize
    // leaving its entire marked area in one move, not a multi-step route
    // whose first tile is still threatened.
    int warningEscape(int start) {
        for (int offset : offsets) {
            int q = start + offset;
            if (q >= 0 && q < danger.length && level.distance(start, q) == 1
                    && !blocked[q] && !occupied[q] && !level.solid[q] && !locked(q) && safe(q)) return q;
        }
        return -1;
    }
    void discardRoute() { remaining = 0; }

    boolean mobileDanger(int cell) {
        return danger[cell] && !fixedDanger[cell];
    }

    // Route away from immediate danger, then continue towards a meaningful
    // safe goal instead of selecting the nearest escape cell on every turn.
    // Never enter a threatened cell again after reaching safety.
    int evade(int start, Mob objective) {
        Arrays.fill(escapeFirst, -1);
        escapeQueue[0] = start;
        escapeFirst[start] = start;
        distance[start] = 0;
        int count = 1, approach = -1, frontier = -1, far = -1;
        for (int i = 0; i < count; i++) {
            int p = escapeQueue[i];
            if (p != start && !danger[p]) {
                if (objective != null && level.distance(p, objective.pos) == 1) {
                    approach = p;
                    break;
                }
                if (frontier < 0 && explorationEdge(p)) frontier = p;
                if (far < 0 || distance[p] > distance[far]) far = p;
            }
            for (int offset : offsets) {
                int q = p + offset;
                if (q < 0 || q >= danger.length || escapeFirst[q] >= 0
                        || level.distance(p, q) != 1 || !known(q) || occupied[q]
                        || blocked[q] || fixedDanger[q] || !baseSafe(q) || locked(q)) continue;
                if (danger[q] && !danger[p]) continue;
                boolean closer = false;
                if (danger[p]) {
                    for (Mob threat : threats) {
                        if (level.distance(p, threat.pos) <= 1
                                && level.distance(q, threat.pos) < level.distance(p, threat.pos)) {
                            closer = true;
                            break;
                        }
                    }
                }
                if (closer) continue;
                escapeFirst[q] = p == start ? q : escapeFirst[p];
                distance[q] = distance[p] + 1;
                escapeQueue[count++] = q;
            }
        }
        if (approach >= 0) evadeGoal = approach;
        else if (evadeGoal == start || evadeGoal < 0
                || escapeFirst[evadeGoal] < 0 || danger[evadeGoal])
            evadeGoal = frontier >= 0 ? frontier : far;
        return evadeGoal < 0 ? -1 : escapeFirst[evadeGoal];
    }

    // Evasion uses a separate BFS; never consult the ordinary scan's
    // cached parent/edge arrays when evaluating its exploration goals.
    private boolean explorationEdge(int cell) {
        if (surveyed[cell]) return false;
        if (!level.visited[cell]) return true;
        for (int offset : offsets) {
            int q = cell + offset;
            if (q >= 0 && q < danger.length && level.distance(cell, q) == 1
                    && unknownFloor(q)) return true;
        }
        return false;
    }

    // Escape by the shortest passable route, without stepping closer to
    // an invulnerable mobile enemy. If already inside a threatened floor,
    // traversing it is allowed only to reach an unthreatened square.
    int escape(int start) {
        Arrays.fill(escapeFirst, -1);
        escapeQueue[0] = start;
        escapeFirst[start] = start;
        int count = 1;
        for (int i = 0; i < count; i++) {
            int p = escapeQueue[i];
            for (int offset : offsets) {
                int q = p + offset;
                if (q < 0 || q >= danger.length || escapeFirst[q] >= 0
                        || level.distance(p, q) != 1 || !known(q) || occupied[q]
                        || blocked[q] || warned[q] || !baseSafe(q)) continue;
                boolean closer = false;
                for (Mob threat : threats) {
                    if (level.distance(q, threat.pos) < level.distance(p, threat.pos)) {
                        closer = true;
                        break;
                    }
                }
                if (closer) continue;
                escapeFirst[q] = p == start ? q : escapeFirst[p];
                if (!danger[q]) return escapeFirst[q];
                escapeQueue[count++] = q;
            }
        }
        return -1;
    }

    boolean searchHere(int p) {
        if (searched[p] || !adjacentSecret(p)) return false;
        searched[p] = true;
        return true;
    }

    int secretStand(int start) {
        for (int i = 1; i < size; i++) {
            int p = cells[i];
            if (p != start && !searched[p] && adjacentSecret(p)) return p;
        }
        return -1;
    }

    private boolean adjacentSecret(int p) {
        if (SECRET_DOOR < 0) return false;
        for (int offset : offsets) {
            int q = p + offset;
            if (q >= 0 && q < danger.length && level.distance(p, q) == 1
                    && level.map[q] == SECRET_DOOR) return true;
        }
        return false;
    }

    boolean safe(int p) {
        return known(p) && safeTerrain(p);
    }

    private boolean safeTerrain(int p) {
        return !danger[p] && baseSafe(p);
    }

    private boolean baseSafe(int p) {
        boolean trap = trapped(p);
        if (level.pit[p] || level.plants.get(p, null) != null) return false;
        if (trap) {
            if (!allowTraps || !(level.passable[p] || level.avoid[p]) || level.solid[p]) return false;
        } else if (!level.passable[p] || level.avoid[p]) return false;
        return safeBlobs(p);
    }

    private boolean safeBlobs(int p) {
        for (int i = 0; i < hazards.size(); i++) {
            Blob blob = hazards.get(i);
            if (blob.cur[p] > 0 && !(allowBlobs && protectedBlob(blob))) return false;
        }
        return true;
    }

    void scan(int start) {
        remaining = doorCount = 0;
        Arrays.fill(parent, -1);
        Arrays.fill(occupied, false);
        for (Mob mob : level.mobs) occupied[mob.pos] = true;
        parent[start] = start;
        distance[start] = 0;
        cells[0] = start;
        size = 1;
        surveyed[start] = true;
        for (int i = 0; i < size; i++) {
            int p = cells[i];
            boolean edge = !level.visited[p];
            for (int offset : offsets) {
                int q = p + offset;
                if (q < 0 || q >= parent.length || parent[q] >= 0 || level.distance(p, q) != 1) continue;
                if (!known(q)) {
                    if (unknownFloor(q)) edge = true;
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
                distance[q] = distance[p] + 1;
                cells[size++] = q;
            }
            edges[p] = !surveyed[p] && edge;
        }
    }

    // Called after a safe BFS. Prefer a destination at least three moves
    // away, or two if that is all the floor permits. Never shuttle one cell.
    int patrol(int start, int previous) {
        if (previous >= 0 && previous != start && reached(previous)
                && level.visited[previous] && safe(previous)) return previous;
        int far = -1, near = -1, farCount = 0, nearCount = 0;
        for (int i = 1; i < size; i++) {
            int cell = cells[i];
            if (!level.visited[cell] || distance[cell] < 2) continue;
            if (distance[cell] >= 3) {
                if (Random.Int(++farCount) == 0) far = cell;
            } else if (Random.Int(++nearCount) == 0) near = cell;
        }
        return far >= 0 ? far : near;
    }

    boolean reached(int p) { return parent[p] >= 0; }
    int steps(int p) { return distance[p]; }

    // Pick the nearest reachable interaction cell, not the container itself.
    int containerStand(int target) {
        int best = -1;
        for (int offset : offsets) {
            int p = target + offset;
            if (p < 0 || p >= parent.length || level.distance(p, target) != 1
                    || !reached(p)) continue;
            if (best < 0 || distance[p] < distance[best]) best = p;
        }
        return best;
    }

    int door(int index) { return doors[index]; }
    int stand(int index) { return stands[index]; }

    // The BFS queue is no longer needed once a goal has been selected.
    int route(int start, int goal) {
        if (start == goal || !reached(goal)) throw new IllegalArgumentException("Invalid route");
        remaining = 0;
        for (int p = goal; p != start; p = parent[p]) cells[remaining++] = p;
        return cells[--remaining];
    }

    boolean hasRoute() { return remaining > 0; }

    // The selected route is stored in reverse order. Only skip the
    // contiguous trap section, and land on the next genuinely safe tile.
    // A trap that is itself the destination still requires protection.
    int trapLanding(int first) {
        if (!trapped(first)) return -1;
        for (int i = remaining - 1; i >= 0; i--) {
            int cell = cells[i];
            if (trapped(cell)) continue;
            return !hazard(cell) && !blocked[cell] && canFlash(cell) ? cell : -1;
        }
        return -1;
    }

    // Fast continuation only checks live state at the current and next
    // cells, rather than rebuilding floor-wide hazard, occupancy and blocked
    // maps. The controller checks mobs and loot before consuming the step.
    int motionStep(Hero hero) {
        int start = hero.pos;
        if (remaining == 0 || allowBlobs || allowTraps || !motionFloor(start)) return -1;
        int cell = cells[remaining - 1];
        if (level.distance(start, cell) != 1 || blocked[cell] || !motionFloor(cell)
                || (!searched[start] && adjacentSecret(start))
                || (!searched[cell] && adjacentSecret(cell))) return -1;

        // Native passive devices may threaten special floors from a distance.
        // Keep their full native danger calculation on these tiles.
        if (level.map[start] == EMPTY_SP || level.map[cell] == EMPTY_SP) {
            prepare(hero);
            if (!safeTerrain(start) || !safeTerrain(cell) || blocked[cell]) return -1;
        } else {
            AutorunWarnings.read(warned);
            if (warned[start] || warned[cell]) return -1;
            for (Blob blob : level.blobs.values()) {
                if (hazardBlob(blob) && (blob.cur[start] > 0 || blob.cur[cell] > 0)) return -1;
            }
        }
        return cell;
    }

    void consumeMotionStep(int start) {
        recordPosition(start);
        remaining--;
    }

    private boolean motionFloor(int cell) {
        return known(cell) && level.passable[cell] && !level.solid[cell]
                && !level.avoid[cell] && !level.pit[cell] && !trapped(cell) && !locked(cell)
                && level.plants.get(cell, null) == null
                && level.map[cell] != HIGH_GRASS && level.map[cell] != FURROWED_GRASS;
    }

    // Ordinary decisions may resume the same route after FOV, mapping or
    // unrelated terrain changes, provided the next step remains legal.
    int resume(int start) {
        if (remaining == 0 || (!searched[start] && adjacentSecret(start))) return -1;
        int cell = cells[remaining - 1];
        if (level.distance(start, cell) != 1 || blocked[cell] || locked(cell)
                || level.solid[cell] || !safe(cell)) return -1;
        for (Mob mob : level.mobs) if (mob.pos == cell) return -1;
        remaining--;
        return cell;
    }

    AutorunKeys.Kind key(int p) {
        if (level.map[p] == CRYSTAL_DOOR) return AutorunKeys.Kind.CRYSTAL;
        if (level.map[p] == LOCKED_DOOR) return AutorunKeys.Kind.IRON;
        return null;
    }

    boolean openedDoor(int p) {
        int tile = level.map[p];
        return tile == DOOR || tile == OPEN_DOOR || tile == EMPTY;
    }

    boolean locked(int p) {
        return key(p) != null || level.map[p] == HERO_LOCK
                || (!level.locked && level.map[p] == LOCKED_EXIT);
    }

    boolean canFlash(int p) {
        return !occupied[p] && !blocked[p] && level.insideMap(p) && safe(p);
    }

    // Count immediate threats; never deliberately flash into a fixed
    // sentry/immovable hazard. A partial retreat must strictly reduce risk.
    private int retreatRisk(int p) {
        if (!danger[p]) return 0;
        if (fixedDanger[p]) return Integer.MAX_VALUE;
        int risk = 0;
        for (Mob threat : threats)
            if (level.distance(p, threat.pos) == 1) risk++;
        return Math.max(1, risk);
    }

    // On a sealed floor, flashing may bypass blocking mobs, but must remain
    // in the known connected terrain. Do not cross walls, chasms or locks.
    int retreatLanding(int start) {
        if (level.locked) {
            Arrays.fill(escapeFirst, -1);
            escapeQueue[0] = start;
            escapeFirst[start] = start;
            int count = 1;
            for (int i = 0; i < count; i++) {
                int p = escapeQueue[i];
                for (int offset : offsets) {
                    int q = p + offset;
                    if (q < 0 || q >= parent.length || escapeFirst[q] >= 0
                            || level.distance(p, q) != 1 || !level.insideMap(q) || !known(q)
                            || level.pit[q] || level.solid[q] || locked(q) || level.map[q] == LOCKED_EXIT
                            || !(level.passable[q] || (trapped(q) && level.avoid[q]))) continue;
                    escapeFirst[q] = start;
                    escapeQueue[count++] = q;
                }
            }
        }
        int currentRisk = retreatRisk(start);
        int best = -1, bestRisk = Integer.MAX_VALUE, bestDistance = Integer.MAX_VALUE;
        for (int p = 0; p < parent.length; p++) {
            if (p == start || (level.locked && escapeFirst[p] < 0)
                    || !level.insideMap(p) || !known(p) || occupied[p] || blocked[p]
                    || level.solid[p] || locked(p) || level.map[p] == LOCKED_EXIT || !baseSafe(p)) continue;
            int risk = retreatRisk(p);
            int d = level.distance(start, p);
            if (risk < currentRisk && (risk < bestRisk || (risk == bestRisk && d < bestDistance))) {
                best = p;
                bestRisk = risk;
                bestDistance = d;
            }
        }
        return best;
    }

    // Only the native ModAutoAttack.flash path may land on a trap or chasm
    // that ordinary walking cannot reach. ModFlash grants levitation there.
    boolean lootLanding(int p) {
        if (canFlash(p)) return true;
        return level.insideMap(p) && known(p) && !occupied[p] && !blocked[p]
                && !danger[p] && !locked(p) && !level.solid[p]
                && (level.passable[p] || level.avoid[p])
                && (trapped(p) || level.pit[p])
                && level.plants.get(p, null) == null && safeBlobs(p);
    }

    int containerLanding(int start, int target) {
        int best = -1, risk = Integer.MAX_VALUE;
        for (int offset : offsets) {
            int p = target + offset;
            if (p < 0 || p >= parent.length || p == start || level.distance(p, target) != 1
                    || !lootLanding(p)) continue;
            int rank = level.pit[p] ? 2 : trapped(p) ? 1 : 0;
            if (rank < risk || (rank == risk && level.distance(start, p) < level.distance(start, best))) {
                best = p;
                risk = rank;
            }
        }
        return best;
    }

    // An observed attack justifies approaching the source even when its
    // neighbouring landing tile has not yet been revealed.
    boolean attackLanding(int cell) {
        return cell >= 0 && cell < occupied.length && level.insideMap(cell)
                && !occupied[cell] && !blocked[cell] && safeTerrain(cell);
    }

    int unexplored(int start) {
        int best = -1, distance = Integer.MAX_VALUE;
        for (int p = 0; p < parent.length; p++) {
            if (!level.visited[p] && !surveyed[p] && !occupied[p] && !blocked[p] && level.insideMap(p)
                    && safeTerrain(p)) {
                int d = level.distance(start, p);
                if (d < distance) { best = p; distance = d; }
            }
        }
        return best;
    }

    private boolean unknownFloor(int p) {
        return !known(p) && (level.passable[p] || level.avoid[p])
                && !level.pit[p] && !level.solid[p];
    }

    boolean grass(int p) {
        return !surveyed[p] && (level.map[p] == HIGH_GRASS || level.map[p] == FURROWED_GRASS);
    }

    boolean frontier(int p) {
        if (reached(p)) return edges[p];
        if (surveyed[p]) return false;
        if (!level.visited[p]) return true;
        for (int offset : offsets) {
            int q = p + offset;
            if (q >= 0 && q < parent.length && level.distance(p, q) == 1 && unknownFloor(q)) return true;
        }
        return false;
    }
}
