package com.spd.mod.journal;

import com.shatteredpixel.shatteredpixeldungeon.ui.CheckBox;
import com.shatteredpixel.shatteredpixeldungeon.windows.WndInfoBuff;
import com.spd.mod.mechanics.ModAutorun;
import com.watabou.noosa.ui.Component;

/** Autorun live configuration window. */
public class WndAutorunInfo extends WndInfoBuff {

    private static final int GAP = 3;
    private static final int CHECK_HEIGHT = 18;

    public WndAutorunInfo(final ModAutorun buff) {
        super(buff);

        final CheckBox runCheck = new CheckBox("Run") {
            @Override
            protected void onClick() {
                if (!valid(buff)) {
                    WndAutorunInfo.this.hide();
                    return;
                }

                super.onClick();
                buff.toggleRun();
                checked(buff.runEnabled());
            }
        };
        runCheck.checked(buff.runEnabled());

        final CheckBox clearCheck = new CheckBox("Clear") {
            @Override
            protected void onClick() {
                if (!valid(buff)) {
                    WndAutorunInfo.this.hide();
                    return;
                }

                super.onClick();
                buff.toggleClear();
                checked(buff.clearEnabled());
            }
        };
        clearCheck.checked(buff.clearEnabled());

        final CheckBox comboCheck = new CheckBox("Combo") {
            @Override protected void onClick() {
                if (!valid(buff)) {
                    WndAutorunInfo.this.hide();
                    return;
                }
                super.onClick();
                buff.toggleCombo();
                checked(buff.comboEnabled());
            }
        };
        comboCheck.checked(buff.comboEnabled());

        final Component controls = new Component() {
            @Override
            protected void layout() {
                runCheck.setRect(x, y, width, CHECK_HEIGHT);
                clearCheck.setRect(x, y + CHECK_HEIGHT, width, CHECK_HEIGHT);
                comboCheck.setRect(x, y + 2 * CHECK_HEIGHT, width, CHECK_HEIGHT);
            }
        };
        controls.add(runCheck);
        controls.add(clearCheck);
        controls.add(comboCheck);
        controls.setSize(width, CHECK_HEIGHT * 3);

        if (!ModWindowCompat.addToBottom(this, controls, GAP, 2)) {
            controls.setPos(0, height + GAP);
            add(controls);
            resize(width, (int) controls.bottom() + 2);
        }
    }

    private boolean valid(ModAutorun buff) {
        return buff.target != null && ModAutorun.find(buff.target) == buff;
    }
}
