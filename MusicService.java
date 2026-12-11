package com.audio.reportofon;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.media.*;
import android.media.session.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.view.KeyEvent;
import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;

public class MusicService extends Service {
    public static boolean serviceActive = false;
    public static boolean isRecording = false, isPaused = false;
    public static String currentFileName = "";
    public static long startTimeMs = 0, accumulatedMs = 0;
    public static int limitMinutes = 0;
    public static boolean autoSplit = false;

    public static boolean vadEnabled = false;
    public static int vadThreshold = 1500;
    public static int vadDelayMs = 2200;
    public static boolean hqAudio = false;

    public static int currentAmpPct = 0;
    private boolean autoPausedBySilence = false;
    private long silenceStartMs = 0;

    private PowerManager.WakeLock wakeLock;
    private MediaRecorder recorder;
    private MediaSession mediaSession;
    private AudioTrack silentTrack;
    private Thread audioThread;
    private volatile boolean keepAudioRunning = false;
    private Handler timerHandler = new Handler(Looper.getMainLooper());
    private Runnable timerRunnable;
    private Runnable vadRunnable;
    private long lastVolToggleMs = 0;

    private static final String CHANNEL_ID = "music_bg_service_v7";
    public static final String ACT_PLAY_PAUSE = "com.audio.reportofon.SVC_PLAY_PAUSE";
    public static final String ACT_STOP = "com.audio.reportofon.SVC_STOP";
    public static final String ACT_START = "com.audio.reportofon.SVC_START";
    public static final String ACT_REFRESH = "com.audio.reportofon.SVC_REFRESH";
    public static final String ACT_DISABLE = "com.audio.reportofon.SVC_DISABLE";
    private static final int NOTIF_ID = 5050;
    private BroadcastReceiver cmdReceiver;
       private void vibratePattern(int count) {
        try {
            Vibrator v = null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                VibratorManager vm = (VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                if (vm != null) v = vm.getDefaultVibrator();
            }
            if (v == null) v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;

            long[] p = (count == 1) ? new long[]{0, 260} : new long[]{0, 180, 130, 200};
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                v.vibrate(VibrationEffect.createWaveform(p, -1),
                    new VibrationAttributes.Builder().setUsage(VibrationAttributes.USAGE_ALARM).build());
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createWaveform(p, -1));
            } else {
                v.vibrate(p, -1);
            }
        } catch (Exception ignored) {}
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
        private Notification buildPlayerNotification() {
        boolean activePlay = isRecording && !isPaused;
        long elapsedMs = 0;
        if (isRecording) {
            elapsedMs = accumulatedMs + (isPaused ? 0 : (System.currentTimeMillis() - startTimeMs));
        }
        int targetMins = (limitMinutes > 0) ? limitMinutes : 60;
        long totalDurationMs = targetMins * 60000L;
        long remainingMs = Math.max(0L, totalDurationMs - elapsedMs);
        long remSec = remainingMs / 1000L;
        String remStr = String.format(Locale.getDefault(), "%02d:%02d", remSec / 60, remSec % 60);

        if (mediaSession != null) {
            mediaSession.setMetadata(new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, "Mix Ambiental • Deep Focus")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, (activePlay ? "Rămas • " : (isPaused ? (autoPausedBySilence ? "Liniște • " : "Pauză • ") : "Pregătit • ")) + remStr)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, remainingMs)
                .build());
            mediaSession.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_STOP)
                .setState(PlaybackState.STATE_PLAYING, elapsedMs, 1.0f)
                .build());
            if (!mediaSession.isActive()) mediaSession.setActive(true);
        }

        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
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
        b.setContentTitle("Mix Ambiental • Rămas " + remStr)
         .setContentText(activePlay ? "Vol+: Stop | Vol-: Pauză" : (isPaused ? (autoPausedBySilence ? "Pauză automată (liniște)" : "În pauză (Vol-: Continuă)") : "Pregătit (Vol+: Start)"))
         .setSmallIcon(android.R.drawable.ic_media_play).setOngoing(true).setOnlyAlertOnce(true)
         .setVisibility(Notification.VISIBILITY_PUBLIC).setContentIntent(openPi)
         .addAction(new Notification.Action.Builder(ppIcon, ppLabel, ppPi).build())
         .addAction(new Notification.Action.Builder(android.R.drawable.ic_media_next, "Stop", stopPi).build())
         .setStyle(new Notification.MediaStyle().setMediaSession(mediaSession.getSessionToken()).setShowActionsInCompactView(0, 1));
        return b.build();
    }

    private void refreshNotif() {
        if (!serviceActive) return;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, buildPlayerNotification());
    }
        public void doStart() {
        if (isRecording) return;
        serviceActive = true;
        try {
            currentFileName = "Track_" + new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.getDefault()).format(new Date()) + ".m4a";
            recorder = new MediaRecorder();
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioEncodingBitRate(hqAudio ? 192000 : 96000);
            recorder.setAudioSamplingRate(hqAudio ? 48000 : 44100);

            recorder.setOutputFile(new File(getRecFolder(), currentFileName).getAbsolutePath());
            recorder.prepare(); recorder.start();
            isRecording = true; isPaused = false; autoPausedBySilence = false;
            accumulatedMs = 0; startTimeMs = System.currentTimeMillis(); silenceStartMs = System.currentTimeMillis();
            vibratePattern(1); refreshNotif();
        } catch (Exception e) { isRecording = false; }
    }

    public void doPlayPause() {
        if (!serviceActive) return;
        if (!isRecording) { doStart(); return; }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && recorder != null) {
                if (!isPaused) {
                    recorder.pause();
                    accumulatedMs += (System.currentTimeMillis() - startTimeMs);
                    isPaused = true;
                    autoPausedBySilence = false;
                    vibratePattern(2);
                } else {
                    recorder.resume();
                    startTimeMs = System.currentTimeMillis();
                    silenceStartMs = System.currentTimeMillis();
                    isPaused = false;
                    autoPausedBySilence = false;
                    vibratePattern(1);
                }
                refreshNotif();
            }
        } catch (Exception ignored) {}
    }

    public void doStop(boolean restartNext) {
        if (!isRecording || recorder == null) return;
        try {
            recorder.stop(); recorder.release(); recorder = null;
            isRecording = false; isPaused = false; autoPausedBySilence = false; accumulatedMs = 0; currentAmpPct = 0;
            vibratePattern(2); refreshNotif();
            exportToPublicMusic(new File(getRecFolder(), currentFileName), currentFileName);
            if (restartNext && serviceActive) timerHandler.postDelayed(this::doStart, 400);
        } catch (Exception e) { isRecording = false; isPaused = false; autoPausedBySilence = false; }
    }

    public void doVolumeDirection(int direction) {
        if (!serviceActive) return;
        long now = System.currentTimeMillis();
        if (now - lastVolToggleMs < 450) return;
        lastVolToggleMs = now;
        if (direction > 0) {
            if (!isRecording) doStart();
            else doStop(false);
        } else if (direction < 0) {
            if (isRecording) doPlayPause();
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MusicReportofon::RecLock");
            wakeLock.acquire();
        }

        cmdReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                String a = i.getAction();
                if (ACT_START.equals(a)) doStart();
                else if (ACT_PLAY_PAUSE.equals(a)) doPlayPause();
                else if (ACT_STOP.equals(a)) doStop(false);
            }
        };
        IntentFilter f = new IntentFilter(); f.addAction(ACT_START); f.addAction(ACT_PLAY_PAUSE); f.addAction(ACT_STOP);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) registerReceiver(cmdReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(cmdReceiver, f);

        mediaSession = new MediaSession(this, "MusicBgSession");
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { if (isRecording && isPaused) doPlayPause(); }
            @Override public void onPause() { if (isRecording && !isPaused) doPlayPause(); }
            @Override public void onSkipToNext() { if (isRecording) doStop(false); }
            @Override public void onStop() { }
            @Override public boolean onMediaButtonEvent(Intent i) {
                if (!serviceActive) return super.onMediaButtonEvent(i);
                KeyEvent ke = i.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                if (ke != null && ke.getAction() == KeyEvent.ACTION_DOWN && ke.getRepeatCount() == 0) {
                    if (ke.getKeyCode() == KeyEvent.KEYCODE_MEDIA_NEXT) {
                        if (isRecording) doStop(false);
                    } else if (ke.getKeyCode() == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || ke.getKeyCode() == KeyEvent.KEYCODE_MEDIA_PLAY || ke.getKeyCode() == KeyEvent.KEYCODE_MEDIA_PAUSE) {
                        if (isRecording) doPlayPause();
                    }
                    return true;
                }
                return super.onMediaButtonEvent(i);
            }
        });
        mediaSession.setPlaybackToRemote(new VolumeProvider(VolumeProvider.VOLUME_CONTROL_RELATIVE, 100, 50) {
            @Override public void onAdjustVolume(int direction) {
                if (direction != 0 && serviceActive) timerHandler.post(() -> doVolumeDirection(direction));
            }
        });
        mediaSession.setActive(true);
    }
        @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String a = (intent != null) ? intent.getAction() : null;
        if (ACT_DISABLE.equals(a)) {
            serviceActive = false;
            if (isRecording) doStop(false);
            if (mediaSession != null) mediaSession.setActive(false);
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!serviceActive && !ACT_START.equals(a) && !ACT_REFRESH.equals(a)) {
            if (mediaSession != null) mediaSession.setActive(false);
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        serviceActive = true;
        if (mediaSession != null && !mediaSession.isActive()) mediaSession.setActive(true);

        if (!keepAudioRunning) {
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

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, buildPlayerNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, buildPlayerNotification());
            }

            timerRunnable = new Runnable() {
                @Override public void run() {
                    if (isRecording && !isPaused) {
                        long sec = (accumulatedMs + (System.currentTimeMillis() - startTimeMs)) / 1000;
                        if (limitMinutes > 0 && sec >= limitMinutes * 60L) doStop(autoSplit);
                        else refreshNotif();
                    } else if (serviceActive) {
                        refreshNotif();
                    }
                    timerHandler.postDelayed(this, 1000);
                }
            };
            timerHandler.postDelayed(timerRunnable, 1000);

            vadRunnable = new Runnable() {
                @Override public void run() {
                    if (isRecording && recorder != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        try {
                            long now = System.currentTimeMillis();
                            if (!isPaused) {
                                int amp = recorder.getMaxAmplitude();
                                currentAmpPct = Math.min(100, (amp * 100) / 16000);
                                if (vadEnabled) {
                                    if (amp >= vadThreshold) {
                                        silenceStartMs = now;
                                    } else if ((now - silenceStartMs) >= vadDelayMs) {
                                        recorder.pause();
                                        accumulatedMs += (now - startTimeMs);
                                        isPaused = true;
                                        autoPausedBySilence = true;
                                        refreshNotif();
                                    }
                                } else {
                                    silenceStartMs = now;
                                }
                            } else if (autoPausedBySilence) {
                                if (!vadEnabled) {
                                    recorder.resume();
                                    startTimeMs = now;
                                    isPaused = false;
                                    autoPausedBySilence = false;
                                    refreshNotif();
                                } else {
                                    int sr = 8000;
                                    int minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                                    if (minBuf > 0) {
                                        AudioRecord ar = new AudioRecord(MediaRecorder.AudioSource.MIC, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf);
                                        if (ar.getState() == AudioRecord.STATE_INITIALIZED) {
                                            short[] buf = new short[minBuf / 2];
                                            ar.startRecording();
                                            int read = ar.read(buf, 0, buf.length);
                                            ar.stop();
                                            ar.release();
                                            int maxA = 0;
                                            for (int i = 0; i < read; i++) {
                                                int v = Math.abs(buf[i]);
                                                if (v > maxA) maxA = v;
                                            }
                                            currentAmpPct = Math.min(100, (maxA * 100) / 16000);
                                            if (maxA >= vadThreshold) {
                                                recorder.resume();
                                                startTimeMs = System.currentTimeMillis();
                                                silenceStartMs = startTimeMs;
                                                isPaused = false;
                                                autoPausedBySilence = false;
                                                refreshNotif();
                                            }
                                        } else {
                                            ar.release();
                                        }
                                    }
                                }
                            } else {
                                currentAmpPct = 0;
                            }
                        } catch (Exception ignored) {}
                    } else {
                        currentAmpPct = 0;
                    }
                    timerHandler.postDelayed(this, 250);
                }
            };
            timerHandler.postDelayed(vadRunnable, 250);
        }

        if (ACT_START.equals(a)) doStart();
        else if (ACT_PLAY_PAUSE.equals(a)) doPlayPause();
        else if (ACT_STOP.equals(a)) doStop(false);
        else if (ACT_REFRESH.equals(a)) refreshNotif();

        return START_STICKY;
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        if (serviceActive) {
            Intent restart = new Intent(getApplicationContext(), MusicService.class).setAction(ACT_REFRESH);
            PendingIntent pi = PendingIntent.getService(this, 2, restart, PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_IMMUTABLE);
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            if (am != null) am.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 500, pi);
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        keepAudioRunning = false;
        timerHandler.removeCallbacks(timerRunnable);
        timerHandler.removeCallbacks(vadRunnable);
        if (wakeLock != null && wakeLock.isHeld()) { try { wakeLock.release(); } catch (Exception ignored) {} }
        try { if (cmdReceiver != null) unregisterReceiver(cmdReceiver); } catch (Exception ignored) {}
        if (mediaSession != null) { mediaSession.setActive(false); mediaSession.release(); }
        if (isRecording && recorder != null) { try { recorder.stop(); recorder.release(); } catch (Exception ignored) {} }
        super.onDestroy();
    }
}
