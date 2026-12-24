package app.homepad;

import java.io.*;
import java.math.BigInteger;
import java.net.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.interfaces.*;
import java.security.spec.*;
import java.util.*;

/** Runs commands on a Fire TV the way a computer with ADB does: one connection, one command at a time. */
final class Adb implements Closeable, FireKeys.Channel {
    static final class NotAllowed extends IOException { NotAllowed() { super("not allowed"); } }
    /** Delivery cannot be ruled out. Never turn this into a second press. */
    static final class Unconfirmed extends IOException {
        Unconfirmed(IOException e) { super("TV did not confirm the press", e); }
    }
    private static final int CNXN = 0x4e584e43, AUTH = 0x48545541, OPEN = 0x4e45504f, OKAY = 0x59414b4f, WRTE = 0x45545257, CLSE = 0x45534c43;
    private static final byte[] SHA1 = {0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14};
    private final Socket s;
    private final DataInputStream in;
    private final OutputStream out;
    private int next = 1, cmd, a0, a1;
    volatile boolean open;

    /** One local authorization per room. A new stick never inherits another screen's approval. */
    static KeyPair key(TvWire w, String room) throws GeneralSecurityException {
        synchronized (Adb.class) {
            String key = "adbkey_" + room;
            String k = w.get(key);
            KeyFactory f = KeyFactory.getInstance("RSA");
            if (k != null) {
                RSAPrivateCrtKey p = (RSAPrivateCrtKey) f.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(k)));
                return new KeyPair(f.generatePublic(new RSAPublicKeySpec(p.getModulus(), p.getPublicExponent())), p);
            }
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(new RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4));
            KeyPair p = g.generateKeyPair();
            w.put(key, Base64.getEncoder().encodeToString(p.getPrivate().getEncoded()));
            return p;
        }
    }

    /** ask = send our key when the TV doesn't know it, which puts a question on its screen. */
    Adb(Socket k, String host, int port, KeyPair key, boolean ask, int wait) throws IOException {
        s = k;
        try {
            s.connect(new InetSocketAddress(host, port), 3000);
            s.setTcpNoDelay(true);
            s.setSoTimeout(5000);
            in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            out = s.getOutputStream();
            send(CNXN, 0x01000000, 4096, "host::\0".getBytes(StandardCharsets.UTF_8));
            boolean signed = false, asked = false;
            while (true) {
                byte[] d = recv();
                if (cmd == CNXN) break;
                if (cmd != AUTH || a0 != 1) throw new IOException("unexpected answer");
                if (!signed) { signed = true; send(AUTH, 2, 0, sign(key, d)); }
                else if (ask && !asked) { asked = true; s.setSoTimeout(wait); send(AUTH, 3, 0, pub((RSAPublicKey) key.getPublic())); }
                else throw new NotAllowed();
            }
            open = true;
        } catch (GeneralSecurityException e) { close(); throw new IOException(e);
        } catch (IOException | RuntimeException e) { close(); throw e; }
    }

    static byte[] sign(KeyPair k, byte[] token) throws GeneralSecurityException {
        byte[] m = Arrays.copyOf(SHA1, SHA1.length + token.length);
        System.arraycopy(token, 0, m, SHA1.length, token.length);
        Signature g = Signature.getInstance("NONEwithRSA");
        g.initSign(k.getPrivate());
        g.update(m);
        return g.sign();
    }

    /** Android's own layout for a public key: size, -1/n mod 2^32, n, 2^4096 mod n, exponent, all little-endian. */
    static byte[] pub(RSAPublicKey k) {
        BigInteger n = k.getModulus(), w = BigInteger.ONE.shiftLeft(32);
        ByteBuffer b = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(64).putInt(w.subtract(n.mod(w).modInverse(w)).intValue()).put(little(n)).put(little(BigInteger.ONE.shiftLeft(4096).mod(n))).putInt(k.getPublicExponent().intValue());
        return (Base64.getEncoder().encodeToString(b.array()) + " homepad@android\0").getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] little(BigInteger v) {
        byte[] a = v.toByteArray(), r = new byte[256];
        for (int i = 0; i < 256 && i < a.length; i++) r[i] = a[a.length - 1 - i];
        return r;
    }

    private void send(int c, int x, int y, byte[] d) throws IOException {
        int sum = 0;
        for (byte b : d) sum += b & 255;
        ByteBuffer b = ByteBuffer.allocate(24 + d.length).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(c).putInt(x).putInt(y).putInt(d.length).putInt(sum).putInt(~c).put(d);
        out.write(b.array());
        out.flush();
    }

    private byte[] recv() throws IOException {
        byte[] h = new byte[24];
        in.readFully(h);
        ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        cmd = b.getInt(); a0 = b.getInt(); a1 = b.getInt();
        int n = b.getInt();
        if (n < 0 || n > 1 << 20) throw new IOException("bad length");
        byte[] d = new byte[n];
        in.readFully(d);
        return d;
    }

    synchronized String shell(String line, int wait) throws IOException {
        return shell(line, wait, false);
    }

    synchronized String shell(String line, int wait, boolean press) throws IOException {
        boolean accepted = false;
        try {
            s.setSoTimeout(wait);
            int me = next++;
            send(OPEN, me, 0, ("shell:" + line + "\0").getBytes(StandardCharsets.UTF_8));
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            while (true) {
                byte[] d = recv();
                if (a1 != me) continue; // the end of an earlier command
                if (cmd == OKAY) accepted = true;
                else if (cmd == WRTE) { accepted = true; o.write(d, 0, d.length); send(OKAY, me, a0, new byte[0]); if (o.size() > 4_000_000) throw new IOException("too much"); }
                else if (cmd == CLSE) {
                    if (a0 == 0 && !accepted) throw new IOException("Shell refused");
                    if (a0 != 0) send(CLSE, me, a0, new byte[0]);
                    return o.toString("UTF-8");
                }
            }
        } catch (IOException e) { close(); if (press && accepted) throw new Unconfirmed(e); throw e; }
    }

    // The input connection owns one raw (non-PTY) shell. Status uses another socket.
    private int local, remote;
    private final StringBuilder lines = new StringBuilder();

    @Override public String query(String command) throws IOException { return shell(command, 4000); }

    @Override public synchronized String begin(String command) throws IOException {
        local = next++;
        remote = 0;
        s.setSoTimeout(4000);
        send(OPEN, local, 0, ("shell:" + command + "\0").getBytes(StandardCharsets.UTF_8));
        return reply(false);
    }

    @Override public synchronized String exchange(String line) throws IOException {
        if (!open || remote == 0) throw new EOFException();
        try {
            send(WRTE, local, remote, (line + "\n").getBytes(StandardCharsets.US_ASCII));
            return reply(true);
        } catch (IOException e) { close(); throw new Unconfirmed(e); }
    }

    /** ADB may split a line, or return the shell output before the transport ACK. */
    private String reply(boolean writing) throws IOException {
        boolean ack = false;
        while (true) {
            int end = lines.indexOf("\n");
            if (ack && end >= 0) {
                String line = lines.substring(0, end).trim();
                lines.delete(0, end + 1);
                return line;
            }
            byte[] d = recv();
            if (a1 != local) continue;
            if (cmd == CLSE) throw new EOFException("Input stream closed");
            if (cmd == OKAY) {
                if (!writing) remote = a0;
                ack = true;
            } else if (cmd == WRTE) {
                send(OKAY, local, a0, new byte[0]);
                lines.append(new String(d, StandardCharsets.US_ASCII));
                if (lines.length() > 1024) throw new IOException("Unexpected TV response");
            }
        }
    }

    @Override public void close() { open = false; try { s.close(); } catch (IOException ignored) { } }
}
