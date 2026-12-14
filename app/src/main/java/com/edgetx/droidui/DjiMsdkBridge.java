package com.edgetx.droidui;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;
import android.widget.Toast;

import dji.sdk.keyvalue.key.DJIFlightControllerKey;
import dji.sdk.keyvalue.key.DJIKey;
import dji.sdk.keyvalue.key.DJIKeyInfo;
import dji.sdk.keyvalue.key.DJIRemoteControllerKey;
import dji.sdk.keyvalue.key.KeyTools;
import dji.sdk.keyvalue.value.common.EmptyMsg;
import dji.sdk.keyvalue.value.common.LocationCoordinate2D;
import dji.sdk.keyvalue.value.remotecontroller.BatteryInfo;
import dji.sdk.keyvalue.value.remotecontroller.FiveDimensionPressedStatus;
import dji.sdk.keyvalue.value.remotecontroller.RcButtonAction;
import dji.sdk.keyvalue.value.remotecontroller.RcCustomButtonEvent;
import dji.sdk.keyvalue.value.remotecontroller.RcCustomButtonHardwareStatus;
import dji.sdk.keyvalue.value.remotecontroller.RCFlightModeSwitch;
import dji.sdk.keyvalue.value.remotecontroller.RcGPSInfo;
import dji.sdk.keyvalue.value.remotecontroller.RemoteControllerType;
import dji.sdk.keyvalue.value.remotecontroller.RCTransformationSwitchState;
import dji.sdk.keyvalue.value.remotecontroller.RcSoftSwitchMode;
import dji.v5.common.callback.CommonCallbacks;
import dji.v5.common.error.IDJIError;
import dji.v5.common.register.DJISDKInitEvent;
import dji.v5.manager.KeyManager;
import dji.v5.manager.SDKManager;
import dji.v5.manager.interfaces.SDKManagerCallback;

import java.io.File;

/**
 * Reads remote-controller buttons through the DJI Mobile SDK.
 *
 * <p>Only the RC Plus 2's 5-way switch <em>directions</em> matter here. The device
 * reports them as {@code ABS_HAT0X} / {@code ABS_HAT0Y} motion events, which the
 * RC firmware never dispatches to apps - so Android's input layer cannot see
 * them at all (see {@code joystick.cpp}). The SDK is the only documented API that
 * knows about the 5-way switch ({@code RcCustomizableButton.CUSTOM_BUTTON_FIVE_D_*}).
 *
 * <p>This class is only loaded when the SDK is packaged ({@code dji.msdk=true});
 * {@link EdgeTxApplication} guards the load reflectively.
 */
public final class DjiMsdkBridge {
    private static final String TAG = "EdgeTXUI";

    /** Button ids handed to joystick.cpp. Keep in sync with nativeOnDjiButton. */
    static final int BTN_UP = 1;
    static final int BTN_DOWN = 2;
    static final int BTN_LEFT = 3;
    static final int BTN_RIGHT = 4;
    static final int BTN_PRESS = 5;

    private static final Object OWNER = new Object();
    private static DJIKey<RcCustomButtonEvent> sButtonKey;
    private static boolean sListening;

    /**
     * Which SDK key a remote's buttons answer on is not documented and not the same on
     * different remotes: the RC Plus 2 fires the plain Boolean keys while several of them
     * never arrive from an RC Pro at all. With the trigger file {@link #PROBE_TRIGGER} next
     * to the app's external files every button key the SDK has is listened to and logged, so
     * a new remote can be identified by pressing one control at a time and reading which key
     * answered. On top of that every key {@link DJIRemoteControllerKey} defines - including
     * the ones nothing here uses yet - is asked whether this remote has it, and the answer is
     * logged as one matrix (see {@link #probeEveryRemoteControllerKey}). Nothing else changes
     * while it is off, and no probe listener is installed.
     */
    private static final String PROBE_TRIGGER = "hid_probe";
    private static volatile boolean sProbe;

    /** A separate owner, so a probed key can also be one the normal code listens to. */
    private static final Object PROBE_OWNER = new Object();

    /**
     * The keys {@link #probe} already listens to. Only the sweep needs it: it walks the whole
     * key class, which includes the ones probed by name, and subscribing twice would log every
     * change of those twice.
     */
    private static final java.util.Set<DJIKeyInfo<?>> sProbedKeys =
            java.util.Collections.synchronizedSet(new java.util.HashSet<DJIKeyInfo<?>>());

    static {
        // libedgetx_ui.so is normally loaded by NativeActivity, which registers it
        // against the framework's class loader. ART only looks for a native method
        // in the libraries registered against the loader of the class that declares
        // it, so without this the call below dies with UnsatisfiedLinkError.
        // Loading it again here is a no-op for the linker itself.
        try {
            System.loadLibrary("edgetx_ui");
        } catch (Throwable t) {
            Log.w(TAG, "dji: could not load edgetx_ui", t);
        }
    }

    private DjiMsdkBridge() {}

    /**
     * A 5-way direction (one of the {@code BTN_*} ids above). {@code down} is the
     * level, so a trim mode can hold the trim switch the way a real one is held.
     *
     * <p>Up and down turn EdgeTX's rotary encoder by one detent - up is a step
     * left, down a step right. Left and right page back and forward, and press is
     * Enter. A release of those is ignored. See the switch in joystick.cpp for
     * the whole table.
     */
    static native void nativeOnDjiButton(int buttonId, boolean down);

    /**
     * One press of the RC's go-home button. joystick.cpp counts them: one press puts
     * the 5-way back to normal, two make it trim the left stick, three the right one.
     */
    static native void nativeOnDjiGoHome();

    /**
     * Stick positions. Android never dispatches the RC's stick MotionEvents, and
     * /dev/input/event4 cannot be opened by an app, so these four SDK keys are the
     * only source. `axis` is 0 left-horizontal, 1 left-vertical, 2 right-horizontal,
     * 3 right-vertical; `value` is the raw SDK reading, centred on zero.
     */
    static native void nativeOnDjiStick(int axis, int value);

    /**
     * Hardware switch position. `index` is 0 = SA, 1 = SB (the board's switch
     * table); `state` is <0 up, 0 middle, >0 down.
     */
    static native void nativeOnDjiSwitch(int index, int state);

    /**
     * The last position this process sent for a switch: <0 up, 0 middle, >0 down, and 0
     * while nothing has moved it yet. Read before flipping one of our own buttons' switches,
     * because the R1/R2/R3 keys and a restored position can move the same switch without
     * this side seeing it.
     */
    static native int nativeSwitchState(int index);

    /**
     * The RC's controls are reporting - or never will. joystick.cpp stops holding the
     * firmware back and EdgeTX boots (see the readiness section below).
     */
    static native void nativeSetInputsReady();

    /**
     * Absolute dial position. `dial` is 0 = left, 1 = right; the dials report the
     * same -660..660 range as the sticks.
     *
     * They are the board's P1 and P2 inputs, so whatever a radio normally does with
     * a pot - Volume and Backlight through a special function - works with them.
     */
    static native void nativeOnDjiDial(int dial, int value);

    /**
     * Scroll-wheel movement, in detents (the SDK value is relative).
     *
     * No built-in control produces the MODEL or TELE keys: the 5-way's up/down
     * report the plain UP/DOWN keys instead.
     */
    static native void nativeOnDjiScrollWheel(int steps);

    // ------------------------------------------------------ startup readiness --
    //
    // EdgeTX's boot checks read the throttle and the switches once and warn about what
    // they find, so the firmware is not started until the RC's own controls are actually
    // reporting - joystick::inputsReady() is what link_start() waits on. Without this
    // the throttle still reads as centred while the SDK starts up, and the user gets
    // "throttle not at idle" for a stick that is at the bottom.

    /** True once joystick.cpp has been told it may let the firmware boot. */
    private static boolean sInputsReady;
    /** Set once listen() is done, i.e. the switch positions are in place. */
    private static boolean sListeningDone;
    /** The four stick axes, each counted the first time it reports. */
    private static final boolean[] sStickSeen = new boolean[4];
    private static int sSticksSeen;

    /**
     * The sticks are what the boot checks care about most - the throttle warning is
     * decided from one of them, and a value that has not arrived yet reads as centre.
     * Both the listeners and the poller come through here.
     */
    private static void markStickSeen(int axis) {
        if (axis < 0 || axis >= sStickSeen.length) return;
        synchronized (DjiMsdkBridge.class) {
            if (!sStickSeen[axis]) {
                sStickSeen[axis] = true;
                sSticksSeen++;
            }
        }
        checkInputsReady();
    }

    private static void markListeningDone() {
        synchronized (DjiMsdkBridge.class) {
            sListeningDone = true;
        }
        checkInputsReady();
    }

    /** Registration or listening failed: nothing is coming, so do not wait for it. */
    private static void markInputsReady(String why) {
        synchronized (DjiMsdkBridge.class) {
            if (sInputsReady) return;
        }
        Log.i(TAG, "dji: " + why + " - nothing left to wait for, the firmware may boot");
        releaseFirmwareStart();
    }

    private static void checkInputsReady() {
        final int seen;
        synchronized (DjiMsdkBridge.class) {
            if (sInputsReady || !sListeningDone || sSticksSeen < sStickSeen.length) return;
            seen = sSticksSeen;
        }
        Log.i(TAG, "dji: sticks reporting (" + seen + "/4), the firmware may boot");
        releaseFirmwareStart();
    }

    private static void releaseFirmwareStart() {
        synchronized (DjiMsdkBridge.class) {
            if (sInputsReady) return;
            sInputsReady = true;
        }
        try {
            nativeSetInputsReady();
        } catch (Throwable t) {
            Log.w(TAG, "dji: could not release the firmware start", t);
        }
    }

    public static void init(Application app) {
        // For the one-off messages that have to be read on the remote itself - see
        // announceDpad.
        sApp = app;
        // Before anything is dispatched: where the latching switches were left.
        sPrefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        restoreLatchedSwitches();

        // Verbose input diagnostics, decided once at start (see PROBE_TRIGGER).
        try {
            sProbe = new File(app.getExternalFilesDir(null), PROBE_TRIGGER).isFile();
        } catch (Throwable t) {
            sProbe = false;
        }

        // EdgeTX's haptics are played on the remote's own motor, and that does not need the SDK
        // (see shakeRemote), so the motor is looked up before any of the registration below.
        try {
            sVibrator = (Vibrator) app.getSystemService(Context.VIBRATOR_SERVICE);
        } catch (Throwable t) {
            sVibrator = null;
        }
        Log.i(TAG, "dji: EdgeTX haptics go to the remote's own motor: "
                + (sVibrator != null && sVibrator.hasVibrator() ? "yes" : "no motor here"));

        // The RC Plus is read the way its reference app reads it (see RcModel.packetOnly): the
        // control packet carries every button, the 5-way and the flight-mode code, and neither
        // the SDK nor the remote's log is touched. What is left of this class there is the
        // native side both other readers push through.
        if (REMOTE.packetOnly) {
            listenProtocolOnly();
            return;
        }

        if (SDKManager.getInstance().isRegistered()) {
            listen();
            return;
        }
        SDKManager.getInstance().init(app, new SDKManagerCallback() {
            @Override public void onRegisterSuccess() {
                Log.i(TAG, "dji: register success");
                listen();
            }

            @Override public void onRegisterFailure(IDJIError error) {
                Log.w(TAG, "dji: register failed: " + error);
                markInputsReady("registration failed");
            }

            @Override public void onProductDisconnect(int id) { }

            @Override public void onProductConnect(int id) { }

            @Override public void onProductChanged(int id) { }

            @Override public void onInitProcess(DJISDKInitEvent event, int totalProcess) {
                // init() is asynchronous: calling registerApp() straight after it
                // returns fails with REGISTER_WITHOUT_INIT. Registration has to wait
                // for the SDK to finish initialising.
                if (event == DJISDKInitEvent.INITIALIZE_COMPLETE) {
                    Log.i(TAG, "dji: sdk initialised, registering app");
                    // The App Key comes from the manifest meta-data com.dji.sdk.API_KEY.
                    SDKManager.getInstance().registerApp();
                }
            }

            @Override public void onDatabaseDownloadProgress(long current, long total) { }
        });
    }

    /**
     * The RC Plus's start-up, without the SDK.
     *
     * <p>Its controls come from DJI's protocol stream ({@link RcProtocolInputs}) and, while it is
     * alive, from the joystick's raw reports - see {@link RcModel#packetOnly}. So nothing here
     * registers with the SDK, subscribes to a key or reads the remote's log; the packet's button
     * bits, 5-way and flight-mode code are handed to the same places the SDK's callbacks used to
     * reach (see dispatchProtocolBits and noteProtocolFiveWay).
     *
     * <p>Two things the SDK's registration used to do as a side effect still have to happen: the
     * positions of the latching switches are pushed back, so a model that reads them sees what
     * they were left at, and the haptic poller is started - the firmware's own haptic counter is
     * read from Java on every remote, SDK or not.
     */
    private static void listenProtocolOnly() {
        Log.i(TAG, "dji: remote " + REMOTE.label + " (" + Build.DEVICE + " / " + Build.MODEL
                + "): " + REMOTE.describe());

        // SA, SC and SD are latched on this side only (see kPersistedSwitches in joystick.cpp),
        // and SF/SG/SH are pushed here for the same reason the SDK's registration pushed them:
        // the buttons toggle them, so the value a restart starts from is the last one.
        final int[] latched = {SW_SA, SLOT_VIDEO, SLOT_PAUSE, SLOT_C1, SLOT_C2, SLOT_C3};
        for (int index : latched) {
            if (index >= 0) {
                dispatchToggle(index, sToggleHigh[index]);
            }
        }
        try {
            nativeOnDjiSwitch(SLOT_PHOTO, sShutterPosition);
        } catch (Throwable t) {
            Log.w(TAG, "dji: could not restore the photo switch", t);
        }

        startHapticPolling();
        Log.i(TAG, "dji: no SDK and no log on this remote - every button, the 5-way and SB come"
                + " from DJI's protocol stream, and the raw reports keep the axes when they are"
                + " alive");
    }

    private static void listen() {
        if (sListening) {
            return;
        }
        try {
            // Which remote this is decides the slots below, the flight-mode table and whether
            // the remote's own log may move a switch - so it goes into the log once, with the
            // whole layout, before any of it is used: a button on the wrong switch is otherwise
            // indistinguishable from a button that never arrives.
            Log.i(TAG, "dji: remote " + REMOTE.label + " (" + Build.DEVICE + " / "
                    + Build.MODEL + "): " + REMOTE.describe());
            // What the remote actually has, asked of the SDK rather than assumed: the layout
            // below is the same for a whole family, but whether a given button exists on this
            // one does not. One line for the whole set, then one for whatever has no switch
            // here - that is what "this button does nothing" turns out to be.
            probeKeySupport();
            logKeySupport();
            logRemoteType();
            sButtonKey = KeyTools.createKey(DJIRemoteControllerKey.KeyRcButtonEventPro);
            KeyManager.getInstance().listen(sButtonKey, OWNER,
                    new CommonCallbacks.KeyListener<RcCustomButtonEvent>() {
                        @Override
                        public void onValueChange(RcCustomButtonEvent oldValue,
                                                  RcCustomButtonEvent newValue) {
                            if (newValue == null) {
                                return;
                            }
                            final Integer action = newValue.getButtonActionValue();
                            Log.i(TAG, "dji: rc button event " + newValue.getValue()
                                    + " action=" + action
                                    + " c1=" + newValue.getIsC1Click()
                                    + " c2=" + newValue.getIsC2Click()
                                    + " c3=" + newValue.getIsC3Click()
                                    + " c4=" + newValue.getIsC4Click());
                            // The C1..C4 flags are a press-only reader for those four buttons -
                            // see customButtonPress, which is what uses them on a remote whose
                            // Boolean key for the button never answers. The 5-way is not taken
                            // from here: KeyFiveDimensionPressedStatus and KeyRcHardwareState
                            // below drive it, and acting on this event as well would fire every
                            // press twice.
                            customButtonPress(SLOT_C1, "C1",
                                    keyDelivering("C1", "C1", true), newValue.getIsC1Click());
                            customButtonPress(SLOT_C2, "C2",
                                    keyDelivering("C2", "C2", true), newValue.getIsC2Click());
                            customButtonPress(SLOT_C3, "C3",
                                    keyDelivering("C3", "C3", REMOTE.c3OnSdk),
                                    newValue.getIsC3Click());
                            customButtonPress(SLOT_ROUND, "round button",
                                    keyDelivering("C4", "round button", SLOT_ROUND >= 0),
                                    newValue.getIsC4Click());
                            // The event also names the action the button was pressed for, which
                            // is how a remote that publishes no takeoff key at all reports it -
                            // see takeoffFromAction.
                            takeoffFromAction(newValue.getValue());
                            announceButtonAction(newValue.getValue(), action);
                        }
                    });
            listenFiveDimension();
            listenButtonKeys();
            listenSticks();
            startPolling();
            listenSwitches();
            listenArmState();
            listenBattery();
            listenDials();
            if (sProbe) probeKeys();
            startHapticPolling();
            Log.i(TAG, "dji: registered, product category "
                    + SDKManager.getInstance().getProductCategory());
            sListening = true;
            markListeningDone();
            Log.i(TAG, "dji: listening for RC button events");
        } catch (Throwable t) {
            Log.w(TAG, "dji: listen failed", t);
            markInputsReady("listening failed");
        }
    }

    // ------------------------------------------------- what this remote actually has --
    //
    // RcModel says where a button goes; whether the button exists on this particular remote is
    // a different question, and the SDK answers it: isKeySupported() is true only for the keys
    // the remote publishes. A key the remote does not have never fires, so listening to it
    // costs nothing - but a key it does have and this app has no switch for is exactly the
    // "some buttons do nothing" report, and without this it stayed invisible until someone
    // pressed it with the probe file in place.
    //
    // Both answers are asked once at start-up and logged: the whole matrix on one line, then
    // the keys that exist here but have nowhere to go. That is what makes a remote this port
    // has never seen adaptable without measuring it by hand.

    /** The SDK's key names and whether this remote has them, in the order they are asked. */
    private static final java.util.Map<String, Boolean> SUPPORTED =
            new java.util.LinkedHashMap<>();

    private static void probeKeySupport() {
        support("record", DJIRemoteControllerKey.KeyRecordButtonDown);
        support("shutter", DJIRemoteControllerKey.KeyShutterButtonDown);
        support("shutterLongPress", DJIRemoteControllerKey.KeyRCShutterButtonLongPress);
        support("pause", DJIRemoteControllerKey.KeyPauseButtonDown);
        support("goHome", DJIRemoteControllerKey.KeyGoHomeButtonDown);
        support("takeoff", DJIRemoteControllerKey.KeyRCAuthLedButtonDown);
        support("C1", DJIRemoteControllerKey.KeyCustomButton1Down);
        support("C2", DJIRemoteControllerKey.KeyCustomButton2Down);
        support("C3", DJIRemoteControllerKey.KeyCustomButton3Down);
        support("C4", DJIRemoteControllerKey.KeyRCCustomButton4Down);
        support("playback", DJIRemoteControllerKey.KeyRCPlaybackButtonDown);
        support("rcSwitch", DJIRemoteControllerKey.KeyRCSwitchButtonDown);
        support("rightWheel", DJIRemoteControllerKey.KeyRCRightWheelButtonDown);
        support("scrollWheel", DJIRemoteControllerKey.KeyScrollWheel);
        support("leftDial", DJIRemoteControllerKey.KeyLeftDial);
        support("rightDial", DJIRemoteControllerKey.KeyRightDial);
        support("fiveWay", DJIRemoteControllerKey.KeyFiveDimensionPressedStatus);
        support("flightMode", DJIRemoteControllerKey.KeyFlightModeSwitchState);
        support("softSwitchMode", DJIRemoteControllerKey.KeySoftSwitchMode);
        support("transform", DJIRemoteControllerKey.KeyRCTransformationSwitchState);
        // Not buttons of their own: the two keys the C1..C4 fallback readers come from.
        support("buttonEventPro", DJIRemoteControllerKey.KeyRcButtonEventPro);
        support("hardwareState", DJIRemoteControllerKey.KeyRcHardwareState);
    }

    /** One of those keys, whether this remote has it; false when the question itself fails. */
    private static <T> boolean support(String name, DJIKeyInfo<T> info) {
        boolean supported = false;
        try {
            supported = KeyManager.getInstance().isKeySupported(createKeyOf(info));
        } catch (Throwable t) {
            Log.w(TAG, "dji: could not ask whether this remote has '" + name + "'", t);
        }
        SUPPORTED.put(name, supported);
        return supported;
    }

    /** Whether this remote has a key, as answered at start-up. */
    private static boolean has(String name) {
        return Boolean.TRUE.equals(SUPPORTED.get(name));
    }

    private static void logKeySupport() {
        final StringBuilder matrix = new StringBuilder();
        for (java.util.Map.Entry<String, Boolean> key : SUPPORTED.entrySet()) {
            if (matrix.length() > 0) matrix.append(' ');
            matrix.append(key.getKey()).append(Boolean.TRUE.equals(key.getValue()) ? "+" : "-");
        }
        Log.i(TAG, "dji: this remote's SDK keys (+ has it, - does not): " + matrix);

        final StringBuilder nowhere = new StringBuilder();
        for (String name : keysWithoutSwitch()) {
            if (!has(name)) continue;
            if (nowhere.length() > 0) nowhere.append(", ");
            nowhere.append(name);
        }
        if (nowhere.length() > 0) {
            Log.i(TAG, "dji: this remote has keys with no EdgeTX switch here: " + nowhere
                    + " - see RcModel if one of them should drive something");
        }
    }

    /**
     * The keys this remote may have that the layout puts nowhere. Nothing else is listed: the
     * rest of the matrix either drives a switch already or is an axis (the sticks, the dials,
     * the scroll wheel, the 5-way) rather than a button.
     */
    private static String[] keysWithoutSwitch() {
        return SLOT_ROUND >= 0
                ? new String[] {"shutterLongPress", "playback", "rcSwitch", "rightWheel",
                                "transform"}
                : new String[] {"shutterLongPress", "playback", "rcSwitch", "rightWheel",
                                "transform", "C4"};
    }

    /**
     * What the SDK thinks this remote is. Only ever logged: which layout to use still comes
     * from {@link RcModel}, because Build.DEVICE names every remote this port runs on while the
     * SDK's enum has no value for the newest ones (DJI's answer about the RC Pro 2 is that the
     * MSDK does not support it at all). It is here because the two disagreeing is worth seeing
     * in a log, and because on a remote that is not in the table this line says what it is.
     */
    private static void logRemoteType() {
        try {
            final RemoteControllerType type = KeyManager.getInstance().getValue(
                    KeyTools.createKey(DJIRemoteControllerKey.KeyRemoteControllerType),
                    RemoteControllerType.UNKNOWN);
            Log.i(TAG, "dji: the SDK reports remote controller type " + type);
        } catch (Throwable t) {
            Log.w(TAG, "dji: could not read the remote controller type", t);
        }
    }

    /**
     * Every button key the SDK has, logged as it changes, plus the sweep that asks this remote
     * about the whole key class. Only ever installed while the trigger file exists - see
     * {@link #PROBE_TRIGGER}. The names are the key names with the
     * {@code Key...Down} noise removed, because a name like {@code goHome} that never fires
     * while the physical button works is exactly the answer this probe is after.
     */
    private static void probeKeys() {
        Log.i(TAG, "dji: key probe on, listening to every button key the SDK has");
        probe("record", DJIRemoteControllerKey.KeyRecordButtonDown);
        probe("shutter", DJIRemoteControllerKey.KeyShutterButtonDown);
        probe("shutterLongPress", DJIRemoteControllerKey.KeyRCShutterButtonLongPress);
        probe("authLed", DJIRemoteControllerKey.KeyRCAuthLedButtonDown);
        probe("pause", DJIRemoteControllerKey.KeyPauseButtonDown);
        probe("goHome", DJIRemoteControllerKey.KeyGoHomeButtonDown);
        probe("C1", DJIRemoteControllerKey.KeyCustomButton1Down);
        probe("C2", DJIRemoteControllerKey.KeyCustomButton2Down);
        probe("C3", DJIRemoteControllerKey.KeyCustomButton3Down);
        probe("C4", DJIRemoteControllerKey.KeyRCCustomButton4Down);
        probe("rcSwitch", DJIRemoteControllerKey.KeyRCSwitchButtonDown);
        probe("playback", DJIRemoteControllerKey.KeyRCPlaybackButtonDown);
        probe("rightWheel", DJIRemoteControllerKey.KeyRCRightWheelButtonDown);
        probe("scrollWheel", DJIRemoteControllerKey.KeyScrollWheel);
        probe("flightMode", DJIRemoteControllerKey.KeyFlightModeSwitchState);
        probe("softSwitchMode", DJIRemoteControllerKey.KeySoftSwitchMode);
        probe("flightModeString", DJIFlightControllerKey.KeyFlightModeString);
        probe("fcSwitchMode", DJIFlightControllerKey.KeyFCRemoteControllerSwitchMode);
        probe("fcFlightMode", DJIFlightControllerKey.KeyFCFlightMode);
        probe("transform", DJIRemoteControllerKey.KeyRCTransformationSwitchState);
        probe("uavLock", DJIRemoteControllerKey.KeyUavLockStatus);
        probe("machineMode", DJIRemoteControllerKey.KeyRcMachineMode);
        probe("rcShake", DJIRemoteControllerKey.KeyRcShakeMotor);
        reportSupport("flightMode", DJIRemoteControllerKey.KeyFlightModeSwitchState);
        reportSupport("softSwitchMode", DJIRemoteControllerKey.KeySoftSwitchMode);
        reportSupport("transform", DJIRemoteControllerKey.KeyRCTransformationSwitchState);
        reportSupport("hardwareState", DJIRemoteControllerKey.KeyRcHardwareState);
        reportSupport("buttonEventPro", DJIRemoteControllerKey.KeyRcButtonEventPro);
        reportSupport("checkStatus", DJIRemoteControllerKey.KeyRcCheckStatus);
        reportSupport("appWorkStage", DJIRemoteControllerKey.KeyRcAppWorkStage);
        reportSupport("customBtnFunction", DJIRemoteControllerKey.KeyCustomBtnFunction);
        reportSupport("machineMode", DJIRemoteControllerKey.KeyRcMachineMode);
        reportSupport("flightModeString", DJIFlightControllerKey.KeyFlightModeString);
        reportSupport("fcSwitchMode", DJIFlightControllerKey.KeyFCRemoteControllerSwitchMode);
        reportSupport("fcFlightMode", DJIFlightControllerKey.KeyFCFlightMode);
        reportSupport("rcShake", DJIRemoteControllerKey.KeyRcShakeMotor);

        // Everything the class defines, not only the keys listed above: this is the sweep
        // that answers "which keys does this remote have at all", including the ones nothing
        // in the app uses yet. On its own thread - see probeEveryRemoteControllerKey().
        final Thread sweep = new Thread(DjiMsdkBridge::probeEveryRemoteControllerKey,
                "dji-key-sweep");
        sweep.setDaemon(true);
        sweep.start();
    }

    /**
     * Whether the SDK has a handler for a key on this remote at all.
     *
     * <p>Worth asking because "the key never calls back" has two very different causes: the remote
     * does not publish it, or the SDK has nothing behind the name here. This is the same question
     * the direct getValue() answers with REQUEST_HANDLER_NOT_FOUND for the flight-mode switch.
     */
    private static <T> void reportSupport(final String name, DJIKeyInfo<T> info) {
        try {
            final boolean supported = KeyManager.getInstance().isKeySupported(createKeyOf(info));
            Log.i(TAG, "dji: key " + name + (supported ? " is supported" : " is NOT supported")
                    + " on this remote");
        } catch (Throwable t) {
            Log.w(TAG, "dji: could not ask about " + name, t);
        }
    }

    /** One probed key: every callback, initial snapshot included. */
    private static <T> void probe(String name, DJIKeyInfo<T> info) {
        sProbedKeys.add(info);
        try {
            KeyManager.getInstance().listen(KeyTools.createKey(info), PROBE_OWNER,
                    new CommonCallbacks.KeyListener<T>() {
                        @Override
                        public void onValueChange(T oldValue, T newValue) {
                            Log.i(TAG, "dji: probe " + name + " " + oldValue + " -> "
                                    + newValue);
                        }
                    });
        } catch (Throwable t) {
            Log.w(TAG, "dji: probe " + name + " could not listen", t);
        }
    }

    /**
     * Every key {@link DJIRemoteControllerKey} defines, asked once: whether this remote has it,
     * and what the key itself says it is for.
     *
     * <p>The point is the eighty-odd keys nothing here uses yet. "Does this remote have
     * {@code KeyRcUpgradeVoiceEnable}?" cannot be answered by pressing anything, and it is
     * exactly what decides whether a key is worth wiring up. The other half comes from
     * {@link DJIKeyInfo} itself: {@code isCanListen()} false means the key is a set or an
     * action, so it is reported and never subscribed - nothing in this sweep writes to the
     * remote or performs anything on it.
     *
     * <p>Reflected rather than listed: the class has 117 fields today, and a hand-written copy
     * here would be the one place that silently goes stale when the SDK adds one. It runs on
     * its own thread because every {@link KeyManager#isKeySupported} is a call into the SDK,
     * and a hundred of those do not belong on the thread the activity's lifecycle is on.
     */
    private static void probeEveryRemoteControllerKey() {
        final StringBuilder supported = new StringBuilder();
        final StringBuilder missing = new StringBuilder();
        final StringBuilder writeOnly = new StringBuilder();
        final StringBuilder unwatched = new StringBuilder();
        final StringBuilder watched = new StringBuilder();
        int total = 0;
        int found = 0;
        int listening = 0;
        for (java.lang.reflect.Field field : DJIRemoteControllerKey.class.getFields()) {
            if (!java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
            if (!DJIKeyInfo.class.isAssignableFrom(field.getType())) continue;

            final DJIKeyInfo<?> info;
            try {
                final Object value = field.get(null);
                if (!(value instanceof DJIKeyInfo)) continue;
                info = (DJIKeyInfo<?>) value;
            } catch (Throwable t) {
                continue;
            }

            total++;
            if (!supportedKey(info)) {
                appendName(missing, field.getName());
                continue;
            }
            found++;
            appendName(supported, field.getName());

            if (!info.isCanListen()) {
                appendName(writeOnly, field.getName());
                continue;
            }
            // Reading the RC's password out of the remote and into logcat is not a diagnostic.
            if (PASSWORD_KEY.equals(field.getName())) continue;
            if (alreadyListened(info) || sProbedKeys.contains(info)
                    || !worthWatching(field.getName())) {
                appendName(unwatched, field.getName());
                continue;
            }
            probeKey(field.getName(), info);
            appendName(watched, field.getName());
            listening++;
        }

        Log.i(TAG, "dji: key sweep " + found + "/" + total
                + " keys of DJIRemoteControllerKey are supported here");
        Log.i(TAG, "dji: key sweep supported: " + supported);
        Log.i(TAG, "dji: key sweep not supported: " + missing);
        if (writeOnly.length() > 0) {
            Log.i(TAG, "dji: key sweep supported but set/action only, left alone: " + writeOnly);
        }
        if (unwatched.length() > 0) {
            Log.i(TAG, "dji: key sweep supported, not watched (levels, or probed above): "
                    + unwatched);
        }
        Log.i(TAG, "dji: key sweep now listening to " + listening + " more key(s): " + watched);
    }

    /** The one key whose value is a credential rather than a diagnostic. */
    private static final String PASSWORD_KEY = "KeyRcPassword";

    /**
     * Keys the app already listens to at the rate they report - the four stick axes and the two
     * dials. A second listener on those would double every line of a stream that is already
     * counted, and their values are not what a probe is for.
     */
    private static final DJIKeyInfo<?>[] ALREADY_LISTENED = {
            DJIRemoteControllerKey.KeyStickLeftHorizontal,
            DJIRemoteControllerKey.KeyStickLeftVertical,
            DJIRemoteControllerKey.KeyStickRightHorizontal,
            DJIRemoteControllerKey.KeyStickRightVertical,
            DJIRemoteControllerKey.KeyLeftDial,
            DJIRemoteControllerKey.KeyRightDial,
    };

    private static boolean alreadyListened(DJIKeyInfo<?> info) {
        for (DJIKeyInfo<?> listened : ALREADY_LISTENED) {
            if (listened == info) return true;
        }
        return false;
    }

    /** Whether this remote publishes a key at all; false when the question itself fails. */
    private static boolean supportedKey(DJIKeyInfo<?> info) {
        try {
            return KeyManager.getInstance().isKeySupported(createKeyOf(info));
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Keys worth watching for changes during a probe: the ones whose name says they are a
     * control. The rest of the class is levels and one-off messages - serial numbers,
     * calibration results, multi-RC bookkeeping - and a listener on those would fill logcat
     * without answering what the probe asks (which key does pressing this button fire).
     */
    private static boolean worthWatching(String name) {
        return name.endsWith("Down") || name.contains("Button") || name.contains("Switch")
                || name.contains("Wheel") || name.contains("Dial") || name.contains("Stick")
                || name.contains("FiveDimension");
    }

    private static void appendName(StringBuilder sb, String name) {
        if (sb.length() > 0) sb.append(", ");
        sb.append(name);
    }

    /** The sweep reaches the key through reflection, so its type is only known at run time. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void probeKey(String name, DJIKeyInfo info) {
        probe(name, info);
    }

    /**
     * The 5-way switch is reported as a <em>level</em> - which directions are held
     * down right now - rather than as press events, so the native side is only told
     * about the rising edge of each direction.
     */
    private static void listenFiveDimension() {
        try {
            final DJIKey<FiveDimensionPressedStatus> key =
                    KeyTools.createKey(DJIRemoteControllerKey.KeyFiveDimensionPressedStatus);
            KeyManager.getInstance().listen(key, OWNER,
                    new CommonCallbacks.KeyListener<FiveDimensionPressedStatus>() {
                        @Override
                        public void onValueChange(FiveDimensionPressedStatus oldValue,
                                                  FiveDimensionPressedStatus newValue) {
                            Log.i(TAG, "dji: 5-way " + describe(newValue));
                            dispatchFiveDimension(newValue);
                        }
                    });
        } catch (Throwable t) {
            Log.w(TAG, "dji: 5-way listen failed", t);
        }

        // KeyRcHardwareState carries the same struct alongside the C1..C4 flags.
        try {
            final DJIKey<RcCustomButtonHardwareStatus> key =
                    KeyTools.createKey(DJIRemoteControllerKey.KeyRcHardwareState);
            KeyManager.getInstance().listen(key, OWNER,
                    new CommonCallbacks.KeyListener<RcCustomButtonHardwareStatus>() {
                        @Override
                        public void onValueChange(RcCustomButtonHardwareStatus oldValue,
                                                  RcCustomButtonHardwareStatus newValue) {
                            if (newValue == null) {
                                return;
                            }
                            // A level, pushed every few hundred milliseconds even when
                            // nothing is held, so only a change is worth a line. The C1..C4
                            // flags ride along because on some remotes they are the only
                            // place a custom button shows up at all.
                            final String state =
                                    describe(newValue.getFiveDimensionPressStatus())
                                    + " c1=" + newValue.getIsC1Click()
                                    + " c2=" + newValue.getIsC2Click()
                                    + " c3=" + newValue.getIsC3Click()
                                    + " c4=" + newValue.getIsC4Click();
                            synchronized (DjiMsdkBridge.class) {
                                if (state.equals(sLastHardwareState) && !sProbe) {
                                    dispatchFiveDimension(newValue.getFiveDimensionPressStatus());
                                    return;
                                }
                                sLastHardwareState = state;
                            }
                            Log.i(TAG, "dji: rc hardware " + state);
                            // ... and the same four flags as a level, which is the only place
                            // some remotes show a custom button at all: see customButtonLevel.
                            customButtonLevel(SLOT_C1, "C1",
                                    keyDelivering("C1", "C1", true), newValue.getIsC1Click());
                            customButtonLevel(SLOT_C2, "C2",
                                    keyDelivering("C2", "C2", true), newValue.getIsC2Click());
                            customButtonLevel(SLOT_C3, "C3",
                                    keyDelivering("C3", "C3", REMOTE.c3OnSdk),
                                    newValue.getIsC3Click());
                            customButtonLevel(SLOT_ROUND, "round button",
                                    keyDelivering("C4", "round button", SLOT_ROUND >= 0),
                                    newValue.getIsC4Click());
                            dispatchFiveDimension(newValue.getFiveDimensionPressStatus());
                        }
                    });
        } catch (Throwable t) {
            Log.w(TAG, "dji: rc hardware listen failed", t);
        }
    }

    // ------------------------------------------------------- RC buttons -> switches
    //
    // The RC's photo, video and pause buttons reach neither Android's input layer
    // nor KeyRcButtonEventPro: the kernel key codes behind them are eaten by the
    // RC's own dpad service in SystemUI, and the pause button is not even in the
    // kernel input stream (the raw gpio-keys device stays silent for it). The
    // SDK's plain Boolean button keys do work, so SC/SD/SE and SF are driven from those.
    // Indices are the board's switch table, see joystick.cpp requestSwitch(); which of
    // them a given remote's button drives is that remote's row in RcModel.
    //
    // Driving them from the SDK rather than from Android key codes is what makes them
    // keep working while the UI is gone (the app swiped away, RcLinkService still holding
    // the firmware): key events only reach a window that has focus, the SDK's callbacks do
    // not need one. SI is the exception: the R1/R2/R3 buttons are Android key codes F4..F6
    // (see joystick.cpp: kPositionKeys) and KeyRcButtonEventPro never fires on this remote,
    // so SI has no SDK route and stops with the window. SF/SG/SH are on the SDK as C1/C2/C3.
    //
    // Which reader actually delivers a given button differs per reader and per remote: the SDK's
    // keys go silent in waves, the raw reports carry four buttons only, and the remote's own log
    // needs READ_LOGS. That is no longer decided here button by button - every reader feeds the
    // same place (RcButtons), which merges their copies of one press, so no button is left
    // waiting on a single reader that happens to be having a bad day.
    //
    // Measured on the RC: all of them fire. The shutter is the odd one - it reports a press
    // but not its half press, so it drives a switch of its own, see listenShutter().

    static final int SWITCH_C = RcModel.SC;   // video on the Plus family, pause on the Pro family
    static final int SWITCH_D = RcModel.SD;   // pause on the Plus family, video on the Pro family
    static final int SWITCH_E = RcModel.SE;   // photo on the Plus family, round button on the RC Pro
    static final int SWITCH_F = RcModel.SF;   // C1 on the Plus family, the photo switch on the Pro family

    /**
     * The shutter button as a switch (SLOT_PHOTO - SE on one remote, SF on the other, see
     * the slot constants below).
     *
     * The button's two stages cannot be told apart, because only one of them is reported at
     * all: the remote's half press (the focus detent) is in none of the data - MSDK has no
     * key for it, and the remote's input device carries no camera/focus key code either -
     * while a press all the way down shows up as a single Boolean:
     *
     *     KeyShutterButtonDown   false -> true
     *
     * (Measured on the RC: two half presses held for 2 s each produced no callback at all,
     * two full presses produced exactly one each. KeyRCShutterButtonLongPress, the other
     * shutter key MSDK offers, has never fired once here, so there is no hold time to go on
     * either.)
     *
     * What is left is a single "the shutter was pressed" event, so every press steps that
     * switch to the other end: low <-> high. That way each press shows up as a change wherever
     * it was standing, which pressing to the end it already sits at would not. The middle
     * position is where it sits until the first press.
     *
     * The slot is a switch that exists on every card this port boots - SE on the Plus family,
     * SF on the Pro one - so the shutter never needs a switch of its own.
     */
    private static final int SHUTTER_LOW = 1;    // the down end
    private static final int SHUTTER_HIGH = -1;  // the up end

    private static void setShutterPosition(int position) {
        sShutterPosition = position;
        persistSwitch(PREF_PHOTO, position);
        // The letter is derived, not written out: this line used to say "switch E" whatever
        // the remote, which reads as a wrong mapping in the log while the switch it drives is
        // a different one.
        Log.i(TAG, "dji: shutter -> switch " + (char) ('A' + SLOT_PHOTO) + " "
                + (position > 0 ? "low" : "high"));
        nativeOnDjiSwitch(SLOT_PHOTO, position);
    }

    /**
     * One edge of the photo button, from either of the two sources that carry it.
     *
     * <p>Both do: the SDK's {@code KeyShutterButtonDown} and the joystick's raw report (byte
     * 16, bit 0x08). Which one arrives - and in what order - depends on the remote and on the
     * press itself: on the RC Pro the report is the reliable one and the SDK key fires only
     * now and then, while on the RC Plus 2 it is the other way round. A press that both
     * deliver would otherwise step that switch twice and leave it where it started, which is
     * exactly how it looked before this existed (measured: "shutter -> low" 46 ms before
     * "shutter -> high" on one press out of four). One physical press is one step, so the
     * second copy is dropped by {@link RcButtons}, which is where that rule lives now - and
     * because both readers are wired in, this button also works on a remote whose shutter key
     * never answers at all.
     */
    private static void shutterEdge(boolean down, int source) {
        final int what = RcButtons.edge(SLOT_PHOTO, source, down);
        if (what == RcButtons.MERGED) {
            logMerged("photo", source, SLOT_PHOTO);
            return;
        }
        if (what != RcButtons.PRESS) {
            return;
        }
        setShutterPosition(sShutterPosition > 0 ? SHUTTER_HIGH : SHUTTER_LOW);
    }

    /** Last RC hardware state written to the log, so an unchanged level is not logged. */
    private static String sLastHardwareState;

    private static void listenShutter() {
        try {
            final DJIKey<Boolean> key =
                    KeyTools.createKey(DJIRemoteControllerKey.KeyShutterButtonDown);
            KeyManager.getInstance().listen(key, OWNER,
                    new CommonCallbacks.KeyListener<Boolean>() {
                        /** True until the SDK's first callback for this key, which is a snapshot. */
                        private boolean first = true;

                        @Override
                        public void onValueChange(Boolean oldValue, Boolean newValue) {
                            Log.i(TAG, "dji: shutter " + oldValue + " -> " + newValue);
                            if (first) {
                                first = false;
                                return;   // the SDK's initial snapshot, not a release
                            }
                            shutterEdge(Boolean.TRUE.equals(newValue), RcButtons.SOURCE_SDK);
                        }
                    });

            // This slot latches, so a restart brings back the position of the last press; the
            // middle position is where it sits until the first one.
            nativeOnDjiSwitch(SLOT_PHOTO, sShutterPosition);
        } catch (Throwable t) {
            Log.w(TAG, "dji: shutter listen failed", t);
        }
    }

    private static void listenButtonKeys() {
        // The video button latches, like the takeoff button (SA) and the pause button (SD):
        // one press and it stays where it went. Held down it reports a press, nothing more -
        // the SDK has no latched level for it, and the button itself is momentary - so
        // without the toggle there is no level for a model to assign.
        listenToggleSwitch(SLOT_VIDEO, "video", DJIRemoteControllerKey.KeyRecordButtonDown);
        listenShutter();
        // The pause button is a press-only button like the takeoff one, and the model
        // wants a latched level out of it (a channel that stays high until the next
        // press), so it toggles SD instead of being high only while it is held.
        listenToggleSwitch(SLOT_PAUSE, "pause", DJIRemoteControllerKey.KeyPauseButtonDown);
        // C1/C2/C3 are one switch each on the Plus family: C1 -> SF, C2 -> SG, C3 -> SH. They
        // used to pick the three positions of SF; SG and SH came from R1/R2, which now pick
        // SI's positions (see joystick.cpp: kPositionKeys), so both took a button here. SF
        // is on the SDK because only the SDK keeps reporting while the UI is closed (key
        // events need a focused window).
        //
        // The Pro family keeps the C1/C2 -> SG/SH pair it always drove, with C3 on SI. The RC
        // Pro's C3 SDK key is deliberately not listened to (see RcModel.c3OnSdk): the only time
        // it ever fired, it did so in the same millisecond as the return button's raw bit, so a
        // slot for it would move whenever the return key is pressed. The remote's own log still
        // reaches it (see onDpadPress).
        listenToggleSwitch(SLOT_C1, "C1", DJIRemoteControllerKey.KeyCustomButton1Down);
        listenToggleSwitch(SLOT_C2, "C2", DJIRemoteControllerKey.KeyCustomButton2Down);
        if (REMOTE.c3OnSdk) {
            listenToggleSwitch(SLOT_C3, "C3", DJIRemoteControllerKey.KeyCustomButton3Down);
        }
        // The round button beside the screen: where the layout has a switch for it and the
        // remote really has the SDK's C4 key, that key is a third reader for it - the raw
        // report's byte 16 bit 0x01 (see RcRawJoystick) and the remote's own log are the other
        // two, and RcButtons merges their copies of one press. On a remote without the button
        // the support check says so and nothing is installed.
        if (SLOT_ROUND >= 0 && has("C4")) {
            listenToggleSwitch(SLOT_ROUND, "round button",
                    DJIRemoteControllerKey.KeyRCCustomButton4Down);
        }
        listenGoHome();
        listenKeysWithoutSwitch();
    }

    /**
     * The SDK keys this app has nothing to drive, listened to for one reason: a press proves
     * the key works, which is the difference between "the button is dead" and "this app has no
     * switch for it". Only the keys the SDK says this remote has are installed (see
     * probeKeySupport), so a remote without them pays nothing.
     *
     * <p>KeyRCSwitchButtonDown is the best example: DJI documents it as the "shoot photo and
     * record button" (the photo/video mode switch), MSDK 5.3.0 and later - it is a real button
     * on some remotes, and there is no EdgeTX switch that means "switch the camera mode".
     */
    private static void listenKeysWithoutSwitch() {
        unmapped("rcSwitch", DJIRemoteControllerKey.KeyRCSwitchButtonDown);
        unmapped("playback", DJIRemoteControllerKey.KeyRCPlaybackButtonDown);
        unmapped("rightWheel", DJIRemoteControllerKey.KeyRCRightWheelButtonDown);
        unmapped("shutterLongPress", DJIRemoteControllerKey.KeyRCShutterButtonLongPress);
        unmapped("transform", DJIRemoteControllerKey.KeyRCTransformationSwitchState);
        if (SLOT_ROUND < 0) {
            unmapped("C4", DJIRemoteControllerKey.KeyRCCustomButton4Down);
        }
    }

    private static <T> void unmapped(final String name, DJIKeyInfo<T> info) {
        if (!has(name)) {
            return;
        }
        try {
            KeyManager.getInstance().listen(KeyTools.createKey(info), OWNER,
                    new CommonCallbacks.KeyListener<T>() {
                        @Override
                        public void onValueChange(T oldValue, T newValue) {
                            if (newValue == null) {
                                return;   // the SDK has taken the key away, for now
                            }
                            if (newValue instanceof Boolean && !Boolean.TRUE.equals(newValue)) {
                                return;   // the release half of a press-only key
                            }
                            announceUnmapped(name);
                        }
                    });
        } catch (Throwable t) {
            Log.w(TAG, "dji: could not listen to '" + name + "'", t);
        }
    }

    private static final java.util.Set<String> sUnmappedSeen = new java.util.HashSet<>();

    private static void announceUnmapped(String name) {
        synchronized (DjiMsdkBridge.class) {
            if (sUnmappedSeen.add(name)) {
                Log.i(TAG, "dji: '" + name + "' fired - this remote has that key and the app has "
                        + "no EdgeTX switch for it yet (see RcModel)");
            }
        }
    }

    /**
     * How close two reports of the go-home button may be and still be one physical press.
     *
     * <p>On a remote that registers with the SDK, this button is read twice: the SDK's
     * {@code KeyGoHomeButtonDown} and DJI's protocol stream both carry it, a few milliseconds
     * apart. The trim gesture counts the presses, so a copy that got through turned two clicks
     * into four - and four or more is the one count the trim mode ignores - which is what made
     * the double/triple click work only when one of the two readers happened to be silent.
     * {@link RcButtons} merges the other buttons over the same 120 ms for the same reason.
     */
    private static final long GO_HOME_MERGE_MS = 120;

    /** When the last go-home press was counted, 0 while none has been. */
    private static long sGoHomePressAt;

    /**
     * One press of the go-home / H button, however many readers saw it.
     *
     * @return true when this is the press that counts, false for another reader's copy of it.
     */
    private static boolean goHomePress() {
        final long now = SystemClock.uptimeMillis();
        synchronized (DjiMsdkBridge.class) {
            if (sGoHomePressAt != 0 && now - sGoHomePressAt < GO_HOME_MERGE_MS) {
                return false;
            }
            sGoHomePressAt = now;
            return true;
        }
    }

    /**
     * The go-home button, which is two different things depending on the remote.
     *
     * <p>On the RC Plus 2 it is the H button, which is not a switch of its own: pressing it one,
     * two or three times tells the 5-way what to trim, so only the presses are forwarded. Holding
     * it, on the other hand, is that remote's stand-in for a long press of the return button - see
     * {@link #HOLD_FOR_EXIT_MS}.
     *
     * <p>On the RC Pro and the RC Pro 2 it is the landing / return-to-home button, and it is a
     * switch: the user drives SA with it, so neither of the two above applies there
     * ({@link RcModel#goHomeLands}). Both are left off there on purpose - the trim count would
     * put the 5-way into a trim mode after two presses of a switch the user toggles freely, and
     * a slightly slow press of it would close the page (or kill a running Lua script) as a
     * "long press of the return key". The long press is not needed on the RC Pro either: its
     * return button really is in the joystick's raw reports (see RcRawJoystick), so holding it
     * gives EdgeTX a genuine long press rather than the 8 ms tap the RC Plus 2's input stack
     * flattens it to.
     *
     * <p>Where it is the trim modifier, the SDK and DJI's protocol stream both report its
     * presses; {@link #goHomePress()} is what keeps one physical click from being counted twice.
     */
    private static void listenGoHome() {
        try {
            final DJIKey<Boolean> key =
                    KeyTools.createKey(DJIRemoteControllerKey.KeyGoHomeButtonDown);
            KeyManager.getInstance().listen(key, OWNER,
                    new CommonCallbacks.KeyListener<Boolean>() {
                        private long pressedAt;

                        @Override
                        public void onValueChange(Boolean oldValue, Boolean newValue) {
                            if (newValue != null && newValue &&
                                (oldValue == null || !oldValue)) {
                                pressedAt = System.currentTimeMillis();
                                Log.i(TAG, "dji: go-home pressed");
                                // Where this button IS the landing switch, two readers report
                                // it that are not copies of each other: the SDK here, and the
                                // remote's own log as ACTION_KEY_GOHOME (see onDpadPress). They
                                // used to be exclusive - the log while it was being read, this
                                // branch otherwise - which left the switch depending on
                                // READ_LOGS, a hand grant a reinstall takes away. Both go into
                                // RcButtons now and it merges them, so the switch moves once
                                // whichever reader saw the press. The trim gesture is not wanted
                                // there: SA is a switch the user toggles freely, and on the RC
                                // Pro the return button carries that gesture instead (see
                                // joystick.cpp: handle_exit_click).
                                if (REMOTE.goHomeLands) {
                                    buttonEdge(SW_SA, "landing", RcButtons.SOURCE_SDK, true);
                                    return;
                                }
                                if (goHomePress()) {
                                    nativeOnDjiGoHome();
                                }
                                return;
                            }

                            if (oldValue == null || !Boolean.TRUE.equals(oldValue) ||
                                pressedAt == 0) {
                                return;
                            }

                            // This button does report its release, and with the real
                            // duration: measured on the remote, a tap is 99-110 ms and a
                            // hold 1160-2053 ms. That makes it the one input a long press
                            // can be built from, because the return button itself arrives as
                            // an 8 ms tap however long it is held.
                            final long held = System.currentTimeMillis() - pressedAt;
                            pressedAt = 0;
                            Log.i(TAG, "dji: go-home released after " + held + " ms");
                            if (REMOTE.goHomeLands) {
                                // The landing button has a job of its own there (see above), but
                                // its readers still have to be told the press is over, or the
                                // next one would be taken for a copy of this one.
                                buttonEdge(SW_SA, "landing", RcButtons.SOURCE_SDK, false);
                                return;
                            }
                            if (held >= HOLD_FOR_EXIT_MS) {
                                try {
                                    nativeOnDjiGoHomeHeld();
                                } catch (Throwable t) {
                                    Log.w(TAG, "dji: could not send the long press", t);
                                }
                            }
                        }
                    });
        } catch (Throwable t) {
            Log.w(TAG, "dji: go-home listen failed", t);
        }
    }

    /**
     * How long the RC Plus 2's H button has to be held to count as a long press of the return
     * key. Above the 99-110 ms a tap takes and below the 1.1 s a deliberate hold takes, so the
     * two cannot be confused; EdgeTX itself calls anything over ~320 ms a long press.
     *
     * <p>Not used where this button is the landing switch instead - see
     * {@link #listenGoHome}.
     */
    private static final long HOLD_FOR_EXIT_MS = 600;

    /** The H button was held: joystick.cpp turns that into a long press of the return key. */
    static native void nativeOnDjiGoHomeHeld();

    static final int STICK_LEFT_H = 0;
    static final int STICK_LEFT_V = 1;
    static final int STICK_RIGHT_H = 2;
    static final int STICK_RIGHT_V = 3;

    private static final java.util.Set<String> sAnnounced = new java.util.HashSet<>();
    /**
     * The RC's L1/L2/L3/R1/R2/R3 buttons are NOT here: they arrive as Android key
     * codes F1..F6 and are turned into EdgeTX switches in joystick.cpp.
     *
     * The SDK's own boolean button keys are what the rest of the mappings above use
     * (KeyRecordButtonDown, KeyShutterButtonDown, KeyCustomButton1...3Down,
     * KeyPauseButtonDown): they all fire on this remote, unlike KeyRcButtonEventPro,
     * which never does.
     */

    /** One log line per control, the first time it reports. */
    private static void announce(String what) {
        synchronized (DjiMsdkBridge.class) {
            if (sAnnounced.add(what)) {
                Log.i(TAG, "dji: " + what + " active");
            }
        }
    }

    /** The four stick axes, the only source for the RC's sticks. */
    private static void listenSticks() {
        listenStick(STICK_LEFT_H, DJIRemoteControllerKey.KeyStickLeftHorizontal);
        listenStick(STICK_LEFT_V, DJIRemoteControllerKey.KeyStickLeftVertical);
        listenStick(STICK_RIGHT_H, DJIRemoteControllerKey.KeyStickRightHorizontal);
        listenStick(STICK_RIGHT_V, DJIRemoteControllerKey.KeyStickRightVertical);
    }

    private static void listenStick(final int axis, DJIKeyInfo<Integer> info) {
        try {
            final DJIKey<Integer> key = KeyTools.createKey(info);
            KeyManager.getInstance().listen(key, OWNER,
                    new CommonCallbacks.KeyListener<Integer>() {
                        @Override
                        public void onValueChange(Integer oldValue, Integer newValue) {
                            if (newValue == null) {
                                return;
                            }
                            announce("sticks");
                            dispatchStick(axis, newValue);
                        }
                    });
        } catch (Throwable t) {
            Log.w(TAG, "dji: stick listen failed for axis " + axis, t);
        }
    }

    /** Indices in the board's switch table (tx16smk3.json): 0 = SA, 1 = SB, 7 = SH, 9 = SJ. */
    static final int SW_SA = RcModel.SA;
    static final int SW_SB = RcModel.SB;
    static final int SW_SH = RcModel.SH;

    /** SG and SH, which the RC Plus family takes from C2/C3, see listenButtonKeys(). */
    static final int SW_SG = RcModel.SG;

    /** SI - the R1/R2/R3 keys pick its position; the Pro family's C3 drives it. */
    static final int SW_SI = RcModel.SI;

    /**
     * Which switch each of these controls drives on <em>this</em> remote.
     *
     * <p>A button is the same button on every remote; the switch it lands on is not, and neither
     * is the reader that delivers it. All of that - the slots below, whether the SDK's C3 key is
     * listened to, whether the remote's own log may move a switch, and what the go-home button
     * is - belongs to this remote's row in {@link RcModel}. Nothing here is decided per remote
     * any more, so a remote that is not in that table gets a layout it can be compared against
     * instead of a branch that was never written for it.
     */
    private static final RcModel REMOTE = RcModel.CURRENT;
    private static final int SLOT_VIDEO = REMOTE.video;
    private static final int SLOT_PAUSE = REMOTE.pause;
    private static final int SLOT_C1 = REMOTE.c1;
    private static final int SLOT_C2 = REMOTE.c2;
    private static final int SLOT_C3 = REMOTE.c3;

    /** Where the photo button lands. */
    private static final int SLOT_PHOTO = REMOTE.photo;

    /** Where the round button beside the screen lands, -1 on a remote that has none. */
    private static final int SLOT_ROUND = REMOTE.round;

    /**
     * The takeoff button and the flight-mode switch.
     *
     * The takeoff button latches in hardware and has its own red/green LED (red = low,
     * green = high), but the SDK only reports the moment it is pressed: a ~200 ms
     * false -> true -> false pulse on KeyRCAuthLedButtonDown, never the latched level.
     * Mirroring the value therefore never moves the switch, so each press toggles
     * instead - one press high, the next low, which is exactly what the hardware does.
     *
     * KeyRCTransformationSwitchState is deliberately not listened to: the RC Plus 2
     * does not have that switch and the key never fires on it.
     */
    private static void listenSwitches() {
        listenToggleSwitch(SW_SA, "takeoff", DJIRemoteControllerKey.KeyRCAuthLedButtonDown);
        listenEnumSwitch(SW_SB, "flightMode", DJIRemoteControllerKey.KeyFlightModeSwitchState);
        // The same switch again, under the name the remote publishes more willingly: measured on
        // the RC Pro, KeySoftSwitchMode delivered nothing (not even an initial snapshot), so the
        // physical flight-mode key above is its only measured source. Keep this listener for
        // other remotes that publish the soft-switch key; repeated positions are de-duplicated.
        listenEnumSwitch(SW_SB, "softSwitchMode", DJIRemoteControllerKey.KeySoftSwitchMode);
    }

    /**
     * The two states a press-only button toggles between, as EdgeTX switch positions.
     * The takeoff button powers up low with a red LED, and that low state is the
     * switch's down position, so the arrow points up whenever the LED is green.
     */
    private static final int SWITCH_LOW = 1;
    private static final int SWITCH_HIGH = -1;

    /**
     * Latched state of each button that only reports presses, as EdgeTX sees it: one
     * SDK press pulse maps to exactly one toggle, so this has to track it here.
     */
    static final int SWITCH_COUNT = 10;   // SA..SJ
    private static final boolean[] sToggleHigh = initialToggleStates();

    private static boolean[] initialToggleStates() {
        final boolean[] states = new boolean[SWITCH_COUNT];
        // The firmware resets every switch to "up" on boot, and these five are software
        // latches: starting high makes their first press move them visibly. SA, SC and SD
        // stay low because their buttons power up in the low position (the takeoff button's
        // red LED says so).
        states[SWITCH_E] = true;   // SE: photo (Plus family), round button (RC Pro)
        states[SWITCH_F] = true;   // SF: C1 on the RC Plus 2
        states[SW_SG] = true;
        states[SW_SH] = true;
        states[SW_SI] = true;
        return states;
    }

    /**
     * One press or one release of a switch-driving button, from whichever reader saw it: the
     * press moves the switch, the release only closes it, and a copy of a press that another
     * reader has already counted moves nothing.
     *
     * <p>Which readers see which buttons, how far apart their copies of one press arrive, and
     * why they are merged rather than outvoted is {@link RcButtons}' business - this is only the
     * last step of it, shared by every reader so no button can be left depending on one of them.
     */
    private static void buttonEdge(int index, String label, int source, boolean down) {
        final int what = RcButtons.edge(index, source, down);
        if (what == RcButtons.PRESS) {
            toggleSwitch(index, label, source);
        } else if (what == RcButtons.MERGED) {
            logMerged(label, source, index);
        }
    }

    /**
     * Two readers saw the same physical press. Worth a line every time: it is what says both are
     * alive for that button, which is the question behind every "this switch only works
     * sometimes" report - and it is also what proves one press is still only one movement.
     */
    private static void logMerged(String label, int source, int index) {
        Log.i(TAG, "dji: " + label + " press came from " + RcButtons.sourceName(source)
                + " as well, merged with the " + RcButtons.sourceName(RcButtons.pressSource(index))
                + " one");
    }

    // ------------------------------------------------- C1..C4, the second readers --
    //
    // KeyCustomButton1..3Down (and KeyRCCustomButton4Down for the round button) are the exact
    // readers: one callback per edge, at the moment of the press. They are not always there,
    // though - the SDK drops its keys to null in waves, and on some remotes the key for a
    // button never answers at all - and for C1..C3, pause and takeoff there is then no other
    // reader but the remote's log, which needs READ_LOGS. The SDK has two more places the same
    // four buttons show up, and MSDK names both for exactly this:
    //
    //     KeyRcButtonEventPro  RcCustomButtonEvent.isC1Click .. isC4Click   one event per press
    //     KeyRcHardwareState   RcCustomButtonHardwareStatus.isC1Click ..     a level, pushed
    //                                                                      every few hundred ms
    //
    // Both are used only while the Boolean key is not delivering (see keyDelivering): when
    // it is, it is both faster and exact, and a copy from these would be that same press counted
    // twice - which is the one thing RcButtons exists to prevent.

    /** Last level seen for each switch in KeyRcHardwareState, so only a change is an edge. */
    private static final boolean[] sHardwareHeld = new boolean[SWITCH_COUNT];

    /**
     * Whether this remote's own Boolean key for a button is delivering right now: it exists
     * here, this app listens to it, and it is not in one of the SDK's silent waves.
     *
     * @param sdkKey  the key's name in the support matrix (see probeKeySupport)
     * @param watched the name the listener reports its silences under; the round button's
     *                listener calls itself "round button", its key is "C4"
     * @param listened false for a key this app deliberately does not subscribe to - the RC Pro's
     *                C3, which fires whenever the return button is pressed (RcModel.c3OnSdk)
     */
    private static boolean keyDelivering(String sdkKey, String watched, boolean listened) {
        return listened && has(sdkKey) && !SILENT_SINCE.containsKey(watched);
    }

    /**
     * One press of C1..C4 from {@code KeyRcButtonEventPro} - an event, with no release behind
     * it, so it is merged the way the remote's own log is (see RcButtons.tap).
     */
    private static void customButtonPress(int index, String label, boolean primaryDelivering,
                                          Integer clicked) {
        if (index < 0 || clicked == null || clicked == 0 || primaryDelivering) {
            return;
        }
        if (RcButtons.tap(index, RcButtons.SOURCE_EVENT) != RcButtons.PRESS) {
            logMerged(label, RcButtons.SOURCE_EVENT, index);
            return;
        }
        Log.i(TAG, "dji: " + label + " from the button event - its own SDK key is not "
                + "delivering on this remote");
        toggleSwitch(index, label, RcButtons.SOURCE_EVENT);
    }

    /**
     * One level change of C1..C4 from {@code KeyRcHardwareState}, the SDK's periodic push. A
     * level rather than an event, so the press steps the switch and the release is passed on to
     * close it; RcButtons gives this reader the wider merge window it needs.
     */
    private static void customButtonLevel(int index, String label, boolean primaryDelivering,
                                          Boolean clicked) {
        if (index < 0) {
            return;
        }
        final boolean down = Boolean.TRUE.equals(clicked);
        final boolean changed;
        synchronized (DjiMsdkBridge.class) {
            changed = sHardwareHeld[index] != down;
            sHardwareHeld[index] = down;
        }
        if (!changed || primaryDelivering) {
            return;
        }
        buttonEdge(index, label, RcButtons.SOURCE_HW, down);
    }

    /**
     * Position of the photo switch (SE) from the last press, which is also where a
     * restart picks it up again (see {@link #restoreLatchedSwitches}).
     */
    private static int sShutterPosition = 0;

    /** Where the latching switch positions are kept between runs. */
    private static final String PREFS = "link";
    private static final String PREF_TAKEOFF = "switchSA";
    private static final String PREF_VIDEO = "switchSC";
    private static final String PREF_PAUSE = "switchSD";
    private static final String PREF_PHOTO = "switchSE";
    private static final String PREF_SG = "switchSG";
    private static final String PREF_SH = "switchSH";
    private static final String PREF_SF = "switchSF";

    private static SharedPreferences sPrefs;

    /**
     * Picks up the positions the latching switches had when the app last ran.
     *
     * <p>The takeoff, video and pause buttons latch in the remote's own hardware, and the SDK
     * only ever reports a press, never the latched level - so those positions are remembered
     * here and handed back on the next start, remote reboot included: the model sees the
     * settings it was left with, and the next press puts the button and the switch back in
     * step.
     *
     * <p>SF, SG and SH need to be restored here because the SDK registration pushes their
     * state at startup, and C1/C2/C3 drive them from this side. The photo slot (SE on the RC
     * Plus 2, SF on the Pro family) is pushed at startup the same way. The remaining switches are
     * restored by joystick.cpp alone: nothing here sends them without a press, and
     * {@link #toggleSwitch} reads the real position before it flips one.
     *
     * <p>This runs from Application.onCreate, early enough to beat the SDK's registration,
     * whereas the native side only learns its directory once RcLinkService starts the link.
     */
    private static void restoreLatchedSwitches() {
        final SharedPreferences prefs = sPrefs;
        if (prefs == null) {
            Log.w(TAG, "dji: no preferences, the switches start from their power-on state");
            return;
        }

        final int takeoff = prefs.getInt(PREF_TAKEOFF, 0);
        if (takeoff != 0) sToggleHigh[SW_SA] = (takeoff == SWITCH_HIGH);

        final int video = prefs.getInt(PREF_VIDEO, 0);
        if (video != 0) sToggleHigh[SLOT_VIDEO] = (video == SWITCH_HIGH);

        final int pause = prefs.getInt(PREF_PAUSE, 0);
        if (pause != 0) sToggleHigh[SLOT_PAUSE] = (pause == SWITCH_HIGH);

        final int photo = prefs.getInt(PREF_PHOTO, 0);
        if (photo != 0) sShutterPosition = photo;

        final int sg = prefs.getInt(PREF_SG, 0);
        if (sg != 0) sToggleHigh[SW_SG] = (sg == SWITCH_HIGH);

        final int sh = prefs.getInt(PREF_SH, 0);
        if (sh != 0) sToggleHigh[SW_SH] = (sh == SWITCH_HIGH);

        final int sf = prefs.getInt(PREF_SF, 0);
        if (sf != 0) sToggleHigh[SWITCH_F] = (sf == SWITCH_HIGH);

        Log.i(TAG, "dji: switches carried over - takeoff "
                + (sToggleHigh[SW_SA] ? "high" : "low") + ", video "
                + (sToggleHigh[SLOT_VIDEO] ? "high" : "low") + ", pause "
                + (sToggleHigh[SLOT_PAUSE] ? "high" : "low") + ", photo " + sShutterPosition
                + ", SF " + (sToggleHigh[SWITCH_F] ? "high" : "low")
                + ", SG " + (sToggleHigh[SW_SG] ? "high" : "low")
                + ", SH " + (sToggleHigh[SW_SH] ? "high" : "low"));
    }

    /** Remembers one of the latching positions for the next run. */
    private static void persistSwitch(String key, int position) {
        final SharedPreferences prefs = sPrefs;
        if (prefs == null) return;
        prefs.edit().putInt(key, position).apply();
    }

    /**
     * A button reporting only its press, driving a two-position EdgeTX switch: the
     * takeoff button (SA), the video button (SC) and the pause button (SD) all work this way.
     *
     * The first callback is the initial snapshot rather than a press, and the SDK also
     * reports the release half of the pulse, so only a press is acted on.
     *
     * <p>Both positions are remembered across a restart (see
     * {@link #restoreLatchedSwitches}), with one caveat that cannot be designed away: a press
     * <em>toggles</em> the remote's own latch and this level together, so the two only stay in
     * step while they started in step. A press made while the app was dead - the remote's
     * latch moving on its own - leaves them permanently inverted, and nothing here can tell:
     * the SDK never reports the latched level (the initial snapshot logged below is what would
     * settle that). Starting from "low" instead is wrong in the far more common case where the
     * latch simply stayed where it was.
     *
     * <p>Whether the remote's latch can be read at all is still open, and the snapshot log
     * line below is what would answer it: if the SDK reports the latched level in the first
     * callback rather than a plain {@code false}, that value is the right starting point and
     * the toggling stops being a guess.
     */
    private static void listenToggleSwitch(final int index, final String label,
                                           DJIKeyInfo<Boolean> info) {
        try {
            final DJIKey<Boolean> key = KeyTools.createKey(info);
            final CommonCallbacks.KeyListener<Boolean> listener =
                    new CommonCallbacks.KeyListener<Boolean>() {
                        /** True until the SDK's first callback for this key, which is a snapshot. */
                        private boolean first = true;

                        @Override
                        public void onValueChange(Boolean oldValue, Boolean newValue) {
                            noteKeyValue(label, newValue);
                            if (newValue != null && "takeoff".equals(label)) {
                                // The remote's own key for the takeoff button is a reader this
                                // remote really has: whoever else reports the button (the action
                                // event - see takeoffFromAction) then stands aside instead of
                                // counting the same press a second time.
                                sTakeoffKeyAlive = true;
                            }
                            if (first) {
                                // The SDK usually opens a subscription with the cached value -
                                // see the note above. Logged, but not acted on by itself: the
                                // edge test below decides, so a snapshot of "not pressed" does
                                // nothing while one of "pressed" counts, and a key that has no
                                // cached value to deliver at all does not lose its first press
                                // as the snapshot it never was.
                                first = false;
                                Log.i(TAG, "dji: " + label + " initial snapshot " + newValue);
                            }
                            // The edge is a change to "pressed", not "the first callback after
                            // the snapshot": a key that never pushes a snapshot used to have its
                            // very first press swallowed as one - which is what a takeoff button
                            // that does nothing on the RC Plus looks like. A null oldValue comes
                            // back after a silent wave (the key was dropped and re-delivered), and
                            // a press there is still a press. A null newValue is a release, which
                            // this reader ignores anyway.
                            if (Boolean.TRUE.equals(newValue)) {
                                if (!Boolean.TRUE.equals(oldValue)) {
                                    buttonEdge(index, label, RcButtons.SOURCE_SDK, true);
                                }
                            } else if (oldValue != null) {
                                buttonEdge(index, label, RcButtons.SOURCE_SDK, false);
                            }
                        }
                    };
            KeyManager.getInstance().listen(key, OWNER, listener);
            dispatchToggle(index, sToggleHigh[index]);
        } catch (Throwable t) {
            Log.w(TAG, "dji: " + label + " listen failed", t);
        }
    }

    /**
     * The button-action half of {@code KeyRcButtonEventPro}, said once per distinct value.
     *
     * <p>For a button whose Boolean key, Android key code and name in the remote's own log are
     * all missing - the RC Plus's takeoff button is exactly that - this is the last channel that
     * could carry it, and a log line is no use on a remote without adb. The name and the number
     * a press reports are what the mapping needs, so both go on the screen.
     */
    private static void announceButtonAction(RcButtonAction value, Integer raw) {
        if (value == null && (raw == null || raw == 0)) {
            return;
        }
        final String what = String.valueOf(value) + " action=" + raw;
        synchronized (DjiMsdkBridge.class) {
            if (!sActionsAnnounced.add(what)) {
                return;
            }
        }
        Log.i(TAG, "dji: the button event names " + what);
    }

    /** Distinct button actions already said, so one press says one thing. */
    private static final java.util.Set<String> sActionsAnnounced = new java.util.HashSet<>();

    /**
     * One press of the takeoff button seen through the SDK's cached value - see the poll in
     * {@link #pollLoop}. The cache says "pressed" now and "not pressed" again a moment later;
     * only the first half is acted on, as a tap with no release behind it (the same shape the
     * remote's own log has), so a value that sticks at "pressed" costs one toggle rather than a
     * switch that stays down - and a copy of the very same press arriving from the listener is
     * merged instead of toggling SA twice.
     */
    private static void takeoffPressed(int source, String how) {
        if (RcButtons.tap(SW_SA, source) != RcButtons.PRESS) {
            return;
        }
        Log.i(TAG, "dji: takeoff pressed (seen by the " + how + ")");
        toggleSwitch(SW_SA, "takeoff", source);
    }

    /**
     * True once the SDK has delivered any value for the takeoff button's own key
     * ({@code KeyRCAuthLedButtonDown}), the snapshot it opens a subscription with included.
     * False all the way through on a remote that does not publish that key at all - the RC Plus
     * has no such key in its product capability list - which is what makes
     * {@link #takeoffFromAction} its reader there.
     */
    private static volatile boolean sTakeoffKeyAlive;

    /**
     * The takeoff / landing button as the SDK's button-action event reports it: the event names
     * the action a button was pressed for, and the takeoff button's action is
     * {@code ONEKEYTAKEOFFLANDING}.
     *
     * <p>This is the reader for the RC Plus. Its SDK publishes no {@code KeyRCAuthLedButtonDown}
     * at all (its product capability list has no such key), so the listener there never fires -
     * and this is the one remaining path that needs neither the remote's own log
     * ({@code READ_LOGS}) nor a cached value the SDK never fills in. On the RC Plus 2, where
     * that key is the reader, this copy stands aside from the moment the key first answers,
     * rather than relying on the merge window alone.
     *
     * <p>Merged like the remote's log and the polled cache are, so a press two readers saw is
     * still one movement of SA, and only where SA <em>is</em> the takeoff button (the Pro family
     * drives SA from the go-home button, see {@link RcModel#goHomeLands}).
     */
    private static void takeoffFromAction(RcButtonAction action) {
        if (action != RcButtonAction.ONEKEYTAKEOFFLANDING || REMOTE.goHomeLands) {
            return;
        }
        // The remote's own key is the better reader where it works: one callback per edge and
        // no guessing. This copy is taken over only while that key has never answered at all
        // (the RC Plus) or is in one of the SDK's silent waves.
        if (sTakeoffKeyAlive && keyDelivering("takeoff", "takeoff", true)) {
            return;
        }
        if (RcButtons.tap(SW_SA, RcButtons.SOURCE_EVENT) != RcButtons.PRESS) {
            logMerged("takeoff", RcButtons.SOURCE_EVENT, SW_SA);
            return;
        }
        Log.i(TAG, "dji: takeoff from the button-action event - the remote's own key for that "
                + "button is not delivering");
        toggleSwitch(SW_SA, "takeoff", RcButtons.SOURCE_EVENT);
    }

    /**
     * One press of a switch-driving button: the latched level flips and goes out. Called by
     * {@link #buttonEdge} for every reader, and the source only ever appears in the log line -
     * which reader it was is exactly what a "this switch works only sometimes" report needs.
     */
    private static void toggleSwitch(final int index, final String label, final int source) {
        final boolean high;
        synchronized (DjiMsdkBridge.class) {
            // Flip from where the switch really is. SI is moved by the R1/R2/R3 keys in
            // joystick.cpp, and a restart restores saved positions, so the copy kept here can
            // be stale; 0 means joystick.cpp has not seen the switch yet.
            int current = 0;
            try {
                current = nativeSwitchState(index);
            } catch (Throwable t) {
                Log.w(TAG, "dji: could not read switch " + index + " state", t);
            }
            high = current != 0 ? current > 0 : !sToggleHigh[index];
            sToggleHigh[index] = high;
        }
        Log.i(TAG, "dji: switch " + index + " (" + label + ") -> "
                + (high ? "high" : "low") + " [from " + RcButtons.sourceName(source) + "]");
        dispatchToggle(index, high);
    }

    private static void dispatchToggle(int index, boolean high) {
        if (index == SW_SA) {
            persistSwitch(PREF_TAKEOFF, high ? SWITCH_HIGH : SWITCH_LOW);
        } else if (index == SLOT_VIDEO) {
            persistSwitch(PREF_VIDEO, high ? SWITCH_HIGH : SWITCH_LOW);
        } else if (index == SLOT_PAUSE) {
            persistSwitch(PREF_PAUSE, high ? SWITCH_HIGH : SWITCH_LOW);
        } else if (index == SWITCH_F) {
            persistSwitch(PREF_SF, high ? SWITCH_HIGH : SWITCH_LOW);
        } else if (index == SW_SG) {
            persistSwitch(PREF_SG, high ? SWITCH_HIGH : SWITCH_LOW);
        } else if (index == SW_SH) {
            persistSwitch(PREF_SH, high ? SWITCH_HIGH : SWITCH_LOW);
        }

        try {
            nativeOnDjiSwitch(index, high ? SWITCH_HIGH : SWITCH_LOW);
        } catch (Throwable t) {
            Log.w(TAG, "dji: switch " + index + " dispatch failed", t);
        }
    }

    /**
     * The RC's own battery as the SDK sees it. Only a cross-check: it carries a percentage
     * but no charging state, so RcBattery (Android's BatteryManager) is the source of
     * truth. Logging both makes it obvious if they ever disagree.
     */
    private static void listenBattery() {
        try {
            final DJIKey<BatteryInfo> key =
                    KeyTools.createKey(DJIRemoteControllerKey.KeyBatteryInfo);
            KeyManager.getInstance().listen(key, OWNER,
                    new CommonCallbacks.KeyListener<BatteryInfo>() {
                        @Override
                        public void onValueChange(BatteryInfo oldValue, BatteryInfo newValue) {
                            if (newValue == null) {
                                return;
                            }
                            Log.i(TAG, "dji: rc battery " + newValue.getBatteryPercent() + "%, "
                                    + "power=" + newValue.getBatteryPower()
                                    + ", enabled=" + newValue.getEnabled());
                        }
                    });
        } catch (Throwable t) {
            Log.w(TAG, "dji: battery listen failed", t);
        }
    }

    // ---------------------------------------------------- EdgeTX's haptics -> the RC's motor ---
    //
    // EdgeTX decides when to buzz (its own Haptic setting and the model's alarms) and the
    // simulator counts each event; the remote's motor is what can actually be felt. On an RC Pro
    // the motor is Android's to drive: the SDK's KeyRcShakeMotor has no handler there at all
    // (measured: REQUEST_HANDLER_NOT_FOUND, REMOTECONTROLLER.RcShakeMotor:-1), while the same
    // motor answers the device's own vibrator (dumpsys vibrator shows it being driven), so the
    // vibration is asked for directly - which needs no adb grant, only VIBRATE. The SDK call is
    // kept as the fallback for a remote whose motor only answers the SDK.
    //
    // Only events turn into a buzz - a continuous vibration is not something a haptic queue can
    // follow - and they are rate-limited, because a burst of alarms would otherwise be a queue of
    // buzzes the motor cannot keep up with.

    /**
     * How many haptic events the firmware has raised so far, counted by radio/src/haptic.cpp.
     */
    static native int nativeHapticEvents();

    private static final long HAPTIC_POLL_MS = 50;
    /** Long enough to be felt, short enough that a burst of them stays separate. */
    private static final long HAPTIC_BUZZ_MS = 60;
    /** Leave the motor time to finish before the next one. */
    private static final long HAPTIC_MIN_GAP_MS = 150;

    /** The remote's own motor, as the device sees it (null on anything without one). */
    private static Vibrator sVibrator;

    private static long sHapticSeen;
    private static long sLastShakeAt;
    private static long sShakes;

    /**
     * Watches the firmware's haptic counter. A poll rather than a callback because that is what
     * the counter is for (the WASM build reads it the same way, every 50 ms), and it has to keep
     * running after the UI is closed, which the main looper does while the link service holds the
     * process.
     */
    private static void startHapticPolling() {
        final Handler handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                pollHaptics();
                handler.postDelayed(this, HAPTIC_POLL_MS);
            }
        }, HAPTIC_POLL_MS);
    }

    private static void pollHaptics() {
        try {
            final long events = nativeHapticEvents();
            if (events == sHapticSeen) {
                return;
            }
            if (events < sHapticSeen) {
                sHapticSeen = events;   // the firmware was restarted, not another event
                return;
            }
            sHapticSeen = events;

            final long now = System.currentTimeMillis();
            if (now - sLastShakeAt < HAPTIC_MIN_GAP_MS) {
                return;   // still shaking: one event is enough for a burst
            }
            sLastShakeAt = now;
            shakeRemote();
        } catch (Throwable t) {
            Log.w(TAG, "dji: haptic poll failed", t);
        }
    }

    /** One buzz of the remote's motor, through the device's vibrator where there is one. */
    private static void shakeRemote() {
        if (sVibrator != null && sVibrator.hasVibrator()) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    sVibrator.vibrate(VibrationEffect.createOneShot(HAPTIC_BUZZ_MS,
                            VibrationEffect.DEFAULT_AMPLITUDE));
                } else {
                    sVibrator.vibrate(HAPTIC_BUZZ_MS);
                }
                sShakes++;
                if (sShakes <= 3 || sShakes % 20 == 0) {
                    Log.i(TAG, "dji: haptic -> the remote buzzes (" + sShakes + ")");
                }
                return;
            } catch (Throwable t) {
                Log.w(TAG, "dji: could not buzz the remote", t);
            }
        }

        if (REMOTE.packetOnly) {
            return;   // no SDK is registered on this remote, so there is no key to ask
        }

        try {
            final DJIKey.ActionKey<EmptyMsg, EmptyMsg> key =
                    KeyTools.createKey(DJIRemoteControllerKey.KeyRcShakeMotor);
            KeyManager.getInstance().performAction(key, new EmptyMsg(),
                    new CommonCallbacks.CompletionCallbackWithParam<EmptyMsg>() {
                        @Override
                        public void onSuccess(EmptyMsg result) {
                            sShakes++;
                            if (sShakes <= 3 || sShakes % 20 == 0) {
                                Log.i(TAG, "dji: haptic -> remote shake " + sShakes);
                            }
                        }

                        @Override
                        public void onFailure(IDJIError error) {
                            Log.w(TAG, "dji: could not shake the remote: " + error);
                        }
                    });
        } catch (Throwable t) {
            Log.w(TAG, "dji: could not shake the remote", t);
        }
    }

    /**
     * The aircraft's real arm state, as opposed to the button's latch.
     *
     * KeyAreMotorsOn is an input rather than a way to light anything - listening to it
     * cannot colour an LED by itself - but it is the honest source of truth for what the
     * remote is really doing, and it is what the arm indicator should be driven from.
     * It only ever reports while an aircraft is connected.
     */
    private static void listenArmState() {
        try {
            final DJIKey<Boolean> key =
                    KeyTools.createKey(DJIFlightControllerKey.KeyAreMotorsOn);
            KeyManager.getInstance().listen(key, OWNER,
                    new CommonCallbacks.KeyListener<Boolean>() {
                        @Override
                        public void onValueChange(Boolean oldValue, Boolean newValue) {
                            if (newValue == null) {
                                return;
                            }
                            Log.i(TAG, "dji: motors " + oldValue + " -> " + newValue);
                            announce("motor state");
                            // The one lamp this app can reach is not the one on the arm
                            // button, but it is a real lamp, so it follows the arm state.
                            RcLed.setColor(newValue ? RcLed.GREEN : RcLed.RED);
                            // Deliberately not a switch position: SJ used to carry this, but on
                            // the RC Plus 2 it is now the 3-position switch L1/L2/L3 picks
                            // (see joystick.cpp, kPositionKeys), and two writers would fight
                            // over it. Nothing else asked for the arm state as a switch.
                        }
                    });
        } catch (Throwable t) {
            Log.w(TAG, "dji: arm state listen failed", t);
        }
    }

    /**
     * One switch position, from either source: the SDK's listener, or the poll that reads the
     * same key while the listener is quiet (see {@link #pollLoop}). Only a change is logged and
     * dispatched, so the SDK re-delivering a value it already sent costs nothing - and a value
     * that has not changed cannot move the switch twice.
     */
    private static void applySwitchPosition(final int index, Object value) {
        applySwitchPosition(index, "poll", value);
    }

    /** The same, with the key that carried the position, for the diagnosis in the log. */
    private static void applySwitchPosition(final int index, String key, Object value) {
        final Integer state = switchPosition(value);
        if (state == null) {
            return;               // UNKNOWN, or a key that went silent
        }
        if (index == SW_SB) {
            if (state != sSdkFlightMode) {
                // Tracked apart from the applied position: the packet has usually moved SB to
                // this value already, and the count below is what RcProtocolInputs uses to tell
                // a live SDK from a dead one.
                sSdkFlightMode = state;
                sSdkSwitchMoves++;
                Log.i(TAG, "dji: SB from the SDK -> " + flightModeName(state) + " (" + key + ')');
            }
            if (state != 0) {
                sSwitchEndSeen = true;
                if (REMOTE.packetFlightMode && !sSdkTookOverPacket) {
                    // The packet is the fast start-up reader. The SDK's first real end is a
                    // trustworthy live position, so hand SB to it permanently rather than
                    // letting the two readers alternate when the packet stream blinks.
                    sSdkTookOverPacket = true;
                    Log.i(TAG, "dji: SDK reported an SB end; packet startup reader released");
                }
            } else if (!sSwitchEndSeen) {
                Log.i(TAG, "dji: SB stays put - the SDK opened with the middle, and no reader "
                        + "has seen an end yet");
                return;
            }
            if (REMOTE.packetFlightMode && !sPacketSwitchUnusable && !sSdkTookOverPacket
                    && RcProtocolInputs.streamAlive() && sPacketCodeEndSeen) {
                // Until the SDK reports a real end, the live packet stream is the fast reader.
                // A stale SDK copy cannot pull SB back; after the first real SDK end above,
                // the SDK stays authoritative even if packets briefly stop and resume.
                return;
            }
        }
        applyPosition(index, state);
    }

    /** One position, already decoded, from any of the keys that carry this switch. */
    private static void applyPosition(final int index, final int state) {
        if (state == sLastSwitchPosition[index]) {
            return;               // nothing new: a second key reporting the same position
        }
        sLastSwitchPosition[index] = state;
        Log.i(TAG, "dji: switch " + index + " -> " + (state > 0 ? "down" : state < 0 ? "up" : "mid"));
        try {
            nativeOnDjiSwitch(index, state);
        } catch (Throwable t) {
            Log.w(TAG, "dji: switch dispatch failed", t);
        }
    }

    /** Last position applied per switch, so a repeat is not a second move. */
    private static final int[] sLastSwitchPosition = new int[SWITCH_COUNT];

    static {
        for (int i = 0; i < sLastSwitchPosition.length; i++) {
            sLastSwitchPosition[i] = Integer.MIN_VALUE;   // nothing applied yet
        }
    }

    private static <T> void listenEnumSwitch(final int index, final String name,
                                             DJIKeyInfo<T> info) {
        try {
            final DJIKey<T> key = KeyTools.createKey(info);
            final CommonCallbacks.KeyListener<T> listener =
                    new CommonCallbacks.KeyListener<T>() {
                        @Override
                        public void onValueChange(T oldValue, T newValue) {
                            noteKeyValue(name, newValue);
                            applySwitchPosition(index, name, newValue);
                        }
                    };
            KeyManager.getInstance().listen(key, OWNER, listener);
        } catch (Throwable t) {
            Log.w(TAG, "dji: switch listen failed for " + index, t);
        }
    }

    // ---- what the SDK's silences look like from here ---------------------------
    //
    // The SDK sets every key of this remote to null in waves and re-delivers them when it gets
    // round to it. Measured on the RC Pro: waves of 20-60 s in which controls can be moved with
    // nothing arriving at all, which is what "sometimes it does nothing" is.
    //
    // The DJI app (dji.go.v5) is what was measured to cause this: it subscribes to the same
    // remote through the same SDK, and while it is there the pushes arrive late or not at all.
    // Measured on the RC Pro, one app instance, one switch:
    //   * with dji.go.v5 force-stopped: four positions in 13 s, every value distinct, and not a
    //     single "went silent" line in the log;
    //   * with it started again: the flight-mode key, C1, C2, video and pause all went null
    //     within seconds.
    // It cannot simply be kept away, though: on this remote it comes back on its own (seen twice,
    // the second time a force-stop was needed again 20 minutes later - pidof empty at one check
    // and the app at pid 7488 at the next), and a wave every 10 to 30 s was observed on
    // 2026-09-25 18:12-18:16 at a moment when a pidof check happened to find it stopped. So treat
    // that app as the usual cause rather than as something this code can force away, and treat a
    // wave as possible either way.
    //
    // What matters for a model is which control has a second reader: the flight-mode switch has
    // none (the remote's own log has no name for a switch, the raw reports do not carry it). The
    // landing, pause and C1..C3 buttons are wave-proof through the remote's own button log
    // (RcDpadLog), which is exactly why READ_LOGS is worth having; the raw USB report covers the
    // rest. A remote reboot used to look like the cure because the DJI app has not started yet
    // after one.
    //
    // Nothing an app does shortens a wave; all of these were tried against one:
    //   * cancelling the subscription and re-issuing it every 10 s, and again every 4 s once the
    //     above was known: not one extra value arrives, and a fresh listen does not even
    //     re-deliver the cached value;
    //   * asking for the value directly (the asynchronous getValue, a real request, unlike the
    //     synchronous one the sticks poll, which only reads the cache): the SDK answers
    //     REQUEST_HANDLER_NOT_FOUND for REMOTECONTROLLER.FlightModeSwitchState, so there is no
    //     handler to ask.
    // The remote re-publishes its whole key set when it has anything to report - measured, any
    // button press brought all of it back within 200 ms, the flight-mode switch's current
    // position included, while moving the switch alone does not, because a switch is not an
    // event and the SDK has already dropped its cache.
    //
    // What is left is to notice it happen: the position arrives when the channel comes back, so
    // the switch catches up by itself. This records how long each key was quiet for, which is
    // what makes the behaviour visible in a log - and the line for the switch says what the
    // remedy is, since that is not something this app can do.

    private static final java.util.Map<String, Long> SILENT_SINCE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** One value from a watched key: null means the SDK has taken it away, for now. */
    private static void noteKeyValue(String name, Object value) {
        final Long since = SILENT_SINCE.get(name);
        if (value == null) {
            if (since == null) {
                SILENT_SINCE.put(name, System.currentTimeMillis());
                if (sProbe) Log.i(TAG, "dji: " + name + " went silent");
                if ("flightMode".equals(name)) {
                    // Once per wave, and only for the switch a model is likely to use: it is the
                    // one control with no second reader - the remote's own button log has no
                    // name for a switch, and the raw reports do not carry it - so a wave is felt
                    // here first and nowhere else. Nothing an app does shortens one; see the
                    // silence notes above.
                    Log.i(TAG, "dji: the flight-mode switch has stopped being reported - the "
                            + "remote's own data channel is having one of its quiet spells");
                }
            }
            return;
        }
        if (since != null) {
            SILENT_SINCE.remove(name);
            if (sProbe) {
                Log.i(TAG, "dji: " + name + " is back after "
                        + (System.currentTimeMillis() - since) + " ms");
            }
        }
    }

    /**
     * Which enumeration each physical position of the three-position switch reports, top
     * first, and the EdgeTX position each of those drives.
     *
     * <p>The numbering has nothing to do with the physical order, and the remotes do not even
     * agree with each other: measured by moving the switch and reading the log, the RC Plus 2
     * reports SWITCH_TWO at the top and SWITCH_ONE in the middle, the RC Pro the other way
     * round. One table for both leaves the switch rotated by a whole position on one of them -
     * the middle position then lands on an end and the switch appears dead. Which way round a
     * remote reports it is part of its row in {@link RcModel} ({@code proFlightMode}); the two
     * remotes that have not been measured inherit the order of the family they belong to.
     *
     * <p>The sign is EdgeTX's, not the remote's: the switch is labelled high/middle/low and
     * its high end is EdgeTX's down position, so the top is +1 rather than -1.
     */
    private static final RCFlightModeSwitch[] FLIGHT_MODE_TOP_FIRST = flightModeTopFirst();
    private static final int[] POSITION_TOP_FIRST = {1, 0, -1};

    private static RCFlightModeSwitch[] flightModeTopFirst() {
        if (REMOTE.proFlightMode) {
            return new RCFlightModeSwitch[]{
                    RCFlightModeSwitch.SWITCH_ONE, RCFlightModeSwitch.SWITCH_TWO,
                    RCFlightModeSwitch.SWITCH_THREE};
        }
        return new RCFlightModeSwitch[]{
                RCFlightModeSwitch.SWITCH_TWO, RCFlightModeSwitch.SWITCH_ONE,
                RCFlightModeSwitch.SWITCH_THREE};
    }

    /** Maps the SDK's switch enumerations onto EdgeTX's -1 / 0 / 1 positions. */
    private static Integer switchPosition(Object value) {
        if (value instanceof RCFlightModeSwitch) {
            final RCFlightModeSwitch position = (RCFlightModeSwitch) value;
            for (int index = 0; index < FLIGHT_MODE_TOP_FIRST.length; index++) {
                if (FLIGHT_MODE_TOP_FIRST[index] == position) {
                    return POSITION_TOP_FIRST[index];
                }
            }
            return null;              // UNKNOWN
        }
        if (value instanceof RcSoftSwitchMode) {
            // The same physical switch as RCFlightModeSwitch above, published under a second key
            // - and this is the one that answers while the other is silent (measured on the RC
            // Pro, where KeySoftSwitchMode was the only key of the whole set that kept
            // reporting through a wave). The names are the remote's own, top to bottom:
            //     TRIPOD  = C   -> EdgeTX down, the same way round as the other key
            //     POSITION = N  -> middle
            //     SPORT   = S   -> EdgeTX up
            // Both keys feed SB and applySwitchPosition() drops a position that is already set,
            // so whichever of the two arrives first is the one that counts.
            switch ((RcSoftSwitchMode) value) {
                case TRIPOD: return 1;
                case POSITION: return 0;
                case SPORT: return -1;
                default: return null;              // UNKNOWN
            }
        }
        if (value instanceof RCTransformationSwitchState) {
            switch ((RCTransformationSwitchState) value) {
                case RETRACT: return -1;
                case DEPLOY: return 1;
                default: return null;              // UNKNOWN
            }
        }
        return null;
    }

    /** The RC's two dials, as rotary encoder sources (see nativeOnDjiDial). */
    static final int DIAL_LEFT = 0;
    static final int DIAL_RIGHT = 1;

    /**
     * Which dials the SDK has shown that it *carries*, one bit each - see {@link #dialFromSdk}.
     *
     * <p>A value alone does not mean anything: the dial keys hand out their resting value even
     * where the dial never reaches them, and one such value used to keep DJI's protocol stream
     * away from that dial for the rest of the session (measured on the RC Plus: one of the two
     * dials never moved while the other did). What counts is a value that *differs* from the one
     * the key opened with - the dial has really been turned through the SDK.
     */
    private static volatile int sSdkDials;

    /** The value each dial key opened with, so the first change is what counts. */
    private static final int[] sDialOpening = {Integer.MIN_VALUE, Integer.MIN_VALUE};

    /** Whether the SDK has ever delivered a *new* value for this dial - RcProtocolInputs' gate. */
    static boolean dialFromSdk(int dial) {
        return dial >= DIAL_LEFT && dial <= DIAL_RIGHT && (sSdkDials & (1 << dial)) != 0;
    }

    // --------------------------------------------------------------- polling --
    //
    // The SDK hands the stick positions out on change, and what was measured on this RC
    // is the whole story of how direct the sticks can feel:
    //
    //   raw kernel stick stream   70 Hz (14 ms) - but /dev/input/event4 is root:input, no
    //                             hidraw exists, and the framework has no joystick mapper
    //                             for the device, so no app ever sees those events
    //   one stick axis via the SDK   8-14 new values a second, gaps mostly 130-280 ms
    //   app -> firmware -> mixer -> RF   ~10 ms (CRSF frames at 400 kbaud, 200 a second)
    //
    // The SDK is what is left, and polling it harder makes it *worse*: with this loop at
    // 5 ms (190 passes, ~1150 getValue() calls a second) the axes changed only 4-10 times
    // a second, with gaps up to 600 ms; at 200 ms they change 8-14 times a second, with
    // gaps mostly under 300 ms. KeyManager.getValue() reads the cache the pushes come from
    // anyway, so all that traffic bought no freshness and cost the RC's own service the
    // time it needed. The listeners above are the primary source; this loop is only the
    // safety net for a push that never arrives.
    private static final int POLL_INTERVAL_MS = 200;

    /**
     * How often the SDK really hands over a new stick position, and how long it goes quiet
     * in between.
     *
     * <p>The value only changes while the stick moves, so this line says exactly what the
     * sticks cost in latency - and it counts every value from both sources, so it stays
     * honest whatever the poll interval is. Logged once a second, and only while a stick
     * is being moved: an idle radio stays quiet.
     */
    private static final long STICK_RATE_LOG_MS = 1000;
    private static final int STICK_AXES = 4;

    private static final long[] sStickChanges = new long[STICK_AXES];
    private static final long[] sStickLastChangeMs = new long[STICK_AXES];
    private static final long[] sStickMaxGapMs = new long[STICK_AXES];
    private static long sPolls;
    private static long sRateWindowStartMs;

    private static void startPolling() {
        final Thread thread = new Thread(DjiMsdkBridge::pollLoop, "dji-poll");
        thread.setDaemon(true);
        thread.start();
    }

    private static void pollLoop() {
        final KeyManager manager = KeyManager.getInstance();

        // The four sticks, then the two dials: both are absolute values that the app
        // turns into analog inputs (the sticks are the axes, the dials are P1/P2).
        final DJIKey<Integer>[] keys = new DJIKey[] {
                KeyTools.createKey(DJIRemoteControllerKey.KeyStickLeftHorizontal),
                KeyTools.createKey(DJIRemoteControllerKey.KeyStickLeftVertical),
                KeyTools.createKey(DJIRemoteControllerKey.KeyStickRightHorizontal),
                KeyTools.createKey(DJIRemoteControllerKey.KeyStickRightVertical),
                KeyTools.createKey(DJIRemoteControllerKey.KeyLeftDial),
                KeyTools.createKey(DJIRemoteControllerKey.KeyRightDial),
        };
        final int[] last = new int[keys.length];
        final boolean[] seen = new boolean[keys.length];

        // The remote's three-position switch is read here as well, and for a reason the sticks do
        // not have: the SDK sets every key of this remote to null in waves ("<key> -> null" in
        // the log) and re-delivers them whenever it feels like it - measured on the RC Pro, one
        // wave lasted 44 s, and a switch moved in that time never arrived at all. That is what
        // "the switches only work sometimes" is. A level read here goes through the same entry
        // point a published one does (applySwitchPosition), which is what keeps one movement
        // from being applied twice.
        //
        // The buttons are not polled: a press is an event, so the cache holds nothing to read
        // between presses, and during a wave it holds null - the log reader (RcDpadLog) is what
        // covers the buttons the SDK drops, and RcButtons merges the two where both see a press.
        // The one exception is below: the takeoff button, which on the RC Plus has no other
        // reader at all.
        final DJIKey<RCFlightModeSwitch> flightModeKey =
                createKeyOf(DJIRemoteControllerKey.KeyFlightModeSwitchState);
        RCFlightModeSwitch lastFlightMode = null;

        // The takeoff / LED button, polled - and only where SA is that button (see
        // RcModel.goHomeLands). It is the one control with no second reader of its own: the
        // raw reports do not carry it and no Android key code stands behind it, so unless the
        // remote's own log names it (see onDpadPress) a silent listener leaves it dead. The
        // listener subscribed in listenSwitches() is what drives SA on the RC Plus 2, but the
        // RC Plus has not been seen to answer that key, so the cache is sampled as well - a
        // press-only key does hold its last value there, which is what makes this worth doing.
        // It is acted on only when the value changes to "pressed", so a cache that sticks at
        // "pressed" costs one toggle, never a switch held down.
        final DJIKey<Boolean> takeoffKey = REMOTE.goHomeLands
                ? null : createKeyOf(DJIRemoteControllerKey.KeyRCAuthLedButtonDown);
        Boolean lastTakeoff = null;

        // The remote's own GPS used to be listened for here as KeyRcGPSInfo, which reports as
        // supported on the RC Pro and then never delivers anything (measured with the probe, like
        // KeySoftSwitchMode and KeyFlightModeString). It comes from Android's own location stack
        // instead, which is already tracking the same chip - see RcGps.

        sRateWindowStartMs = System.currentTimeMillis();

        while (true) {
            sPolls++;

            // The four sticks, then the two dials: both are absolute values that the app
            // turns into analog inputs (the sticks are the axes, the dials are P1/P2).
            for (int i = 0; i < keys.length; i++) {
                final Integer value;
                try {
                    value = manager.getValue(keys[i]);
                } catch (Throwable t) {
                    continue;
                }
                if (value == null) {
                    continue;
                }
                final int raw = value;
                if (seen[i] && raw == last[i]) {
                    continue;
                }
                seen[i] = true;
                last[i] = raw;
                if (i < STICK_AXES) {
                    dispatchStick(i, raw);
                } else {
                    dispatchDial(i - STICK_AXES, raw);
                }
            }

            logStickRate();

            // The switch and the buttons: same idea, but a level rather than an axis, so it
            // goes straight into the code the listeners use.
            try {
                final RCFlightModeSwitch mode = manager.getValue(flightModeKey);
                if (mode != null && !mode.equals(lastFlightMode)) {
                    lastFlightMode = mode;
                    if (sProbe) Log.i(TAG, "dji: poll flightMode = " + mode);
                    applySwitchPosition(SW_SB, mode);
                }
            } catch (Throwable t) {
                // A key with no handler yet: the listener will say so, once.
            }

            if (takeoffKey != null) {
                try {
                    final Boolean pressed = manager.getValue(takeoffKey);
                    if (pressed != null && !pressed.equals(lastTakeoff)) {
                        lastTakeoff = pressed;
                        if (pressed) {
                            takeoffPressed(RcButtons.SOURCE_HW, "poll");
                        }
                    }
                } catch (Throwable t) {
                    // No handler for this key on this remote: the listener is all there is then.
                }
            }
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** The poll works on keys whose value type it does not care about. */
    @SuppressWarnings("unchecked")
    private static <T> DJIKey<T> createKeyOf(DJIKeyInfo<T> info) {
        return KeyTools.createKey(info);
    }

    /**
     * One new stick position, from either source: the listener that fires when the SDK
     * publishes it, or the safety-net poll. Every stick value the app ever sees goes
     * through here, which is what makes the rate line count all of them.
     *
     * <p>While the raw USB reader is feeding the axes (see {@link RcRawJoystick}) this
     * copy is not pushed: it reports the same numbers but up to 90 ms older, so putting it
     * on top of a fresh one would only add jitter. It is still counted here, which is what
     * keeps the rate line honest about what the SDK alone is doing. The same applies while
     * DJI's protocol stream feeds them (see {@link RcProtocolInputs}), which is the reader
     * that covers the sticks when the raw reports are not arriving.
     */
    private static void dispatchStick(int axis, int raw) {
        noteStickChange(axis);
        markStickSeen(axis);
        RcRawJoystick.noteSdkStick(axis, raw);
        if (RcRawJoystick.ownsInputs() || RcProtocolInputs.ownsSticks()) {
            return;
        }
        try {
            nativeOnDjiStick(axis, raw);
        } catch (Throwable t) {
            Log.w(TAG, "dji: stick dispatch failed", t);
        }
    }

    /**
     * One dial value, from either source. The dials are reported the same way the sticks
     * are, so the raw USB reader takes them over on the same terms. The scroll wheel is
     * NOT part of this: it is not in the joystick's reports at all.
     *
     * <p>A value that differs from the one the key opened with is a dial the SDK really has,
     * which is what tells {@link RcProtocolInputs} to leave that one to it - see
     * {@link #dialFromSdk}. The resting value alone does not count: the keys hand one out even
     * where the dial never reaches them.
     */
    private static void dispatchDial(int dial, int value) {
        if (dial >= DIAL_LEFT && dial <= DIAL_RIGHT) {
            if (sDialOpening[dial] == Integer.MIN_VALUE) {
                sDialOpening[dial] = value;
            } else if (value != sDialOpening[dial]) {
                // Turned through the SDK, so this dial is the SDK's - see dialFromSdk.
                sSdkDials |= 1 << dial;
            }
        }
        RcRawJoystick.noteSdkDial(dial, value);
        if (RcRawJoystick.ownsInputs()) {
            return;
        }
        try {
            nativeOnDjiDial(dial, value);
        } catch (Throwable t) {
            Log.w(TAG, "dji: dial dispatch failed", t);
        }
    }

    /** Records one new stick value, for the rate line below. */
    private static void noteStickChange(int axis) {
        final long now = System.currentTimeMillis();
        sStickChanges[axis]++;
        if (sStickLastChangeMs[axis] != 0) {
            final long gap = now - sStickLastChangeMs[axis];
            // A gap longer than a window is the stick having been at rest, not a slow
            // report, so only gaps inside one burst are counted.
            if (gap <= STICK_RATE_LOG_MS && gap > sStickMaxGapMs[axis]) {
                sStickMaxGapMs[axis] = gap;
            }
        }
        sStickLastChangeMs[axis] = now;
    }

    /**
     * One line a second while the sticks are being moved: how often the SDK produced a
     * new value per axis, the longest gap inside a burst, and the achieved poll rate.
     * Nothing has moved means nothing is printed, so an idle radio stays quiet.
     */
    private static void logStickRate() {
        final long now = System.currentTimeMillis();
        final long window = now - sRateWindowStartMs;
        if (window < STICK_RATE_LOG_MS) {
            return;
        }
        sRateWindowStartMs = now;

        final StringBuilder text = new StringBuilder();
        for (int axis = 0; axis < STICK_AXES; axis++) {
            if (sStickChanges[axis] > 0) {
                if (text.length() > 0) {
                    text.append(", ");
                }
                text.append("axis ").append(axis).append(' ')
                        .append(sStickChanges[axis] * 1000 / window).append("/s")
                        .append(" (max gap ").append(sStickMaxGapMs[axis]).append(" ms)");
            }
            sStickChanges[axis] = 0;
            sStickMaxGapMs[axis] = 0;
        }

        if (text.length() > 0) {
            Log.i(TAG, "dji: stick rate " + text + " | "
                    + (sPolls * 1000 / window) + " polls/s");
            // Side by side with what the raw USB reader has for the same axes: the two are
            // the same numbers from the same hardware, so this is what catches a sign
            // that does not match (see RcRawJoystick.AXIS_SIGN).
            RcRawJoystick.logComparison();
        }
        sPolls = 0;
    }

    /**
     * The two dials and the scroll wheel. The dials are absolute (-660..660, same
     * as the sticks) and drive EdgeTX's rotary encoder; the wheel only reports
     * relative steps, which the native side accumulates into the SL2 slider.
     */
    private static void listenDials() {
        listenDial(DIAL_LEFT, DJIRemoteControllerKey.KeyLeftDial);
        listenDial(DIAL_RIGHT, DJIRemoteControllerKey.KeyRightDial);
        listenScrollWheel();
    }

    private static void listenDial(final int dial, DJIKeyInfo<Integer> info) {
        try {
            final DJIKey<Integer> key = KeyTools.createKey(info);
            KeyManager.getInstance().listen(key, OWNER,
                    new CommonCallbacks.KeyListener<Integer>() {
                        @Override
                        public void onValueChange(Integer oldValue, Integer newValue) {
                            if (newValue == null) {
                                return;
                            }
                            announce("dial " + dial);
                            dispatchDial(dial, newValue);
                        }
                    });
        } catch (Throwable t) {
            Log.w(TAG, "dji: dial listen failed for dial " + dial, t);
        }
    }

    private static void listenScrollWheel() {
        try {
            final DJIKey<Integer> key = KeyTools.createKey(DJIRemoteControllerKey.KeyScrollWheel);
            KeyManager.getInstance().listen(key, OWNER,
                    new CommonCallbacks.KeyListener<Integer>() {
                        @Override
                        public void onValueChange(Integer oldValue, Integer newValue) {
                            if (newValue == null || newValue == 0) {
                                return;
                            }
                            announce("scroll wheel");
                            try {
                                nativeOnDjiScrollWheel(newValue);
                            } catch (Throwable t) {
                                Log.w(TAG, "dji: scroll wheel dispatch failed", t);
                            }
                        }
                    });
        } catch (Throwable t) {
            Log.w(TAG, "dji: scroll wheel listen failed", t);
        }
    }

    private static final boolean[] sFiveDimPrev = new boolean[5];

    private static void dispatchFiveDimension(FiveDimensionPressedStatus status) {
        if (status == null) {
            return;
        }
        // The raw reports carry the same five directions (byte 17), see RcRawJoystick: while
        // they are feeding the firmware, this copy would be a second press of every one.
        if (RcRawJoystick.ownsInputs()) {
            return;
        }
        edge(0, status.getUpwards(), BTN_UP);
        edge(1, status.getDownwards(), BTN_DOWN);
        edge(2, status.getLeftwards(), BTN_LEFT);
        edge(3, status.getRightwards(), BTN_RIGHT);
        edge(4, status.getMiddlePressed(), BTN_PRESS);
    }

    private static void edge(int slot, Boolean now, int buttonId) {
        final boolean on = now != null && now;
        if (on != sFiveDimPrev[slot]) {
            dispatch(buttonId, on);
        }
        sFiveDimPrev[slot] = on;
    }

    private static void dispatch(int buttonId, boolean down) {
        // This runs inside an SDK callback on the main thread: letting anything
        // escape would take the whole app down.
        try {
            nativeOnDjiButton(buttonId, down);
        } catch (Throwable t) {
            Log.w(TAG, "dji: native button dispatch failed", t);
        }
    }

    /**
     * The 5-way and the record button are also in the joystick's raw USB reports, and
     * {@link RcRawJoystick} feeds them through these two while it is running. They land in
     * exactly the places the SDK's own callbacks use, so the trim mode, the key map and the
     * 5-way's centring rules apply unchanged - and on a remote whose SDK data never arrives
     * they are then the only source for these two controls at all.
     */
    static void onRawFiveWay(int buttonId, boolean down) {
        dispatch(buttonId, down);
    }

    /**
     * The raw reader stopped. The four directions are no longer known to be down, so the next
     * level from the SDK or the protocol — if the key is still held — is a new press rather
     * than a level this class already counted.
     */
    static void noteRawFiveWayDropped() {
        for (int slot = 0; slot < 4; slot++) {
            sFiveDimPrev[slot] = false;
        }
    }

    /**
     * The record button as the joystick's raw reports see it: the same switch {@code video}
     * drives and the same press - RcButtons is what keeps the two from both counting it, and the
     * button keeps working on a remote where the SDK's copy of it never arrives.
     */
    static void onRawRecordButton(boolean down) {
        try {
            buttonEdge(SLOT_VIDEO, "video", RcButtons.SOURCE_RAW, down);
        } catch (Throwable t) {
            Log.w(TAG, "dji: record button dispatch failed", t);
        }
    }

    /**
     * The photo button as the joystick's raw reports see it - byte 16 bit 3.
     *
     * <p>On the RC Pro the shutter is in those reports and the SDK's
     * {@code KeyShutterButtonDown} only answers now and then (measured: it does fire on this
     * remote, but not for every press) - so before this the button missed presses. Stepping SE is
     * the same work that callback does, so the two remotes end up in one place - and on the
     * RC Plus 2, which never sets this bit, nothing changes at all.
     */
    static void onRawShutter(boolean down) {
        try {
            shutterEdge(down, RcButtons.SOURCE_RAW);
        } catch (Throwable t) {
            Log.w(TAG, "dji: shutter from the raw report failed", t);
        }
    }

    /**
     * The round button beside the screen: byte 16 bit 0x01 of the joystick report, which is the
     * only place the SDK does not also carry it.
     *
     * <p>It drives SE on the RC Pro. On the RC Plus 2 it used to toggle SI, but SI became the
     * three-position switch R1/R2/R3 pick (see joystick.cpp: kPositionKeys), so the button has
     * no switch left there and its presses are dropped.
     *
     * <p>It reaches the app twice, which is what this button taught us: the joystick report
     * calls it bit 0x01, and the remote's own log calls it {@code ACTION_KEY_C4}. Both readers
     * feed the one slot and RcButtons merges them, so the press counts once whether or not
     * READ_LOGS was ever granted and whether or not the USB claim went through.
     */
    static void onRawRoundButton(boolean down) {
        if (SLOT_ROUND < 0) {
            return;   // no switch for this button on this remote
        }
        try {
            buttonEdge(SLOT_ROUND, "round button", RcButtons.SOURCE_RAW, down);
        } catch (Throwable t) {
            Log.w(TAG, "dji: the round button could not be delivered", t);
        }
    }

    // --------------------------------------- DJI's protocol stream, the last reader --
    //
    // The RC's own control packet, read in the dji.go.v5 process by RcProtocolService and handed
    // here as its 32-bit button/switch field. It is the last reader of them all, and the only one
    // that needs neither a permission nor the SDK: on the RC Plus the takeoff / ARM button
    // answers nothing else at all.
    //
    // Every button below may move its switch only while the reader that normally delivers it is
    // not delivering - the same rule the SDK's button event follows (see customButtonPress). That
    // is what keeps a remote whose own keys work behaving exactly as it did, while a button that
    // would otherwise be dead still lands.
    //
    // Not taken from this packet everywhere: the 5-way (the raw reports carry it at 400 Hz, and
    // a press-only copy of a direction would step the rotary twice - on the RC Plus, which has
    // no SDK reader left, the packet's bits are used exactly while those reports are not
    // arriving, see noteProtocolFiveWay), and focus / FN, which have no EdgeTX switch here.

    /**
     * The three-position switch, in bits 16..17 of the same field.
     *
     * <p>This is the one control the SDK cannot be relied on for while DJI's own app runs: the
     * flight-mode keys go null in the SDK's quiet spells, the remote's own log has no name for a
     * switch, and the raw reports do not carry it - which is why SB used to stop working as soon
     * as DJI Fly was started. The packet keeps reporting it.
     *
     * <p>The code itself is the reference reader's (RC Plus Control 1.15,
     * {@code com.rcplus.keyprobe}: its native part hands the field back unchanged and the app
     * decodes {@code (bits >>> 16) & 3}). Which end of the switch each code means was measured
     * on the RC Plus by moving SB: code 1 is the high end and code 2 the low one - the other way
     * round from the order the reference reader's display suggested, which is what made high and
     * low swap on that remote. +1 is EdgeTX's down position and the label's high end (see
     * {@link #POSITION_TOP_FIRST}), so the table below ends +1 for code 1.
     *
     * <p>The table is the measured one and is not re-learned at run time: an attempt at that
     * paired a late SDK copy with whatever code the packet was already on and moved high and low
     * around within a session (measured in a log: "code 1 -> the middle" while the lever was at
     * the top). A code of 3 is not a position of a three-position switch and is dropped rather
     * than guessed at.
     */
    private static final int PROTO_SWITCH_SHIFT = 16;
    private static final int PROTO_SWITCH_MASK = 0x3;
    private static final int PROTO_SWITCH_UNKNOWN = Integer.MIN_VALUE;

    /** What each code means: the middle, the high end (+1), the low end (-1), nothing. */
    private static final int[] sCodePosition = {0, 1, -1, PROTO_SWITCH_UNKNOWN};

    /**
     * How long the ARM bit has to stay set before the moment it clears counts as a press of its
     * own.
     *
     * <p>The bit is the 授权灯 of the takeoff button, and whether the firmware reports the
     * button's level (a ~200 ms pulse per press, like the SDK's own key) or the LED's latched
     * state (high for as long as the remote is armed) has not been measured. It may also be
     * active-low. A press therefore always counts when the bit goes high, and a bit that goes
     * low again only counts when it had been high for longer than a press can last - that is the
     * LED changing state, or the resting level of an active-low button. The rise that follows
     * such an active-low press within the same window is its release, so it is not counted a
     * second time: counting both would toggle SA straight back and the button would look dead.
     */
    private static final long PROTO_ARM_LATCH_MS = 2000;

    /**
     * How far apart two processes' copies of one ARM press may be.
     *
     * <p>Two DJI process names are bound on the remotes read from the packet alone (see
     * RcProtocolInputs), and both of them report the same button field: the same press is then
     * seen twice, and two toggles of SA for one press look exactly like a button that does
     * nothing. One press is at least 100 ms long and its copies are two packets apart, so
     * anything inside this window that comes from the <em>other</em> process is that same press.
     */
    private static final long ARM_CROSS_PROCESS_MS = 500;

    /** When the last ARM press was counted, and which process reported it. */
    private static long sArmPressAt;
    private static String sArmPressProcess;
    private static boolean sArmCopyLogged;

    private static final int PROTO_PAUSE = 1 << 4;
    private static final int PROTO_GOHOME = 1 << 5;
    private static final int PROTO_PHOTO = 1 << 6;
    private static final int PROTO_RECORD = 1 << 8;
    private static final int PROTO_ARM = 1 << 10;
    private static final int PROTO_C1 = 1 << 18;
    private static final int PROTO_C2 = 1 << 19;
    private static final int PROTO_C3 = 1 << 20;
    private static final int PROTO_C4 = 1 << 21;

    /**
     * The 5-way switch, one bit per direction, in the same field - the reference reader names
     * them in exactly this order ({@code 五维中}, {@code 五维右}, {@code 五维左}, {@code 五维下},
     * {@code 五维上}).
     *
     * <p>Only the RC Plus uses them: it is the remote with no SDK reader after
     * {@link RcModel#packetOnly}, and a press is the moment the bit comes on. Where the raw USB
     * reports are alive they carry the same directions at 400 Hz, so the bits are only tracked
     * there (see noteProtocolFiveWay).
     */
    private static final int PROTO_FIVE_MIDDLE = 1 << 11;
    private static final int PROTO_FIVE_RIGHT = 1 << 12;
    private static final int PROTO_FIVE_LEFT = 1 << 13;
    private static final int PROTO_FIVE_DOWN = 1 << 14;
    private static final int PROTO_FIVE_UP = 1 << 15;

    /** The last button field seen, so a press is an edge and not a level. */
    private static int sProtocolBits;
    private static boolean sProtocolSeen;

    /**
     * How many times the button field has changed.
     *
     * <p>A stream whose field carries nothing sends the value it opens with and never another
     * one, so this is what tells a live field from an empty one - and it is what
     * {@link RcProtocolInputs} uses to decide whether the other process's field is worth binding
     * on a remote with no SDK to ask (see RcModel.packetOnly).
     */
    private static volatile int sProtocolFieldMoves;

    /** That count, for {@link RcProtocolInputs}. */
    static int protocolFieldMoves() {
        return sProtocolFieldMoves;
    }

    /** Whether bit 10 of the field has ever been seen set - the takeoff / ARM button. */
    private static volatile boolean sArmBitSeen;

    /** That, for {@link RcProtocolInputs}: a field that never sets bit 10 has no ARM press. */
    static boolean armBitSeen() {
        return sArmBitSeen;
    }

    /** How many field changes have been written to the log - see {@link #logProtocolField}. */
    private static int sFieldLogCount;

    /**
     * Every change of the button field, for the remotes that have nothing else to read it from.
     *
     * <p>On those (RcModel.packetOnly) this log line is the only way to answer "SA does nothing":
     * it prints the whole field, the bits that came and went, and the three-position code, so one
     * press of the button says whether the remote put it in a bit this app maps, in one it does
     * not, or in no bit at all. Bounded to the first forty changes, which is many presses and
     * still no flood: every later change is silent.
     */
    private static void logProtocolField(int bits, int pressed, int released) {
        if (!REMOTE.packetOnly) {
            return;
        }
        synchronized (DjiMsdkBridge.class) {
            if (sFieldLogCount > 40) {
                return;
            }
            if (++sFieldLogCount > 40) {
                Log.i(TAG, "dji: the protocol field has changed 40 times - not logging it any more");
                return;
            }
        }
        Log.i(TAG, "dji: protocol field 0x" + Integer.toHexString(bits)
                + " +0x" + Integer.toHexString(pressed) + " -0x" + Integer.toHexString(released)
                + " (switch code " + ((bits >>> PROTO_SWITCH_SHIFT) & PROTO_SWITCH_MASK) + ')');
    }

    /** When the go-home bit came on, so its release can be timed - see dispatchProtocolBits. */
    private static long sGoHomeAt;

    /** ARM-bit edge state is kept per DJI process; button fields need not share an owner. */
    private static final java.util.Map<String, ProtocolArmState> sProtocolArmStates =
            new java.util.HashMap<>();

    private static final class ProtocolArmState {
        int bits;
        boolean seen;
        long setAt;
        long clearAt;
        boolean lowWasPress;
    }

    /** One source-independent ARM edge stream from a specific DJI process. */
    static void onProtocolArmBits(int bits, String process, boolean initial, int source) {
        if (REMOTE.goHomeLands || process == null) {
            return;
        }

        final long now = SystemClock.uptimeMillis();
        final boolean set = (bits & PROTO_ARM) != 0;
        if (set) {
            sArmBitSeen = true;
        }
        boolean countPress = false;
        boolean activeLowRelease = false;
        long interval = 0;

        synchronized (DjiMsdkBridge.class) {
            ProtocolArmState state = sProtocolArmStates.get(process);
            if (state == null) {
                state = new ProtocolArmState();
                sProtocolArmStates.put(process, state);
            }
            if (initial || !state.seen) {
                state.seen = true;
                state.bits = bits;
                state.setAt = set ? now : 0;
                state.clearAt = 0;
                state.lowWasPress = false;
                return;
            }

            final boolean wasSet = (state.bits & PROTO_ARM) != 0;
            state.bits = bits;
            if (wasSet == set) {
                return;
            }

            if (set) {
                interval = state.clearAt == 0 ? 0 : now - state.clearAt;
                activeLowRelease = state.lowWasPress && state.clearAt != 0
                        && interval < PROTO_ARM_LATCH_MS;
                state.setAt = now;
                state.clearAt = 0;
                state.lowWasPress = false;
                countPress = !activeLowRelease;
            } else {
                interval = state.setAt == 0 ? 0 : now - state.setAt;
                state.setAt = 0;
                state.clearAt = now;
                state.lowWasPress = interval >= PROTO_ARM_LATCH_MS;
                countPress = state.lowWasPress;
            }
        }

        if (activeLowRelease) {
            Log.i(TAG, "dji: ARM bit in " + process + " returned after " + interval
                    + " ms - release, not another press");
        } else if (countPress) {
            if (crossProcessCopy(process)) {
                return;
            }
            if (!set) {
                Log.i(TAG, "dji: ARM bit in " + process + " went out after " + interval
                        + " ms - latched level press");
            }
            takeoffPressed(source, "protocol stream (" + process + ')');
        }
    }

    /**
     * Whether this press is the other process's copy of one that has just been counted.
     *
     * <p>Both process names send the same field (see ARM_CROSS_PROCESS_MS), and one press counted
     * twice would toggle SA twice - which is a button that looks dead. The caller records the
     * press when this returns false.
     */
    private static boolean crossProcessCopy(String process) {
        final long now = SystemClock.uptimeMillis();
        synchronized (DjiMsdkBridge.class) {
            if (sArmPressAt != 0 && now - sArmPressAt < ARM_CROSS_PROCESS_MS
                    && process != null && !process.equals(sArmPressProcess)) {
                if (!sArmCopyLogged) {
                    sArmCopyLogged = true;
                    Log.i(TAG, "dji: both DJI processes reported the same ARM press - counted"
                            + " once (the second was in " + process + ')');
                }
                return true;
            }
            sArmPressAt = now;
            sArmPressProcess = process;
            return false;
        }
    }

    /**
     * One button field from DJI's protocol stream, as the RC firmware reports it.
     *
     * <p>The field is a level, one bit per control, refreshed with every packet; a press is the
     * moment a bit goes from clear to set. The three-position switch in bits 16..17 is a state
     * rather than a press, so it is applied on the first packet as well.
     */
    static void onProtocolBits(int bits) {
        if ((bits & PROTO_ARM) != 0) {
            sArmBitSeen = true;
        }
        if (!sProtocolSeen) {
            // The first packet is the state the remote is in, not a press.
            sProtocolSeen = true;
            sProtocolBits = bits;
            Log.i(TAG, "dji: the protocol field opens at 0x" + Integer.toHexString(bits)
                    + " (switch code " + ((bits >>> PROTO_SWITCH_SHIFT) & PROTO_SWITCH_MASK) + ')');
            noteProtocolFlightMode(bits);
            noteProtocolFiveWay(bits);
            return;
        }
        final int pressed = bits & ~sProtocolBits;
        final int released = sProtocolBits & ~bits;
        sProtocolBits = bits;
        if ((pressed | released) == 0) {
            // The levels are unchanged, but the raw reader may have stopped owning the inputs in
            // the meantime - then the state the remote is in has to be taken as the baseline.
            noteProtocolFiveWay(bits);
            return;
        }
        sProtocolFieldMoves++;
        logProtocolField(bits, pressed, released);
        try {
            noteProtocolFlightMode(bits);
            noteProtocolFiveWay(bits);
            announceProtocolBits(pressed);
            dispatchProtocolBits(pressed, released);
        } catch (Throwable t) {
            Log.w(TAG, "dji: a protocol button could not be delivered", t);
        }
    }

    /**
     * The 5-way from bits 11..15 of the button field.
     *
     * <p>On the RC Plus this is the reader the 5-way has once the SDK is gone, and the bits are
     * a level: both edges are forwarded, exactly as {@link #dispatchFiveDimension} does for the
     * SDK's copy (the two share {@link #sFiveDimPrev}), so a trim mode can hold the switch down.
     * While the raw USB reports own the inputs they have already delivered that edge, so the
     * levels are only tracked here - an edge copied from this packet as well would trim twice.
     * If the raw reader stops, the bits in the next packet are taken as the state the remote
     * is in, not as a new edge.
     */
    private static void noteProtocolFiveWay(int bits) {
        if (!REMOTE.packetOnly) {
            return;
        }
        final boolean raw = RcRawJoystick.ownsInputs();
        final int[] masks = {PROTO_FIVE_UP, PROTO_FIVE_DOWN, PROTO_FIVE_LEFT,
                PROTO_FIVE_RIGHT, PROTO_FIVE_MIDDLE};
        final int[] ids = {BTN_UP, BTN_DOWN, BTN_LEFT, BTN_RIGHT, BTN_PRESS};
        for (int slot = 0; slot < ids.length; slot++) {
            final boolean on = (bits & masks[slot]) != 0;
            if (!raw && on != sFiveDimPrev[slot]) {
                dispatch(ids[slot], on);
            }
            sFiveDimPrev[slot] = on;
        }
    }

    /** The packet's latest switch code (0..2), -1 while none has been seen. */
    private static volatile int sPacketCode = -1;

    /**
     * Whether the field has been seen to carry one of the switch's ends, see
     * {@link #noteProtocolFlightMode} - the middle is only trusted after that.
     */
    private static volatile boolean sPacketCodeEndSeen;

    /** Whether the three-position code has ever shown an end - for {@link RcProtocolInputs}. */
    static boolean switchCodeAnswered() {
        return sPacketCodeEndSeen;
    }

    /**
     * Whether *any* reader has reported one of the switch's ends since the app started.
     *
     * <p>Both readers can hand out the middle before either has seen the lever: the SDK's keys
     * open with their default, and the packet's field is empty until the firmware fills it. Acting
     * on that moved a switch that sat at an end to the middle for the first seconds of every
     * start, only to be corrected once the lever was really read - the middle is therefore not
     * applied until some reader has reported an end. A switch that really is in the middle is
     * already there: its last position is put back at boot (see joystick.cpp).
     */
    private static volatile boolean sSwitchEndSeen;

    /** The SDK's own last flight-mode position, so only a *new* one is counted. */
    private static volatile int sSdkFlightMode = PROTO_SWITCH_UNKNOWN;

    /** Set when the field's three-position code is shown not to follow the switch - see below. */
    private static volatile boolean sPacketSwitchUnusable;

    /** Set on the SDK's first real end; the packet then remains a start-up reader only. */
    private static volatile boolean sSdkTookOverPacket;

    /** How many code changes are allowed inside {@link #PROTO_SB_CHANGE_WINDOW_MS}. */
    private static final int PROTO_SB_MAX_CHANGES = 10;
    private static final long PROTO_SB_CHANGE_WINDOW_MS = 5000;
    private static int sPacketCodeChanges;
    private static long sPacketCodeWindowAt;

    /**
     * SB from the packet's own three-position code.
     *
     * <p>Enabled only on the RC Plus to match the reference app's fast path. On the remotes that
     * have the SDK it gets SB onto the right position during start-up, and the SDK then takes
     * over permanently on its first real end. The RC Plus registers no SDK at all (see
     * {@link RcModel#packetOnly}), so there the code is the reader for good and nothing can take
     * it away. The RC Plus 2 remains on the SDK because its packet code was observed changing
     * while the lever was still.
     *
     * <p>It applies the position the moment the code changes (the reference reader's behaviour),
     * takes the middle only once the field has shown one of the ends (the field opens empty, and
     * that read as the middle put an end-position lever to the middle for the first seconds of a
     * start), and gives up for the session if the code keeps changing while the lever is still.
     */
    private static void noteProtocolFlightMode(int bits) {
        if (!REMOTE.packetFlightMode || sPacketSwitchUnusable || sSdkTookOverPacket) {
            return;
        }
        final int code = (bits >>> PROTO_SWITCH_SHIFT) & PROTO_SWITCH_MASK;
        if (code == sPacketCode) {
            return;                         // a level: only a change is news
        }
        sPacketCode = code;
        if (code == PROTO_SWITCH_MASK) {
            return;                         // 3: not a position of this switch
        }
        if (codeTooRestless()) {
            return;
        }
        if (code != 0) {
            sPacketCodeEndSeen = true;
            sSwitchEndSeen = true;
        } else if (!sPacketCodeEndSeen) {
            return;
        }
        Log.i(TAG, "dji: SB from the packet, code " + code + " -> "
                + flightModeName(sCodePosition[code]));
        applyPosition(SW_SB, sCodePosition[code]);
    }

    /**
     * Whether these code changes are too many to be a hand on a lever.
     *
     * <p>Measured on the RC Plus 2: its field carries a code that cycles 2 / 0 / 1 / 0 two or
     * three times a second with the switch still, so it is not this switch at all. A lever moved
     * by hand does not produce that; when it happens the packet's SB reader is given up for the
     * rest of the session and the SDK keeps the switch.
     */
    private static boolean codeTooRestless() {
        final long now = SystemClock.uptimeMillis();
        if (now - sPacketCodeWindowAt > PROTO_SB_CHANGE_WINDOW_MS) {
            sPacketCodeWindowAt = now;
            sPacketCodeChanges = 0;
        }
        if (++sPacketCodeChanges <= PROTO_SB_MAX_CHANGES) {
            return false;
        }
        sPacketSwitchUnusable = true;
        Log.i(TAG, "dji: the packet's flight-mode code changed " + sPacketCodeChanges
                + " times in " + PROTO_SB_CHANGE_WINDOW_MS + " ms - that is not this switch, "
                + (REMOTE.packetOnly ? "SB keeps the position it is at"
                                     : "SB stays on the SDK"));
        return true;
    }

    /** How many new flight-mode positions the SDK has delivered, for RcProtocolInputs. */
    private static volatile int sSdkSwitchMoves;

    /** How many positions the SDK's own copy of SB has delivered - RcProtocolInputs asks this. */
    static int sdkSwitchMoves() {
        return sSdkSwitchMoves;
    }

    /** One position the way a person reads the switch, for the lines above. */
    private static String flightModeName(int position) {
        return position > 0 ? "high" : position < 0 ? "low" : "the middle";
    }

    /**
     * The button field has a new source - another process.
     *
     * <p>Its first value is the state the remote is in, not a press: it is taken as the
     * baseline, exactly as the first packet of a stream is (see {@link #onProtocolBits}). Without
     * that, the step from one process's field to another's would be read as every bit that
     * differs being pressed or released at once.
     */
    static void onProtocolSourceChanged() {
        sProtocolSeen = false;
    }

    /** Bits already named in the log, one line each, so a log always says what the field carries. */
    private static final java.util.Set<Integer> sProtocolBitSeen = new java.util.HashSet<>();

    /**
     * One line the first time each bit of the field is seen set.
     *
     * <p>It is what makes the next "this button does nothing" report answerable from a log alone:
     * the button's bit is named here even when this app has no switch for it, so a remote whose
     * ARM button turns out to be another bit says so instead of staying a guess.
     */
    private static void announceProtocolBits(int pressed) {
        for (int bit = 0; bit < Integer.SIZE; bit++) {
            final int mask = 1 << bit;
            if ((pressed & mask) == 0) {
                continue;
            }
            synchronized (DjiMsdkBridge.class) {
                if (!sProtocolBitSeen.add(bit)) {
                    continue;
                }
            }
            Log.i(TAG, "dji: DJI's protocol stream uses button bit " + bit
                    + " (0x" + Integer.toHexString(mask) + "): " + protocolBitName(bit));
        }
    }

    /**
     * The bit of the field a button from the remote's own log is carried in, or -1 for a name
     * this packet has no bit for.
     */
    private static int protocolBitOf(String name) {
        switch (name) {
            case "PAUSE": return 4;
            case "GOHOME": return 5;
            case "C1": return 18;
            case "C2": return 19;
            case "C3": return 20;
            case "C4": return 21;
            default: return isTakeoffName(name) ? 10 : -1;
        }
    }

    /**
     * Whether DJI's protocol stream has been seen to carry this button at all.
     *
     * <p>Only such a button is taken away from the remote's own log. A button whose bit never
     * appears - because this firmware puts it somewhere else, or does not send it - keeps the
     * log as its reader, which is what "the stream is alive, so everything comes from it" used
     * to remove.
     */
    private static boolean protocolCarries(String name) {
        final int bit = protocolBitOf(name);
        if (bit < 0) {
            return false;
        }
        synchronized (DjiMsdkBridge.class) {
            return sProtocolBitSeen.contains(bit);
        }
    }

    /** What each bit of the field is, as far as this app decodes it. */
    private static String protocolBitName(int bit) {
        switch (bit) {
            case 4: return "pause -> SD";
            case 5: return "go-home / landing";
            case 6: return "photo -> the photo switch";
            case 7: return "focus (not mapped)";
            case 8: return "record -> SC";
            case 9: return "FN (not mapped)";
            case 10: return "takeoff / ARM -> SA";
            case 11: case 12: case 13: case 14: case 15:
                return "5-way (the packet's reader once the raw reports are not arriving)";
            case 16: case 17: return "three-position switch code -> SB";
            case 18: return "C1 -> SF";
            case 19: return "C2 -> SG";
            case 20: return "C3 -> SH";
            case 21: return "C4 / round button";
            default: return "not mapped here";
        }
    }

    private static void dispatchProtocolBits(int pressed, int released) {
        // Every button here is a press-only reader, wired in the same way the remote's own log is:
        // RcButtons merges its copy with the SDK's, the log's and the raw report's, so one
        // physical press still moves the switch once - and a press those readers missed is
        // exactly what this reader is for. (Gating on "is the other reader delivering" was tried
        // first and is wrong: that state is per remote, not per press, so a single press the log
        // missed stayed dead - which is what C1/C2/C3 "sometimes doing nothing" was.)
        if ((pressed & PROTO_PAUSE) != 0) {
            protocolPress(SLOT_PAUSE, "pause");
        }
        if ((pressed & PROTO_RECORD) != 0) {
            protocolPress(SLOT_VIDEO, "video");
        }
        if ((pressed & PROTO_C1) != 0) {
            protocolPress(SLOT_C1, "C1");
        }
        if ((pressed & PROTO_C2) != 0) {
            protocolPress(SLOT_C2, "C2");
        }
        if ((pressed & PROTO_C3) != 0) {
            protocolPress(SLOT_C3, "C3");
        }
        if ((pressed & PROTO_C4) != 0) {
            protocolPress(SLOT_ROUND, "round button");
        }

        if ((pressed & PROTO_GOHOME) != 0) {
            if (REMOTE.goHomeLands) {
                // The landing switch, driven the way the remote's own log drives it.
                protocolPress(SW_SA, "landing");
            } else if (goHomePress()) {
                // The H key: counted exactly as the SDK's own callback counts it, and merged
                // with that callback's copy of the same press (see goHomePress).
                Log.i(TAG, "dji: go-home from DJI's protocol stream");
                sGoHomeAt = SystemClock.uptimeMillis();
                nativeOnDjiGoHome();
            }
        }
        if ((released & PROTO_GOHOME) != 0 && !REMOTE.goHomeLands && sGoHomeAt != 0) {
            // The hold this button answers to is a long press of the return key, and the packet
            // carries its release as well - so the duration the SDK's callback used to measure
            // comes from the bits here. Only where the packet is the reader for this button
            // (RcModel.packetOnly): everywhere else the SDK's own callback already counts it.
            final long held = SystemClock.uptimeMillis() - sGoHomeAt;
            sGoHomeAt = 0;
            if (REMOTE.packetOnly) {
                Log.i(TAG, "dji: go-home released after " + held + " ms");
                if (held >= HOLD_FOR_EXIT_MS) {
                    try {
                        nativeOnDjiGoHomeHeld();
                    } catch (Throwable t) {
                        Log.w(TAG, "dji: could not send the long press", t);
                    }
                }
            }
        }

        // The photo button is a switch that steps on every press and both of its edges are in
        // this packet, so it goes through the same latch the other two readers use.
        if ((pressed & PROTO_PHOTO) != 0) {
            shutterEdge(true, RcButtons.SOURCE_PROTOCOL);
        }
        if ((released & PROTO_PHOTO) != 0) {
            shutterEdge(false, RcButtons.SOURCE_PROTOCOL);
        }
    }

    /** One press from DJI's protocol stream; RcButtons drops it if another reader had it too. */
    private static void protocolPress(int index, String label) {
        if (index < 0) {
            return;
        }
        if (RcButtons.tap(index, RcButtons.SOURCE_PROTOCOL) != RcButtons.PRESS) {
            logMerged(label, RcButtons.SOURCE_PROTOCOL, index);
            return;
        }
        Log.i(TAG, "dji: " + label + " from DJI's protocol stream");
        toggleSwitch(index, label, RcButtons.SOURCE_PROTOCOL);
    }

    /**
     * One press of a button the remote reported in its own log - see RcDpadLog for why that log
     * is the reliable reader for these and not the SDK.
     *
     * <p>All of them are press-only buttons, and each press steps its switch. Where the SDK, the
     * raw report or both also carry the same button, their copies are merged with this one by
     * RcButtons, so a press that both readers see still counts once. The 5-way, the shutter, the
     * focus and the record buttons are not mapped from here at all: the first four are in the
     * joystick's raw USB reports, and for the two camera buttons the raw bit is the reliable
     * reader on this remote - see onRawShutter and onRawRecordButton.
     */
    /** One log line the first time the protocol stream makes the log step aside. */
    private static boolean sLogStoodAside;

    static void onDpadPress(final String name) {
        // DJI's own protocol stream reports every one of these buttons with its real press
        // timing (see onProtocolBits), while this log line is only written at the *release*.
        // Where the stream is delivering there is nothing left for the log to add: its copy is a
        // second, later press of the same button, which is what a long press turned into two
        // toggles - the "C1/C2/C3 sometimes do nothing" report. So the log is the reader only
        // while the protocol stream is not delivering (a remote whose library does not answer,
        // or before the first packet). It stands aside per button, not as a whole: a blanket rule
        // takes the log away from a button whose bit this firmware never sets, and the ARM button
        // is exactly the one that cannot afford it - the log is its only other reader.
        if (RcProtocolInputs.delivering() && protocolCarries(name)) {
            if (!sLogStoodAside) {
                sLogStoodAside = true;
                Log.i(TAG, "dji: the remote's own log stands aside for DJI's protocol stream");
            }
            return;
        }
        // Whether this reader may move a switch at all is the remote's own business (see
        // RcModel.logDrivesSwitches). On the RC Plus 2 the SDK and Android key codes already
        // deliver every one of these buttons, so a copy from the log would only ever be a
        // duplicate; on the others the log is the reader that keeps arriving while the SDK's
        // keys go silent, and RcButtons merges its copy with the other readers' anyway. The
        // pause button is on this path everywhere: SD is its slot on every remote.
        if (!REMOTE.logDrivesSwitches && !"PAUSE".equals(name)) {
            return;
        }
        final int index;
        final String label;
        switch (name) {
            case "PAUSE":  index = SLOT_PAUSE; label = "pause"; break;
            // The remote's own landing / return-to-home button. Where it IS a switch (RcModel
            // .goHomeLands) the log is the reader that keeps arriving while the SDK's keys are
            // silent (see listenGoHome for the other one), and the two are merged, so a press
            // lands whichever of them is having a good day. Where it is the 5-way's trim
            // modifier instead - the RC Plus 2's H key and, since it is the same button here,
            // the RC Plus's return-home button - nothing may move SA: the SDK is what counts
            // those presses (nativeOnDjiGoHome), and counting the log's copy as well would arm
            // the trim mode on half the clicks it takes. SA is the takeoff button there, and a
            // takeoff-shaped name for it is handled by the default branch below.
            case "GOHOME":
                if (!REMOTE.goHomeLands) return;
                index = SW_SA;    label = "landing"; break;
            case "C1":     index = SLOT_C1;  label = "C1"; break;
            case "C2":     index = SLOT_C2;  label = "C2"; break;
            case "C3":     index = SLOT_C3;  label = "C3"; break;
            case "C4":
                // The round button beside the screen, under the name the remote's log uses for
                // it - the same press the joystick report delivers as byte 16 bit 0x01, merged
                // with it by RcButtons.
                if (SLOT_ROUND < 0) return;
                index = SLOT_ROUND;
                label = "round button";
                break;
            case "UP": case "DOWN": case "LEFT": case "RIGHT": case "MIDDLE":
            case "SHUTTER": case "FOCUS": case "RECORD":
                return;
            default:
                // The takeoff button, the one with the red/green LED. On the RC Plus 2 the SDK
                // key for it (KeyRCAuthLedButtonDown) is what drives SA; the RC Plus has not
                // been measured for that key, and its own log is already the reader that covers
                // the buttons the SDK does not deliver there (C1/C2/C3), so a takeoff-shaped
                // name in that log drives the same switch. Only where SA *is* the takeoff
                // button: on the Pro family SA is the landing button (RcModel.goHomeLands).
                if (!REMOTE.goHomeLands && isTakeoffName(name)) {
                    if (sTakeoffName == null) {
                        sTakeoffName = name;
                        Log.i(TAG, "dji: the remote's own log calls the takeoff button '"
                                + name + "'");
                    }
                    index = SW_SA;
                    label = "takeoff";
                    break;
                }
                // Something this app has never seen: worth one line, so a new control can be
                // identified from the log rather than guessed at.
                announceDpad(name);
                return;
        }
        // This reader writes one line per press and never a release (see RcDpadLog), so the
        // switch is stepped straight away - and RcButtons drops the copy when one of the readers
        // that does report both edges has already counted this press.
        if (RcButtons.tap(index, RcButtons.SOURCE_LOG) != RcButtons.PRESS) {
            logMerged(label, RcButtons.SOURCE_LOG, index);
            return;
        }
        toggleSwitch(index, label, RcButtons.SOURCE_LOG);
    }

    /** One log line the first time each unknown action turns up. */
    private static final java.util.Set<String> sDpadSeen = new java.util.HashSet<>();

    /** The name the takeoff button turned out to have in the remote's own log, once seen. */
    private static String sTakeoffName;

    /**
     * Whether a name from the remote's own log reads like its takeoff / LED button. The log
     * names each control with its own {@code ACTION_KEY_*} constant, and this is the one whose
     * name is not known - the RC Plus is the remote whose SDK key for the button has not been
     * seen to answer, and it is the only one that needs this reader. Matching on the word
     * instead of on one exact spelling is deliberate: the constant could be TAKEOFF,
     * TAKEOFF_LANDING or ONEKEYTAKEOFF. The name that matched is logged the first time, so a
     * log always says which one it was.
     */
    private static boolean isTakeoffName(String name) {
        return name.contains("TAKEOFF") || name.contains("TAKE_OFF")
                || name.contains("AUTHLED") || name.contains("AUTH_LED");
    }

    /** Kept for {@link #announceDpad}: a Toast needs a context, the reader has none. */
    private static Application sApp;

    /**
     * The first press of a button this app has no mapping for: one line in the log, and - because
     * this runs on the remote and a dead button is otherwise indistinguishable from a button with
     * no name here - the same sentence on the screen, once per name. That is how a remote whose
     * buttons are only in its own log gets its names written down without adb.
     */
    private static void announceDpad(final String name) {
        synchronized (DjiMsdkBridge.class) {
            if (!sDpadSeen.add(name)) {
                return;
            }
            Log.i(TAG, "dji: the remote logged an unknown button '" + name
                    + "' - it has no EdgeTX mapping yet");
        }

        final Application app = sApp;
        if (app == null) {
            return;
        }
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(app, "遥控器按键 '" + name + "' 还没映射到 EdgeTX 开关",
                            Toast.LENGTH_LONG).show();
                } catch (Throwable t) {
                    Log.w(TAG, "dji: could not show '" + name + "'", t);
                }
            }
        });
    }

    private static String describe(FiveDimensionPressedStatus status) {
        if (status == null) {
            return "null";
        }
        return "up=" + status.getUpwards()
                + " down=" + status.getDownwards()
                + " left=" + status.getLeftwards()
                + " right=" + status.getRightwards()
                + " press=" + status.getMiddlePressed();
    }
}

