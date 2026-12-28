package tw.nekomimi.nekogram.settings;

import android.content.Context;
import android.net.wifi.WifiManager;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Local-only mDNS responder for {@code http://velogram.local:9010/}.
 *
 * It answers mDNS A queries for {@code velogram.local} with the phone's
 * current private IPv4 address on the same subnet as the requester (the
 * hotspot/laptop side). No internet, router, DNS server or extra app is
 * needed; the phone server already listens on 0.0.0.0:9010. The responder
 * re-joins interfaces whenever the hotspot or its IP changes, and keeps
 * working after reboots while the MCP service is running.
 */
public final class VeloMdnsResponder {

    public static final String HOSTNAME = "velogram.local";
    private static final String GROUP = "224.0.0.251";
    private static final int PORT = 5353;
    private static final int TTL_SECONDS = 120;
    private static final int REFRESH_MS = 5000;

    private static VeloMdnsResponder instance;

    private final Object lock = new Object();
    private volatile boolean running;
    private Thread thread;
    private MulticastSocket socket;
    private WifiManager.MulticastLock multicastLock;
    private List<LocalAddress> joinedAddresses = Collections.emptyList();
    private String joinedSignature = "";

    private VeloMdnsResponder() {
    }

    public static synchronized void start() {
        // Only the main app (hub) is reachable on the LAN/hotspot port.
        // Clones bind 127.0.0.1 only and must not advertise this name.
        if (!VeloMcpHub.isHub()) {
            return;
        }
        if (instance != null && instance.running) {
            return;
        }
        VeloMdnsResponder responder = new VeloMdnsResponder();
        instance = responder;
        responder.startInternal();
    }

    public static synchronized void stop() {
        VeloMdnsResponder responder = instance;
        instance = null;
        if (responder != null) {
            responder.stopInternal();
        }
    }

    private void startInternal() {
        if (running) {
            return;
        }
        running = true;
        try {
            WifiManager wm = (WifiManager) ApplicationLoader.applicationContext
                    .getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("VeloGramMdns");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        thread = new Thread(this::loop, "VeloMdns");
        thread.setDaemon(true);
        thread.start();
    }

    private void stopInternal() {
        running = false;
        Thread t = thread;
        if (t != null) {
            t.interrupt();
            try {
                t.join(800);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        closeSocket();
        if (multicastLock != null) {
            try {
                if (multicastLock.isHeld()) {
                    multicastLock.release();
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            multicastLock = null;
        }
    }

    private void loop() {
        long lastRefresh = 0;
        byte[] buffer = new byte[2048];
        while (running) {
            long now = System.currentTimeMillis();
            if (now - lastRefresh >= REFRESH_MS) {
                lastRefresh = now;
                refreshSocket();
            }
            MulticastSocket s = socket;
            if (s == null) {
                sleepQuietly(500);
                continue;
            }
            try {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                s.receive(packet);
                try {
                    handlePacket(s, packet);
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            } catch (java.net.SocketTimeoutException ignored) {
            } catch (Throwable e) {
                if (running) {
                    FileLog.e(e);
                    closeSocket();
                    sleepQuietly(500);
                }
            }
        }
    }

    private void refreshSocket() {
        List<LocalAddress> current = collectLocalAddresses();
        StringBuilder sig = new StringBuilder();
        for (LocalAddress a : current) {
            sig.append(a.iface.getName()).append('=')
                    .append(a.address.getHostAddress()).append('/')
                    .append(a.prefix).append(';');
        }
        String signature = sig.toString();
        if (socket != null && signature.equals(joinedSignature)) {
            return;
        }
        closeSocket();
        joinedAddresses = current;
        joinedSignature = signature;
        if (current.isEmpty()) {
            return;
        }
        MulticastSocket s = null;
        try {
            s = new MulticastSocket(null);
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(PORT));
            s.setTimeToLive(1);
            s.setSoTimeout(1000);
            InetAddress group = InetAddress.getByName(GROUP);
            Set<String> joinedNames = new HashSet<>();
            for (LocalAddress a : current) {
                String name = a.iface.getName();
                if (!joinedNames.add(name)) {
                    continue;
                }
                try {
                    s.joinGroup(new InetSocketAddress(group, PORT), a.iface);
                } catch (Throwable e) {
                    // Some interfaces (or ROMs) refuse multicast join; keep
                    // trying the other interfaces, especially the hotspot.
                    FileLog.e(e);
                }
            }
            socket = s;
        } catch (Throwable e) {
            FileLog.e(e);
            if (s != null) {
                try {
                    s.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void closeSocket() {
        MulticastSocket s = socket;
        socket = null;
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void handlePacket(MulticastSocket s, DatagramPacket packet)
            throws IOException {
        byte[] data = packet.getData();
        int length = packet.getLength();
        if (length < 12) {
            return;
        }
        int flags = ((data[2] & 0xFF) << 8) | (data[3] & 0xFF);
        if ((flags & 0x8000) != 0) {
            return; // response packet, not a query
        }
        int qdCount = ((data[4] & 0xFF) << 8) | (data[5] & 0xFF);
        if (qdCount <= 0 || qdCount > 32) {
            return;
        }
        int offset = 12;
        boolean matched = false;
        boolean unicastRequested = packet.getPort() != PORT;
        for (int q = 0; q < qdCount; q++) {
            NameResult nr = readName(data, length, offset);
            if (nr == null) {
                return;
            }
            offset = nr.next;
            if (offset + 4 > length) {
                return;
            }
            int qtype = ((data[offset] & 0xFF) << 8)
                    | (data[offset + 1] & 0xFF);
            int qclass = ((data[offset + 2] & 0xFF) << 8)
                    | (data[offset + 3] & 0xFF);
            offset += 4;
            if ((qclass & 0x8000) != 0) {
                unicastRequested = true;
            }
            if (HOSTNAME.equals(nr.name)
                    && (qtype == 1 || qtype == 255)
                    && (qclass & 0x7FFF) == 1) {
                matched = true;
            }
        }
        if (!matched) {
            return;
        }
        int questionsEnd = offset;

        List<LocalAddress> addresses = addressesFor(packet.getAddress());
        if (addresses.isEmpty()) {
            return;
        }
        // Standard mDNS responses have QDCOUNT=0; only legacy unicast DNS
        // and QU (unicast-requested) replies echo the question section.
        boolean echoQuestion = unicastRequested;
        byte[] response = buildResponse(data, qdCount, questionsEnd,
                addresses, echoQuestion);
        if (response == null) {
            return;
        }

        // Unicast reply to the querier (works for QU queries and queries
        // sent from an ephemeral port; the route to the laptop uses the
        // hotspot interface automatically).
        try {
            s.send(new DatagramPacket(response, response.length,
                    packet.getAddress(), packet.getPort()));
        } catch (Throwable e) {
            FileLog.e(e);
        }

        if (unicastRequested && packet.getPort() == PORT) {
            // QU query: the querier asked for a unicast reply only.
            return;
        }
        // Standard multicast reply as well, sent explicitly through the
        // hotspot interface(s) matching the querier's subnet.
        InetAddress group;
        try {
            group = InetAddress.getByName(GROUP);
        } catch (Throwable e) {
            return;
        }
        Set<String> sentIfaces = new HashSet<>();
        for (LocalAddress a : addresses) {
            if (!sentIfaces.add(a.iface.getName())) {
                continue;
            }
            MulticastSocket out = null;
            try {
                out = new MulticastSocket(
                        new InetSocketAddress(a.address, 0));
                out.setTimeToLive(1);
                out.send(new DatagramPacket(response, response.length,
                        group, PORT));
            } catch (Throwable ignored) {
            } finally {
                if (out != null) {
                    try {
                        out.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private byte[] buildResponse(byte[] query, int qdCount,
                                 int questionsEnd,
                                 List<LocalAddress> addresses,
                                 boolean echoQuestion) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(256);
            writeU16(out, ((query[0] & 0xFF) << 8) | (query[1] & 0xFF));
            writeU16(out, 0x8400); // QR=1, AA=1
            writeU16(out, echoQuestion ? qdCount : 0);
            writeU16(out, addresses.size());
            writeU16(out, 0);
            writeU16(out, 0);
            if (echoQuestion) {
                out.write(query, 12, questionsEnd - 12);
            }

            byte[] answerName = encodeName(HOSTNAME);
            for (LocalAddress a : addresses) {
                out.write(answerName);
                writeU16(out, 1); // TYPE A
                writeU16(out, 0x8001); // CLASS IN + cache-flush
                writeU32(out, TTL_SECONDS);
                writeU16(out, 4);
                out.write(a.address.getAddress());
            }
            return out.toByteArray();
        } catch (Throwable e) {
            return null;
        }
    }

    private static List<LocalAddress> addressesFor(InetAddress sender) {
        List<LocalAddress> all = collectLocalAddresses();
        if (all.isEmpty()) {
            return all;
        }
        byte[] senderBytes = sender == null ? null : sender.getAddress();
        if (senderBytes == null || senderBytes.length != 4) {
            return all;
        }
        List<LocalAddress> sameSubnet = new ArrayList<>();
        for (LocalAddress a : all) {
            if (sameSubnet(senderBytes, a.address.getAddress(),
                    a.prefix)) {
                sameSubnet.add(a);
            }
        }
        List<LocalAddress> result = sameSubnet.isEmpty()
                ? all : sameSubnet;
        if (result.size() > 4) {
            return new ArrayList<>(result.subList(0, 4));
        }
        return result;
    }

    private static boolean sameSubnet(byte[] a, byte[] b, int prefix) {
        if (a == null || b == null || a.length != 4 || b.length != 4) {
            return false;
        }
        if (prefix <= 0 || prefix > 32) {
            prefix = 24;
        }
        int full = prefix / 8;
        int rem = prefix % 8;
        for (int i = 0; i < full; i++) {
            if (a[i] != b[i]) {
                return false;
            }
        }
        if (rem != 0) {
            int mask = 0xFF << (8 - rem);
            if ((a[full] & mask) != (b[full] & mask)) {
                return false;
            }
        }
        return true;
    }

    private static final class LocalAddress {
        final NetworkInterface iface;
        final Inet4Address address;
        final int prefix;

        LocalAddress(NetworkInterface iface, Inet4Address address,
                     int prefix) {
            this.iface = iface;
            this.address = address;
            this.prefix = prefix;
        }
    }

    private static List<LocalAddress> collectLocalAddresses() {
        List<LocalAddress> out = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces =
                    NetworkInterface.getNetworkInterfaces();
            if (interfaces == null) {
                return out;
            }
            while (interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                if (ni == null || !ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                String name = ni.getName() == null ? ""
                        : ni.getName().toLowerCase(Locale.US);
                if (name.startsWith("rmnet") || name.startsWith("ccmni")
                        || name.startsWith("pdp") || name.startsWith("ppp")
                        || name.startsWith("tun") || name.startsWith("dummy")
                        || name.startsWith("sit") || name.startsWith("ip6tnl")) {
                    continue;
                }
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (ia == null) {
                        continue;
                    }
                    InetAddress addr = ia.getAddress();
                    if (!(addr instanceof Inet4Address)
                            || addr.isLoopbackAddress()
                            || addr.isLinkLocalAddress()
                            || !addr.isSiteLocalAddress()) {
                        continue;
                    }
                    out.add(new LocalAddress(ni, (Inet4Address) addr,
                            ia.getNetworkPrefixLength()));
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return out;
    }

    private static final class NameResult {
        final String name;
        final int next;

        NameResult(String name, int next) {
            this.name = name;
            this.next = next;
        }
    }

    private static NameResult readName(byte[] data, int length, int start) {
        StringBuilder sb = new StringBuilder();
        int pos = start;
        int next = -1;
        int jumps = 0;
        while (pos >= 0 && pos < length) {
            int len = data[pos] & 0xFF;
            if (len == 0) {
                pos++;
                if (next < 0) {
                    next = pos;
                }
                return new NameResult(sb.toString(), next);
            }
            if ((len & 0xC0) == 0xC0) {
                if (pos + 1 >= length) {
                    return null;
                }
                int ptr = ((len & 0x3F) << 8) | (data[pos + 1] & 0xFF);
                if (next < 0) {
                    next = pos + 2;
                }
                if (++jumps > 16) {
                    return null;
                }
                pos = ptr;
                continue;
            }
            if ((len & 0xC0) != 0 || pos + 1 + len > length) {
                return null;
            }
            if (sb.length() > 0) {
                sb.append('.');
            }
            for (int i = 0; i < len; i++) {
                sb.append((char) (data[pos + 1 + i] & 0xFF));
            }
            pos += 1 + len;
        }
        return null;
    }

    private static byte[] encodeName(String name) {
        byte[] ascii = name.toLowerCase(Locale.US)
                .getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream out = new ByteArrayOutputStream(
                ascii.length + 2);
        int start = 0;
        for (int i = 0; i <= ascii.length; i++) {
            if (i == ascii.length || ascii[i] == '.') {
                out.write(i - start);
                out.write(ascii, start, i - start);
                start = i + 1;
            }
        }
        out.write(0);
        return out.toByteArray();
    }

    private static void writeU16(ByteArrayOutputStream out, int v) {
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeU32(ByteArrayOutputStream out, long v) {
        out.write((int) ((v >> 24) & 0xFF));
        out.write((int) ((v >> 16) & 0xFF));
        out.write((int) ((v >> 8) & 0xFF));
        out.write((int) (v & 0xFF));
    }
}
