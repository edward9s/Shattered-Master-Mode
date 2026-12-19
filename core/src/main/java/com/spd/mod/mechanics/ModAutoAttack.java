package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.actors.Char;
import com.watabou.utils.Callback;

/** Shared ABI only. Either optional buff may be omitted by narrow injection. */
interface ModAutoAttack {
    boolean assassinEnabled();
    boolean flash(int cell);
    int landing(Char enemy);
    void strike(Char enemy, int landing, Callback finished);
}
