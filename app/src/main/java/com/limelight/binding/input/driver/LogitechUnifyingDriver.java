package com.limelight.binding.input.driver;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.os.Handler;
import android.os.SystemClock;

import com.limelight.LimeLog;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Self-contained USB driver for Logitech Unifying receivers (046D:C52B / C532)
 * using DJ mode for keyboard/mouse/consumer reports and dynamically probing
 * HID++ 2.0 feature 0x6100 (TOUCHPAD_RAW_XY) for raw multi-touch coordinates.
 */
final class LogitechUnifyingDriver implements UsbInputDriver {
    static final int LOGITECH_VID = 0x046D;
    static final int LOGITECH_PID_UNIFYING_1 = 0xC52B;
    static final int LOGITECH_PID_UNIFYING_2 = 0xC532;

    static final byte LOGITECH_REPORT_ID_DJ_SHORT = 0x20;
    static final byte LOGITECH_DJ_TYPE_KEYBOARD = 0x01;
    static final byte LOGITECH_DJ_TYPE_MOUSE = 0x02;
    static final byte LOGITECH_DJ_TYPE_CONSUMER = 0x03;

    private static final int HID_CLASS_REQ_OUT = 0x21;
    private static final int HID_REQ_SET_REPORT = 0x09;
    private static final int HID_OUTPUT_REPORT_DJ_SHORT = 0x0220;
    private static final int HID_OUTPUT_REPORT_HIDPP_LONG = 0x0211;
    private static final int LOGITECH_DJ_REPORT_LENGTH = 15;
    private static final byte LOGITECH_DJ_NOTIF_CONNECTION_STATUS = 0x42;

    private static final byte HIDPP_REPORT_ID_SHORT = 0x10;
    private static final byte HIDPP_REPORT_ID_LONG = 0x11;
    private static final int HIDPP_REPORT_LONG_LENGTH = 20;
    private static final int HIDPP_SW_ID = 0x0A;
    private static final int HIDPP_FEATURE_ROOT_INDEX = 0x00;
    private static final int HIDPP_CMD_ROOT_GET_FEATURE = 0x00;
    private static final int HIDPP_PAGE_TOUCHPAD_RAW_XY = 0x6100;
    private static final int HIDPP_CMD_TOUCHPAD_GET_RAW_INFO = 0x00;
    private static final int HIDPP_CMD_TOUCHPAD_SET_RAW_REPORT_STATE = 0x20;
    private static final byte HIDPP_EVENT_TOUCHPAD_RAW_XY = 0x00;
    private static final byte HIDPP_RAW_STATE_ENHANCED = 0x05;
    private static final byte HIDPP_RAW_STATE_BASIC = 0x01;
    private static final byte HIDPP_RAW_STATE_DISABLED = 0x00;
    private static final int HIDPP_ERROR_1P0 = 0x8F;
    private static final int HIDPP_ERROR_2P0 = 0xFF;
    private static final int HIDPP_MAX_SLOT = UsbHidKeyboardParser.MAX_SLOT;
    private static final int DJ_FALLBACK_MOTION_COUNT = 3;
    private static final long DJ_FALLBACK_WINDOW_MS = 50L;
    private static final int CONTROL_TIMEOUT_MS = 500;
    private static final int TEARDOWN_TIMEOUT_MS = 200;

    static final UsbInputDriver.Factory FACTORY = new UsbInputDriver.Factory() {
        @Override
        public boolean canClaim(UsbDevice device) {
            return findLogitechDjInterface(device) != null;
        }

        @Override
        public UsbInputDriver open(UsbDevice device,
                                   UsbDeviceConnection connection,
                                   Handler mainHandler,
                                   UsbHidKeyboardParser.Listener listener) {
            UsbKeyboardManager.InterfaceMatch djMatch = findLogitechDjInterface(device);
            if (djMatch == null) {
                return null;
            }

            List<UsbInterface> claimed = new ArrayList<>();
            boolean djClaimed = false;
            for (int i = 0; i < device.getInterfaceCount(); i++) {
                UsbInterface iface = device.getInterface(i);
                if (iface.getInterfaceClass() != UsbConstants.USB_CLASS_HID) {
                    continue;
                }
                if (connection.claimInterface(iface, true)) {
                    claimed.add(iface);
                    if (iface.getId() == djMatch.iface.getId()) {
                        djClaimed = true;
                    }
                }
            }
            if (!djClaimed) {
                LimeLog.warning("Failed to claim Logitech DJ interface on " + device.getDeviceName());
                UsbKeyboardManager.releaseAndReattachAll(connection, claimed);
                return null;
            }

            int res = sendDjModeCommand(connection, djMatch.iface, true, CONTROL_TIMEOUT_MS);
            if (res < 0) {
                LimeLog.warning("Failed to enable Logitech DJ mode on " + device.getDeviceName() + ": " + res);
                UsbKeyboardManager.releaseAndReattachAll(connection, claimed);
                return null;
            }

            LimeLog.info("Claimed Logitech Unifying DJ receiver: " + device.getDeviceName());
            return new LogitechUnifyingDriver(
                    connection, djMatch.iface, claimed, djMatch.inEp, mainHandler, listener);
        }
    };

    interface HidppTransport {
        int sendHidpp20Long(int devIdx, int featureIdx, int functionId, byte... params);
        int sendDjMode(boolean enable);
        void sleepMs(long ms);
        void onRawTouchpadConfigured(int slot, TouchpadGestureProcessor.TouchpadSpec spec);
        void onRawXyReport(int slot, byte[] report, int length, long eventTimeMs);
        void onDjReport(byte[] report, int length, boolean suppressMotionAndScroll);
        boolean isRunning();
    }

    static final class LogitechHidppController {
        enum RawTouchpadState {
            UNPROBED,
            QUERYING_FEATURE,
            QUERYING_RAW_INFO,
            ENABLING_ENHANCED,
            ENABLING_BASIC,
            ACTIVE,
            UNSUPPORTED
        }

        private static final class SlotHidppState {
            RawTouchpadState state = RawTouchpadState.UNPROBED;
            int mtFeatureIndex;
            boolean rawRequested;
            byte rawStateParam;
            long probeSentMs;
            int probeAttempts;
            long lastRawXyMs;
            long lastRearmMs;
            int consecutiveDjMotionWithoutRaw;
            long firstDjMotionWithoutRawMs;
        }

        private final HidppTransport transport;
        private final SlotHidppState[] slots = new SlotHidppState[HIDPP_MAX_SLOT + 1];

        LogitechHidppController(HidppTransport transport) {
            this.transport = transport;
            for (int i = 0; i < slots.length; i++) {
                slots[i] = new SlotHidppState();
            }
        }

        RawTouchpadState getSlotState(int slot) {
            return slots[slot].state;
        }

        private void rearmRawMode(SlotHidppState s, int devIdx, long nowMs, long cooldownMs) {
            if (s.mtFeatureIndex > 0 && (nowMs - s.lastRearmMs) >= cooldownMs && transport.isRunning()) {
                s.lastRearmMs = nowMs;
                transport.sendHidpp20Long(devIdx, s.mtFeatureIndex,
                        HIDPP_CMD_TOUCHPAD_SET_RAW_REPORT_STATE, s.rawStateParam);
            }
        }

        void handleDjReport(byte[] buffer, int len, long nowMs) {
            int devIdx = buffer[1] & 0xFF;
            if (len >= 4 && buffer[2] == LOGITECH_DJ_NOTIF_CONNECTION_STATUS) {
                if (devIdx >= 1 && devIdx <= HIDPP_MAX_SLOT && (buffer[3] & 0x01) == 0) {
                    SlotHidppState s = slots[devIdx];
                    s.consecutiveDjMotionWithoutRaw = 0;
                    s.firstDjMotionWithoutRawMs = 0L;
                    if (s.state == RawTouchpadState.ACTIVE) {
                        rearmRawMode(s, devIdx, nowMs, 500L);
                    } else if (s.state != RawTouchpadState.UNSUPPORTED) {
                        s.probeAttempts = 0;
                        s.state = RawTouchpadState.UNPROBED;
                    }
                }
                return;
            }

            if (len < 10) {
                return;
            }
            byte reportType = buffer[2];
            if (reportType != LOGITECH_DJ_TYPE_KEYBOARD &&
                    reportType != LOGITECH_DJ_TYPE_MOUSE &&
                    reportType != LOGITECH_DJ_TYPE_CONSUMER) {
                return;
            }

            boolean suppressDjMotion = false;
            if (devIdx >= 1 && devIdx <= HIDPP_MAX_SLOT) {
                SlotHidppState s = slots[devIdx];
                maybeStartOrRetryTouchpadProbe(s, devIdx, nowMs);
                if (reportType == LOGITECH_DJ_TYPE_MOUSE && s.state == RawTouchpadState.ACTIVE) {
                    suppressDjMotion = true;
                    boolean hasMotionOrScroll = buffer[5] != 0 || buffer[6] != 0 || buffer[7] != 0 ||
                            buffer[8] != 0 || buffer[9] != 0;
                    if (hasMotionOrScroll &&
                            (s.lastRawXyMs == 0L || (nowMs - s.lastRawXyMs) >= 100L)) {
                        if (s.consecutiveDjMotionWithoutRaw == 0) {
                            s.firstDjMotionWithoutRawMs = nowMs;
                        }
                        s.consecutiveDjMotionWithoutRaw++;
                        if (s.consecutiveDjMotionWithoutRaw >= DJ_FALLBACK_MOTION_COUNT &&
                                (nowMs - s.firstDjMotionWithoutRawMs) >= DJ_FALLBACK_WINDOW_MS) {
                            suppressDjMotion = false;
                            rearmRawMode(s, devIdx, nowMs, 1000L);
                        }
                    }
                }
            }

            transport.onDjReport(buffer, len, suppressDjMotion);
        }

        private void maybeStartOrRetryTouchpadProbe(SlotHidppState s, int devIdx, long nowMs) {
            if (!transport.isRunning()) {
                return;
            }
            if (s.state == RawTouchpadState.ACTIVE || s.state == RawTouchpadState.UNSUPPORTED) {
                return;
            }
            if (s.state != RawTouchpadState.UNPROBED && (nowMs - s.probeSentMs) <= 1500L) {
                return;
            }
            if (s.probeAttempts >= 3) {
                s.state = RawTouchpadState.UNSUPPORTED;
                return;
            }
            s.probeAttempts++;
            s.probeSentMs = nowMs;
            s.state = RawTouchpadState.QUERYING_FEATURE;
            transport.sendHidpp20Long(devIdx, HIDPP_FEATURE_ROOT_INDEX, HIDPP_CMD_ROOT_GET_FEATURE,
                    (byte) (HIDPP_PAGE_TOUCHPAD_RAW_XY >> 8),
                    (byte) (HIDPP_PAGE_TOUCHPAD_RAW_XY & 0xFF));
        }

        void handleHidppReport(byte[] buffer, int len, long nowMs) {
            int devIdx = buffer[1] & 0xFF;
            if (devIdx < 1 || devIdx > HIDPP_MAX_SLOT) {
                return;
            }
            SlotHidppState s = slots[devIdx];

            boolean isErr1p0 = (buffer[0] == HIDPP_REPORT_ID_SHORT && (buffer[2] & 0xFF) == HIDPP_ERROR_1P0);
            boolean isErr2p0 = (buffer[0] == HIDPP_REPORT_ID_LONG && (buffer[2] & 0xFF) == HIDPP_ERROR_2P0);
            if (isErr1p0 || isErr2p0) {
                if (len >= 6 && (buffer[4] & 0x0F) == HIDPP_SW_ID) {
                    int errFeat = buffer[3] & 0xFF;
                    int errFunc = buffer[4] & 0xF0;
                    int errCode = buffer[5] & 0xFF;
                    if (s.state == RawTouchpadState.ENABLING_ENHANCED &&
                            errFeat == s.mtFeatureIndex &&
                            errFunc == HIDPP_CMD_TOUCHPAD_SET_RAW_REPORT_STATE) {
                        s.state = RawTouchpadState.ENABLING_BASIC;
                        s.rawStateParam = HIDPP_RAW_STATE_BASIC;
                        s.probeSentMs = nowMs;
                        if (transport.isRunning()) {
                            transport.sendHidpp20Long(devIdx, errFeat, HIDPP_CMD_TOUCHPAD_SET_RAW_REPORT_STATE,
                                    HIDPP_RAW_STATE_BASIC);
                        }
                    } else if (isErr1p0 && (errCode == 0x07 || errCode == 0x09)) {
                        s.state = RawTouchpadState.UNPROBED;
                    } else {
                        s.state = RawTouchpadState.UNSUPPORTED;
                    }
                }
                return;
            }

            int featIdx = buffer[2] & 0xFF;
            int funcAndSw = buffer[3] & 0xFF;
            if ((funcAndSw & 0x0F) == HIDPP_SW_ID) {
                int funcId = funcAndSw & 0xF0;
                if (s.state == RawTouchpadState.QUERYING_FEATURE &&
                        featIdx == HIDPP_FEATURE_ROOT_INDEX &&
                        funcId == HIDPP_CMD_ROOT_GET_FEATURE) {
                    int resolvedFeat = buffer[4] & 0xFF;
                    if (resolvedFeat == 0) {
                        s.state = RawTouchpadState.UNSUPPORTED;
                        return;
                    }
                    s.mtFeatureIndex = resolvedFeat;
                    s.state = RawTouchpadState.QUERYING_RAW_INFO;
                    s.probeSentMs = nowMs;
                    if (transport.isRunning()) {
                        transport.sendHidpp20Long(devIdx, resolvedFeat, HIDPP_CMD_TOUCHPAD_GET_RAW_INFO);
                    }
                } else if (s.state == RawTouchpadState.QUERYING_RAW_INFO &&
                        buffer[0] == HIDPP_REPORT_ID_LONG &&
                        len >= HIDPP_REPORT_LONG_LENGTH &&
                        featIdx == s.mtFeatureIndex &&
                        funcId == HIDPP_CMD_TOUCHPAD_GET_RAW_INFO) {
                    TouchpadGestureProcessor.TouchpadSpec spec = parseHidppRawInfo(buffer, len);
                    if (spec == null) {
                        s.state = RawTouchpadState.UNSUPPORTED;
                        return;
                    }
                    LimeLog.info("Logitech HID++ raw touchpad detected on slot " + devIdx +
                            " (feat=" + featIdx + ", " + spec.xSize + "x" + spec.ySize +
                            ", contacts=" + spec.maxContacts + ", origin=" + spec.origin +
                            ", res=" + spec.resUnitsPerMm + "/mm)");
                    transport.onRawTouchpadConfigured(devIdx, spec);
                    s.state = RawTouchpadState.ENABLING_ENHANCED;
                    s.rawStateParam = HIDPP_RAW_STATE_ENHANCED;
                    s.probeSentMs = nowMs;
                    s.rawRequested = true;
                    if (transport.isRunning()) {
                        transport.sendHidpp20Long(devIdx, featIdx, HIDPP_CMD_TOUCHPAD_SET_RAW_REPORT_STATE,
                                HIDPP_RAW_STATE_ENHANCED);
                    }
                } else if ((s.state == RawTouchpadState.ENABLING_ENHANCED ||
                        s.state == RawTouchpadState.ENABLING_BASIC) &&
                        featIdx == s.mtFeatureIndex &&
                        funcId == HIDPP_CMD_TOUCHPAD_SET_RAW_REPORT_STATE) {
                    s.state = RawTouchpadState.ACTIVE;
                    LimeLog.info("Enabled Logitech HID++ raw touchpad mode on slot " + devIdx +
                            " (state=0x" + Integer.toHexString(s.rawStateParam & 0xFF) + ")");
                }
                return;
            }

            if (buffer[0] == HIDPP_REPORT_ID_LONG &&
                    len >= HIDPP_REPORT_LONG_LENGTH &&
                    s.mtFeatureIndex > 0 &&
                    featIdx == s.mtFeatureIndex &&
                    buffer[3] == HIDPP_EVENT_TOUCHPAD_RAW_XY) {
                if (s.state == RawTouchpadState.ENABLING_ENHANCED ||
                        s.state == RawTouchpadState.ENABLING_BASIC) {
                    s.state = RawTouchpadState.ACTIVE;
                }
                s.lastRawXyMs = nowMs;
                s.consecutiveDjMotionWithoutRaw = 0;
                s.firstDjMotionWithoutRawMs = 0L;
                transport.onRawXyReport(devIdx, buffer, len, nowMs);
            }
        }

        void teardownHardware() {
            boolean disabledAnyRaw = false;
            for (int slot = 1; slot <= HIDPP_MAX_SLOT; slot++) {
                SlotHidppState s = slots[slot];
                if (s.rawRequested && s.mtFeatureIndex > 0) {
                    transport.sendHidpp20Long(slot, s.mtFeatureIndex, HIDPP_CMD_TOUCHPAD_SET_RAW_REPORT_STATE,
                            HIDPP_RAW_STATE_DISABLED);
                    disabledAnyRaw = true;
                }
            }
            if (disabledAnyRaw) {
                transport.sleepMs(30L);
            }
            transport.sendDjMode(false);
        }
    }

    private final UsbDeviceConnection connection;
    private final UsbInterface primaryIface;
    private final List<UsbInterface> claimedInterfaces;
    private final UsbEndpoint inEndpoint;
    private final Handler mainHandler;
    private final UsbHidKeyboardParser.Listener listener;
    private final UsbHidKeyboardParser parser = new UsbHidKeyboardParser();
    private final TouchpadGestureProcessor[] touchpadProcessors =
            new TouchpadGestureProcessor[HIDPP_MAX_SLOT + 1];
    private final LogitechHidppController hidppController;

    private volatile boolean stopped = false;
    private volatile boolean packetRunning = true;

    private LogitechUnifyingDriver(UsbDeviceConnection connection,
                                   UsbInterface primaryIface,
                                   List<UsbInterface> claimedInterfaces,
                                   UsbEndpoint inEndpoint,
                                   Handler mainHandler,
                                   UsbHidKeyboardParser.Listener listener) {
        this.connection = connection;
        this.primaryIface = primaryIface;
        this.claimedInterfaces = claimedInterfaces;
        this.inEndpoint = inEndpoint;
        this.mainHandler = mainHandler;
        this.listener = listener;
        this.hidppController = new LogitechHidppController(new HidppTransport() {
            @Override
            public int sendHidpp20Long(int devIdx, int featureIdx, int functionId, byte... params) {
                return LogitechUnifyingDriver.this.sendHidpp20Long(devIdx, featureIdx, functionId, params);
            }

            @Override
            public int sendDjMode(boolean enable) {
                return sendDjModeCommand(connection, primaryIface, enable, TEARDOWN_TIMEOUT_MS);
            }

            @Override
            public void sleepMs(long ms) {
                SystemClock.sleep(ms);
            }

            @Override
            public void onRawTouchpadConfigured(int slot, TouchpadGestureProcessor.TouchpadSpec spec) {
                mainHandler.post(() -> {
                    if (!stopped) {
                        touchpadProcessors[slot] = new TouchpadGestureProcessor(spec);
                    }
                });
            }

            @Override
            public void onRawXyReport(int slot, byte[] report, int length, long eventTimeMs) {
                final byte[] copy = Arrays.copyOf(report, length);
                mainHandler.post(() -> {
                    if (!stopped) {
                        TouchpadGestureProcessor proc = touchpadProcessors[slot];
                        if (proc != null) {
                            processHidppRawXyReport(copy, copy.length, eventTimeMs,
                                    parser.hasHeldMouseButtons(), proc, parser, listener);
                        }
                    }
                });
            }

            @Override
            public void onDjReport(byte[] report, int length, boolean suppressMotionAndScroll) {
                final byte[] copy = Arrays.copyOf(report, length);
                mainHandler.post(() -> {
                    if (!stopped) {
                        decodeDjReport(copy, copy.length, suppressMotionAndScroll, parser, listener);
                    }
                });
            }

            @Override
            public boolean isRunning() {
                return packetRunning && !stopped;
            }
        });
    }

    @Override
    public String getReaderThreadName() {
        return "UsbLogitechDjReader";
    }

    @Override
    public UsbEndpoint getInEndpoint() {
        return inEndpoint;
    }

    @Override
    public List<UsbInterface> getClaimedInterfaces() {
        return claimedInterfaces;
    }

    @Override
    public void onPacket(byte[] data, int length, long nowMs, boolean running) {
        packetRunning = running;
        if (length <= 0) {
            return;
        }
        if (data[0] == LOGITECH_REPORT_ID_DJ_SHORT) {
            hidppController.handleDjReport(data, length, nowMs);
        } else if ((data[0] == HIDPP_REPORT_ID_LONG && length >= HIDPP_REPORT_LONG_LENGTH) ||
                (data[0] == HIDPP_REPORT_ID_SHORT && length >= 7)) {
            hidppController.handleHidppReport(data, length, nowMs);
        }
    }

    @Override
    public void teardownHardware() {
        hidppController.teardownHardware();
    }

    @Override
    public void releaseHeldState() {
        for (int i = 1; i <= HIDPP_MAX_SLOT; i++) {
            if (touchpadProcessors[i] != null) {
                touchpadProcessors[i].reset();
            }
        }
        parser.releaseAll(listener);
    }

    @Override
    public void markStopped() {
        stopped = true;
        packetRunning = false;
    }

    static void decodeDjReport(byte[] data,
                               int length,
                               boolean suppressMouseMotionAndScroll,
                               UsbHidKeyboardParser parser,
                               UsbHidKeyboardParser.Listener listener) {
        if (data == null || parser == null || listener == null || length < 10 ||
                data[0] != LOGITECH_REPORT_ID_DJ_SHORT) {
            return;
        }
        int slot = data[1] & 0xFF;
        if (slot < 1 || slot > HIDPP_MAX_SLOT) {
            return;
        }

        byte reportType = data[2];
        switch (reportType) {
            case LOGITECH_DJ_TYPE_KEYBOARD:
                parser.processKeyboardReportForSlot(slot, data, 3, length, false, listener);
                break;

            case LOGITECH_DJ_TYPE_MOUSE:
                int buttons = data[3] & 0x1F;
                int rawX = (data[5] & 0xFF) | ((data[6] & 0x0F) << 8);
                int dx = (rawX & 0x800) != 0 ? (rawX | ~0xFFF) : rawX;
                int rawY = ((data[6] & 0xF0) >> 4) | ((data[7] & 0xFF) << 4);
                int dy = (rawY & 0x800) != 0 ? (rawY | ~0xFFF) : rawY;
                int vWheel = data[8];
                int hWheel = data[9];
                parser.processMouseReport(slot, buttons, dx, dy, vWheel, hWheel,
                        suppressMouseMotionAndScroll, listener);
                break;

            case LOGITECH_DJ_TYPE_CONSUMER:
                int usage0 = (data[3] & 0xFF) | ((data[4] & 0xFF) << 8);
                int usage1 = (data[5] & 0xFF) | ((data[6] & 0xFF) << 8);
                parser.processConsumerReport(slot, usage0, usage1, listener);
                break;

            default:
                break;
        }
    }

    static TouchpadGestureProcessor.TouchpadSpec parseHidppRawInfo(byte[] report, int length) {
        if (report == null || length < 19) {
            return null;
        }
        int xSize = ((report[4] & 0xFF) << 8) | (report[5] & 0xFF);
        int ySize = ((report[6] & 0xFF) << 8) | (report[7] & 0xFF);
        int maxContacts = report[11] & 0xFF;
        int origin = report[12] & 0xFF;
        boolean flipY = (origin == TouchpadGestureProcessor.ORIGIN_LOWER_LEFT) && (ySize > 0);
        int rawResDpi = ((report[17] & 0xFF) << 8) | (report[18] & 0xFF);
        int resUnitsPerMm = rawResDpi > 0
                ? Math.max(1, (rawResDpi * 2) / 51)
                : TouchpadGestureProcessor.DEFAULT_RES_UNITS_PER_MM;
        return new TouchpadGestureProcessor.TouchpadSpec(
                xSize, ySize, maxContacts, origin, resUnitsPerMm, flipY);
    }

    static void processHidppRawXyReport(byte[] data,
                                        int length,
                                        long eventTimeMs,
                                        boolean physicalButtonsHeld,
                                        TouchpadGestureProcessor processor,
                                        UsbHidKeyboardParser parser,
                                        UsbHidKeyboardParser.Listener listener) {
        if (data == null || length < 20 || processor == null || listener == null) {
            return;
        }

        boolean endOfFrame = (data[12] & 0x01) != 0;
        boolean spuriousFlag = ((data[12] >> 1) & 0x01) != 0;
        boolean padButton = ((data[12] >> 2) & 0x01) != 0;
        int fingerCount = data[19] & 0x0F;

        if (spuriousFlag) {
            processor.discardPending();
            return;
        }

        if (fingerCount > 0) {
            decodeRawXySlot(data, 6, processor);
            decodeRawXySlot(data, 13, processor);
        }

        if (endOfFrame || fingerCount <= 2) {
            int slot = data[1] & 0xFF;
            if (slot < 1 || slot > HIDPP_MAX_SLOT) {
                slot = 1;
            }
            processor.commitFrame(slot, eventTimeMs, padButton, physicalButtonsHeld, parser, listener);
        }
    }

    private static void decodeRawXySlot(byte[] data, int off, TouchpadGestureProcessor processor) {
        int contactType = (data[off] & 0xFF) >> 6;
        int x = ((data[off] & 0x3F) << 8) | (data[off + 1] & 0xFF);
        int contactStatus = (data[off + 2] & 0xFF) >> 6;
        int yRaw = ((data[off + 2] & 0x3F) << 8) | (data[off + 3] & 0xFF);
        int fingerId = (data[off + 6] & 0xFF) >> 4;

        if (contactType == 0 && contactStatus != 0) {
            processor.addContact(fingerId, x, yRaw);
        }
    }

    private static int sendDjModeCommand(UsbDeviceConnection connection,
                                         UsbInterface iface,
                                         boolean enable,
                                         int timeoutMs) {
        byte[] cmd = new byte[LOGITECH_DJ_REPORT_LENGTH];
        cmd[0] = LOGITECH_REPORT_ID_DJ_SHORT;
        cmd[1] = (byte) 0xFF;
        cmd[2] = (byte) 0x80;
        cmd[3] = enable ? (byte) 0x3F : (byte) 0x00;
        return connection.controlTransfer(
                HID_CLASS_REQ_OUT, HID_REQ_SET_REPORT, HID_OUTPUT_REPORT_DJ_SHORT,
                iface.getId(), cmd, cmd.length, timeoutMs);
    }

    private int sendHidpp20Long(int devIdx, int featureIdx, int functionId, byte... params) {
        byte[] pkt = new byte[HIDPP_REPORT_LONG_LENGTH];
        pkt[0] = HIDPP_REPORT_ID_LONG;
        pkt[1] = (byte) devIdx;
        pkt[2] = (byte) featureIdx;
        pkt[3] = (byte) ((functionId & 0xF0) | (HIDPP_SW_ID & 0x0F));
        if (params != null) {
            int count = Math.min(params.length, HIDPP_REPORT_LONG_LENGTH - 4);
            System.arraycopy(params, 0, pkt, 4, count);
        }
        return connection.controlTransfer(
                HID_CLASS_REQ_OUT, HID_REQ_SET_REPORT, HID_OUTPUT_REPORT_HIDPP_LONG,
                primaryIface.getId(), pkt, pkt.length, 200);
    }

    private static UsbKeyboardManager.InterfaceMatch findLogitechDjInterface(UsbDevice device) {
        if (device.getVendorId() != LOGITECH_VID) {
            return null;
        }
        int pid = device.getProductId();
        if (pid != LOGITECH_PID_UNIFYING_1 && pid != LOGITECH_PID_UNIFYING_2) {
            return null;
        }
        return UsbKeyboardManager.findHidInterface(device, 0, 0, LOGITECH_DJ_REPORT_LENGTH);
    }
}
