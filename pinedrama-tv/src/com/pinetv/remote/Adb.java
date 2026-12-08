package com.pinetv.remote;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.HashMap;
import java.util.Map;

import javax.crypto.Cipher;

/** Minimal ADB client that talks to the stick's own adbd on 127.0.0.1:5555. */
public class Adb {
    static final int CNXN = 0x4e584e43, AUTH = 0x48545541, OPEN = 0x4e45504f,
            OKAY = 0x59414b4f, CLSE = 0x45534c43, WRTE = 0x45545257;
    static final int VERSION = 0x01000000, MAXDATA = 4096;
    private static final byte[] SHA1_PREFIX = {0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02,
            0x1a, 0x05, 0x00, 0x04, 0x14};

    public interface Listener {
        void onData(byte[] data);
    }

    private final Context ctx;
    private Socket sock;
    private DataInputStream in;
    private OutputStream out;
    private int nextId = 1;
    private final Map<Integer, Stream> streams = new HashMap<Integer, Stream>();
    private volatile boolean closed;

    public Adb(Context c) {
        ctx = c;
    }

    public class Stream {
        final int local;
        int remote;
        final Listener listener;
        final Object lock = new Object();
        boolean ready, canWrite = true, dead;

        Stream(int l, Listener li) {
            local = l;
            listener = li;
        }

        public void write(String s) throws IOException {
            byte[] b = s.getBytes("UTF-8");
            synchronized (lock) {
                long until = System.currentTimeMillis() + 5000;
                while (!canWrite && !dead && System.currentTimeMillis() < until) {
                    try { lock.wait(200); } catch (InterruptedException e) { return; }
                }
                if (dead) throw new IOException("stream closed");
                canWrite = false;
            }
            send(WRTE, local, remote, b);
        }

        public boolean isDead() {
            return dead;
        }
    }

    /** Connects and authenticates. Blocks while the TV shows its "Allow USB debugging?" prompt. */
    public void connect() throws Exception {
        sock = new Socket();
        sock.connect(new InetSocketAddress("127.0.0.1", 5555), 3000);
        sock.setTcpNoDelay(true);
        in = new DataInputStream(sock.getInputStream());
        out = sock.getOutputStream();
        Log.i("PineTV", "socket open, sending CNXN");
        send(CNXN, VERSION, MAXDATA, "host::\0".getBytes("UTF-8"));
        KeyPair kp = keys();
        boolean sentSig = false;
        while (true) {
            Msg m = read();
            Log.i("PineTV", "auth step got " + Integer.toHexString(m.cmd) + " arg0=" + m.arg0);
            if (m.cmd == CNXN) break;
            if (m.cmd != AUTH) continue;
            if (!sentSig) {
                sentSig = true;
                send(AUTH, 2, 0, sign(kp.getPrivate(), m.data));
            } else {
                sock.setSoTimeout(0);
                send(AUTH, 3, 0, pubKey((RSAPublicKey) kp.getPublic()));
            }
        }
        Thread t = new Thread(new Runnable() {
            public void run() {
                loop();
            }
        }, "adb-reader");
        t.setDaemon(true);
        t.start();
    }

    public boolean isClosed() {
        return closed;
    }

    public void close() {
        closed = true;
        try { sock.close(); } catch (Exception ignored) { }
    }

    /** Opens a service such as "shell:" and waits until adbd accepts it. */
    public Stream open(String service, Listener l) throws Exception {
        Stream s;
        synchronized (streams) {
            s = new Stream(nextId++, l);
            streams.put(s.local, s);
        }
        send(OPEN, s.local, 0, (service + "\0").getBytes("UTF-8"));
        synchronized (s.lock) {
            long until = System.currentTimeMillis() + 5000;
            while (!s.ready && !s.dead && System.currentTimeMillis() < until) s.lock.wait(200);
        }
        if (!s.ready) throw new IOException("adb refused " + service);
        return s;
    }

    private void loop() {
        try {
            while (!closed) {
                Msg m = read();
                Stream s;
                synchronized (streams) {
                    s = streams.get(m.arg1);
                }
                if (s == null) continue;
                if (m.cmd == OKAY) {
                    synchronized (s.lock) {
                        s.remote = m.arg0;
                        s.ready = true;
                        s.canWrite = true;
                        s.lock.notifyAll();
                    }
                } else if (m.cmd == WRTE) {
                    send(OKAY, s.local, s.remote, null);
                    if (s.listener != null) s.listener.onData(m.data);
                } else if (m.cmd == CLSE) {
                    synchronized (s.lock) {
                        s.dead = true;
                        s.lock.notifyAll();
                    }
                    synchronized (streams) {
                        streams.remove(s.local);
                    }
                }
            }
        } catch (Exception e) {
            closed = true;
        }
        synchronized (streams) {
            for (Stream s : streams.values()) {
                synchronized (s.lock) {
                    s.dead = true;
                    s.lock.notifyAll();
                }
            }
            streams.clear();
        }
    }

    // ---- wire format ----

    static class Msg {
        int cmd, arg0, arg1;
        byte[] data;
    }

    private Msg read() throws IOException {
        byte[] h = new byte[24];
        in.readFully(h);
        ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        Msg m = new Msg();
        m.cmd = b.getInt();
        m.arg0 = b.getInt();
        m.arg1 = b.getInt();
        int len = b.getInt();
        m.data = new byte[len];
        in.readFully(m.data);
        return m;
    }

    private synchronized void send(int cmd, int a0, int a1, byte[] data) throws IOException {
        int len = data == null ? 0 : data.length;
        int sum = 0;
        for (int i = 0; i < len; i++) sum += data[i] & 0xff;
        ByteBuffer b = ByteBuffer.allocate(24 + len).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(cmd).putInt(a0).putInt(a1).putInt(len).putInt(sum).putInt(cmd ^ 0xffffffff);
        if (len > 0) b.put(data);
        out.write(b.array());
        out.flush();
    }

    // ---- keys ----

    private KeyPair keys() throws Exception {
        File pri = new File(ctx.getFilesDir(), "adbkey"), pub = new File(ctx.getFilesDir(), "adbkey.pub");
        KeyFactory kf = KeyFactory.getInstance("RSA");
        if (pri.exists() && pub.exists()) {
            return new KeyPair(kf.generatePublic(new X509EncodedKeySpec(readAll(pub))),
                    kf.generatePrivate(new PKCS8EncodedKeySpec(readAll(pri))));
        }
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        KeyPair kp = g.generateKeyPair();
        writeAll(pri, kp.getPrivate().getEncoded());
        writeAll(pub, kp.getPublic().getEncoded());
        return kp;
    }

    private static byte[] sign(PrivateKey k, byte[] token) throws Exception {
        Cipher c = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        c.init(Cipher.ENCRYPT_MODE, k);
        c.update(SHA1_PREFIX);
        return c.doFinal(token);
    }

    /** Android's mincrypt RSAPublicKey layout, base64, then a name. */
    private static byte[] pubKey(RSAPublicKey k) throws Exception {
        int words = 64;
        BigInteger n = k.getModulus();
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = n.mod(r32).modInverse(r32).negate().mod(r32);
        BigInteger rr = BigInteger.ONE.shiftLeft(words * 32 * 2).mod(n);
        ByteBuffer b = ByteBuffer.allocate(4 + 4 + words * 4 * 2 + 4).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(words);
        b.putInt(n0inv.intValue());
        for (int i = 0; i < words; i++) b.putInt(n.shiftRight(32 * i).mod(r32).intValue());
        for (int i = 0; i < words; i++) b.putInt(rr.shiftRight(32 * i).mod(r32).intValue());
        b.putInt(k.getPublicExponent().intValue());
        String s = Base64.encodeToString(b.array(), Base64.NO_WRAP) + " PineDrama-TV-Remote\0";
        return s.getBytes("UTF-8");
    }

    private static byte[] readAll(File f) throws IOException {
        byte[] b = new byte[(int) f.length()];
        DataInputStream d = new DataInputStream(new FileInputStream(f));
        try { d.readFully(b); } finally { d.close(); }
        return b;
    }

    private static void writeAll(File f, byte[] b) throws IOException {
        FileOutputStream o = new FileOutputStream(f);
        try { o.write(b); } finally { o.close(); }
    }
}
