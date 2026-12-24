package com.spd.mod.journal;

import com.shatteredpixel.shatteredpixeldungeon.ui.BuffIcon;
import com.spd.mod.mechanics.ModAutorun;

public class ModGridAutorun extends ModGridEntry {
    public ModGridAutorun() {
        this(new ModAutorun());
    }

    private ModGridAutorun(ModAutorun buff) {
        super(new BuffIcon(buff, true), buff.name(), buff.desc());
    }

    @Override
    public boolean onClick(float x, float y) {
        if (!inside(x, y)) return false;
        ModCharSelector.startHeroOnly(ModAutorun.class);
        return true;
    }
}
