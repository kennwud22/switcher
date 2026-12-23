package id.liveswitcher.core;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Mencari server di jaringan WiFi yang sama lewat siaran UDP. */
public final class Discovery {
    public static final int PORT = 48080;
    private static final String ASK = "LIVESWITCHER?", ANSWER = "LIVESWITCHER!";

    public static final class Found {
        public final String host, name;
        public final int port;
        Found(String host, int port, String name) { this.host = host; this.port = port; this.name = name; }
    }

    private final DatagramSocket socket;

    /** Sisi server: jawab setiap pencarian. */
    public Discovery(int httpPort, String name) throws SocketException {
        socket = new DatagramSocket(PORT);
        Thread t = new Thread(() -> {
            byte[] answer = (ANSWER + " " + httpPort + " " + name).getBytes(StandardCharsets.UTF_8);
            byte[] buf = new byte[64];
            while (!socket.isClosed()) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    socket.receive(p);
                    if (new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8).equals(ASK))
                        socket.send(new DatagramPacket(answer, answer.length, p.getAddress(), p.getPort()));
                } catch (IOException ignored) {
                    // paket gagal: tunggu pencarian berikutnya
                }
            }
        }, "discovery");
        t.setDaemon(true);
        t.start();
    }

    public void stop() { socket.close(); }

    /** Sisi perangkat: memblokir selama ms milidetik. */
    public static List<Found> scan(int ms) {
        List<Found> out = new ArrayList<>();
        byte[] ask = ASK.getBytes(StandardCharsets.UTF_8);
        try (DatagramSocket s = new DatagramSocket()) {
            s.setBroadcast(true);
            long end = System.currentTimeMillis() + ms, resend = 0;
            byte[] buf = new byte[256];
            while (System.currentTimeMillis() < end) {
                if (System.currentTimeMillis() >= resend) {
                    resend = System.currentTimeMillis() + 500;
                    for (InetAddress a : targets()) {
                        try { s.send(new DatagramPacket(ask, ask.length, a, PORT)); } catch (IOException ignored) { }
                    }
                }
                s.setSoTimeout(200);
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    s.receive(p);
                    String[] a = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8).split(" ", 3);
                    String host = p.getAddress().getHostAddress();
                    boolean known = false;
                    for (Found f : out) known |= f.host.equals(host);
                    if (!known && a.length == 3 && a[0].equals(ANSWER)) out.add(new Found(host, Integer.parseInt(a[1]), a[2]));
                } catch (SocketTimeoutException | NumberFormatException ignored) { }
            }
        } catch (IOException ignored) {
            // tanpa jaringan: hasil kosong
        }
        return out;
    }

    private static List<InetAddress> targets() throws IOException {
        List<InetAddress> out = new ArrayList<>();
        out.add(InetAddress.getByName("255.255.255.255"));
        for (NetworkInterface n : interfaces())
            for (InterfaceAddress a : n.getInterfaceAddresses()) if (a.getBroadcast() != null) out.add(a.getBroadcast());
        return out;
    }

    private static List<NetworkInterface> interfaces() throws SocketException {
        List<NetworkInterface> out = new ArrayList<>();
        for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces()))
            if (n.isUp() && !n.isLoopback()) out.add(n);
        return out;
    }

    /** Alamat IPv4 lokal; WiFi dan hotspot didahulukan, data seluler dan VPN dilewati. */
    public static List<String> localIps() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface n : interfaces()) {
                String name = n.getName();
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun") || name.startsWith("dummy")) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses()))
                    if (a instanceof Inet4Address && !a.isLinkLocalAddress()) {
                        if (name.startsWith("wlan")) out.add(0, a.getHostAddress());
                        else out.add(a.getHostAddress());
                    }
            }
        } catch (SocketException ignored) { }
        return out;
    }
}
