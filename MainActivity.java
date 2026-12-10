package com.audio.reportofon;

import android.Manifest;
import android.content.*;
import android.content.pm.PackageManager;
import android.media.*;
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
import java.util.*;

public class MainActivity extends BridgeActivity {
    private MediaPlayer player;
    private String playingFileName = "";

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

    private void startMusicSvc(String action) {
        Intent i = new Intent(this, MusicService.class);
        if (action != null) i.setAction(action);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i);
        else startService(i);
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.POST_NOTIFICATIONS}, 202);
            }
        }

        if (this.bridge != null && this.bridge.getWebView() != null) {
            this.bridge.getWebView().addJavascriptInterface(new Object() {
                @JavascriptInterface public boolean hasMicPermission() { return ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED; }
                @JavascriptInterface public void requestMicPermission() { ActivityCompat.requestPermissions(MainActivity.this, new String[]{Manifest.permission.RECORD_AUDIO}, 101); }
                @JavascriptInterface public void setPowerMode(boolean on) {
                    if (on) {
                        if (!hasMicPermission()) { requestMicPermission(); return; }
                        MusicService.serviceActive = true;
                        startMusicSvc(MusicService.ACT_REFRESH);
                    } else {
                        MusicService.serviceActive = false;
                        startMusicSvc(MusicService.ACT_DISABLE);
                    }
                }
                @JavascriptInterface public void setLimits(int mins, boolean split) {
                    MusicService.limitMinutes = mins;
                    MusicService.autoSplit = split;
                    if (MusicService.serviceActive) startMusicSvc(MusicService.ACT_REFRESH);
                }
                @JavascriptInterface public void setVad(boolean on, int threshPct) {
                    MusicService.vadEnabled = on;
                    MusicService.vadThreshold = Math.max(200, threshPct * 160);
                }
                @JavascriptInterface public void setExtraCfg(int delayMs, boolean hq) {
                    MusicService.vadDelayMs = Math.max(1000, delayMs);
                    MusicService.hqAudio = hq;
                }
                @JavascriptInterface public int getAmpPct() {
                    return MusicService.currentAmpPct;
                }
                                @JavascriptInterface public String getStatus() {
                    long sec = 0;
                    if (MusicService.isRecording) {
                        sec = (MusicService.accumulatedMs + (MusicService.isPaused ? 0 : (System.currentTimeMillis() - MusicService.startTimeMs))) / 1000;
                    }
                    return (MusicService.isRecording ? "1" : "0") + "|" + (MusicService.isPaused ? "1" : "0") + "|" + sec + "|" + MusicService.currentFileName + "|" + (MusicService.serviceActive ? "1" : "0");
                }
                @JavascriptInterface public String startRec() {
                    if (!hasMicPermission()) { requestMicPermission(); return "NO_PERM"; }
                    MusicService.serviceActive = true;
                    startMusicSvc(MusicService.ACT_START);
                    return "OK";
                }
                @JavascriptInterface public String pauseResumeRec() { startMusicSvc(MusicService.ACT_PLAY_PAUSE); return "OK"; }
                @JavascriptInterface public String stopRec() { startMusicSvc(MusicService.ACT_STOP); return "OK"; }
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
                @JavascriptInterface public void pauseFile() { try { if (player != null && player.isPlaying()) player.pause(); } catch (Exception ignored) {} }
                @JavascriptInterface public void stopPlay() { try { playingFileName = ""; if (player != null) { player.stop(); player.release(); player = null; } } catch (Exception ignored) {} }
                @JavascriptInterface public String getPlayPos() {
                    try {
                        if (player != null && !playingFileName.isEmpty()) {
                            return playingFileName + "|" + (player.isPlaying() ? "1" : "0") + "|" + player.getCurrentPosition() + "|" + Math.max(1, player.getDuration());
                        }
                    } catch (Exception ignored) {}
                    return "|0|0|1";
                }
                @JavascriptInterface public void seekTo(int ms) {
                    try { if (player != null) player.seekTo(ms); } catch (Exception ignored) {}
                }
                @JavascriptInterface public boolean renameFile(String oldName, String newName) {
                    try {
                        String clean = newName.trim().replaceAll("[^a-zA-Z0-9._ -]", "_");
                        if (clean.isEmpty()) return false;
                        if (!clean.endsWith(".m4a")) clean += ".m4a";
                        File src = new File(getRecFolder(), oldName);
                        File dst = new File(getRecFolder(), clean);
                        if (!src.exists() || dst.exists()) return false;
                        return src.renameTo(dst);
                    } catch (Exception e) { return false; }
                }
                @JavascriptInterface public void shareFile(String name) {
                    try {
                        File f = new File(getRecFolder(), name);
                        if (!f.exists()) return;
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            ContentValues v = new ContentValues();
                            v.put(MediaStore.Audio.Media.DISPLAY_NAME, name);
                            v.put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4");
                            v.put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/MusicRec");
                            Uri uri = getContentResolver().insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, v);
                            if (uri != null) {
                                OutputStream out = getContentResolver().openOutputStream(uri);
                                FileInputStream in = new FileInputStream(f);
                                byte[] buf = new byte[4096]; int len;
                                while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
                                in.close(); out.close();
                                Intent sh = new Intent(Intent.ACTION_SEND);
                                sh.setType("audio/mp4");
                                sh.putExtra(Intent.EXTRA_STREAM, uri);
                                sh.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                                startActivity(Intent.createChooser(sh, "Trimite înregistrarea"));
                            }
                        }
                    } catch (Exception ignored) {}
                }
                @JavascriptInterface public void deleteFile(String name) { try { File f = new File(getRecFolder(), name); if (f.exists()) f.delete(); } catch (Exception ignored) {} }
            }, "AndroidRec");
        }
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (MusicService.serviceActive && (e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP || e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
                if (e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP) {
                    startMusicSvc(MusicService.isRecording ? MusicService.ACT_STOP : MusicService.ACT_START);
                } else {
                    if (MusicService.isRecording) startMusicSvc(MusicService.ACT_PLAY_PAUSE);
                }
            }
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override public void onDestroy() {
        if (player != null) { try { player.stop(); player.release(); } catch (Exception ignored) {} }
        super.onDestroy();
    }
}
