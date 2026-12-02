package com.dlnaradio.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {

    private static final int REQ_NOTIF = 100;

    private DlnaService svc;
    private boolean bound = false;
    private com.google.android.exoplayer2.ExoPlayer localPlayer = null;

    /** Name of the station currently held by the local player, "" when none. */
    private String localStationName = "";
    /** True when the local player is prepared but intentionally paused. */
    private boolean localPaused = false;

    private ListView listStations;
    private TextView tvDevice;
    private TextView tvStatus;
    private Button btnPlay, btnPause, btnStop, btnSearch, btnDisconnect, btnAddStation;

    private final List<String> names = new ArrayList<>();
    private final List<String> urls = new ArrayList<>();
    private ArrayAdapter<String> adapter;
    /** Index of the row currently playing; -1 = none. Drives the breathing highlight. */
    private int currentPlayingIndex = -1;
    private SharedPreferences prefs;

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            svc = ((DlnaService.LocalBinder) service).getService();
            bound = true;
            svc.setCallback(new DlnaService.DlnaCallback() {
                @Override
                public void onDeviceFound(final List<DlnaService.DeviceInfo> devices) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() { showDevicePicker(devices); }
                    });
                }
                @Override
                public void onConnected(final String deviceName) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            tvDevice.setText("Connected: " + deviceName);
                            toast("Connected to " + deviceName);
                            // BUGFIX(v1.4): rebuild the status line here. Before, the
                            // "Searching for DLNA devices..." text written when the
                            // Search button was pressed stayed on screen after a
                            // successful connect, because onConnected() only updated
                            // the device line.
                            refreshStatus();
                        }
                    });
                }
                @Override
                public void onDisconnected() {
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            tvDevice.setText(R.string.no_device);
                            tvStatus.setText(R.string.status_idle);
                            currentPlayingIndex = -1;
                            if (adapter != null) adapter.notifyDataSetChanged();
                            toast("Disconnected");
                        }
                    });
                }
                @Override
                public void onStatus(final String text) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() { tvStatus.setText(text); }
                    });
                }
                @Override
                public void onError(final String msg) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() { toast(msg); }
                    });
                }
            });
            // BUGFIX(v1.1): do not blindly write "Idle" here. Rebuilding the
            // status from the real playback state keeps "Playing: <station>"
            // visible after the app is brought back from the background.
            refreshStatus();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            bound = false;
            svc = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }

        prefs = getSharedPreferences("stations", MODE_PRIVATE);
        tvDevice = findViewById(R.id.tvDevice);
        tvStatus = findViewById(R.id.tvStatus);
        listStations = findViewById(R.id.listStations);
        btnPlay = findViewById(R.id.btnPlay);
        btnPause = findViewById(R.id.btnPause);
        btnStop = findViewById(R.id.btnStop);
        btnSearch = findViewById(R.id.btnSearch);
        btnDisconnect = findViewById(R.id.btnDisconnect);
        btnAddStation = findViewById(R.id.btnAddStation);

        loadStations();
        adapter = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, names) {
            @Override
            public View getView(int position, View convertView, android.view.ViewGroup parent) {
                View v = super.getView(position, convertView, parent);
                // ListView recycles row views: always reset first, then re-attach
                // the animation only on the currently-playing row, otherwise the
                // breathing would "jump" onto other rows while scrolling.
                v.clearAnimation();
                v.setAlpha(1f);
                if (position == currentPlayingIndex) {
                    android.view.animation.AlphaAnimation breathe =
                            new android.view.animation.AlphaAnimation(1f, 0.25f);
                    breathe.setDuration(500);
                    breathe.setRepeatMode(android.view.animation.Animation.REVERSE);
                    breathe.setRepeatCount(android.view.animation.Animation.INFINITE);
                    breathe.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
                    v.startAnimation(breathe);
                }
                return v;
            }
        };
        listStations.setAdapter(adapter);

        listStations.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(android.widget.AdapterView<?> parent, View view, int position, long id) {
                String nm = names.get(position);
                String ul = urls.get(position);
                currentPlayingIndex = position;
                adapter.notifyDataSetChanged();
                if (bound && svc != null && svc.isConnected()) {
                    if (!svcReady()) return;
                    stopLocal();
                    svc.playUrl(nm, ul);
                } else {
                    localPlay(nm, ul);
                }
            }
        });

        listStations.setOnItemLongClickListener(new android.widget.AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(android.widget.AdapterView<?> parent, View view, final int position, long id) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("Delete station")
                        .setMessage("Delete \"" + names.get(position) + "\"?")
                        .setPositiveButton("Delete", (d, w) -> {
                            if (position == currentPlayingIndex) currentPlayingIndex = -1;
                            names.remove(position);
                            urls.remove(position);
                            saveStations();
                            adapter.notifyDataSetChanged();
                        })
                        .setNegativeButton("Cancel", null)
                        .show();
                return true;
            }
        });

        btnSearch.setOnClickListener(v -> {
            if (svcReady()) {
                tvStatus.setText("Searching for DLNA devices...");
                svc.searchDevices();
            }
        });
        btnDisconnect.setOnClickListener(v -> {
            if (svcReady()) svc.disconnect();
        });
        btnAddStation.setOnClickListener(v -> showAddDialog());
        btnPlay.setOnClickListener(v -> {
            if (bound && svc != null && svc.isConnected()) {
                if (svcReady()) svc.resume();
            } else if (localPlayer != null) {
                localPlayer.setPlayWhenReady(true);
                localPaused = false;
                refreshStatus();
            }
        });
        btnPause.setOnClickListener(v -> {
            if (bound && svc != null && svc.isConnected()) {
                if (svcReady()) svc.pause();
            } else if (localPlayer != null) {
                localPlayer.setPlayWhenReady(false);
                localPaused = true;
                refreshStatus();
            }
        });
        btnStop.setOnClickListener(v -> {
            if (bound && svc != null && svc.isConnected()) {
                if (svcReady()) svc.stop();
            } else {
                stopLocal();
                refreshStatus();
            }
            currentPlayingIndex = -1;
            adapter.notifyDataSetChanged();
        });
    }

    @Override
    protected void onStart() {
        super.onStart();
        Intent it = new Intent(this, DlnaService.class);
        bindService(it, conn, Context.BIND_AUTO_CREATE);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(it);
            } else {
                startService(it);
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (bound) {
            try { unbindService(conn); } catch (Exception ignored) { }
            bound = false;
        }
    }

    @Override
    protected void onDestroy() {
        stopLocal();
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // BUGFIX(v1.1): the status line is refreshed from the real state every
        // time the activity becomes visible again.
        refreshStatus();
    }

    /**
     * BUGFIX(v1.1): rebuild the status line from the real playback state.
     *
     * The old code called tvStatus.setText(... ? "Device ready" : "Idle") from
     * onServiceConnected(), which fires again every time the app returns from
     * the background, so a station that was still playing was overwritten with
     * "Idle". This helper is the single place that decides what the status line
     * shows, and it never loses the current station name.
     */
    private void refreshStatus() {
        if (localPlayer != null) {
            tvStatus.setText(localPaused ? "Paused: " + localStationName
                                        : "Local: " + localStationName);
            return;
        }
        if (bound && svc != null && svc.isConnected()) {
            String st = svc.getCurrentStation();
            if (st != null && !st.isEmpty()) {
                tvStatus.setText(svc.isRemotePlaying() ? "Playing: " + st : "Paused: " + st);
            } else {
                tvStatus.setText("Device ready");
            }
            return;
        }
        tvStatus.setText(R.string.status_idle);
    }

    private void localPlay(final String name, String url) {
        if (url == null || url.isEmpty()) { toast("Station URL is empty"); return; }
        stopLocal();
        localStationName = name;
        localPaused = false;
        try {
            final String streamName = name;
            java.util.Map<String, String> hdrs = new java.util.HashMap<String, String>();
            hdrs.put("User-Agent", "DLNARadio/1.0 (Android)");
            hdrs.put("Icy-MetaData", "1");

            com.google.android.exoplayer2.upstream.DefaultHttpDataSource.Factory httpFactory =
                    new com.google.android.exoplayer2.upstream.DefaultHttpDataSource.Factory()
                            .setUserAgent("DLNARadio/1.0 (Android)")
                            .setAllowCrossProtocolRedirects(true)
                            .setDefaultRequestProperties(hdrs);

            // BUGFIX(v1.4): .m3u8 must go through HlsMediaSource, everything else
            // through ProgressiveMediaSource. v1.3 always used Progressive, which
            // cannot parse an HLS playlist -> the 3 HLS presets never started.
            com.google.android.exoplayer2.MediaItem item =
                    com.google.android.exoplayer2.MediaItem.fromUri(android.net.Uri.parse(url));
            com.google.android.exoplayer2.source.MediaSource source;
            if (isHls(url)) {
                source = new com.google.android.exoplayer2.source.hls.HlsMediaSource
                        .Factory(httpFactory)
                        .createMediaSource(item);
            } else {
                source = new com.google.android.exoplayer2.source.ProgressiveMediaSource
                        .Factory(httpFactory)
                        .createMediaSource(item);
            }

            com.google.android.exoplayer2.DefaultLoadControl loadControl =
                    new com.google.android.exoplayer2.DefaultLoadControl.Builder()
                            .setBufferDurationsMs(
                                    15000,
                                    50000,
                                    15000,
                                    10000)
                            .build();

            com.google.android.exoplayer2.ExoPlayer player =
                    new com.google.android.exoplayer2.ExoPlayer.Builder(this)
                            .setLoadControl(loadControl)
                            .setHandleAudioBecomingNoisy(true)
                            .build();
            player.setAudioAttributes(
                    new com.google.android.exoplayer2.audio.AudioAttributes.Builder()
                            .setUsage(com.google.android.exoplayer2.C.USAGE_MEDIA)
                            .setContentType(com.google.android.exoplayer2.C.AUDIO_CONTENT_TYPE_MUSIC)
                            .build(), true);

            player.addListener(new com.google.android.exoplayer2.Player.Listener() {
                @Override public void onPlaybackStateChanged(int state) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (state == com.google.android.exoplayer2.Player.STATE_BUFFERING) {
                                tvStatus.setText("Buffering: " + streamName);
                            } else if (state == com.google.android.exoplayer2.Player.STATE_READY) {
                                tvStatus.setText("Local: " + streamName);
                            } else if (state == com.google.android.exoplayer2.Player.STATE_ENDED) {
                                stopLocal();
                                refreshStatus();
                            }
                        }
                    });
                }
                @Override public void onPlayerError(com.google.android.exoplayer2.PlaybackException error) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            toast("Local playback failed");
                            stopLocal();
                            refreshStatus();
                        }
                    });
                }
            });

            player.setMediaSource(source);
            player.prepare();
            player.setPlayWhenReady(true);
            localPlayer = player;
            tvStatus.setText("Buffering: " + name);
        } catch (Exception e) {
            toast("Local playback failed: " + e.getMessage());
            stopLocal();
            refreshStatus();
        }
    }

    /** .m3u8 -> HLS; .mp3 / .aac / bare live stream -> Progressive. */
    private static boolean isHls(String url) {
        String u = url.toLowerCase();
        int q = u.indexOf('?');
        if (q >= 0) u = u.substring(0, q);
        return u.endsWith(".m3u8");
    }

    private void stopLocal() {
        if (localPlayer != null) {
            try { localPlayer.release(); } catch (Exception ignored) { }
            localPlayer = null;
            localPaused = false;
            localStationName = "";
        }
    }

    private boolean svcReady() {
        if (bound && svc != null) return true;
        toast("Service is not ready yet, please try again in a moment");
        return false;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    private void showDevicePicker(List<DlnaService.DeviceInfo> devices) {
        if (devices.isEmpty()) {
            tvStatus.setText("No devices found");
            toast("No DLNA devices found\nCheck that AP / client isolation is off on the router, and that the DLNA speaker has casting / DLNA receiving enabled");
            return;
        }
        String[] items = new String[devices.size()];
        for (int i = 0; i < devices.size(); i++) {
            DlnaService.DeviceInfo d = devices.get(i);
            items[i] = d.friendlyName + "\n" + d.ipAddress;
        }
        // BUGFIX(v1.4): the search is over - put the status line back to the real
        // playback state instead of leaving "Searching for DLNA devices..." up.
        refreshStatus();
        new AlertDialog.Builder(this)
                .setTitle("Select DLNA device")
                .setItems(items, (d, w) -> {
                    if (svcReady()) svc.connectDevice(devices.get(w));
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showAddDialog() {
        final EditText inputName = new EditText(this);
        inputName.setHint("Station name, e.g. ABC North Tas");
        final EditText inputUrl = new EditText(this);
        inputUrl.setHint("http://192.168.50.201:8080/abcnorthtas.mp3");
        inputUrl.setText("http://");

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = (int) (16 * getResources().getDisplayMetrics().density);
        box.setPadding(p * 2, p, p * 2, 0);
        box.addView(inputName);
        box.addView(inputUrl);

        new AlertDialog.Builder(this)
                .setTitle("Add station")
                .setView(box)
                .setPositiveButton("Add", (d, w) -> {
                    String n = inputName.getText().toString().trim();
                    String u = inputUrl.getText().toString().trim();
                    if (n.isEmpty()) n = u;
                    if (!u.isEmpty()) {
                        names.add(n);
                        urls.add(u);
                        saveStations();
                        adapter.notifyDataSetChanged();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void loadStations() {
        String json = prefs.getString("list", null);
        if (json == null) {
            String[][] builtin = {
                {"中央人民广播电台老年之声", "http://ngcdn001.cnr.cn/live/lnzs/index.m3u8"},
                {"中央人民广播电台文艺之声", "http://ngcdn001.cnr.cn/live/wyzs/index.m3u8"},
                {"北京新闻广播", "https://lhttp.qtfm.cn/live/339/64k.mp3"},
                {"健康广播", "https://lhttp-hw.qtfm.cn/live/20470/64k.mp3"},
                {"古典音乐", "https://radio.chinesemusicworld.com/chinesemusic.mp3"},
                {"中央电视一台伴音", "https://piccpndali.v.myalicdn.com/audio/cctv1_2.m3u8"},
            };
            for (String[] s : builtin) { names.add(s[0]); urls.add(s[1]); }
            saveStations();
            return;
        }
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                names.add(o.optString("name"));
                urls.add(o.optString("url"));
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void saveStations() {
        try {
            JSONArray arr = new JSONArray();
            for (int i = 0; i < names.size(); i++) {
                JSONObject o = new JSONObject();
                o.put("name", names.get(i));
                o.put("url", urls.get(i));
                arr.put(o);
            }
            prefs.edit().putString("list", arr.toString()).apply();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}
