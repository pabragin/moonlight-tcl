package com.limelight.shell;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * The little of the adb protocol needed to run one shell command on this device's own adbd over TCP:
 * CNXN, AUTH with an RSA key, OPEN "shell:", WRTE/OKAY, CLSE. Message layout and key format as in
 * AOSP packages/modules/adb (protocol.txt, crypto/rsa_2048_key.cpp).
 */
public final class LocalAdb {
    static final int A_CNXN = 0x4e584e43;
    static final int A_AUTH = 0x48545541;
    static final int A_OPEN = 0x4e45504f;
    static final int A_OKAY = 0x59414b4f;
    static final int A_CLSE = 0x45534c43;
    static final int A_WRTE = 0x45545257;

    static final int AUTH_TOKEN = 1;
    static final int AUTH_SIGNATURE = 2;
    static final int AUTH_RSAPUBLICKEY = 3;

    /** The protocol version that still carries payload checksums; every adbd speaks it */
    private static final int VERSION = 0x01000000;
    private static final int MAX_PAYLOAD = 4096;
    private static final int MAX_INCOMING_PAYLOAD = 1024 * 1024;
    private static final int MAX_OUTPUT = 64 * 1024;
    private static final int TOKEN_SIZE = 20;
    private static final int KEY_WORDS = 64;
    private static final int LOCAL_ID = 1;

    /** DER prefix of a SHA-1 DigestInfo: adb signs its token as if it were a SHA-1 digest */
    private static final byte[] SHA1_DIGEST_INFO = {
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14};

    /** The key that identifies this client to adbd. */
    public interface Identity {
        /** PKCS#1 v1.5 signature over the bytes as they are (no hashing). */
        byte[] signRaw(byte[] data) throws Exception;

        /** What adbd stores once the user accepts the key: publicKeyPayload() of the same key. */
        byte[] publicKey();
    }

    /** adbd does not know this key and nobody accepted it on the screen within the wait. */
    public static final class NotAuthorizedException extends IOException {
        NotAuthorizedException() {
            super("adb key not accepted");
        }
    }

    private LocalAdb() {
    }

    /**
     * Runs a shell command and returns what it printed. A key adbd does not know yet is offered to it only
     * when authWaitMs is above zero: adbd then asks the user on the screen and this call waits that long
     * for the answer. With zero an unknown key fails at once and nothing appears on the screen.
     */
    public static String shell(String host, int port, Identity identity, String command,
                               int connectTimeoutMs, int ioTimeoutMs, int authWaitMs) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(ioTimeoutMs);
            DataInputStream in = new DataInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();

            out.write(message(A_CNXN, VERSION, MAX_PAYLOAD, "host::\0".getBytes(StandardCharsets.US_ASCII)));
            boolean signatureSent = false;
            while (true) {
                Message m = read(in);
                if (m.command == A_CNXN) {
                    break;
                }
                if (m.command != A_AUTH || m.arg0 != AUTH_TOKEN) {
                    throw new IOException("unexpected adb message " + Integer.toHexString(m.command));
                }
                if (!signatureSent) {
                    signatureSent = true;
                    byte[] signature;
                    try {
                        signature = identity.signRaw(signaturePayload(m.payload));
                    } catch (Exception e) {
                        throw new IOException("cannot sign adb token", e);
                    }
                    out.write(message(A_AUTH, AUTH_SIGNATURE, 0, signature));
                }
                else if (authWaitMs <= 0) {
                    throw new NotAuthorizedException();
                }
                else {
                    // adbd asks the user now; its answer is CNXN, or nothing at all
                    out.write(message(A_AUTH, AUTH_RSAPUBLICKEY, 0, identity.publicKey()));
                    socket.setSoTimeout(authWaitMs);
                    try {
                        m = read(in);
                    } catch (SocketTimeoutException e) {
                        throw new NotAuthorizedException();
                    }
                    if (m.command != A_CNXN) {
                        throw new NotAuthorizedException();
                    }
                    socket.setSoTimeout(ioTimeoutMs);
                    break;
                }
            }

            out.write(message(A_OPEN, LOCAL_ID, 0, ("shell:" + command + "\0").getBytes(StandardCharsets.UTF_8)));
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            while (true) {
                Message m = read(in);
                if (m.command == A_WRTE) {
                    if (output.size() < MAX_OUTPUT) {
                        output.write(m.payload, 0, Math.min(m.payload.length, MAX_OUTPUT - output.size()));
                    }
                    out.write(message(A_OKAY, LOCAL_ID, m.arg0, new byte[0]));
                }
                else if (m.command == A_CLSE) {
                    out.write(message(A_CLSE, LOCAL_ID, m.arg0, new byte[0]));
                    break;
                }
                else if (m.command != A_OKAY) {
                    throw new IOException("unexpected adb message " + Integer.toHexString(m.command));
                }
            }
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    static final class Message {
        int command, arg0, arg1;
        byte[] payload;
    }

    private static Message read(DataInputStream in) throws IOException {
        byte[] header = new byte[24];
        in.readFully(header);
        ByteBuffer b = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        Message m = new Message();
        m.command = b.getInt();
        m.arg0 = b.getInt();
        m.arg1 = b.getInt();
        int length = b.getInt();
        b.getInt(); // checksum
        if (b.getInt() != ~m.command || length < 0 || length > MAX_INCOMING_PAYLOAD) {
            throw new IOException("malformed adb message");
        }
        m.payload = new byte[length];
        in.readFully(m.payload);
        return m;
    }

    /** One message: 24-byte little-endian header (command, two arguments, length, byte sum, ~command), payload. */
    static byte[] message(int command, int arg0, int arg1, byte[] payload) {
        int sum = 0;
        for (byte value : payload) {
            sum += value & 0xFF;
        }
        ByteBuffer b = ByteBuffer.allocate(24 + payload.length).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(command).putInt(arg0).putInt(arg1).putInt(payload.length).putInt(sum).putInt(~command);
        b.put(payload);
        return b.array();
    }

    /** What gets signed for an AUTH token: the token dressed as a SHA-1 DigestInfo. */
    static byte[] signaturePayload(byte[] token) throws IOException {
        if (token.length != TOKEN_SIZE) {
            throw new IOException("adb token of " + token.length + " bytes");
        }
        byte[] data = new byte[SHA1_DIGEST_INFO.length + TOKEN_SIZE];
        System.arraycopy(SHA1_DIGEST_INFO, 0, data, 0, SHA1_DIGEST_INFO.length);
        System.arraycopy(token, 0, data, SHA1_DIGEST_INFO.length, TOKEN_SIZE);
        return data;
    }

    /**
     * adb's own binary form of a 2048-bit RSA public key, all little-endian: word count (64),
     * -1/n mod 2^32, the modulus, R^2 mod n with R = 2^2048, the exponent. 524 bytes.
     */
    static byte[] encodePublicKey(BigInteger modulus, BigInteger exponent) {
        if (modulus.bitLength() != KEY_WORDS * 32) {
            throw new IllegalArgumentException("adb needs a 2048-bit key");
        }
        BigInteger word = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = word.subtract(modulus.mod(word).modInverse(word));
        BigInteger rr = BigInteger.ONE.shiftLeft(KEY_WORDS * 32 * 2).mod(modulus);
        ByteBuffer b = ByteBuffer.allocate(4 + 4 + KEY_WORDS * 4 * 2 + 4).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(KEY_WORDS);
        b.putInt(n0inv.intValue());
        b.put(littleEndian(modulus, KEY_WORDS * 4));
        b.put(littleEndian(rr, KEY_WORDS * 4));
        b.putInt(exponent.intValue());
        return b.array();
    }

    /** The AUTH RSAPUBLICKEY payload: base64 of the encoded key, a space, a name for the list of keys, NUL. */
    static byte[] publicKeyPayload(BigInteger modulus, BigInteger exponent, String name) {
        String text = java.util.Base64.getEncoder().encodeToString(encodePublicKey(modulus, exponent)) + " " + name + "\0";
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] littleEndian(BigInteger value, int size) {
        byte[] big = value.toByteArray();
        byte[] little = new byte[size];
        for (int i = 0; i < size && i < big.length; i++) {
            little[i] = big[big.length - 1 - i];
        }
        return little;
    }
}
