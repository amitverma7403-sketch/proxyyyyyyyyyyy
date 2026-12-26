package com.nodemax.app;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * The phone's link to the server: one HTTPS connection that carries everything, so the mobile radio can sleep whenever
 * no traffic flows. The server opens numbered streams inside it; for each one the phone connects to the site and
 * passes the bytes both ways. There are no timers in here: every thread waits until something really happens.
 * Under heavy load the server asks for up to three extra connections ("lanes") and drops them again afterwards.
 * Plain Java on purpose (no Android classes), so it can be tested on any computer.
 */
final class Link {
    /** What the engine needs from the app around it. */
    interface Host {
        void busy();                       // traffic is moving: keep the CPU awake a little longer

        String report();                   // the status report as JSON

        void message(Link l, String json); // the server sent something that is not traffic

        void log(String s);
    }

    static final int LOST = 0;             // the link worked and then broke
    static final int NO_REACH = -1;        // could not reach the server at all
    // any other result of run() is the HTTP code the server answered instead of accepting the link

    private static final int OPEN = 1, DATA = 2, CLOSE = 3, WIN = 4, PING = 5, JSON = 6, OPENED = 7, PONG = 8;
    private static final int CHUNK = 16384, UP_WIN = 1 << 20, LANE_FULL = 1 << 20, LANE_OK = 1 << 18, MAX_STREAMS = 1100;
    private static final long STEP_MS = 250, CONNECT_MS = 10000, DNS_MS = 120000, DNS_OLD_MS = 6 * 3600000L;

    final AtomicLong carried = new AtomicLong();
    final AtomicLong opened = new AtomicLong();
    final AtomicInteger active = new AtomicInteger();
    // small counters for the panel, so a problem on one phone can be seen from there
    final AtomicInteger ok4 = new AtomicInteger(), ok6 = new AtomicInteger(), slow4 = new AtomicInteger(), slow6 = new AtomicInteger();
    final AtomicInteger dnsOk = new AtomicInteger(), dnsBackup = new AtomicInteger(), dnsBad = new AtomicInteger();
    private volatile long avoid4Until = 0;  // IPv4 did not answer lately: try IPv6 first until then
    private int bad4 = 0;                   // io thread only
    volatile long lastRx = 0;
    volatile boolean up = false;

    private final String url, token, session = UUID.randomUUID().toString();
    private final boolean test;            // test builds only: allows http and private addresses
    private final Host host;
    private final Lane[] lanes = new Lane[4];
    private final Selector selector;
    private final ConcurrentLinkedQueue<Runnable> tasks = new ConcurrentLinkedQueue<Runnable>();
    // one lookup per name at a time, so 64 is far more than ever runs; they end by themselves when idle
    private final ThreadPoolExecutor dns = new ThreadPoolExecutor(64, 64, 15, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>());
    private final Map<String, List<Object[]>> lookups = new HashMap<String, List<Object[]>>();  // name -> streams waiting for it
    private final Map<String, Object[]> dnsCache = new ConcurrentHashMap<String, Object[]>();
    private final PriorityQueue<Timer> timers = new PriorityQueue<Timer>();  // only while a site is being connected
    private volatile boolean stopped = false;
    private volatile Lane first;

    Link(String url, String token, boolean test, Host host) throws IOException {
        this.url = url;
        this.token = token;
        this.test = test;
        this.host = host;
        this.selector = Selector.open();
        dns.allowCoreThreadTimeOut(true);
        backup.allowCoreThreadTimeOut(true);
    }

    /** Connects and works until the link ends. Blocking. Returns LOST, NO_REACH or the server's HTTP code. */
    int run() {
        int r;
        try {
            Lane main = new Lane(0);
            first = main;
            r = main.connect();
            if (r != 101 || stopped) {
                main.close();
                return r == 101 ? LOST : r;
            }
            lanes[0] = main;
            Thread io = new Thread(new Runnable() {
                @Override
                public void run() {
                    ioLoop();
                }
            }, "link-io");
            io.start();
            up = true;
            main.startWriter();
            sendReport();
            main.readLoop();
            return LOST;
        } finally {
            stop();
        }
    }

    void stop() {
        stopped = true;
        up = false;
        Lane f = first;
        if (f != null) {
            f.close();
        }
        for (Lane l : lanes) {
            if (l != null) {
                l.close();
            }
        }
        dns.shutdownNow();
        backup.shutdownNow();
        selector.wakeup();
        if (lanes[0] == null) {  // the loop that normally closes it never started
            try {
                selector.close();
            } catch (IOException ignored) {
            }
        }
    }

    void sendReport() {
        send(host.report());
    }

    void send(String json) {
        Lane l = lanes[0];
        if (l != null && json != null) {
            try {
                l.frame(JSON, 0, json.getBytes("UTF-8"));
            } catch (IOException ignored) {
            }
        }
    }

    /** The server is busy with this phone and wants n connections in total. */
    void grow(int n) {
        for (int i = 1; i < Math.min(n, lanes.length); i++) {
            synchronized (lanes) {
                if (stopped || lanes[i] != null) {
                    continue;
                }
                lanes[i] = new Lane(i);
            }
            final Lane l = lanes[i];
            new Thread(new Runnable() {
                @Override
                public void run() {
                    if (l.connect() == 101 && !stopped) {
                        l.startWriter();
                        l.readLoop();
                    }
                    l.close();
                    synchronized (lanes) {
                        if (lanes[l.num] == l) {
                            lanes[l.num] = null;
                        }
                    }
                }
            }, "link-lane" + i).start();
        }
    }

    // ------------------------------------------------------------------ one connection to the server
    private final class Lane {
        final int num;
        final HashMap<Integer, Stream> streams = new HashMap<Integer, Stream>();  // io thread only
        final LinkedHashSet<Stream> waiting = new LinkedHashSet<Stream>();        // io thread only: paused, queue was full
        private final ArrayDeque<byte[]> q = new ArrayDeque<byte[]>();
        private volatile int queued = 0;
        private volatile boolean dead = false;
        private volatile Socket sock;
        private DataInputStream in;
        private OutputStream out;

        Lane(int num) {
            this.num = num;
        }

        int connect() {
            try {
                URL u = new URL(url);
                boolean tls = "https".equals(u.getProtocol());
                if (!tls && !test) {
                    return NO_REACH;
                }
                int port = u.getPort() > 0 ? u.getPort() : tls ? 443 : 80;
                Socket s = null;
                IOException last = null;
                for (InetAddress a : InetAddress.getAllByName(u.getHost())) {
                    s = new Socket();
                    sock = s;
                    try {
                        s.connect(new InetSocketAddress(a, port), 8000);
                        break;
                    } catch (IOException e) {
                        last = e;
                        s.close();
                        s = null;
                    }
                }
                if (s == null) {
                    throw last == null ? new IOException("no address") : last;
                }
                s.setTcpNoDelay(true);
                s.setSoTimeout(12000);
                if (tls) {
                    SSLSocket t = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(s, u.getHost(), port, true);
                    SSLParameters p = t.getSSLParameters();
                    p.setEndpointIdentificationAlgorithm("HTTPS");  // the certificate must be for this host
                    t.setSSLParameters(p);
                    t.startHandshake();
                    s = t;
                    sock = t;
                }
                in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 65536));
                out = new BufferedOutputStream(s.getOutputStream(), 32768);
                out.write(("GET " + u.getPath() + "/agent/link HTTP/1.1\r\nHost: " + u.getAuthority() + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                        + "Authorization: Bearer " + token + "\r\nX-Lane: " + num + "\r\nX-Session: " + session + "\r\n\r\n").getBytes("US-ASCII"));
                out.flush();
                StringBuilder head = new StringBuilder();
                while (head.indexOf("\r\n\r\n") < 0) {
                    int c = in.read();
                    if (c < 0 || head.length() > 8192) {
                        throw new IOException("bad answer");
                    }
                    head.append((char) c);
                }
                String h = head.toString();
                int code = Integer.parseInt(h.substring(9, 12));
                // a wrong token only counts when our own server says so, not some login page on public Wi-Fi
                if (code == 401 && !h.toLowerCase(java.util.Locale.US).contains("x-nodemax-link")) {
                    code = 502;
                }
                s.setSoTimeout(0);
                lastRx = System.currentTimeMillis();
                return code;
            } catch (Exception e) {
                host.log("link " + num + ": " + e);
                return NO_REACH;
            }
        }

        void startWriter() {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    writeLoop();
                }
            }, "link-out" + num).start();
        }

        void frame(int type, int sid, byte[] body) {
            byte[] f = new byte[7 + body.length];
            f[0] = (byte) type;
            f[1] = (byte) (sid >>> 24);
            f[2] = (byte) (sid >>> 16);
            f[3] = (byte) (sid >>> 8);
            f[4] = (byte) sid;
            f[5] = (byte) (body.length >>> 8);
            f[6] = (byte) body.length;
            System.arraycopy(body, 0, f, 7, body.length);
            push(f);
        }

        void push(byte[] f) {
            synchronized (q) {
                if (dead) {
                    return;
                }
                q.add(f);
                queued += f.length;
                q.notify();
            }
        }

        private void writeLoop() {
            try {
                while (true) {
                    byte[] f;
                    boolean more;
                    synchronized (q) {
                        while (q.isEmpty() && !dead) {
                            q.wait();
                        }
                        if (dead) {
                            return;
                        }
                        f = q.poll();
                        more = !q.isEmpty();
                    }
                    out.write(f);
                    if (!more) {
                        out.flush();
                    }
                    int left;
                    synchronized (q) {
                        queued -= f.length;
                        left = queued;
                    }
                    if (left < LANE_OK && left + f.length >= LANE_OK) {
                        post(new Runnable() {
                            @Override
                            public void run() {
                                resumeWaiting();
                            }
                        });
                    }
                }
            } catch (Exception e) {
                close();
            }
        }

        void resumeWaiting() {
            ArrayList<Stream> go = new ArrayList<Stream>(waiting);
            waiting.clear();
            for (Stream s : go) {
                s.interest();
            }
        }

        void readLoop() {
            try {
                while (!stopped) {
                    final int type = in.readUnsignedByte(), sid = in.readInt(), len = in.readUnsignedShort();
                    final byte[] b = new byte[len];
                    in.readFully(b);
                    lastRx = System.currentTimeMillis();
                    host.busy();
                    if (type == PING) {
                        frame(PONG, 0, b);
                    } else if (type == JSON) {
                        host.message(Link.this, new String(b, "UTF-8"));
                    } else if (type == OPEN) {
                        final Stream s = new Stream(this, sid);
                        post(new Runnable() {
                            @Override
                            public void run() {
                                streams.put(sid, s);
                                active.incrementAndGet();
                            }
                        });
                        final int port = ((b[0] & 255) << 8) | (b[1] & 255);
                        final String name = new String(b, 2, len - 2, "UTF-8");
                        lookUp(s, name, port);
                    } else if (type == DATA || type == WIN || type == CLOSE) {
                        post(new Runnable() {
                            @Override
                            public void run() {
                                Stream s = streams.get(sid);
                                if (s == null) {
                                    return;
                                }
                                if (type == DATA) {
                                    s.toSite(b);
                                } else if (type == WIN) {
                                    s.credit += ByteBuffer.wrap(b).getInt();
                                    s.interest();
                                } else {
                                    s.serverClosed();
                                }
                            }
                        });
                    }
                }
            } catch (Exception e) {
                if (!stopped && !dead) {
                    host.log("link " + num + " ended: " + e);
                }
            } finally {
                close();
            }
        }

        void close() {
            synchronized (q) {
                if (dead) {
                    return;
                }
                dead = true;
                q.clear();
                q.notifyAll();
            }
            try {
                Socket s = sock;
                if (s != null) {
                    s.close();
                }
            } catch (Exception ignored) {
            }
            post(new Runnable() {
                @Override
                public void run() {
                    for (Stream s : new ArrayList<Stream>(streams.values())) {
                        s.drop(false);
                    }
                }
            });
        }
    }

    // ------------------------------------------------------------------ one site connection (io thread only)
    private final class Stream {
        final Lane lane;
        final int sid;
        final List<Timer> tries = new ArrayList<Timer>();
        final ArrayDeque<ByteBuffer> pend = new ArrayDeque<ByteBuffer>();
        SocketChannel ch;
        SelectionKey key;
        InetAddress[] addrs;
        String name;
        int port, next = 0, open = 0, credit = UP_WIN, unacked = 0;
        int failCode = 4;
        long deadline;
        boolean gone = false, closeAfter = false, gotData = false;
        long lastWrite = 0;

        Stream(Lane lane, int sid) {
            this.lane = lane;
            this.sid = sid;
        }

        void fail(int code) {
            if (!gone && ch == null) {
                if (code == 3 || code == 9) {  // these addresses did not work: look the name up again next time
                    Object[] old = dnsCache.get(name == null ? "" : name);
                    if (old != null) {
                        old[1] = 0L;
                    }
                }
                lane.frame(OPENED, sid, new byte[]{(byte) code});
                drop(false);
            }
        }

        /** Tries the next address. A second one starts after 0.3 s if the first is slow, and the quickest wins. */
        void tryNext() {
            if (gone || ch != null) {
                return;
            }
            if (System.currentTimeMillis() > deadline) {
                for (Try t : attempts) {
                    note(t, false);
                }
                fail(9);
                return;
            }
            if (next >= addrs.length) {
                if (open == 0) {
                    fail(failCode);
                }
                return;
            }
            if (next == 0 && addrs.length > 1 && System.currentTimeMillis() < avoid4Until) {
                ArrayList<InetAddress> o = new ArrayList<InetAddress>();
                for (InetAddress x : addrs) {
                    if (!(x instanceof Inet4Address)) {
                        o.add(x);
                    }
                }
                for (InetAddress x : addrs) {
                    if (x instanceof Inet4Address) {
                        o.add(x);
                    }
                }
                addrs = o.toArray(new InetAddress[0]);
            }
            InetAddress a = addrs[next++];
            if (next < addrs.length) {
                timers.add(new Timer(this, System.currentTimeMillis() + STEP_MS));
            }
            SocketChannel c = null;
            try {
                c = SocketChannel.open();
                c.configureBlocking(false);
                c.socket().setTcpNoDelay(true);
                boolean now = c.connect(new InetSocketAddress(a, port));
                Try t = new Try(this, c, !(a instanceof Inet4Address));
                open++;
                attempts.add(t);
                if (now) {
                    connected(t);
                } else {
                    c.register(selector, SelectionKey.OP_CONNECT, t);
                }
            } catch (Exception e) {
                shut(c);
                // no socket at all means this phone is out of file handles: that is load, not a dead network
                failCode = c == null ? 1 : 3;
                tryNext();
            }
        }

        final List<Try> attempts = new ArrayList<Try>();

        void connected(Try t) throws IOException {
            ch = t.ch;
            note(t, true);
            for (Try o : attempts) {
                if (o != t) {
                    if (System.currentTimeMillis() - o.at > 2000) {
                        note(o, false);  // had plenty of time and still lost
                    }
                    shut(o.ch);
                }
            }
            attempts.clear();
            opened.incrementAndGet();
            lane.frame(OPENED, sid, new byte[]{0});
            key = ch.keyFor(selector);
            if (key == null) {
                key = ch.register(selector, 0, this);
            } else {
                key.attach(this);
            }
            flush();
        }

        void interest() {
            if (gone || key == null || !key.isValid()) {
                return;
            }
            int ops = pend.isEmpty() ? 0 : SelectionKey.OP_WRITE;
            if (credit > 0 && !closeAfter) {
                if (lane.queued > LANE_FULL) {
                    lane.waiting.add(this);
                } else {
                    ops |= SelectionKey.OP_READ;
                }
            }
            key.interestOps(ops);
        }

        void toSite(byte[] b) {
            pend.add(ByteBuffer.wrap(b));
            if (ch != null) {
                flush();
            }
        }

        void flush() {
            try {
                while (!pend.isEmpty()) {
                    ByteBuffer b = pend.peek();
                    int n = ch.write(b);
                    lastWrite = System.currentTimeMillis();
                    carried.addAndGet(n);
                    unacked += n;
                    if (b.hasRemaining()) {
                        break;
                    }
                    pend.poll();
                }
                if (unacked >= 65536) {
                    lane.frame(WIN, sid, ByteBuffer.allocate(4).putInt(unacked).array());
                    unacked = 0;
                }
                if (pend.isEmpty() && closeAfter) {
                    drop(false);
                } else {
                    interest();
                }
            } catch (IOException e) {
                drop(true);
            }
        }

        void fromSite() {
            try {
                for (int i = 0; i < 6 && credit > 0 && lane.queued <= LANE_FULL; i++) {
                    rbuf.clear();
                    rbuf.limit(Math.min(CHUNK, credit));
                    int n = ch.read(rbuf);
                    if (n < 0) {
                        drop(true);
                        return;
                    }
                    if (n == 0) {
                        break;
                    }
                    rbuf.flip();
                    byte[] f = new byte[7 + n];
                    f[0] = DATA;
                    f[1] = (byte) (sid >>> 24);
                    f[2] = (byte) (sid >>> 16);
                    f[3] = (byte) (sid >>> 8);
                    f[4] = (byte) sid;
                    f[5] = (byte) (n >>> 8);
                    f[6] = (byte) n;
                    rbuf.get(f, 7, n);
                    credit -= n;
                    gotData = true;
                    carried.addAndGet(n);
                    lane.push(f);
                }
                interest();
            } catch (IOException e) {
                drop(true);
            }
        }

        void serverClosed() {
            if (ch != null && !pend.isEmpty()) {
                closeAfter = true;  // hand over what we still hold, then close
                interest();
            } else {
                if (gotData && System.currentTimeMillis() - lastWrite > 3000 && ch != null) {
                    try {  // the exchange is over: reset instead of a slow goodbye, which frees the carrier's port at once
                        ch.socket().setSoLinger(true, 0);
                    } catch (Exception ignored) {
                    }
                }
                drop(false);
            }
        }

        void drop(boolean tell) {
            if (gone) {
                return;
            }
            gone = true;
            for (Try t : attempts) {
                shut(t.ch);
            }
            shut(ch);
            pend.clear();
            lane.waiting.remove(this);
            if (lane.streams.remove(sid) != null) {
                active.decrementAndGet();
            }
            if (tell) {
                lane.frame(CLOSE, sid, new byte[0]);
            }
        }
    }

    private static final class Try {
        final Stream s;
        final SocketChannel ch;
        final boolean v6;
        final long at = System.currentTimeMillis();

        Try(Stream s, SocketChannel ch, boolean v6) {
            this.s = s;
            this.ch = ch;
            this.v6 = v6;
        }
    }

    /** Remembers which kind of address works on this network. Some carriers stall IPv4 while IPv6 is fine. */
    private void note(Try t, boolean ok) {
        if (t.v6) {
            (ok ? ok6 : slow6).incrementAndGet();
        } else {
            (ok ? ok4 : slow4).incrementAndGet();
            bad4 = ok ? 0 : bad4 + 1;
            if (ok) {
                avoid4Until = 0;
            } else if (bad4 >= 3) {
                avoid4Until = System.currentTimeMillis() + 5 * 60000L;
            }
        }
    }

    private static final class Timer implements Comparable<Timer> {
        final Stream s;
        final long at;

        Timer(Stream s, long at) {
            this.s = s;
            this.at = at;
        }

        @Override
        public int compareTo(Timer o) {
            return Long.compare(at, o.at);
        }
    }

    private static void shut(SocketChannel c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
            }
        }
    }

    // ------------------------------------------------------------------ names to addresses
    private final ThreadPoolExecutor backup = new ThreadPoolExecutor(16, 16, 15, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>());

    private static boolean literal(String n) {
        return n.indexOf(':') >= 0 || n.matches("[0-9.]+");
    }

    /**
     * Finds the addresses of a site without ever letting a slow DNS server hold up other sites:
     * plain IP addresses need no lookup, a known name is used at once (and refreshed on the side when it is old),
     * equal names share one lookup, and when the carrier's DNS is silent for a second, public DNS is asked as well.
     */
    private void lookUp(final Stream s, final String name, final int port) {
        if (literal(name)) {
            try {
                InetAddress a = InetAddress.getByName(name);  // no network involved
                boolean fine = test || isPublic(a);
                begin(s, name, port, fine ? new InetAddress[]{a} : null, fine ? 0 : 2);
            } catch (Exception e) {
                begin(s, name, port, null, 4);
            }
            return;
        }
        Object[] hit = dnsCache.get(name);
        long now = System.currentTimeMillis();
        boolean fresh = hit != null && (Long) hit[1] > now;
        boolean usable = hit != null && now - (Long) hit[2] < DNS_OLD_MS;
        if (usable) {
            begin(s, name, port, (InetAddress[]) hit[0], 0);
            if (fresh) {
                return;
            }
        }
        synchronized (lookups) {
            List<Object[]> w = lookups.get(name);
            if (w != null) {
                if (!usable) {
                    w.add(new Object[]{s, port});
                }
                return;
            }
            w = new ArrayList<Object[]>();
            if (!usable) {
                w.add(new Object[]{s, port});
            }
            lookups.put(name, w);
        }
        final boolean[] over = {false, false};  // answered, carrier gave up
        try {
            dns.execute(new Runnable() {
                @Override
                public void run() {
                    InetAddress[] a = null;
                    try {
                        a = InetAddress.getAllByName(name);
                    } catch (Exception ignored) {
                    }
                    if (a != null) {
                        dnsOk.incrementAndGet();
                        answer(name, a, over);
                    } else {
                        synchronized (over) {
                            over[1] = true;  // let the public DNS decide, at once
                            over.notifyAll();
                        }
                    }
                }
            });
            backup.execute(new Runnable() {
                @Override
                public void run() {
                    synchronized (over) {
                        try {
                            if (!over[0] && !over[1]) {
                                over.wait(1000);
                            }
                        } catch (InterruptedException e) {
                            return;
                        }
                        if (over[0]) {
                            return;
                        }
                    }
                    InetAddress[] a = null;
                    for (int i = 0; i < 2 && a == null && !stopped; i++) {
                        a = askPublicDns(name, i == 0 ? "1.1.1.1" : "8.8.8.8");
                    }
                    if (a != null) {
                        dnsBackup.incrementAndGet();
                    }
                    answer(name, a, over);
                }
            });
        } catch (Exception e) {  // the link is closing
            answer(name, null, over);
        }
    }

    /** The first good answer wins; "no such site" is only believed when the public DNS says so too. */
    private void answer(String name, InetAddress[] all, boolean[] over) {
        synchronized (over) {
            if (over[0]) {
                return;
            }
            over[0] = true;
            over.notifyAll();
        }
        InetAddress[] a = null;
        int code = 4;
        if (all != null) {
            ArrayList<InetAddress> v4 = new ArrayList<InetAddress>(), v6 = new ArrayList<InetAddress>();
            for (InetAddress x : all) {
                if (!test && !isPublic(x)) {
                    code = 2;
                } else if (x instanceof Inet4Address) {
                    v4.add(x);
                } else {
                    v6.add(x);
                }
            }
            v4.addAll(v6);  // the carrier's shared IPv4 address first, IPv6 if that is slow or missing
            if (!v4.isEmpty()) {
                a = v4.toArray(new InetAddress[0]);
                if (dnsCache.size() > 2000) {
                    dnsCache.clear();
                }
                long now = System.currentTimeMillis();
                dnsCache.put(name, new Object[]{a, now + DNS_MS, now});
            }
        }
        if (a == null) {
            dnsBad.incrementAndGet();
        }
        List<Object[]> w;
        synchronized (lookups) {
            w = lookups.remove(name);
        }
        for (int i = 0; w != null && i < w.size(); i++) {
            begin((Stream) w.get(i)[0], name, (Integer) w.get(i)[1], a, code);
        }
    }

    /** One small DNS question over UDP. Returns null when there is no answer within 2 seconds. */
    private InetAddress[] askPublicDns(String name, String server) {
        DatagramSocket u = null;
        try {
            java.io.ByteArrayOutputStream q = new java.io.ByteArrayOutputStream();
            int id = (int) (Math.random() * 65535);
            q.write(new byte[]{(byte) (id >> 8), (byte) id, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0});
            for (String part : name.split("\\.")) {
                byte[] b = part.getBytes("US-ASCII");
                if (b.length == 0 || b.length > 63) {
                    return null;
                }
                q.write(b.length);
                q.write(b);
            }
            q.write(new byte[]{0, 0, 1, 0, 1});
            u = new DatagramSocket();
            u.setSoTimeout(2000);
            InetSocketAddress to = new InetSocketAddress(InetAddress.getByName(test && testDns != null ? testDns : server), 53);
            u.connect(to);  // answers from anyone else are ignored
            byte[] out = q.toByteArray(), in = new byte[1500];
            u.send(new DatagramPacket(out, out.length));
            DatagramPacket p = new DatagramPacket(in, in.length);
            u.receive(p);
            ByteBuffer b = ByteBuffer.wrap(in, 0, p.getLength());
            if ((b.getShort() & 0xffff) != id) {
                return null;
            }
            b.position(6);
            int n = b.getShort();
            b.position(out.length);
            ArrayList<InetAddress> found = new ArrayList<InetAddress>();
            for (int i = 0; i < n; i++) {
                int l;
                while ((l = b.get() & 255) != 0) {
                    if (l >= 192) {
                        b.get();
                        break;
                    }
                    b.position(b.position() + l);
                }
                int type = b.getShort();
                b.position(b.position() + 6);
                int len = b.getShort() & 0xffff;
                if (type == 1 && len == 4) {
                    byte[] ip = new byte[4];
                    b.get(ip);
                    found.add(InetAddress.getByAddress(ip));
                } else {
                    b.position(b.position() + len);
                }
            }
            return found.isEmpty() ? null : found.toArray(new InetAddress[0]);
        } catch (Exception e) {
            return null;
        } finally {
            if (u != null) {
                u.close();
            }
        }
    }

    static String testDns = null;

    /** Never let the network reach the phone itself or the home network behind it, whatever a name points to. */
    private static boolean isPublic(InetAddress a) {
        if (a.isLoopbackAddress() || a.isAnyLocalAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress() || a.isMulticastAddress()) {
            return false;
        }
        byte[] b = a.getAddress();
        if (b.length == 4) {
            int x = b[0] & 255, y = b[1] & 255;
            return !(x == 0 || x >= 224 || (x == 100 && y >= 64 && y < 128) || (x == 169 && y == 254));
        }
        return (b[0] & 0xfe) != 0xfc;
    }

    private void begin(final Stream s, final String name, final int port, final InetAddress[] a, final int code) {
        post(new Runnable() {
            @Override
            public void run() {
                if (s.gone) {
                    return;
                }
                if (a == null || active.get() > MAX_STREAMS) {
                    s.fail(a == null ? code : 1);
                    return;
                }
                s.name = name;
                s.port = port;
                s.addrs = a;
                s.deadline = System.currentTimeMillis() + CONNECT_MS;
                timers.add(new Timer(s, s.deadline + 1));
                s.tryNext();
            }
        });
    }

    // ------------------------------------------------------------------ the io thread
    private final ByteBuffer rbuf = ByteBuffer.allocateDirect(CHUNK);

    private void post(Runnable r) {
        tasks.add(r);
        selector.wakeup();
    }

    private void ioLoop() {
        try {
            while (!stopped || !tasks.isEmpty()) {
                long wait = 0;  // 0 = sleep until something happens
                while (!timers.isEmpty() && (timers.peek().s.gone || timers.peek().s.ch != null)) {
                    timers.poll();
                }
                if (!timers.isEmpty()) {
                    wait = Math.max(1, timers.peek().at - System.currentTimeMillis());
                }
                if (tasks.isEmpty()) {
                    selector.select(wait);
                } else {
                    selector.selectNow();
                }
                Runnable r;
                while ((r = tasks.poll()) != null) {
                    r.run();
                }
                long now = System.currentTimeMillis();
                while (!timers.isEmpty() && timers.peek().at <= now) {
                    timers.poll().s.tryNext();
                }
                Iterator<SelectionKey> it = selector.selectedKeys().iterator();
                boolean moved = it.hasNext();
                while (it.hasNext()) {
                    SelectionKey k = it.next();
                    it.remove();
                    if (!k.isValid()) {
                        continue;
                    }
                    Object o = k.attachment();
                    if (o instanceof Try) {
                        finishTry((Try) o, k);
                    } else {
                        Stream s = (Stream) o;
                        if (k.isWritable()) {
                            s.flush();
                        }
                        if (k.isValid() && k.isReadable()) {
                            s.fromSite();
                        }
                    }
                }
                if (moved) {
                    host.busy();
                }
            }
        } catch (Throwable e) {
            host.log("link io: " + e);
            Lane l = lanes[0];
            if (l != null) {
                l.close();
            }
        } finally {
            for (SelectionKey k : selector.keys()) {
                try {
                    k.channel().close();
                } catch (IOException ignored) {
                }
            }
            try {
                selector.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void finishTry(Try t, SelectionKey k) {
        Stream s = t.s;
        if (s.gone || s.ch != null) {
            shut(t.ch);
            return;
        }
        try {
            if (t.ch.finishConnect()) {
                s.connected(t);
            }
        } catch (Exception e) {
            s.failCode = e instanceof ConnectException && String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.US).contains("refused") ? 5 : 3;
            s.open--;
            s.attempts.remove(t);
            k.cancel();
            shut(t.ch);
            s.tryNext();
        }
    }
}
