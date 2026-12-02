package com.dlnaradio.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.app.PendingIntent;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.core.app.NotificationCompat;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.ByteArrayInputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * DLNA foreground service: SSDP discovery of MediaRenderers, remote playback control over SOAP/AVTransport.
 * The render device (the DLNA speaker) pulls the stream itself; the phone only sends control commands, so a blank screen does not stop playback.
 */
public class DlnaService extends Service {

    private static final String CHANNEL_ID = "dlna_radio";
    private static final int NOTIF_ID = 1;

    private static final String SSDP_HOST = "239.255.255.250";
    private static final int SSDP_PORT = 1900;
    private static final String SEARCH_TARGET =
            "urn:schemas-upnp-org:device:MediaRenderer:1";
    private static final String AV_SERVICE =
            "urn:schemas-upnp-org:service:AVTransport:1";

    private static final MediaType XML_TYPE = MediaType.parse("text/xml; charset=utf-8");

    public static class DeviceInfo {
        public String friendlyName = "DLNA Device";
        public String ipAddress = "";
        public String location = "";
        public String avControlUrl = "";
    }

    public interface DlnaCallback {
        void onDeviceFound(List<DeviceInfo> devices);
        void onConnected(String deviceName);
        void onDisconnected();
        void onStatus(String status);
        void onError(String msg);
    }

    public class LocalBinder extends Binder {
        public DlnaService getService() {
            return DlnaService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build();

    private volatile DlnaCallback cb;
    private WifiManager.MulticastLock multicastLock;
    private volatile DeviceInfo current;
    private String currentStation = "";
    /** BUGFIX(v1.1): remember whether the renderer is playing right now. */
    private volatile boolean remotePlaying = false;

    public void setCallback(DlnaCallback c) { this.cb = c; }

    public boolean isConnected() {
        DeviceInfo d = current;
        return d != null && d.avControlUrl != null && !d.avControlUrl.isEmpty();
    }

    /** BUGFIX(v1.1): station handed to the renderer, "" when nothing was cast. */
    public String getCurrentStation() {
        return currentStation == null ? "" : currentStation;
    }

    /** BUGFIX(v1.1): true while the renderer is playing. */
    public boolean isRemotePlaying() {
        return remotePlaying && isConnected();
    }

    // ================= Lifecycle =================

    @Override
    public void onCreate() {
        super.onCreate();
        ensureChannel();
        notifyNow("DLNA Radio - Idle");
        acquireMulticast();
        try {
            startForeground(NOTIF_ID, buildNotification("DLNA Radio - Idle"));
        } catch (Exception e) {
            // Some ROMs add extra limits on the foreground service type; fall back to a plain bound service on failure
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        } catch (Exception ignored) {
        }
        worker.shutdownNow();
    }

    private void acquireMulticast() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext()
                    .getSystemService(WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("dlna-ssdp");
                multicastLock.setReferenceCounted(true);
                multicastLock.acquire();
            }
        } catch (Exception ignored) {
        }
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "DLNA Radio", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, open, piFlags);
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("DLNA Radio")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_radio)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(contentIntent)
                .setAutoCancel(false)
                .build();
    }

    private void removeNotification() {
        try {
            stopForeground(true);
        } catch (Exception ignored) {
        }
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Exception ignored) {
        }
    }

    private void notifyNow(String text) {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(text));
        } catch (Exception ignored) {
        }
    }

    // ================= SSDP device discovery =================

    public void searchDevices() {
        worker.execute(new Runnable() {
            @Override
            public void run() {
                final Set<String> locations = new LinkedHashSet<>();
                DatagramSocket sock = null;
                try {
                    if (multicastLock != null && !multicastLock.isHeld()) {
                        multicastLock.acquire();
                    }
                    sock = new DatagramSocket();
                    sock.setSoTimeout(2200);

                    byte[] req = ("M-SEARCH * HTTP/1.1\r\n"
                            + "HOST: " + SSDP_HOST + ":" + SSDP_PORT + "\r\n"
                            + "MAN: \"ssdp:discover\"\r\n"
                            + "MX: 2\r\n"
                            + "ST: " + SEARCH_TARGET + "\r\n"
                            + "\r\n").getBytes("UTF-8");

                    InetAddress group = InetAddress.getByName(SSDP_HOST);
                    DatagramPacket out = new DatagramPacket(
                            req, req.length, group, SSDP_PORT);

                    for (int round = 0; round < 3; round++) {
                        sock.send(out);
                        long deadline = System.currentTimeMillis() + 2000;
                        while (System.currentTimeMillis() < deadline) {
                            byte[] buf = new byte[4096];
                            DatagramPacket in = new DatagramPacket(buf, buf.length);
                            try {
                                sock.receive(in);
                            } catch (Exception idle) {
                                break;
                            }
                            String msg = new String(buf, 0, in.getLength(), "UTF-8");
                            if (msg.startsWith("HTTP/1.1 200")) {
                                String loc = readHeader(msg, "LOCATION");
                                if (loc != null && loc.startsWith("http")) {
                                    locations.add(loc.trim());
                                }
                            }
                        }
                    }
                } catch (Exception e) {
                    error("SSDP search failed: " + e);
                } finally {
                    if (sock != null) sock.close();
                }

                final List<DeviceInfo> found = new ArrayList<>();
                for (String loc : locations) {
                    DeviceInfo d = fetchDevice(loc);
                    if (d != null && d.avControlUrl != null && !d.avControlUrl.isEmpty()) {
                        found.add(d);
                    }
                }
                ui.post(new Runnable() {
                    @Override public void run() {
                        if (cb != null) cb.onDeviceFound(found);
                    }
                });
            }
        });
    }

    private static String readHeader(String msg, String key) {
        String[] lines = msg.split("\r\n");
        for (String line : lines) {
            int c = line.indexOf(':');
            if (c <= 0) continue;
            if (line.substring(0, c).trim().equalsIgnoreCase(key)) {
                return line.substring(c + 1).trim();
            }
        }
        return null;
    }

    private DeviceInfo fetchDevice(String location) {
        try {
            Request req = new Request.Builder().url(location).get().build();
            try (Response rsp = http.newCall(req).execute()) {
                if (!rsp.isSuccessful() || rsp.body() == null) return null;
                String xml = rsp.body().string();
                return parseDevice(xml, location);
            }
        } catch (Exception e) {
            return null;
        }
    }

    private DeviceInfo parseDevice(String xml, String location) {
        try {
            XmlPullParser p = XmlPullParserFactory.newInstance().newPullParser();
            p.setInput(new ByteArrayInputStream(xml.getBytes("UTF-8")), "UTF-8");

            DeviceInfo d = new DeviceInfo();
            d.location = location;
            d.ipAddress = hostOnly(location);

            boolean nameTaken = false;
            String serviceType = null;
            int event;
            while ((event = p.next()) != XmlPullParser.END_DOCUMENT) {
                if (event != XmlPullParser.START_TAG) continue;
                String tag = p.getName();

                if ("friendlyName".equals(tag)) {
                    String v = p.nextText();
                    if (!nameTaken && v != null && !v.trim().isEmpty()) {
                        d.friendlyName = v.trim();
                        nameTaken = true;
                    }
                } else if ("serviceType".equals(tag)) {
                    serviceType = p.nextText();
                } else if ("controlURL".equals(tag)) {
                    String v = p.nextText();
                    if (serviceType != null && serviceType.contains("AVTransport")
                            && d.avControlUrl.isEmpty()) {
                        d.avControlUrl = resolveUrl(location, v == null ? "" : v.trim());
                    }
                }
            }
            return d;
        } catch (Exception e) {
            return null;
        }
    }

    private static String hostPortOnly(String url) {
        String s = url;
        int i = s.indexOf("://");
        if (i > 0) s = s.substring(i + 3);
        int j = s.indexOf('/');
        if (j >= 0) s = s.substring(0, j);
        return s;
    }

    private static String hostOnly(String url) {
        String hp = hostPortOnly(url);
        int c = hp.indexOf(':');
        return c > 0 ? hp.substring(0, c) : hp;
    }

    private static String resolveUrl(String base, String ref) {
        if (ref == null || ref.isEmpty()) return "";
        if (ref.regionMatches(true, 0, "http", 0, 4)) return ref;
        String path = ref.startsWith("/") ? ref : "/" + ref;
        return "http://" + hostPortOnly(base) + path;
    }

    // ================= Connect / playback control =================

    public void connectDevice(DeviceInfo d) {
        current = d;
        notifyNow("Connected: " + d.friendlyName);
        ui.post(new Runnable() {
            @Override public void run() {
                if (cb != null) cb.onConnected(d.friendlyName);
            }
        });
    }

    public void disconnect() {
        if (isConnected()) stop();
        current = null;
        currentStation = "";
        remotePlaying = false;
        notifyNow("DLNA Radio - Idle");
        ui.post(new Runnable() {
            @Override public void run() {
                if (cb != null) cb.onDisconnected();
            }
        });
    }

    public void playUrl(final String title, final String url) {
        worker.execute(new Runnable() {
            @Override
            public void run() {
                if (!isConnected()) {
                    error("Please search for and connect a DLNA device first");
                    return;
                }
                String meta = esc(didl(title, url));
                String body = "<u:SetAVTransportURI xmlns:u=\"" + AV_SERVICE + "\">"
                        + "<InstanceID>0</InstanceID>"
                        + "<CurrentURI>" + esc(url) + "</CurrentURI>"
                        + "<CurrentURIMetaData>" + meta + "</CurrentURIMetaData>"
                        + "</u:SetAVTransportURI>";
                if (!soap("SetAVTransportURI", body)) return;

                String play = "<u:Play xmlns:u=\"" + AV_SERVICE + "\">"
                        + "<InstanceID>0</InstanceID><Speed>1</Speed></u:Play>";
                if (soap("Play", play)) {
                    try {
                        startForeground(NOTIF_ID,
                                buildNotification("Playing: " + title));
                    } catch (Exception ignored) {
                    }
                    currentStation = title;
                    remotePlaying = true;
                    final String text = "Playing: " + title;
                    notifyNow(text);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (cb != null) cb.onStatus(text);
                        }
                    });
                }
            }
        });
    }

    public void resume() {
        remotePlaying = true;
        simpleCommand("Play",
                "<u:Play xmlns:u=\"" + AV_SERVICE + "\">"
                        + "<InstanceID>0</InstanceID><Speed>1</Speed></u:Play>",
                currentStation.isEmpty() ? "Playing" : "Playing: " + currentStation);
    }

    public void pause() {
        remotePlaying = false;
        simpleCommand("Pause",
                "<u:Pause xmlns:u=\"" + AV_SERVICE + "\">"
                        + "<InstanceID>0</InstanceID></u:Pause>",
                "Paused: " + (currentStation.isEmpty() ? "station" : currentStation));
    }

    public void stop() {
        worker.execute(new Runnable() {
            @Override public void run() {
                if (!isConnected()) {
                    error("Not connected to a DLNA device yet");
                    return;
                }
                String body = "<u:Stop xmlns:u=\"" + AV_SERVICE + "\">"
                        + "<InstanceID>0</InstanceID></u:Stop>";
                if (soap("Stop", body)) {
                    remotePlaying = false;
                    final String text = "Stopped";
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (cb != null) cb.onStatus(text);
                        }
                    });
                    removeNotification();
                }
            }
        });
    }

    private void simpleCommand(final String action, final String body, final String statusText) {
        worker.execute(new Runnable() {
            @Override
            public void run() {
                if (!isConnected()) {
                    error("Not connected to a DLNA device yet");
                    return;
                }
                if (soap(action, body)) {
                    notifyNow(statusText);
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (cb != null) cb.onStatus(statusText);
                        }
                    });
                }
            }
        });
    }

    private static String didl(String title, String url) {
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\""
                + " xmlns:dc=\"http://purl.org/dc/elements/1.1/\""
                + " xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">"
                + "<item id=\"0\" parentID=\"-1\" restricted=\"1\">"
                + "<dc:title>" + esc(title) + "</dc:title>"
                + "<upnp:class>object.item.audioItem.musicTrack</upnp:class>"
                + "<res protocolInfo=\"http-get:*:audio/mpeg:*\" size=\"0\" duration=\"0\">"
                + esc(url) + "</res>"
                + "</item></DIDL-Lite>";
    }

    private boolean soap(String action, String body) {
        try {
            String env = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                    + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\""
                    + " s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                    + "<s:Body>" + body + "</s:Body></s:Envelope>";

            Request req = new Request.Builder()
                    .url(current.avControlUrl)
                    .header("SOAPACTION", "\"" + AV_SERVICE + "#" + action + "\"")
                    .post(RequestBody.create(env.getBytes("UTF-8"), XML_TYPE))
                    .build();

            try (Response rsp = http.newCall(req).execute()) {
                if (rsp.isSuccessful()) return true;
                String detail = "";
                if (rsp.body() != null) {
                    String b = rsp.body().string();
                    if (b.length() > 200) b = b.substring(0, 200);
                    detail = " " + b;
                }
                error(action + " failed: HTTP " + rsp.code() + detail);
                return false;
            }
        } catch (Exception e) {
            error(action + " failed: " + e);
            return false;
        }
    }

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': sb.append("&amp;"); break;
                case '<': sb.append("&lt;"); break;
                case '>': sb.append("&gt;"); break;
                case '"': sb.append("&quot;"); break;
                case '\'': sb.append("&apos;"); break;
                default: sb.append(c);
            }
        }
        return sb.toString();
    }

    private void error(String msg) {
        final String m = msg;
        ui.post(new Runnable() {
            @Override public void run() {
                if (cb != null) cb.onError(m);
            }
        });
    }
}
