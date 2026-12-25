package de.ayutv.testvpn;

import android.content.Intent;
import android.net.VpnService;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Kleinstes VPN: Es leitet nichts weiter, sondern beantwortet jede HTTP-Anfrage selbst, mit der Adresse, von der sie kam. Kommt eine
 * Antwort, lief die Verbindung also durch das VPN. Auf Port 1080 ist es dabei zugleich ein SOCKS5-Proxy, und auf „/langsam“ kommt nie eine
 * Antwort. Nur Java und nur Android: Im Prozess des Test-APKs gibt es kein Kotlin.
 */
public class TestVpn extends VpnService {
    static final String ADDRESS = "10.9.0.2";
    private static ParcelFileDescriptor tun;

    @Override
    public int onStartCommand(Intent intent, int flags, int id) {
        String action = intent == null ? "" : String.valueOf(intent.getAction());
        if (action.endsWith("AUS")) {
            close();
            stopSelf();
        } else if (action.endsWith("AN")) {
            close();
            if (prepare(this) != null) Log.w("TestVpn", "nicht erlaubt");
            Builder b = new Builder().setSession("Test-VPN").addAddress(ADDRESS, 32).setMtu(1400).setBlocking(true);
            if (action.startsWith("HEIMNETZ")) {
                // Alles außer 10.0.0.0/8, wie bei VPN-Apps mit „lokales Netzwerk erlauben“.
                String[] routes = {"0.0.0.0/5", "8.0.0.0/7", "11.0.0.0/8", "12.0.0.0/6", "16.0.0.0/4", "32.0.0.0/3", "64.0.0.0/2", "128.0.0.0/1"};
                for (String route : routes) b.addRoute(route.split("/")[0], Integer.parseInt(route.split("/")[1]));
            } else if (action.startsWith("NUR_NAMEN")) {
                // Wie ein Werbeblocker: Nur die Namensabfragen gehen hinein.
                b.addDnsServer("10.9.0.53").addRoute("10.9.0.53", 32);
            } else b.addRoute("0.0.0.0", 0);
            try {
                b.addAllowedApplication(action.startsWith("OHNE_UNS") ? getPackageName() : "de.ayutv");
                tun = b.establish();
                final ParcelFileDescriptor mine = tun;
                new Thread(() -> answer(mine)).start();
                Log.i("TestVpn", "an " + (tun != null));
            } catch (Exception e) {
                Log.w("TestVpn", "geht nicht", e);
            }
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onRevoke() {
        close();
        stopSelf();
    }

    private static void close() {
        try {
            if (tun != null) tun.close();
        } catch (IOException ignored) {
        }
        tun = null;
    }

    private static void answer(ParcelFileDescriptor fd) {
        byte[] packet = new byte[2048];
        try (FileInputStream in = new FileInputStream(fd.getFileDescriptor()); FileOutputStream out = new FileOutputStream(fd.getFileDescriptor())) {
            int size;
            while ((size = in.read(packet)) >= 0) {
                if (size < 40 || packet[0] >> 4 != 4 || packet[9] != 6) continue;
                ByteBuffer p = ByteBuffer.wrap(packet, 0, size);
                int ip = (packet[0] & 15) * 4, tcp = (packet[ip + 12] >> 4 & 15) * 4, data = size - ip - tcp;
                int from = p.getInt(12), to = p.getInt(16), flags = packet[ip + 13] & 63;
                int seq = p.getInt(ip + 4), ack = p.getInt(ip + 8);
                short fromPort = p.getShort(ip), toPort = p.getShort(ip + 2);
                if ((flags & 4) != 0) continue;
                if ((flags & 2) != 0) out.write(reply(to, from, toPort, fromPort, 1000, seq + 1, 0x12, new byte[0]));
                else if (data > 0 && toPort == 1080 && (packet[ip + tcp] == 5 || packet[ip + tcp] == 1)) {
                    out.write(reply(to, from, toPort, fromPort, ack, seq + data, 0x18, socks(packet, ip + tcp, data)));
                } else if (data > 0) {
                    String asked = new String(packet, ip + tcp, data, StandardCharsets.US_ASCII);
                    Log.i("TestVpn", "Anfrage " + (packet[16] & 255) + "." + (packet[17] & 255) + "." + (packet[18] & 255) + "." + (packet[19] & 255) + " " +
                            (asked.startsWith("GET ") ? asked.substring(4, Math.max(4, asked.indexOf(" HTTP"))) : "(kein GET)"));
                    if (asked.startsWith("GET /langsam ")) {
                        out.write(reply(to, from, toPort, fromPort, ack, seq + data, 0x10, new byte[0]));
                        continue;
                    }
                    String who = (from >>> 24) + "." + (from >> 16 & 255) + "." + (from >> 8 & 255) + "." + (from & 255);
                    boolean channel = asked.contains(".ts HTTP");
                    byte[] body = channel ? channel() : who.getBytes(StandardCharsets.US_ASCII);
                    byte[] head = ("HTTP/1.1 200 OK\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
                    out.write(reply(to, from, toPort, fromPort, ack, seq + data, 0x19, ByteBuffer.allocate(head.length + body.length).put(head).put(body).array()));
                } else if ((flags & 1) != 0) out.write(reply(to, from, toPort, fromPort, ack, seq + 1, 0x10, new byte[0]));
            }
        } catch (IOException e) {
            Log.i("TestVpn", "aus");
        }
    }

    /** SOCKS5: mit Anmeldung, wenn sie angeboten wird; jeder Benutzer und jedes Ziel ist recht. */
    private static byte[] socks(byte[] p, int at, int size) {
        if (p[at] == 1) return new byte[] {1, 0};
        if (size == 2 + p[at + 1]) return new byte[] {5, (byte) (size == 4 ? 2 : 0)};
        return new byte[] {5, 0, 0, 1, 0, 0, 0, 0, 0, 0};
    }

    /** Ein Sender: sechs leere Pakete eines Fernsehstroms (mehr passt nicht in ein Netzpaket). */
    private static byte[] channel() {
        byte[] ts = new byte[6 * 188];
        for (int i = 0; i < ts.length; i += 188) {
            ts[i] = 0x47;
            ts[i + 1] = 0x1f;
            ts[i + 2] = (byte) 0xff;
            ts[i + 3] = 0x10;
        }
        return ts;
    }

    private static byte[] reply(int from, int to, short fromPort, short toPort, int seq, int ack, int flags, byte[] body) {
        ByteBuffer b = ByteBuffer.allocate(40 + body.length);
        b.put((byte) 0x45).put((byte) 0).putShort((short) b.capacity()).putInt(0).put((byte) 64).put((byte) 6).putShort((short) 0).putInt(from).putInt(to);
        b.putShort(fromPort).putShort(toPort).putInt(seq).putInt(ack).put((byte) 0x50).put((byte) flags).putShort((short) 60000).putInt(0).put(body);
        b.putShort(10, sum(b, 0, 20, 0));
        long pseudo = (from >>> 16) + (from & 0xffffL) + (to >>> 16) + (to & 0xffffL) + 6 + 20 + body.length;
        b.putShort(36, sum(b, 20, b.capacity(), pseudo));
        return b.array();
    }

    private static short sum(ByteBuffer b, int start, int end, long sum) {
        for (int i = start; i < end; i += 2) sum += (b.get(i) & 255) << 8 | (i + 1 < end ? b.get(i + 1) & 255 : 0);
        while (sum >> 16 != 0) sum = (sum & 0xffff) + (sum >> 16);
        return (short) ~sum;
    }
}
