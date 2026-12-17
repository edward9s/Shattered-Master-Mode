package com.spd.mod.mechanics;

import com.shatteredpixel.shatteredpixeldungeon.actors.buffs.TargetActTriggerBuff;
import com.shatteredpixel.shatteredpixeldungeon.actors.hero.Hero;

/** Optional native turn hook. No route state is saved in this buff. */
public final class AutorunMotion extends TargetActTriggerBuff {
    @Override public void onTargetAct() {
        if (!(target instanceof Hero)) {
            detach();
            return;
        }
        Hero hero = (Hero) target;
        ModAutorun owner = ModAutorun.find(hero);
        if (owner == null || !owner.continueMotion(hero)) detach();
    }
}
