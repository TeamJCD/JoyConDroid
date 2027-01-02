package com.rdapps.gamepad.protocol;

import static com.rdapps.gamepad.log.JoyConLog.log;
import static com.rdapps.gamepad.toast.ToastHelper.missingPermission;

import android.Manifest;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHidDevice;
import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.os.Build;
import com.google.android.gms.common.util.Hex;
import com.rdapps.gamepad.BuildConfig;
import com.rdapps.gamepad.amiibo.AmiiboConfig;
import com.rdapps.gamepad.button.AxisEnum;
import com.rdapps.gamepad.button.ButtonEnum;
import com.rdapps.gamepad.button.ButtonState;
import com.rdapps.gamepad.command.handler.InputHandler;
import com.rdapps.gamepad.command.handler.OutputHandler;
import com.rdapps.gamepad.device.AbstractDevice;
import com.rdapps.gamepad.led.LedState;
import com.rdapps.gamepad.log.JoyConLog;
import com.rdapps.gamepad.memory.ControllerMemory;
import com.rdapps.gamepad.report.InputReport;
import com.rdapps.gamepad.report.InputReportMode;
import com.rdapps.gamepad.report.OutputReport;
import com.rdapps.gamepad.sensor.AccelerometerEvent;
import com.rdapps.gamepad.sensor.GyroscopeEvent;
import com.rdapps.gamepad.util.BluetoothCompanion;
import com.rdapps.gamepad.util.ByteUtils;
import com.rdapps.gamepad.util.ThreadUtil;
import com.rdapps.gamepad.vibrator.RumbleData;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.Getter;
import lombok.Setter;

public class JoyController extends AbstractDevice {
    private static final String TAG = JoyController.class.getName();

    @Getter
    private final ControllerType controllerType;

    //Memory
    @Getter
    private final ControllerMemory controllerMemory;

    //Button State
    @Getter
    private final ButtonState buttonState;

    //Amiibo
    @Getter
    private final AmiiboConfig amiiboConfig;

    //Executor Service
    @Getter
    private final ScheduledExecutorService executorService;
    private ScheduledFuture<?> scheduledFuture;

    //Config
    private final JoyControllerConfig controllerConfig;

    //Output Handler
    @Setter
    @Getter
    private OutputHandler outputHandler;

    //Input Handler
    @Setter
    @Getter
    private InputHandler inputHandler;

    //State
    @Getter
    private final JoyControllerState state;

    @Getter
    private final Queue<AccelerometerEvent> accelerometerEvents = new LinkedBlockingQueue<>();
    @Getter
    private final Queue<GyroscopeEvent> gyroscopeEvents = new LinkedBlockingQueue<>();

    @Getter
    @Setter
    private Callback callbackFunction;

    @Getter
    @Setter
    private JoyControllerListener listener;

    private final AtomicBoolean isInFullMode;
    private final Object handshakeLock = new Object();
    private ScheduledFuture<?> handshakeFuture;

    /*
     * Bluetooth link-mode gating: a report landing inside BTM's Sniff Mode /
     * SetTsi renegotiation window makes the Switch disconnect (confirmed via
     * host-side HCI capture, 2026-08-20). JoyConDroidCompanion's Mode-Change
     * hook can't see the renegotiation *start* (no hook on the outbound Sniff
     * Mode command), only its *result* — so whenever the observed link mode
     * changes, treat the following LINK_MODE_QUIET_MS as unsafe to send in,
     * on the assumption a fresh renegotiation may still be settling. Falls
     * back to sending unconditionally when getBluetoothLinkMode() reports
     * LINK_MODE_UNKNOWN (module not installed, or no hook target found on
     * this device) — see WAIT_BEFORE_HANDSHAKE_MS in JoyControllerConfig for
     * that fallback path's own mitigation.
     */
    private static final long LINK_MODE_QUIET_MS = 75;
    private volatile BluetoothCompanion.LinkMode lastLinkMode = null;
    private volatile long lastLinkModeChangeAtNanos = 0;

    JoyController(
            Context context,
            ControllerType controllerType,
            ControllerMemory controllerMemory,
            ButtonState buttonState,
            AmiiboConfig amiiboConfig,
            ScheduledExecutorService executorService,
            JoyControllerConfig controllerConfig,
            JoyControllerState state,
            JoyControllerListener listener) {
        super(
                context,
                controllerType.getBtName(),
                controllerType.getSubClass(),
                controllerType.getHidName(),
                controllerType.getHidDescription(),
                controllerType.getHidProvider(),
                controllerType.getDescriptor()
        );

        this.controllerType = controllerType;
        this.controllerMemory = controllerMemory;
        this.buttonState = buttonState;
        this.amiiboConfig = amiiboConfig;
        this.executorService = executorService;
        this.controllerConfig = controllerConfig;
        this.state = state;
        this.listener = listener;
        this.isInFullMode = new AtomicBoolean(false);
    }

    public void setButton(ButtonEnum button, int value) {
        this.buttonState.setButton(button, value);
        notifySimpleHidIfNeeded();
    }

    public int getButton(ButtonEnum button) {
        return this.buttonState.getButton(button);
    }

    public void setAxis(AxisEnum axis, int value) {
        this.buttonState.setAxis(axis, value);
        notifySimpleHidIfNeeded();
    }

    private void notifySimpleHidIfNeeded() {
        if (isConnected()
                && state.getInputReportMode() == InputReportMode.SIMPLE_HID
                && inputHandler != null
                && !executorService.isShutdown()) {
            try {
                executorService.execute(inputHandler::sendSimpleHidReport);
            } catch (RejectedExecutionException e) {
                JoyConLog.log(TAG, "Simple HID report rejected", e);
            }
        }
    }

    public int getAxis(AxisEnum axis) {
        return this.buttonState.getAxis(axis);
    }

    public void setAmiiboBytes(byte[] bytes) {
        amiiboConfig.setAmiiboBytes(bytes);
    }

    @Override
    public void setRemoteDevice(BluetoothDevice pluggedDevice) {
        BluetoothDevice previousDevice = getRemoteDevice();
        super.setRemoteDevice(pluggedDevice);
        if (Objects.nonNull(pluggedDevice)) {
            synchronized (handshakeLock) {
                boolean sameDevice = Objects.equals(previousDevice, pluggedDevice);
                boolean handshakeActive = handshakeFuture != null && !handshakeFuture.isDone();
                if (sameDevice && (handshakeActive || isInFullMode())) {
                    log(TAG, "Skipping duplicate handshake for same device.");
                    return;
                }
            }
            log(TAG, "Handshake scheduled.");
            startHandShake();
        } else {
            log(TAG, "Device unplugged; resetting controller state.");
            stopFullReportMode();
            cancelHandshake();
            state.setInputReportMode(InputReportMode.SIMPLE_HID);
            lastLinkMode = null;
            lastLinkModeChangeAtNanos = 0;
        }
    }

    private void cancelHandshake() {
        synchronized (handshakeLock) {
            if (handshakeFuture != null && !handshakeFuture.isDone()) {
                handshakeFuture.cancel(true);
            }
            handshakeFuture = null;
        }
    }

    public void restartHandshake() {
        log(TAG, "Manual handshake restart requested.");
        stopFullReportMode();
        cancelHandshake();
        state.setInputReportMode(InputReportMode.SIMPLE_HID);
        lastLinkMode = null;
        lastLinkModeChangeAtNanos = 0;
        startHandShake();
    }

    private void startHandShake() {
        try {
            synchronized (handshakeLock) {
                if (handshakeFuture != null && !handshakeFuture.isDone()) {
                    handshakeFuture.cancel(true);
                }
                if (!executorService.isShutdown()) {
                    handshakeFuture = executorService.schedule(
                            inputHandler::sendHandShake,
                            controllerConfig.getWaitBeforeHandshakeMs(),
                            TimeUnit.MILLISECONDS);
                }
            }
        } catch (RejectedExecutionException e) {
            JoyConLog.log(TAG, "Executor Rejected", e);
        }
    }

    public synchronized void startFullReportMode() {
        stopFullReportMode();
        isInFullMode.set(true);
        executorService.execute(() -> {
            do {
                long startTime = System.nanoTime();
                boolean result = inputHandler.sendFullReport();
                log(TAG, "Result: " + result);
                ControllerType controllerType = getControllerType();
                long delay = getDelay();
                long endTime = System.nanoTime();
                long wait = ((startTime + delay) - endTime) / 1000_000L;
                if (wait > 0) {
                    ThreadUtil.safeSleep((int) wait);
                }
            } while (isInFullMode.get());
        });
    }

    private long getDelay() {
        long delay = 1_000_000_000 / controllerConfig.getPacketRate();
        JoyConLog.log(TAG, "Delay: " + delay);
        return delay;
    }

    public synchronized void stopFullReportMode() {
        isInFullMode.set(false);
        if (Objects.nonNull(scheduledFuture) && !scheduledFuture.isCancelled()) {
            scheduledFuture.cancel(false);
        }
    }

    public void setPlayerLights(byte lightsByte) {
        byte playerLights = lightsByte;
        state.setPlayerLights(playerLights);
        if (Objects.nonNull(listener)) {
            LedState[] leds = new LedState[]{
                    LedState.OFF,
                    LedState.OFF,
                    LedState.OFF,
                    LedState.OFF
            };

            int i = 0;
            while (playerLights > 0) {
                if ((playerLights & 1) == 1) {
                    leds[i % 4] = (i / 4 == 0) ? LedState.ON : LedState.BLINK;
                }
                i++;
                playerLights = (byte) (playerLights >>> 1);
            }

            listener.setPlayerLights(leds[0], leds[1], leds[2], leds[3]);
        }
    }

    public void setSensorMode(JoyControllerState.SensorMode mode) {
        state.setSensorMode(mode);
        if (mode == JoyControllerState.SensorMode.QUATERNION) {
            state.getQuaternionPacker().reset();
        }
    }

    public void setVibrationEnabled(boolean enabled) {
        state.setVibrationEnabled(enabled);
    }

    public void rumble(RumbleData rumbleData) {
        if (!state.isVibrationEnabled() || listener == null) {
            return;
        }
        listener.rumble(rumbleData.getAndroidAmplitude());
    }

    @Override
    public void onGetReport(BluetoothDevice device, byte type, byte id, int bufferSize) {
        log(TAG, "Get Report Type: " + type + " Id: " + id + " bufferSize: " + bufferSize, true);
    }

    @Override
    public void onSetReport(BluetoothDevice device, byte type, byte id, byte[] data) {
        log(TAG, "Set Report Type: " + type + " Id: " + id + " data: "
                + Hex.bytesToStringUppercase(data), true);
    }

    @Override
    public void onSetProtocol(BluetoothDevice device, byte protocol) {
        log(TAG, "Set Protocol Protocol: " + ByteUtils.encodeHexString(protocol), true);
    }

    @Override
    public void onInterruptData(BluetoothDevice device, byte reportId, byte[] data) {
        //log(TAG, "Interrupt Data Report ID: " + ByteUtils.encodeHexString(reportId) + " data: "
        //        + Hex.bytesToStringUppercase(data));
        OutputReport outputReport = new OutputReport(reportId, data);
        if (ByteUtils.asList(BuildConfig.DEBUG_OUTPUT).contains(outputReport.getReportId())) {
            log(TAG, outputReport.toString());
        }
        outputHandler.handleOutputReport(outputReport);
    }

    @Override
    public void connectingDevice(BluetoothDevice pluggingDevice) {

    }

    @Override
    public void stop() {
        cancelHandshake();
        stopFullReportMode();
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (Objects.nonNull(event) && Objects.nonNull(event.sensor)) {
            if (event.sensor.getType() == Sensor.TYPE_ACCELEROMETER && isAccelerometerEnabled()) {
                accelerometerEvents.add(AccelerometerEvent.createFromSensorEvent(event));
            } else if (event.sensor.getType() == Sensor.TYPE_GYROSCOPE && isGyroscopeEnabled()) {
                gyroscopeEvents.add(GyroscopeEvent.createFromSensorEvent(event));
            }
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int i) {

    }

    /**
     * Returns true if a report should be held back right now because the
     * observed Bluetooth link mode either just changed or changed within the
     * last {@link #LINK_MODE_QUIET_MS}. Always false when no link-mode
     * signal is available (see field comment above).
     */
    private boolean isLinkModeUnsettled() {
        BluetoothCompanion.LinkMode mode = BluetoothCompanion.getBluetoothLinkMode();
        if (mode == BluetoothCompanion.LinkMode.UNKNOWN) {
            return false;
        }
        long now = System.nanoTime();
        if (mode != lastLinkMode) {
            boolean firstRead = lastLinkMode == null;
            lastLinkMode = mode;
            lastLinkModeChangeAtNanos = now;
            return !firstRead;
        }
        return TimeUnit.NANOSECONDS.toMillis(now - lastLinkModeChangeAtNanos) < LINK_MODE_QUIET_MS;
    }

    public boolean sendReport(InputReport report) {
        if (isLinkModeUnsettled()) {
            log(TAG, "Skipping report, link mode unsettled: " + report.getReportId());
            return false;
        }
        if (ByteUtils.asList(BuildConfig.DEBUG_INPUT).contains(report.getReportId())) {
            log(TAG, report.toString());
        }
        BluetoothHidDevice proxy = getProxy();
        BluetoothDevice remoteDevice = getRemoteDevice();
        if (Objects.nonNull(proxy) && Objects.nonNull(remoteDevice)) {
            try {
                return proxy.sendReport(remoteDevice, report.getReportId(), report.build());
            } catch (SecurityException ex) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    missingPermission(context, Manifest.permission.BLUETOOTH_CONNECT);
                    log(TAG, "Missing permission", ex);
                }
            }
        } else {
            log(TAG, "Could not send Report: " + report.toString());
            stopFullReportMode();
        }
        return false;
    }

    public void showAmiiboPicker() {
        if (Objects.nonNull(listener)) {
            listener.showAmiiboPicker();
        }
    }

    public boolean isInFullMode() {
        return isInFullMode.get();
    }
}
