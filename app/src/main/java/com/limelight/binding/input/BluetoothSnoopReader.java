package com.limelight.binding.input;

import android.util.SparseArray;

import com.limelight.LimeLog;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * Raw HID input reports of Bluetooth gamepads, read from the Bluetooth stack's own packet log.
 *
 * Android hands an app only what the kernel's HID driver decoded; the generic driver drops the vendor
 * bytes where a pad keeps its charge and its motion sensors, and the HID host answers a GET_REPORT with
 * an empty template. With "Bluetooth HCI snoop log" set to "Enabled" in the developer options the stack
 * also serves every HCI packet as a btsnoop stream on 127.0.0.1:8872 (SnoopLoggerSocket in AOSP's
 * packages/modules/Bluetooth), and that stream carries the reports as the pad sent them.
 *
 * Only classic-Bluetooth HID input reports on the interrupt channel are handed out (ACL data received,
 * a dynamic L2CAP channel, HIDP DATA/input header 0xA1). Links that came up while the reader listens are
 * known by address; older links only by their ACL handle.
 */
public final class BluetoothSnoopReader {
    public interface Listener {
        /**
         * Reader thread. The report starts at buffer[offset] with its report ID and is only valid during
         * the call.
         */
        void onHidInputReport(int aclHandle, byte[] buffer, int offset, int length);

        /** Reader thread. The link with this handle is gone. */
        void onLinkDown(int aclHandle);
    }

    public static final String HOST = "127.0.0.1";
    public static final int PORT = 8872;

    private static final int CONNECT_TIMEOUT_MS = 1500;
    private static final long RETRY_MS = 15_000;
    private static final int MAX_PACKET = 4096;
    private static final byte[] MAGIC = {'b', 't', 's', 'n', 'o', 'o', 'p', 0};

    private static final int H4_ACL = 0x02;
    private static final int H4_EVENT = 0x04;
    private static final int EVT_CONNECTION_COMPLETE = 0x03;
    private static final int EVT_DISCONNECTION_COMPLETE = 0x05;
    private static final int FLAG_RECEIVED = 0x01;
    private static final int FIRST_DYNAMIC_CID = 0x0040;
    private static final int HIDP_DATA_INPUT = 0xA1;

    private final Listener listener;
    private final SparseArray<String> addresses = new SparseArray<>();
    private volatile boolean running;
    private volatile boolean connected;
    // The TV served its packet log at least once in this process: a reader that is just reconnecting will get it again
    private static volatile boolean everServed;
    private volatile Socket socket;
    private Thread thread;

    public BluetoothSnoopReader(Listener listener) {
        this.listener = listener;
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        thread = new Thread(this::run, "bt-snoop");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void close() {
        running = false;
        Socket s = socket;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
    }

    /** The TV has served its packet log in this process (the log is on, a reader may be between connections). */
    public static boolean wasEverServed() {
        return everServed;
    }

    /** The stream is open: reports will come. */
    public boolean isConnected() {
        return connected;
    }

    /** Reader thread only. The address behind a link that came up while listening, upper case; else null. */
    public String addressOf(int aclHandle) {
        return addresses.get(aclHandle);
    }

    private void run() {
        boolean complained = false;
        while (running) {
            try (Socket s = new Socket()) {
                socket = s;
                s.connect(new InetSocketAddress(HOST, PORT), CONNECT_TIMEOUT_MS);
                DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(s.getInputStream(), 16 * 1024));
                byte[] header = new byte[16];
                in.readFully(header);
                for (int i = 0; i < MAGIC.length; i++) {
                    if (header[i] != MAGIC[i]) {
                        throw new IOException("not a btsnoop stream");
                    }
                }
                connected = true;
                everServed = true;
                complained = false;
                LimeLog.info("Bluetooth packet log: reading");
                pump(in);
            } catch (IOException e) {
                if (running && !complained) {
                    complained = true;
                    LimeLog.info("Bluetooth packet log: not available (" + e.getMessage() + ")");
                }
            } finally {
                connected = false;
                socket = null;
                addresses.clear();
            }
            if (!running) {
                break;
            }
            try {
                Thread.sleep(RETRY_MS);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    private void pump(DataInputStream in) throws IOException {
        byte[] record = new byte[24];
        byte[] packet = new byte[MAX_PACKET];
        while (running) {
            in.readFully(record);
            int length = be32(record, 4);
            int flags = be32(record, 8);
            if (length < 0 || length > MAX_PACKET) {
                throw new IOException("btsnoop record of " + length + " bytes");
            }
            in.readFully(packet, 0, length);
            if ((flags & FLAG_RECEIVED) != 0) {
                dispatch(packet, length);
            }
        }
    }

    /** One received H4 packet. Package-private for the tests. */
    void dispatch(byte[] p, int length) {
        if (length < 1) {
            return;
        }
        int type = p[0] & 0xFF;
        if (type == H4_ACL) {
            // H4 type, handle+flags (2), ACL length (2), L2CAP length (2), channel (2), payload
            if (length < 10) {
                return;
            }
            int handleAndFlags = le16(p, 1);
            boolean firstFragment = ((handleAndFlags >> 12) & 0x3) == 0x2;
            int aclLength = le16(p, 3);
            int l2capLength = le16(p, 5);
            int channel = le16(p, 7);
            // A report that spans several ACL packets is not put together: gamepad reports fit one
            if (!firstFragment || channel < FIRST_DYNAMIC_CID || l2capLength != aclLength - 4
                    || l2capLength < 2 || length < 9 + l2capLength || (p[9] & 0xFF) != HIDP_DATA_INPUT) {
                return;
            }
            listener.onHidInputReport(handleAndFlags & 0x0FFF, p, 10, l2capLength - 1);
        }
        else if (type == H4_EVENT && length >= 3) {
            int event = p[1] & 0xFF;
            if (event == EVT_CONNECTION_COMPLETE && length >= 12 && p[3] == 0) {
                // status, handle (2), address (6, little-endian)
                int handle = le16(p, 4) & 0x0FFF;
                addresses.put(handle, String.format("%02X:%02X:%02X:%02X:%02X:%02X",
                        p[11], p[10], p[9], p[8], p[7], p[6]));
            }
            else if (event == EVT_DISCONNECTION_COMPLETE && length >= 6 && p[3] == 0) {
                int handle = le16(p, 4) & 0x0FFF;
                addresses.remove(handle);
                listener.onLinkDown(handle);
            }
        }
    }

    private static int le16(byte[] b, int offset) {
        return (b[offset] & 0xFF) | ((b[offset + 1] & 0xFF) << 8);
    }

    private static int be32(byte[] b, int offset) {
        return ((b[offset] & 0xFF) << 24) | ((b[offset + 1] & 0xFF) << 16) | ((b[offset + 2] & 0xFF) << 8) | (b[offset + 3] & 0xFF);
    }
}
