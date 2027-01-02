package com.rdapps.gamepad.service;

import static android.bluetooth.BluetoothHidDeviceAppQosSettings.SERVICE_GUARANTEED;
import static android.bluetooth.BluetoothProfile.HID_DEVICE;
import static com.rdapps.gamepad.log.JoyConLog.log;
import static com.rdapps.gamepad.protocol.ControllerType.LEFT_JOYCON;
import static com.rdapps.gamepad.protocol.ControllerType.PRO_CONTROLLER;
import static com.rdapps.gamepad.toast.ToastHelper.bluetoothNotAvailable;
import static com.rdapps.gamepad.toast.ToastHelper.cannotSetBluetoothName;
import static com.rdapps.gamepad.toast.ToastHelper.couldNotRegisterApp;
import static com.rdapps.gamepad.toast.ToastHelper.deviceConnected;
import static com.rdapps.gamepad.toast.ToastHelper.deviceDisconnected;
import static com.rdapps.gamepad.toast.ToastHelper.deviceIsNotCompatible;
import static com.rdapps.gamepad.toast.ToastHelper.missingPermission;
import static com.rdapps.gamepad.toast.ToastHelper.sdpFailed;
import static com.rdapps.gamepad.util.ByteUtils.hexStringToByteArray;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHidDevice;
import android.bluetooth.BluetoothHidDeviceAppQosSettings;
import android.bluetooth.BluetoothHidDeviceAppSdpSettings;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.os.BatteryManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import com.rdapps.gamepad.ControllerActivity;
import com.rdapps.gamepad.R;
import com.rdapps.gamepad.led.LedState;
import com.rdapps.gamepad.protocol.ControllerType;
import com.rdapps.gamepad.protocol.JoyController;
import com.rdapps.gamepad.protocol.JoyControllerBuilder;
import com.rdapps.gamepad.protocol.JoyControllerListener;
import com.rdapps.gamepad.util.PreferenceUtils;
import java.lang.reflect.Method;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import lombok.SneakyThrows;

public class BluetoothControllerService extends Service implements BluetoothProfile.ServiceListener,
        JoyControllerListener {

    private static final int HID_PROFILE_TIME_OUT_SECONDS = 10;
    private static final int MAX_REGISTRATION_RETRY = 10;
    private static final long RECONNECT_DELAY_MS = 2000;

    public static final String DEVICE_TYPE = "DEVICE_TYPE";
    public static final String NINTENDO_SWITCH = "Nintendo Switch";

    private static final String INTENT_DISCONNECT = "INTENT_DISCONNECT";
    private static final String INTENT_RETRY_CONNECT = "INTENT_RETRY_CONNECT";
    private static final String INTENT_FORGET_SWITCH = "INTENT_FORGET_SWITCH";


    private static final int NOTIFICATION_ID = 1332;
    private static final String TAG = "BluetoothControllerService";

    private static final int QOS_TOKEN_RATE = 21720; // 362 bytes * 1000000 us / 16667 us
    private static final int QOS_TOKEN_BUCKET_SIZE = 362;
    private static final int QOS_PEAK_BANDWIDTH = 21720;
    private static final int QOS_LATENCY = 16667;
    private static final int QOS_DELAY_VARIATION = 16667;

    private Handler mainHandler;
    private BroadcastReceiver batteryReceiver;
    private Runnable pendingConnectRunnable;
    private BluetoothDevice lastSwitchDevice;
    private boolean autoReconnectAttempted;

    private final Object registerLock = new Object();

    private BluetoothAdapter bluetoothAdapter;
    private BluetoothHidDevice bluetoothHidDevice;
    private ExecutorService bluetoothHidExecutor;

    private ScheduledExecutorService timeoutScheduler;
    private ScheduledFuture<?> hidFuture;

    State state;
    boolean appRegistered;
    boolean serviceConnected;
    boolean deviceConnected;
    int registrationRetryCounter;
    ControllerType controllerType;

    ControllerActivity controllerActivity;
    JoyController switchController;


    private boolean isNintendoSwitch(BluetoothDevice device) {
        if (device == null) {
            return false;
        }
        try {
            String name = device.getName();
            return name != null && NINTENDO_SWITCH.equalsIgnoreCase(name);
        } catch (SecurityException ex) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                missingPermission(getApplicationContext(),
                        Manifest.permission.BLUETOOTH_CONNECT);
                log(TAG, "Missing permission", ex);
            }
            return false;
        }
    }

    private Optional<BluetoothDevice> getConnectedNintendoSwitch() {
        return Optional.ofNullable(bluetoothAdapter)
                .map(BluetoothAdapter::getBondedDevices)
                .map(Set::stream)
                .map(stream -> stream.filter(this::isNintendoSwitch))
                .flatMap(Stream::findFirst);
    }

    private boolean setBluetoothAdapterName(String deviceName) {
        try {
            String name = bluetoothAdapter.getName();
            if (!Objects.equals(name, deviceName)) {
                PreferenceUtils.saveOriginalName(getApplicationContext(), name);
                boolean setNameSuccess = bluetoothAdapter.setName(deviceName);
                if (!setNameSuccess) {
                    mainHandler.post(() ->
                            cannotSetBluetoothName(getApplicationContext(), deviceName));
                    return false;
                }
            }
            return true;
        } catch (SecurityException ex) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                missingPermission(getApplicationContext(), Manifest.permission.BLUETOOTH_CONNECT);
                log(TAG, "Missing permission", ex);
            }
            return false;
        }
    }

    private boolean revertBluetoothAdapterName() {
        Optional<String> originalNameOpt = PreferenceUtils.getOriginalName(getApplicationContext());
        if (originalNameOpt.isPresent()) {
            try {
                if (bluetoothAdapter.setName(originalNameOpt.get())) {
                    PreferenceUtils.removeOriginalName(getApplicationContext());
                    return true;
                }
            } catch (SecurityException ex) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    missingPermission(getApplicationContext(),
                            Manifest.permission.BLUETOOTH_CONNECT);
                    log(TAG, "Missing permission", ex);
                }
            }
        }
        return false;
    }

    private String getBluetoothMacAddress() {
        String address = PreferenceUtils.getBluetoothAddress(getApplicationContext());

        if (Objects.isNull(address)) {
            address = PreferenceUtils.getGeneratedBluetoothAddress(getApplicationContext());
            if (Objects.isNull(address)) {
                address = randomMacAddress();
                PreferenceUtils.setGeneratedBluetoothAddress(getApplicationContext(), address);
            }
        }

        return address;
    }

    private String randomMacAddress() {
        Random rand = new Random();
        byte[] macAddr = new byte[6];
        rand.nextBytes(macAddr);

        //zeroing last 2 bytes to make it unicast and locally adminstrated
        macAddr[0] = (byte) (macAddr[0] & (byte) 254);

        StringBuilder sb = new StringBuilder(18);
        for (byte b : macAddr) {

            if (sb.length() > 0) {
                sb.append(":");
            }

            sb.append(String.format("%02x", b));
        }

        return sb.toString();
    }

    private void unpairDevice(BluetoothDevice device) {
        try {
            Method m = device.getClass()
                    .getMethod("removeBond", (Class<?>[]) null);
            m.invoke(device, (Object[]) null);
        } catch (Exception e) {
            log(TAG, "Unpair Failed: ", e);
        }
    }

    public boolean isConnected() {
        return deviceConnected;
    }

    public void setControllerActivity(ControllerActivity controllerActivity) {
        this.controllerActivity = controllerActivity;

        if (controllerActivity != null) {
            if (state == State.DISCOVERY) {
                controllerActivity.startHidDeviceDiscovery();
            }
        }
    }

    @SneakyThrows
    @Override
    public void onCreate() {
        log(TAG, "onCreate");

        appRegistered = false;
        serviceConnected = false;
        deviceConnected = false;
        state = State.INITIAL;
        bluetoothAdapter = getApplicationContext().getSystemService(BluetoothManager.class)
                .getAdapter();

        //this.getClass().getMethod("setBluetoothClass", new Class[]{}).invoke(this);
        bluetoothHidExecutor = Executors.newCachedThreadPool();
        bluetoothHidDevice = null;
        timeoutScheduler = Executors.newScheduledThreadPool(1);
        mainHandler = new Handler(getApplicationContext().getMainLooper());

        if (Objects.isNull(bluetoothAdapter)) {
            bluetoothNotAvailable(getApplicationContext());
        } else {
            bluetoothAdapter.getProfileProxy(
                    getApplicationContext(),
                    this,
                    HID_DEVICE
            );
            hidFuture = timeoutScheduler.schedule(this::checkHidProfile,
                    HID_PROFILE_TIME_OUT_SECONDS, TimeUnit.SECONDS);
        }

        batteryReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                applyBatteryState(intent);
            }
        };
        registerReceiver(batteryReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));

        startForeground();
    }

    private void applyBatteryState(Intent intent) {
        if (Objects.isNull(switchController)) {
            return;
        }
        int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
        if (level < 0 || scale <= 0) {
            return;
        }
        float batteryLevel = (float) level / scale;
        switchController.getState().setBatteryLevel(batteryLevel);
        int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        switchController.getState().setCharging(plugged != 0);
    }

    private void checkHidProfile() {
        try {
            if (Objects.isNull(bluetoothHidDevice)) {
                mainHandler.post(() -> {
                    try {
                        if (controllerActivity != null) {
                            controllerActivity.onDeviceNotCompatible();
                        }
                        deviceIsNotCompatible(getApplicationContext());
                    } catch (Exception e) {
                        log(TAG, "HID Not Found Check Internal", e);
                    }
                });
            }
        } catch (Exception e) {
            log(TAG, "HID Not Found Check", e);
        }
    }

    private void cancelHidCheck() {
        try {
            if (Objects.nonNull(timeoutScheduler)) {
                hidFuture.cancel(true);
                timeoutScheduler.shutdownNow();
            }
        } catch (Exception e) {
            log(TAG, "Cancelling HID Check", e);
        }
    }

    private void startForeground() {
        startForeground(NOTIFICATION_ID, createNotification(LEFT_JOYCON));
    }

    private Notification createNotification(ControllerType type) {
        Intent closeIntent = new Intent(getApplicationContext(), BluetoothControllerService.class);
        closeIntent.setAction(INTENT_DISCONNECT);

        Intent retryIntent = new Intent(getApplicationContext(), BluetoothControllerService.class);
        retryIntent.setAction(INTENT_RETRY_CONNECT);

        Intent forgetIntent = new Intent(getApplicationContext(), BluetoothControllerService.class);
        forgetIntent.setAction(INTENT_FORGET_SWITCH);

        String contentTitle = getString(R.string.left_joycon);
        int smallIcon = R.drawable.ic_left_joycon_icon_notification;

        switch (type) {
            case RIGHT_JOYCON:
                contentTitle = getString(R.string.right_joycon);
                smallIcon = R.drawable.ic_right_joycon_icon_notification;
                break;
            case PRO_CONTROLLER:
                contentTitle = getString(R.string.pro_controller);
                smallIcon = R.drawable.ic_procontroller_icon_notification;
                break;
            default:
                break;
        }

        PendingIntent retryPi = PendingIntent.getService(
                getApplicationContext(), 1, retryIntent, PendingIntent.FLAG_IMMUTABLE);
        PendingIntent forgetPi = PendingIntent.getService(
                getApplicationContext(), 2, forgetIntent, PendingIntent.FLAG_IMMUTABLE);

        String channelId =
                createNotificationChannel("joycon_droid", "JoyCon Droid");
        Notification.Builder notificationBuilder = new Notification.Builder(this, channelId);
        return notificationBuilder.setOngoing(true)
                .setSmallIcon(smallIcon)
                .setContentTitle(contentTitle)
                .setContentText(getText(R.string.disconnect_controller))
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(PendingIntent.getService(getApplicationContext(), 0, closeIntent,
                        PendingIntent.FLAG_IMMUTABLE))
                .addAction(new Notification.Action.Builder(
                        null, getString(R.string.notification_retry_connect), retryPi).build())
                .addAction(new Notification.Action.Builder(
                        null, getString(R.string.notification_forget_switch), forgetPi).build())
                .build();
    }

    private void setNotification(ControllerType type) {
        startForeground(NOTIFICATION_ID, createNotification(type));
    }

    private String createNotificationChannel(String channelId, String channelName) {
        NotificationChannel chan = new NotificationChannel(channelId,
                channelName, NotificationManager.IMPORTANCE_NONE);
        chan.setLightColor(Color.BLUE);
        chan.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        NotificationManager service = (NotificationManager)
                getSystemService(Context.NOTIFICATION_SERVICE);
        service.createNotificationChannel(chan);
        return channelId;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        log(TAG, "onStartCommand");
        ControllerType type = controllerType;

        if (Objects.nonNull(intent)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                type = intent.getSerializableExtra(DEVICE_TYPE, ControllerType.class);
            } else {
                @SuppressWarnings("deprecation")
                ControllerType deprecatedType =
                        (ControllerType) intent.getSerializableExtra(DEVICE_TYPE);
                type = deprecatedType;
            }

            String action = intent.getAction();
            if (INTENT_DISCONNECT.equals(action)) {
                state = State.DESTROYING;
                if (Objects.nonNull(controllerActivity)) {
                    controllerActivity.finish();
                }
                stopSelf();
                return START_NOT_STICKY;
            }
            if (INTENT_RETRY_CONNECT.equals(action)) {
                handleRetryConnect();
                return START_STICKY;
            }
            if (INTENT_FORGET_SWITCH.equals(action)) {
                handleForgetSwitch();
                return START_STICKY;
            }
        }

        if (Objects.nonNull(switchController)
                && (type == null || controllerType == type)) {
            if (Objects.nonNull(controllerActivity)) {
                controllerActivity.updateControllerDevice(switchController);
            }
            if (!deviceConnected && appRegistered) {
                BluetoothDevice target = getConnectedNintendoSwitch().orElse(lastSwitchDevice);
                if (target != null) {
                    connect(target);
                } else {
                    state = State.DISCOVERY;
                    if (Objects.nonNull(controllerActivity)) {
                        controllerActivity.startHidDeviceDiscovery();
                    }
                }
            }
            return START_STICKY;
        }

        controllerType = type;

        if (Objects.isNull(controllerType)) {
            controllerType = PRO_CONTROLLER;
        }

        setNotification(controllerType);
        if (Objects.nonNull(switchController)) {
            switchController.stop();
        }

        synchronized (registerLock) {
            state = State.STARTING;
            autoReconnectAttempted = false;
            Context context = getApplicationContext();
            switchController = JoyControllerBuilder.with(context)
                    .setLocalMacAddress(getBluetoothMacAddress())
                    .setType(controllerType)
                    .setListener(this)
                    .build();

            if (Objects.nonNull(controllerActivity)) {
                controllerActivity.updateControllerDevice(switchController);
            }

            if (Objects.nonNull(bluetoothHidDevice)) {
                if (!appRegistered) {
                    registerApp();
                } else {
                    unregisterApp();
                }
            }
        }

        Intent batteryIntent = registerReceiver(null,
                new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (Objects.nonNull(batteryIntent)) {
            applyBatteryState(batteryIntent);
        }

        return START_STICKY;
    }

    private void registerApp() {
        if (registrationRetryCounter >= MAX_REGISTRATION_RETRY) {
            mainHandler.post(() -> couldNotRegisterApp(getApplicationContext()));
        } else {
            BluetoothHidDeviceAppSdpSettings bluetoothHidDeviceAppSdpSettings;
            try {
                bluetoothHidDeviceAppSdpSettings = new BluetoothHidDeviceAppSdpSettings(
                        switchController.getHidName(),
                        switchController.getHidDescription(),
                        switchController.getHidProvider(),
                        switchController.getSubclass(),
                        hexStringToByteArray(switchController.getHidDescriptor())
                );
            } catch (IllegalArgumentException e) {
                log(TAG, "Cannot set SdpSettings", e);
                mainHandler.post(() -> sdpFailed(getApplicationContext()));
                return;
            }

            BluetoothHidDeviceAppQosSettings qos = new BluetoothHidDeviceAppQosSettings(
                    SERVICE_GUARANTEED,
                    QOS_TOKEN_RATE,
                    QOS_TOKEN_BUCKET_SIZE,
                    QOS_PEAK_BANDWIDTH,
                    QOS_LATENCY,
                    QOS_DELAY_VARIATION
            );

            try {
                boolean isRegisterCommandSent = bluetoothHidDevice.registerApp(
                        bluetoothHidDeviceAppSdpSettings,
                        qos,
                        qos,
                        bluetoothHidExecutor,
                        new Callback()
                );

                if (isRegisterCommandSent) {
                    registrationRetryCounter = 0;
                } else {
                    ++registrationRetryCounter;
                }
            } catch (SecurityException ex) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    missingPermission(getApplicationContext(),
                            Manifest.permission.BLUETOOTH_CONNECT);
                    log(TAG, "Missing permission", ex);
                }
            }
        }
    }

    private void unregisterApp() {
        try {
            bluetoothHidDevice.unregisterApp();
        } catch (SecurityException ex) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                missingPermission(getApplicationContext(), Manifest.permission.BLUETOOTH_CONNECT);
                log(TAG, "Missing permission", ex);
            }
        }
    }

    @Override
    public void onDestroy() {
        state = State.DESTROYING;
        cancelPendingConnect();

        if (Objects.nonNull(batteryReceiver)) {
            unregisterReceiver(batteryReceiver);
            batteryReceiver = null;
        }

        NotificationManager notificationManager = (NotificationManager)
                getSystemService(Context.NOTIFICATION_SERVICE);
        notificationManager.cancel(NOTIFICATION_ID);

        if (Objects.nonNull(switchController)) {
            switchController.stop();
        }
        log(TAG, "onDestroy");
        if (Objects.nonNull(bluetoothHidDevice) && Objects.nonNull(bluetoothAdapter)) {
            revertBluetoothAdapterName();
            try {
                bluetoothHidDevice.unregisterApp();
            } catch (SecurityException ex) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    missingPermission(getApplicationContext(),
                            Manifest.permission.BLUETOOTH_CONNECT);
                    log(TAG, "Missing permission", ex);
                }
            }
            bluetoothAdapter.closeProfileProxy(HID_DEVICE, bluetoothHidDevice);
        }
    }

    private final IBinder binder = new BluetoothControllerServiceBinder();

    public JoyController getDevice() {
        return switchController;
    }

    private void cancelPendingConnect() {
        if (pendingConnectRunnable != null && mainHandler != null) {
            mainHandler.removeCallbacks(pendingConnectRunnable);
            pendingConnectRunnable = null;
        }
    }

    private void handleRetryConnect() {
        log(TAG, "Manual retry requested (deviceConnected=" + deviceConnected + ")");
        if (deviceConnected && switchController != null) {
            switchController.restartHandshake();
            return;
        }
        BluetoothDevice target = getConnectedNintendoSwitch().orElse(lastSwitchDevice);
        if (target != null && appRegistered) {
            connect(target);
        } else if (controllerActivity != null) {
            controllerActivity.startHidDeviceDiscovery();
        }
    }

    private void handleForgetSwitch() {
        log(TAG, "Manual forget Switch requested");
        cancelPendingConnect();
        BluetoothDevice target = getConnectedNintendoSwitch().orElse(lastSwitchDevice);
        if (target != null) {
            unpairDevice(target);
        }
        lastSwitchDevice = null;
        deviceConnected = false;
        state = State.DISCOVERY;
        if (switchController != null) {
            switchController.setProxy(null);
            switchController.setRemoteDevice(null);
        }
        if (controllerActivity != null) {
            controllerActivity.startHidDeviceDiscovery();
        }
    }

    public void connect(BluetoothDevice device) {
        if (device == null) {
            return;
        }
        lastSwitchDevice = device;
        if (Objects.isNull(bluetoothHidDevice) || !appRegistered) {
            log(TAG, "connect: HID app not registered yet; deferring");
            return;
        }
        if (deviceConnected) {
            log(TAG, "connect: already connected, skipping");
            return;
        }
        try {
            if (device.getBondState() == BluetoothDevice.BOND_BONDED) {
                if (Objects.nonNull(controllerActivity)) {
                    controllerActivity.stopHidDeviceDiscovery();
                }
                cancelPendingConnect();
                // Avoid racing the Switch's own inbound HID connect attempt.
                pendingConnectRunnable = () -> connectHidDevice(device);
                mainHandler.postDelayed(pendingConnectRunnable, RECONNECT_DELAY_MS);
            } else {
                if (Objects.nonNull(controllerActivity)) {
                    controllerActivity.startHidDeviceDiscovery();
                }
                device.createBond();
            }
        } catch (SecurityException ex) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                missingPermission(getApplicationContext(),
                        Manifest.permission.BLUETOOTH_CONNECT);
                log(TAG, "Missing permission", ex);
            }
        }
    }

    private void connectHidDevice(BluetoothDevice device) {
        pendingConnectRunnable = null;
        if (deviceConnected) {
            log(TAG, "connectHidDevice: already connected, skipping");
            return;
        }
        try {
            boolean connect = bluetoothHidDevice.connect(device);
            log(TAG, "Connect result: " + connect);
        } catch (SecurityException ex) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                missingPermission(getApplicationContext(),
                        Manifest.permission.BLUETOOTH_CONNECT);
                log(TAG, "Missing permission", ex);
            }
        }
    }


    public class BluetoothControllerServiceBinder extends Binder {
        public BluetoothControllerService getService() {
            // Return this instance of LocalService so clients can call public methods
            return BluetoothControllerService.this;
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onServiceConnected(int profile, BluetoothProfile proxy) {
        log(TAG, "Connected Profile: " + profile);
        if (profile == HID_DEVICE) {
            synchronized (registerLock) {
                cancelHidCheck();
                serviceConnected = true;
                bluetoothHidDevice = (BluetoothHidDevice) proxy;
                if (Objects.nonNull(switchController)) {
                    registerApp();
                }
            }
        }
    }

    @Override
    public void onServiceDisconnected(int profile) {
        log(TAG, "Disconnected Profile: " + profile);
        serviceConnected = false;
    }

    private class Callback extends BluetoothHidDevice.Callback {
        private void devicePlugged(BluetoothDevice pluggedDevice) {
            lastSwitchDevice = pluggedDevice;
            switchController.setProxy(bluetoothHidDevice);
            switchController.setRemoteDevice(pluggedDevice);
            if (Objects.nonNull(controllerActivity)) {
                controllerActivity.stopHidDeviceDiscovery();
            }
        }

        private void deviceUnplugged(BluetoothDevice unpluggedDevice) {
            switchController.setProxy(null);
            switchController.setRemoteDevice(null);
            if (Objects.nonNull(controllerActivity)) {
                controllerActivity.stopHidDeviceDiscovery();
            }
        }

        public void onAppStatusChanged(BluetoothDevice pluggedDevice, boolean registered) {
            log(TAG, "onAppStatusChanged: device=" + pluggedDevice
                    + " registered=" + registered + " state=" + state);
            appRegistered = registered;
            if (registered) {
                setBluetoothAdapterName(switchController.getBtName());
                try {
                    BluetoothDevice target = null;
                    if (pluggedDevice != null
                            && isNintendoSwitch(pluggedDevice)
                            && pluggedDevice.getBondState() == BluetoothDevice.BOND_BONDED) {
                        target = pluggedDevice;
                    } else {
                        target = getConnectedNintendoSwitch().orElse(null);
                    }
                    if (target != null) {
                        connect(target);
                    } else {
                        state = State.DISCOVERY;
                        if (controllerActivity != null) {
                            controllerActivity.startHidDeviceDiscovery();
                        }
                    }
                } catch (SecurityException ex) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        missingPermission(getApplicationContext(),
                                Manifest.permission.BLUETOOTH_CONNECT);
                        log(TAG, "Missing permission", ex);
                    }
                }
            } else if (state == State.STARTING) {
                registerApp();
            } else if (state == State.DESTROYING) {
                bluetoothHidExecutor.shutdown();
            }
        }

        public void onConnectionStateChanged(BluetoothDevice device, int state) {
            log(TAG, "onConnectionStateChanged: device=" + device + " state=" + state);
            if (!isNintendoSwitch(device) && !Objects.equals(device, lastSwitchDevice)) {
                return;
            }

            if (BluetoothAdapter.STATE_CONNECTED == state) {
                cancelPendingConnect();
                autoReconnectAttempted = false;
                deviceConnected = true;
                BluetoothControllerService.this.state = State.CONNECTED;
                devicePlugged(device);
                mainHandler.post(() -> deviceConnected(getApplicationContext()));
            } else if (BluetoothAdapter.STATE_DISCONNECTED == state) {
                final boolean wasConnected = deviceConnected;
                cancelPendingConnect();
                deviceConnected = false;
                BluetoothControllerService.this.state = State.DISCONNECTED;
                // Keep the Bluetooth bond intact so the phone can hot-reconnect
                // without repeating the full pairing ritual.
                deviceUnplugged(device);
                mainHandler.post(() -> deviceDisconnected(getApplicationContext()));

                // One-shot automatic reconnect after an unexpected drop (e.g. exiting
                // Switch "Change Grip/Order") while still bonded and active.
                if (wasConnected
                        && !autoReconnectAttempted
                        && appRegistered
                        && device != null) {
                    try {
                        if (device.getBondState() == BluetoothDevice.BOND_BONDED) {
                            autoReconnectAttempted = true;
                            log(TAG, "Scheduling one-shot auto-reconnect after drop");
                            connect(device);
                        }
                    } catch (SecurityException ex) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            missingPermission(getApplicationContext(),
                                    Manifest.permission.BLUETOOTH_CONNECT);
                            log(TAG, "Missing permission", ex);
                        }
                    }
                }
            }
        }

        private void ensureConnectedDevice(BluetoothDevice device) {
            if (!switchController.isConnected()) {
                lastSwitchDevice = device;
                switchController.setProxy(bluetoothHidDevice);
                switchController.setRemoteDevice(device);
            }
        }

        public void onGetReport(BluetoothDevice device, byte type, byte id, int bufferSize) {
            log(
                    TAG,
                    "onGetReport: device="
                            + switchController
                            + " type="
                            + type
                            + " id="
                            + id
                            + " bufferSize="
                            + bufferSize);
            ensureConnectedDevice(device);
            switchController.onGetReport(device, type, id, bufferSize);
        }

        public void onSetReport(BluetoothDevice device, byte type, byte id, byte[] data) {
            log(TAG, "onSetReport: device=" + switchController + " type=" + type + " id=" + id);
            ensureConnectedDevice(device);
            switchController.onSetReport(device, type, id, data);
        }

        public void onSetProtocol(BluetoothDevice device, byte protocol) {
            log(TAG, "onSetProtocol: device=" + switchController + " protocol=" + protocol);
            ensureConnectedDevice(device);
            switchController.onSetProtocol(device, protocol);
        }

        public void onInterruptData(BluetoothDevice device, byte reportId, byte[] data) {
            ensureConnectedDevice(device);
            switchController.onInterruptData(device, reportId, data);
        }

        public void onVirtualCableUnplug(BluetoothDevice device) {
            log(TAG, "onVirtualCableUnplug: device=" + device);
            cancelPendingConnect();
            deviceConnected = false;
            BluetoothControllerService.this.state = State.DISCONNECTED;
            deviceUnplugged(device);
            mainHandler.post(() -> deviceDisconnected(getApplicationContext()));
        }
    }

    private enum State {
        INITIAL,
        CONNECTED,
        DISCONNECTED,
        STARTING,
        DESTROYING,
        DISCOVERY
    }

    public void showAmiiboPicker() {
        if (Objects.nonNull(controllerActivity)) {
            controllerActivity.showAmiiboPicker();
        }
    }

    @Override
    public void setPlayerLights(LedState led1, LedState led2, LedState led3, LedState led4) {
        if (Objects.nonNull(controllerActivity)) {
            controllerActivity.setPlayerLights(led1, led2, led3, led4);
        }
    }

    @Override
    public void rumble(int androidAmplitude) {
        if (Objects.nonNull(controllerActivity)) {
            controllerActivity.rumble(androidAmplitude);
        }
    }
}
