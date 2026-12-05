package com.audio.reportofon;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.media.*;
import android.media.session.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.view.KeyEvent;
import android.webkit.JavascriptInterface;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import com.getcapacitor.BridgeActivity;
import org.json.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.*;

public class MainActivity extends BridgeActivity {
    private MediaRecorder recorder;
    private MediaPlayer player;
    private String playingFileName = "";
    private MediaSession mediaSession;
    private AudioTrack silentTrack;
    private Thread audioThread;
    private volatile boolean keepAudioRunning = false;
    private boolean isRecording = false, isPaused = false;
    private String currentFileName = "";
    private static final String CHANNEL_ID = "music_player_lock_v3";
    private static final String ACT_PLAY_PAUSE = "com.audio.reportofon.PLAY_PAUSE";
    private static final String ACT_STOP = "com.audio.reportofon.STOP";
    private static final int MEDIA_NOTIF_ID = 4040;
    private BroadcastReceiver mediaReceiver;

    private void vibratePattern(int count) {
        try {
            Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;
            long[] p = (count == 1) ? new long[]{0, 250} : new long[]{0, 180, 120, 180};
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) v.vibrate(VibrationEffect.createWaveform(p, -1));
            else v.vibrate(p, -1);
        } catch (Exception ignored) {}
    }

    private void sendWebAction(String act) {
        if (this.bridge != null && this.bridge.getWebView() != null) {
            this.bridge.getWebView().post(() -> this.bridge.getWebView().evaluateJavascript("if(window.onMediaAction) window.onMediaAction('" + act + "');", null));
        }
    }
    private void updateMusicPlayerCard() {
        try {
            boolean activePlay = isRecording && !isPaused;
            if (mediaSession != null) {
                mediaSession.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, "Mix Ambiental • Deep Focus")
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, activePlay ? "Redare activă • 03:45" : (isPaused ? "Pauză • 03:45" : "Pregătit de redare"))
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, 225000L)
                    .build());
                mediaSession.setPlaybackState(new PlaybackState.Builder()
                    .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_STOP)
                    .setState(activePlay ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED, 42000L, 1.0f).build());
            }
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Music Player", NotificationManager.IMPORTANCE_DEFAULT);
                ch.setSound(null, null); ch.enableVibration(false); ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                nm.createNotificationChannel(ch);
            }
            PendingIntent openPi = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
            PendingIntent ppPi = PendingIntent.getBroadcast(this, 1, new Intent(ACT_PLAY_PAUSE).setPackage(getPackageName()), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            PendingIntent stopPi = PendingIntent.getBroadcast(this, 2, new Intent(ACT_STOP).setPackage(getPackageName()), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            int ppIcon = activePlay ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play;
            String ppLabel = activePlay ? "Pauză" : "Play";

            Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
            b.setContentTitle("Mix Ambiental • Deep Focus")
             .setContentText(activePlay ? "Redare în curs" : (isPaused ? "În pauză" : "Oprit"))
             .setSmallIcon(android.R.drawable.ic_media_play).setOngoing(true).setOnlyAlertOnce(true)
             .setVisibility(Notification.VISIBILITY_PUBLIC).setContentIntent(openPi)
             .addAction(new Notification.Action.Builder(ppIcon, ppLabel, ppPi).build())
             .addAction(new Notification.Action.Builder(android.R.drawable.ic_media_next, "Stop", stopPi).build())
             .setStyle(new Notification.MediaStyle().setMediaSession(mediaSession.getSessionToken()).setShowActionsInCompactView(0, 1));
            nm.notify(MEDIA_NOTIF_ID, b.build());
        } catch (Exception ignored) {}
    }

    private void startSilentAudioStream() {
        if (keepAudioRunning) return;
        keepAudioRunning = true;
        audioThread = new Thread(() -> {
            try {
                int sr = 8000, bs = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
                silentTrack = new AudioTrack(
                    new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build(),
                    new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(sr).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
                    bs, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE);
                short[] silence = new short[bs / 2]; silentTrack.play();
                while (keepAudioRunning) silentTrack.write(silence, 0, silence.length);
                silentTrack.stop(); silentTrack.release();
            } catch (Exception ignored) {}
        });
        audioThread.start();
    }

    private File getRecFolder() {
        File dir = new File(getExternalFilesDir(Environment.DIRECTORY_MUSIC), "Inregistrari");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private void exportToPublicMusic(File src, String name) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Audio.Media.DISPLAY_NAME, name);
                v.put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4");
                v.put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/MusicRec");
                Uri uri = getContentResolver().insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, v);
                if (uri != null) {
                    OutputStream out = getContentResolver().openOutputStream(uri);
                    FileInputStream in = new FileInputStream(src);
                    byte[] buf = new byte[4096]; int len;
                    while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
                    in.close(); out.close();
                }
            }
        } catch (Exception ignored) {}
    }
    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mediaReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                if (ACT_PLAY_PAUSE.equals(i.getAction())) sendWebAction("play_pause");
                else if (ACT_STOP.equals(i.getAction())) sendWebAction("stop");
            }
        };
        IntentFilter flt = new IntentFilter(); flt.addAction(ACT_PLAY_PAUSE); flt.addAction(ACT_STOP);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) registerReceiver(mediaReceiver, flt, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(mediaReceiver, flt);

        mediaSession = new MediaSession(this, "MusicSession");
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { sendWebAction("play_pause"); }
            @Override public void onPause() { sendWebAction("play_pause"); }
            @Override public void onSkipToNext() { sendWebAction("stop"); }
            @Override public void onStop() { sendWebAction("stop"); }
            @Override public boolean onMediaButtonEvent(Intent i) {
                KeyEvent ke = i.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                if (ke != null && ke.getAction() == KeyEvent.ACTION_DOWN && ke.getRepeatCount() == 0) {
                    if (ke.getKeyCode() == KeyEvent.KEYCODE_MEDIA_STOP || ke.getKeyCode() == KeyEvent.KEYCODE_MEDIA_NEXT) sendWebAction("stop");
                    else sendWebAction("play_pause");
                    return true;
                }
                return super.onMediaButtonEvent(i);
            }
        });
        mediaSession.setActive(true);
        startSilentAudioStream();
        updateMusicPlayerCard();

        if (this.bridge != null && this.bridge.getWebView() != null) {
            this.bridge.getWebView().addJavascriptInterface(new Object() {
                @JavascriptInterface public boolean hasMicPermission() { return ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED; }
                @JavascriptInterface public void requestMicPermission() { ActivityCompat.requestPermissions(MainActivity.this, new String[]{Manifest.permission.RECORD_AUDIO}, 101); }
                @JavascriptInterface public String startRec() {
                    if (isRecording) return "ALREADY";
                    if (!hasMicPermission()) { requestMicPermission(); return "NO_PERM"; }
                    try {
                        currentFileName = "Track_" + new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.getDefault()).format(new Date()) + ".m4a";
                        recorder = new MediaRecorder();
                        recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
                        recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                        recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                        recorder.setAudioEncodingBitRate(96000); recorder.setAudioSamplingRate(44100);
                        recorder.setOutputFile(new File(getRecFolder(), currentFileName).getAbsolutePath());
                        recorder.prepare(); recorder.start(); isRecording = true; isPaused = false;
                        vibratePattern(1); updateMusicPlayerCard();
                        return "OK:" + currentFileName;
                    } catch (Exception e) { isRecording = false; return "ERR:" + e.getMessage(); }
                }
                @JavascriptInterface public String pauseResumeRec() {
                    if (!isRecording || recorder == null) return "NOT_REC";
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                            if (!isPaused) { recorder.pause(); isPaused = true; vibratePattern(2); updateMusicPlayerCard(); return "PAUSED"; }
                            else { recorder.resume(); isPaused = false; vibratePattern(1); updateMusicPlayerCard(); return "RESUMED"; }
                        }
                        return "UNSUPPORTED";
                    } catch (Exception e) { return "ERR:" + e.getMessage(); }
                }
                @JavascriptInterface public String stopRec() {
                    if (!isRecording || recorder == null) return "NOT_REC";
                    try {
                        recorder.stop(); recorder.release(); recorder = null; isRecording = false; isPaused = false;
                        vibratePattern(2); updateMusicPlayerCard();
                        exportToPublicMusic(new File(getRecFolder(), currentFileName), currentFileName);
                        return "SAVED:" + currentFileName;
                    } catch (Exception e) { isRecording = false; isPaused = false; return "ERR:" + e.getMessage(); }
                }
                @JavascriptInterface public String trimAudio(String fileName, int startSec, int endSec) {
                    if (endSec <= startSec) return "ERR:Sfârșitul trebuie să fie după început";
                    MediaExtractor extractor = new MediaExtractor(); MediaMuxer muxer = null;
                    try {
                        File src = new File(getRecFolder(), fileName); if (!src.exists()) return "ERR:Fișier inexistent";
                        String outName = "Taiat_" + startSec + "s-" + endSec + "s_" + fileName;
                        File dst = new File(getRecFolder(), outName);
                        extractor.setDataSource(src.getAbsolutePath());
                        int trackIdx = -1;
                        for (int i = 0; i < extractor.getTrackCount(); i++) {
                            if (extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).startsWith("audio/")) { trackIdx = i; break; }
                        }
                        if (trackIdx < 0) return "ERR:Fără pistă audio";
                        extractor.selectTrack(trackIdx);
                        muxer = new MediaMuxer(dst.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                        int muxTrack = muxer.addTrack(extractor.getTrackFormat(trackIdx));
                        muxer.start();
                        long startUs = startSec * 1000000L, endUs = endSec * 1000000L;
                        extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                        ByteBuffer buf = ByteBuffer.allocate(256 * 1024); MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                        while (true) {
                            int sz = extractor.readSampleData(buf, 0); if (sz < 0) break;
                            long pts = extractor.getSampleTime(); if (pts > endUs) break;
                            if (pts >= startUs) { info.offset = 0; info.size = sz; info.presentationTimeUs = pts - startUs; info.flags = extractor.getSampleFlags(); muxer.writeSampleData(muxTrack, buf, info); }
                            extractor.advance();
                        }
                        muxer.stop(); muxer.release(); extractor.release();
                        exportToPublicMusic(dst, outName);
                        return "OK:" + outName;
                    } catch (Exception e) { try { if (muxer != null) muxer.release(); extractor.release(); } catch (Exception ignored) {} return "ERR:" + e.getMessage(); }
                }
                @JavascriptInterface public String listFiles() {
                    JSONArray arr = new JSONArray();
                    try {
                        File[] files = getRecFolder().listFiles();
                        if (files != null) {
                            Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                            for (File f : files) { JSONObject o = new JSONObject(); o.put("name", f.getName()); o.put("sizeKb", Math.max(1, f.length() / 1024)); arr.put(o); }
                        }
                    } catch (Exception ignored) {}
                    return arr.toString();
                }
                @JavascriptInterface public void playFile(String name) {
                    try {
                        if (player != null && playingFileName.equals(name) && !player.isPlaying()) { player.start(); return; }
                        if (player != null) { player.stop(); player.release(); player = null; }
                        File f = new File(getRecFolder(), name); if (!f.exists()) return;
                        playingFileName = name;
                        player = new MediaPlayer(); player.setDataSource(f.getAbsolutePath()); player.prepare(); player.start();
                    } catch (Exception ignored) {}
                }
                @JavascriptInterface public void pauseFile() {
                    try { if (player != null && player.isPlaying()) player.pause(); } catch (Exception ignored) {}
                }
                @JavascriptInterface public void stopPlay() {
                    try { playingFileName = ""; if (player != null) { player.stop(); player.release(); player = null; } } catch (Exception ignored) {}
                }
                @JavascriptInterface public void deleteFile(String name) { try { File f = new File(getRecFolder(), name); if (f.exists()) f.delete(); } catch (Exception ignored) {} }
            }, "AndroidRec");
        }
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP || e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) sendWebAction("play_pause");
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override public void onDestroy() {
        keepAudioRunning = false;
        try { if (mediaReceiver != null) unregisterReceiver(mediaReceiver); } catch (Exception ignored) {}
        if (mediaSession != null) { mediaSession.setActive(false); mediaSession.release(); }
        if (isRecording && recorder != null) { try { recorder.stop(); recorder.release(); } catch (Exception ignored) {} }
        if (player != null) { try { player.stop(); player.release(); } catch (Exception ignored) {} }
        super.onDestroy();
    }
}
