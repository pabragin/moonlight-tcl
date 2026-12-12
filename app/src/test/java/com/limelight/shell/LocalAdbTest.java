package com.limelight.shell;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;

public class LocalAdbTest {
    @Test
    public void messageHeaderIsLittleEndianWithByteSumAndMagic() {
        byte[] payload = "host::\0".getBytes(StandardCharsets.US_ASCII);
        ByteBuffer b = ByteBuffer.wrap(LocalAdb.message(LocalAdb.A_CNXN, 0x01000000, 4096, payload)).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(0x4e584e43, b.getInt());
        assertEquals(0x01000000, b.getInt());
        assertEquals(4096, b.getInt());
        assertEquals(7, b.getInt());
        assertEquals('h' + 'o' + 's' + 't' + ':' + ':', b.getInt());
        assertEquals(~0x4e584e43, b.getInt());
        byte[] rest = new byte[7];
        b.get(rest);
        assertArrayEquals(payload, rest);
    }

    @Test
    public void tokenIsSignedAsSha1DigestInfo() throws Exception {
        byte[] token = new byte[20];
        token[19] = 7;
        byte[] data = LocalAdb.signaturePayload(token);
        assertEquals(35, data.length);
        assertEquals(0x30, data[0]);
        assertEquals(0x14, data[14]);
        assertEquals(7, data[34]);
    }

    @Test
    public void publicKeyHasAdbLayout() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        RSAPublicKey key = (RSAPublicKey) generator.generateKeyPair().getPublic();
        BigInteger n = key.getModulus();

        byte[] encoded = LocalAdb.encodePublicKey(n, key.getPublicExponent());
        assertEquals(524, encoded.length);
        ByteBuffer b = ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(64, b.getInt());
        long n0inv = b.getInt() & 0xFFFFFFFFL;
        byte[] modulus = new byte[256];
        b.get(modulus);
        byte[] rr = new byte[256];
        b.get(rr);
        assertEquals(key.getPublicExponent().intValue(), b.getInt());

        assertEquals(n, fromLittleEndian(modulus));
        assertEquals(BigInteger.ONE.shiftLeft(4096).mod(n), fromLittleEndian(rr));
        // n * n0inv = -1 (mod 2^32)
        BigInteger word = BigInteger.ONE.shiftLeft(32);
        assertEquals(word.subtract(BigInteger.ONE), n.multiply(BigInteger.valueOf(n0inv)).mod(word));

        String payload = new String(LocalAdb.publicKeyPayload(n, key.getPublicExponent(), "moonlight@tv"), StandardCharsets.US_ASCII);
        assertTrue(payload.endsWith(" moonlight@tv\0"));
        assertEquals(700, payload.indexOf(' '));
    }

    private static BigInteger fromLittleEndian(byte[] little) {
        byte[] big = new byte[little.length];
        for (int i = 0; i < little.length; i++) {
            big[i] = little[little.length - 1 - i];
        }
        return new BigInteger(1, big);
    }
}
