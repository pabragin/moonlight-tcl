package com.limelight.shell;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import com.limelight.LimeLog;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Starts and stops PadReconnectDaemon. The daemon must run as the shell user, so the app asks the TV's
 * own adbd for it: a TCP connection to 127.0.0.1, the app's adb key (kept in the Android keystore), one
 * shell command. That needs network debugging switched on in the TV's developer options and the key
 * accepted once on the screen ("always allow").
 *
 * TCL's firmware does not deliver BOOT_COMPLETED or MY_PACKAGE_REPLACED to an app that is not running
 * ("[TclAppBoot]: Skipping delivery of static ... for auto run", seen on V655), so on these TVs the
 * daemon comes back only when Moonlight TCL is opened; the receiver stays for firmware that lets it through.
 */
public final class PadReconnectStarter {
    public static final String PREF_KEY = "checkbox_pad_reconnect";

    public enum Result {
        /** The daemon is up (after stop(): the command went through) */
        RUNNING,
        /** Nothing listens on the adb port: network debugging is off */
        ADB_OFF,
        /** adbd does not know the app's key (and, when asked, the user did not accept it) */
        NOT_AUTHORIZED,
        FAILED
    }

    static final String PROCESS_NAME = "moonlight_padreconnect";
    private static final String KEY_ALIAS = "moonlight-local-adb";
    private static final String KEY_NAME = "moonlight-tcl@tv";
    private static final String ADB_HOST = "127.0.0.1";
    private static final int ADB_PORT = 5555;
    private static final int CONNECT_TIMEOUT_MS = 2_000;
    private static final int IO_TIMEOUT_MS = 10_000;
    /** How long the "allow debugging?" dialog may stay on the screen when the user has just flipped the switch */
    private static final int AUTH_WAIT_MS = 60_000;
    /** Right after boot adbd may not listen yet */
    private static final int BACKGROUND_ATTEMPTS = 3;
    private static final long BACKGROUND_RETRY_MS = 8_000;

    private static final AtomicBoolean backgroundStartDone = new AtomicBoolean();

    private PadReconnectStarter() {
    }

    public static boolean isEnabled(Context context) {
        return android.preference.PreferenceManager.getDefaultSharedPreferences(context).getBoolean(PREF_KEY, false);
    }

    /**
     * Blocking. interactive: the user is looking at the screen, so adbd may show its dialog for a key it
     * does not know; otherwise an unknown key is a quiet NOT_AUTHORIZED.
     */
    public static Result start(Context context, boolean interactive) {
        String apk = context.getPackageCodePath();
        // A copy left from before an update runs old code and leaves a few seconds later; while it lives it holds
        // the lock and the new copy would refuse to start. So whatever runs is stopped first.
        String command = killAll() + "; sleep 0.5; CLASSPATH='" + apk + "' nohup app_process /system/bin --nice-name=" + PROCESS_NAME
                + " " + PadReconnectDaemon.class.getName() + " >/dev/null 2>&1 & sleep 2; " + printIfRunning();
        return run(command, interactive, "RUNNING");
    }

    /** Blocking. */
    public static Result stop() {
        String command = killAll() + "; echo STOPPED";
        // RUNNING here reads "the command went through"
        return run(command, false, "STOPPED");
    }

    private static String killAll() {
        return "ps -A -o PID,NAME | while read p n; do [ \"$n\" = " + PROCESS_NAME + " ] && kill $p; done";
    }

    private static String printIfRunning() {
        return "ps -A -o NAME | grep -qx " + PROCESS_NAME + " && echo RUNNING";
    }

    private static Result run(String command, boolean interactive, String expected) {
        try {
            String output = LocalAdb.shell(ADB_HOST, ADB_PORT, new KeystoreIdentity(), command,
                    CONNECT_TIMEOUT_MS, IO_TIMEOUT_MS, interactive ? AUTH_WAIT_MS : 0);
            if (output.contains(expected)) {
                return Result.RUNNING;
            }
            LimeLog.warning("Pad reconnect helper: unexpected answer: " + output.trim());
            return Result.FAILED;
        } catch (ConnectException | SocketTimeoutException e) {
            return Result.ADB_OFF;
        } catch (LocalAdb.NotAuthorizedException e) {
            return Result.NOT_AUTHORIZED;
        } catch (Exception e) {
            LimeLog.warning("Pad reconnect helper: " + e);
            return Result.FAILED;
        }
    }

    /** Once per app process, off the main thread: the daemon is started when the setting is on. */
    public static void startInBackgroundIfEnabled(Context context) {
        final Context app = context.getApplicationContext();
        if (!isEnabled(app) || !backgroundStartDone.compareAndSet(false, true)) {
            return;
        }
        new Thread(() -> startWithRetries(app), "pad-reconnect-start").start();
    }

    private static void startWithRetries(Context app) {
        Result result = Result.FAILED;
        for (int attempt = 0; attempt < BACKGROUND_ATTEMPTS; attempt++) {
            result = start(app, false);
            if (result != Result.ADB_OFF) {
                break;
            }
            try {
                Thread.sleep(BACKGROUND_RETRY_MS);
            } catch (InterruptedException e) {
                break;
            }
        }
        LimeLog.info("Pad reconnect helper: " + result);
    }

    /** After a boot and after an update of the app (the daemon of the old version has exited by itself). */
    public static final class BootReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            final Context app = context.getApplicationContext();
            if (!isEnabled(app) || !backgroundStartDone.compareAndSet(false, true)) {
                return;
            }
            final PendingResult pending = goAsync();
            new Thread(() -> {
                try {
                    startWithRetries(app);
                } finally {
                    pending.finish();
                }
            }, "pad-reconnect-start").start();
        }
    }

    /** A 2048-bit RSA key that never leaves the keystore; made on first use. */
    private static final class KeystoreIdentity implements LocalAdb.Identity {
        private final KeyStore keyStore;

        KeystoreIdentity() throws Exception {
            keyStore = KeyStore.getInstance("AndroidKeyStore");
            keyStore.load(null);
            if (!keyStore.containsAlias(KEY_ALIAS)) {
                KeyPairGenerator generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore");
                generator.initialize(new KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
                        .setKeySize(2048)
                        .setDigests(KeyProperties.DIGEST_NONE)
                        .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                        .build());
                generator.generateKeyPair();
            }
        }

        @Override
        public byte[] signRaw(byte[] data) throws Exception {
            Signature signature = Signature.getInstance("NONEwithRSA");
            signature.initSign((PrivateKey) keyStore.getKey(KEY_ALIAS, null));
            signature.update(data);
            return signature.sign();
        }

        @Override
        public byte[] publicKey() {
            try {
                RSAPublicKey key = (RSAPublicKey) keyStore.getCertificate(KEY_ALIAS).getPublicKey();
                return LocalAdb.publicKeyPayload(key.getModulus(), key.getPublicExponent(), KEY_NAME);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
