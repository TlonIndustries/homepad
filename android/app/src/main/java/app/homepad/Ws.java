package app.homepad;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.*;
import javax.net.ssl.*;

/** A small websocket client, enough for the TVs. One thread reads, any thread may send. */
final class Ws implements Closeable {
    private final Socket s;
    private final DataInputStream in;
    private final OutputStream out;
    volatile boolean open = true;

    final String peerKey;
    // TV certificates are usually self-signed. Discovery and explicit pairing
    // carry no saved credentials. Subsequent connections require the approved key.
    private static SSLSocketFactory factory(String expected) throws IOException {
        try {
            SSLContext c = SSLContext.getInstance("TLS");
            c.init(null, new TrustManager[]{new X509ExtendedTrustManager() {
                public void checkClientTrusted(X509Certificate[] a, String b) throws CertificateException {
                    throw new CertificateException("Not a TLS server");
                }
                public void checkServerTrusted(X509Certificate[] a, String b) throws CertificateException {
                    if (a == null || a.length == 0 || expected != null && !expected.equals(key(a[0])))
                        throw new CertificateException("TV key changed");
                }
                public void checkClientTrusted(X509Certificate[] a, String b, Socket s) throws CertificateException { checkClientTrusted(a,b); }
                public void checkServerTrusted(X509Certificate[] a, String b, Socket s) throws CertificateException { checkServerTrusted(a,b); }
                public void checkClientTrusted(X509Certificate[] a, String b, SSLEngine e) throws CertificateException { checkClientTrusted(a,b); }
                public void checkServerTrusted(X509Certificate[] a, String b, SSLEngine e) throws CertificateException { checkServerTrusted(a,b); }
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            }}, new SecureRandom());
            return c.getSocketFactory();
        } catch (GeneralSecurityException e) { throw new IOException(e); }
    }

    private static String key(java.security.cert.Certificate certificate) {
        return Base64.getEncoder().encodeToString(certificate.getPublicKey().getEncoded());
    }

    Ws(Socket plain, String host, int port, String path, boolean tls, int connectMs) throws IOException {
        this(plain,host,port,path,tls,connectMs,null);
    }

    Ws(Socket plain, String host, int port, String path, boolean tls, int connectMs, String expected) throws IOException {
        Socket k = plain;
        try {
            k.connect(new InetSocketAddress(host, port), connectMs);
            k.setTcpNoDelay(true);
            k.setSoTimeout(6000);
            if (tls) {
                SSLSocket t = (SSLSocket) factory(expected).createSocket(k,host,port,true);
                k = t;
                t.startHandshake();
                peerKey = key(t.getSession().getPeerCertificates()[0]);
            } else peerKey = null;
            in = new DataInputStream(new BufferedInputStream(k.getInputStream()));
            out = k.getOutputStream();
            byte[] r = new byte[16];
            new SecureRandom().nextBytes(r);
            out.write(("GET " + path + " HTTP/1.1\r\nHost: " + host + ":" + port + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: " + Base64.getEncoder().encodeToString(r) + "\r\nSec-WebSocket-Version: 13\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String first = line();
            if (!first.contains(" 101")) throw new IOException("no websocket: " + first);
            while (!line().isEmpty()) { }
            s = k;
        } catch (IOException | RuntimeException e) { try { k.close(); } catch (IOException ignored) { } throw e; }
    }

    private String line() throws IOException {
        StringBuilder b = new StringBuilder();
        for (int c; (c = in.readUnsignedByte()) != '\n'; ) { if (c != '\r') b.append((char) c); if (b.length() > 8192) throw new IOException("long header"); }
        return b.toString();
    }

    void send(String text) throws IOException { frame(1, text.getBytes(StandardCharsets.UTF_8)); }

    private synchronized void frame(int op, byte[] d) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(d.length + 14);
        b.write(0x80 | op);
        if (d.length < 126) b.write(0x80 | d.length);
        else if (d.length < 65536) { b.write(0x80 | 126); b.write(d.length >> 8); b.write(d.length); }
        else { b.write(0x80 | 127); for (int i = 7; i >= 0; i--) b.write((int) ((long) d.length >> (8 * i))); }
        byte[] m = new byte[4];
        new SecureRandom().nextBytes(m);
        b.write(m, 0, 4);
        for (int i = 0; i < d.length; i++) b.write(d[i] ^ m[i & 3]);
        try { out.write(b.toByteArray()); out.flush(); } catch (IOException e) { close(); throw e; }
    }

    /** The next text message. wait 0 = for as long as it takes. */
    String read(int wait) throws IOException {
        try {
            s.setSoTimeout(wait);
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            while (true) {
                int a = in.readUnsignedByte(), op = a & 15, b = in.readUnsignedByte();
                long n = b & 127;
                if (n == 126) n = in.readUnsignedShort(); else if (n == 127) n = in.readLong();
                if (n < 0 || n > 8_000_000 - all.size()) throw new IOException("too long");
                byte[] m = new byte[4], d = new byte[(int) n];
                if ((b & 128) != 0) in.readFully(m);
                in.readFully(d);
                if ((b & 128) != 0) for (int i = 0; i < d.length; i++) d[i] ^= m[i & 3];
                if (op == 8) throw new EOFException("closed");
                if (op == 9) { frame(10, d); continue; }
                if (op == 10) continue;
                all.write(d, 0, d.length);
                if ((a & 128) != 0) return new String(all.toByteArray(), StandardCharsets.UTF_8);
            }
        } catch (IOException e) { close(); throw e; }
    }

    @Override public void close() { open = false; try { s.close(); } catch (IOException ignored) { } }
}
