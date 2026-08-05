package com.stamblock.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * ThorGuard — systemomfattande annonsblockering via ett lokalt VPN.
 * Alla DNS-frågor från hela systemet (alla appar, även spel) dirigeras hit.
 * Domäner som finns i blocklistan svaras med NXDOMAIN (blockerad), resten
 * vidarebefordras till nätverkets egna DNS-servrar (med 1.1.1.1/8.8.8.8/9.9.9.9
 * som reserv) så att sökning och surf fungerar även om en enskild server är nere.
 *
 * v1.2.0 — stabilitetsfix:
 *  - startVpn() kan inte längre köras två gånger (dubbel-establish dödade
 *    läs-loopen → VPN "på" men alla DNS-frågor tysta → ingen sökning fungerade).
 *  - Läs-loopen återhämtar sig själv om tun-interface tappas.
 *  - START_NOT_STICKY + explicit ACTION_STOP → av-knappen stänger alltid av,
 *    inga zombie-omstarter av tjänsten.
 *  - DNS-vidarebefordran provar flera uppströms-servrar, kollar att svarets
 *    transaktions-ID matchar och svarar SERVFAIL i stället för att hänga.
 *
 * v1.3.0 — ROTORSAKEN till "ingen sida laddar": DNS-servern hade SAMMA IP
 * som tun-interfacets egen adress. Trafik till en lokal interface-adress
 * levereras lokalt av kärnan och går ALDRIG in i tunneln → appen såg inga
 * DNS-frågor → allt DNS dog. DNS-servern har nu en egen IP (10.1.10.2),
 * precis som PersonalDNSfilter gör (tun 10.0.2.15, DNS 10.10.10.10).
 */
public class AdBlockVpnService extends VpnService implements Runnable {

    public static final String ACTION_START = "com.stamblock.app.action.START";
    public static final String ACTION_STOP = "com.stamblock.app.action.STOP";

    private static final String TUN_IP = "10.1.10.1"; // tun-interfacets egen adress
    private static final String DNS_IP = "10.1.10.2"; // DNS-serverns adress — MÅSTE skilja sig från tun-IP:en!
    private static final int DNS_PORT = 53;
    private static final String PREFS = "stamblock";
    private static final String KEY_ACTIVE = "active";
    private static final String[] FALLBACK_DNS = {"1.1.1.1", "8.8.8.8", "9.9.9.9"};

    /** Körs i samma process som MainActivity — låter UI:t synka med verkligheten. */
    public static volatile boolean isRunning = false;

    private Thread thread;
    private ParcelFileDescriptor vpnInterface;
    private FileInputStream in;
    private FileOutputStream out;
    private volatile boolean running;
    private final Set<String> blocklist = new HashSet<String>();
    private volatile boolean listLoaded = false;
    private final ExecutorService dnsPool = Executors.newCachedThreadPool();
    private final List<InetAddress> upstreamDns = new ArrayList<InetAddress>();

    @Override
    public void onCreate() {
        super.onCreate();
        showNotification();
        new Thread(new Runnable() {
            @Override
            public void run() {
                loadBlocklist();
            }
        }).start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        startVpn();
        // START_NOT_STICKY: tjänsten får inte starta om av sig själv —
        // användaren styr på/av manuellt. (START_STICKY kunde väcka VPN:en
        // igen efter att användaren stängt av den.)
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        isRunning = false;
        setActive(false);
        try {
            if (in != null) in.close();
        } catch (Exception ignored) {
        }
        try {
            if (out != null) out.close();
        } catch (Exception ignored) {
        }
        try {
            if (vpnInterface != null) vpnInterface.close();
        } catch (Exception ignored) {
        }
        if (thread != null) {
            try {
                thread.interrupt();
            } catch (Exception ignored) {
            }
        }
        stopForeground(true);
        dnsPool.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onRevoke() {
        running = false;
        isRunning = false;
        setActive(false);
        stopSelf();
        super.onRevoke();
    }

    private void setActive(boolean a) {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ACTIVE, a).apply();
    }

    private void showNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel("thorguard",
                    "ThorGuard", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Intent i = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, i, flags);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, "thorguard")
                : new Notification.Builder(this);
        b.setContentTitle("ThorGuard aktiv")
                .setContentText("Annonsblockering på — hela systemet skyddat")
                .setSmallIcon(R.mipmap.ic_launcher)
                .setOngoing(true)
                .setContentIntent(pi);
        try {
            startForeground(1, b.build());
        } catch (Exception ignored) {
            // Om startForeground misslyckas (t.ex. äldre Android) fortsätter VPN ändå
        }
    }

    private void loadBlocklist() {
        try {
            BufferedReader br = new BufferedReader(new InputStreamReader(
                    getAssets().open("blocklist.txt"), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.length() == 0 || line.startsWith("#")) continue;
                int sp = line.indexOf(' ');
                String domain = sp > 0 ? line.substring(sp + 1).trim() : line;
                domain = domain.toLowerCase();
                if (domain.length() > 0) blocklist.add(domain);
            }
            br.close();
            listLoaded = true;
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    /** Hämtar nätverkets egna DNS-servrar (tas före VPN:en etableras) + reservservrar. */
    private void captureUpstreamDns() {
        upstreamDns.clear();
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            Network net = cm.getActiveNetwork();
            if (net != null) {
                LinkProperties lp = cm.getLinkProperties(net);
                if (lp != null && lp.getDnsServers() != null) {
                    for (InetAddress dns : lp.getDnsServers()) {
                        if (dns != null && !upstreamDns.contains(dns)) upstreamDns.add(dns);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        for (String fallback : FALLBACK_DNS) {
            try {
                InetAddress addr = InetAddress.getByName(fallback);
                if (!upstreamDns.contains(addr)) upstreamDns.add(addr);
            } catch (Exception ignored) {
            }
        }
    }

    private synchronized void startVpn() {
        if (running) return; // redan igång — dubbel-establish dödade förr läs-loopen
        captureUpstreamDns();
        try {
            Builder builder = new Builder();
            builder.setSession("ThorGuard");
            builder.setMtu(1500);
            builder.addAddress(TUN_IP, 24);
            // Endast trafik till vår DNS-server (DNS-frågor) går genom VPN:en.
            // All annan trafik (webbsidor, spel, appar) går direkt som vanligt.
            builder.addRoute(DNS_IP, 32);
            builder.addDnsServer(DNS_IP);
            vpnInterface = builder.establish();
            if (vpnInterface == null) {
                isRunning = false;
                setActive(false);
                stopSelf();
                return;
            }
            in = new FileInputStream(vpnInterface.getFileDescriptor());
            out = new FileOutputStream(vpnInterface.getFileDescriptor());
            running = true;
            isRunning = true;
            setActive(true);
            thread = new Thread(this, "thorguard-vpn");
            thread.start();
        } catch (Exception e) {
            e.printStackTrace();
            running = false;
            isRunning = false;
            setActive(false);
        }
    }

    @Override
    public void run() {
        byte[] packet = new byte[32767];
        while (running) {
            try {
                int length = in.read(packet);
                if (length <= 0) continue;
                handlePacket(packet, length);
            } catch (IOException e) {
                if (!running) break;
                // Tun-avbrott (t.ex. nätverksbyte eller dubbel-establish utifrån):
                // starta om VPN:en i stället för att dö tyst med "på" men utan DNS.
                restartVpn();
            }
        }
    }

    private synchronized void restartVpn() {
        if (!running) return;
        running = false;
        isRunning = false;
        try {
            if (in != null) in.close();
        } catch (Exception ignored) {
        }
        try {
            if (out != null) out.close();
        } catch (Exception ignored) {
        }
        try {
            if (vpnInterface != null) vpnInterface.close();
        } catch (Exception ignored) {
        }
        vpnInterface = null;
        in = null;
        out = null;
        try {
            Thread.sleep(200);
        } catch (InterruptedException ignored) {
        }
        startVpn();
    }

    private void handlePacket(byte[] p, int len) {
        if (len < 20) return;
        int version = (p[0] >> 4) & 0xF;
        if (version != 4) return; // endast IPv4
        int ihl = (p[0] & 0xF) * 4;
        if (ihl < 20 || len < ihl + 8) return;
        int protocol = p[9] & 0xFF;
        if (protocol != 17) return; // endast UDP
        int srcIp = readInt(p, 12);
        int dstIp = readInt(p, 16);
        int srcPort = readShort(p, ihl);
        int dstPort = readShort(p, ihl + 2);
        if (dstPort != DNS_PORT) return; // endast DNS-frågor
        int udpLen = readShort(p, ihl + 4);
        if (udpLen < 8) return;
        int payloadStart = ihl + 8;
        if (payloadStart + udpLen - 8 > len) return;
        byte[] query = new byte[udpLen - 8];
        System.arraycopy(p, payloadStart, query, 0, udpLen - 8);

        final String domain = parseDnsQuery(query);
        final byte[] q = query;
        final int cIp = srcIp;
        final int cP = srcPort;
        final int sIp = dstIp;
        final int sP = dstPort;
        dnsPool.execute(new Runnable() {
            @Override
            public void run() {
                if (domain != null && isBlocked(domain)) {
                    byte[] resp = buildBlockedResponse(q);
                    writeUdp(resp, cIp, cP, sIp, sP);
                } else {
                    forwardDns(q, cIp, cP, sIp, sP);
                }
            }
        });
    }

    /** Hämtar domännamnet (QNAME) ur en DNS-fråga, eller null. */
    private String parseDnsQuery(byte[] q) {
        if (q.length < 12) return null;
        int qdcount = readShort(q, 4);
        if (qdcount < 1) return null;
        StringBuilder sb = new StringBuilder();
        int i = 12;
        while (i < q.length) {
            int len = q[i] & 0xFF;
            if (len == 0) break;
            if ((len & 0xC0) == 0xC0) return null; // komprimering finns inte i frågor
            if (i + 1 + len > q.length) return null;
            if (sb.length() > 0) sb.append('.');
            for (int j = 0; j < len; j++) {
                sb.append((char) (q[i + 1 + j] & 0xFF));
            }
            i += 1 + len;
        }
        return sb.toString().toLowerCase();
    }

    private boolean isBlocked(String domain) {
        if (!listLoaded) return false; // vänta tills listan är laddad
        String d = domain;
        while (d.length() > 0) {
            if (blocklist.contains(d)) return true;
            int dot = d.indexOf('.');
            if (dot < 0) break;
            d = d.substring(dot + 1);
        }
        return false;
    }

    /** NXDOMAIN-svar (rcode 3) med frågan ekad tillbaka. */
    private byte[] buildBlockedResponse(byte[] query) {
        byte[] resp = new byte[query.length];
        System.arraycopy(query, 0, resp, 0, query.length);
        resp[2] = (byte) 0x81; // QR=1, RD=1
        resp[3] = (byte) 0x83; // RA=1, rcode=3 (NXDOMAIN)
        return resp;
    }

    private void forwardDns(byte[] query, int clientIp, int clientPort, int serverIp, int serverPort) {
        int queryId = readShort(query, 0);
        for (InetAddress upstream : upstreamDns) {
            DatagramSocket socket = null;
            try {
                socket = new DatagramSocket();
                protect(socket);
                socket.setSoTimeout(2000);
                socket.send(new DatagramPacket(query, query.length, upstream, DNS_PORT));
                long deadline = System.currentTimeMillis() + 2000;
                while (System.currentTimeMillis() < deadline) {
                    byte[] buf = new byte[4096];
                    DatagramPacket resp = new DatagramPacket(buf, buf.length);
                    socket.receive(resp);
                    // Säkerställ att svaret hör till just den här frågan (ID-matchning)
                    if (resp.getLength() >= 2 && readShort(buf, 0) == queryId) {
                        byte[] data = new byte[resp.getLength()];
                        System.arraycopy(buf, 0, data, 0, resp.getLength());
                        writeUdp(data, clientIp, clientPort, serverIp, serverPort);
                        return;
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (socket != null) {
                    try {
                        socket.close();
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        // Alla uppströms-servrar misslyckades — svara SERVFAIL direkt i stället
        // för att låta telefonen hänga i sekunder utan svar.
        try {
            byte[] fail = query.clone();
            fail[2] = (byte) 0x81; // QR=1, RD=1
            fail[3] = (byte) 0x82; // RA=1, rcode=2 (SERVFAIL)
            writeUdp(fail, clientIp, clientPort, serverIp, serverPort);
        } catch (Exception ignored) {
        }
    }

    /** Skriver ett IP-paket (IPv4+UDP) med payload till tun. */
    private void writeUdp(byte[] payload, int clientIp, int clientPort, int serverIp, int serverPort) {
        try {
            int total = 20 + 8 + payload.length;
            byte[] pkt = new byte[total];
            pkt[0] = 0x45; // IPv4, IHL=5
            pkt[1] = 0;
            pkt[2] = (byte) ((total >> 8) & 0xFF);
            pkt[3] = (byte) (total & 0xFF);
            pkt[4] = 0;
            pkt[5] = 0;
            pkt[6] = 0;
            pkt[7] = 0;
            pkt[8] = 64; // TTL
            pkt[9] = 17; // UDP
            writeInt(pkt, 12, serverIp);
            writeInt(pkt, 16, clientIp);
            int ipCsum = checksum(pkt, 0, 20);
            pkt[10] = (byte) ((ipCsum >> 8) & 0xFF);
            pkt[11] = (byte) (ipCsum & 0xFF);
            // UDP-header
            pkt[20] = (byte) ((serverPort >> 8) & 0xFF);
            pkt[21] = (byte) (serverPort & 0xFF);
            pkt[22] = (byte) ((clientPort >> 8) & 0xFF);
            pkt[23] = (byte) (clientPort & 0xFF);
            int udpLen = 8 + payload.length;
            pkt[24] = (byte) ((udpLen >> 8) & 0xFF);
            pkt[25] = (byte) (udpLen & 0xFF);
            pkt[26] = 0;
            pkt[27] = 0; // UDP-checksumma 0 (tillåtet för IPv4)
            System.arraycopy(payload, 0, pkt, 28, payload.length);
            synchronized (this) {
                out.write(pkt);
                out.flush();
            }
        } catch (Exception ignored) {
        }
    }

    private static int readShort(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static int readInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static void writeInt(byte[] b, int off, int v) {
        b[off] = (byte) ((v >> 24) & 0xFF);
        b[off + 1] = (byte) ((v >> 16) & 0xFF);
        b[off + 2] = (byte) ((v >> 8) & 0xFF);
        b[off + 3] = (byte) (v & 0xFF);
    }

    private static int checksum(byte[] b, int off, int len) {
        long sum = 0;
        int i = off;
        int end = off + len;
        while (i < end - 1) {
            sum += ((b[i] & 0xFF) << 8) | (b[i + 1] & 0xFF);
            i += 2;
        }
        if (i < end) sum += (b[i] & 0xFF) << 8;
        while ((sum >> 16) > 0) {
            sum = (sum & 0xFFFF) + (sum >> 16);
        }
        return (int) (~sum) & 0xFFFF;
    }
}
