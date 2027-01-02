package com.rdapps.gamepad;

import com.rdapps.gamepad.protocol.JoyControllerState;
import com.rdapps.gamepad.report.InputReport;
import org.junit.Assert;
import org.junit.Test;

public class InputReportBatteryTest {

    private int batteryNibble(float level, boolean charging) {
        JoyControllerState state = new JoyControllerState(new byte[6]);
        state.setBatteryLevel(level);
        state.setCharging(charging);
        InputReport report = new InputReport(InputReport.Type.STANDARD_FULL_REPORT);
        report.fillBattery(state);
        return report.getBuffer()[1] & 0xF0;
    }

    @Test
    public void testFillBatteryNeverReportsEmpty() {
        Assert.assertEquals(0x20, batteryNibble(0.0f, false));
        Assert.assertEquals(0x20, batteryNibble(0.12f, false));
        Assert.assertEquals(0x30, batteryNibble(0.12f, true));
        Assert.assertEquals(0x40, batteryNibble(0.50f, false));
        Assert.assertEquals(0x60, batteryNibble(0.75f, false));
        Assert.assertEquals(0x80, batteryNibble(1.0f, false));
        Assert.assertEquals(0x90, batteryNibble(1.0f, true));
    }
}
