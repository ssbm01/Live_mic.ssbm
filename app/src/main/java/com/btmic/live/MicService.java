package com.btmic.live;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.ToneGenerator;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.os.Build;
import android.os.IBinder;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;
import android.view.KeyEvent;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class MicService extends Service {

    public static final String ACTION_TOGGLE_MIC = "com.btmic.live.TOGGLE_MIC";
    public static final String ACTION_TOGGLE_RECORD = "com.btmic.live.TOGGLE_RECORD";
    public static final String ACTION_STOP_SERVICE = "com.btmic.live.STOP_SERVICE";
    public static final String ACTION_UPDATE_SETTINGS = "com.btmic.live.UPDATE_SETTINGS";

    private static final String CHANNEL_ID = "smic_live_channel";
    private static final int NOTIFICATION_ID = 101;
    private static final int SAMPLE_RATE = 44100;

    public static boolean isMicActive = false;
    public static boolean isRecording = false;
    public static float micGain = 1.0f;
    public static boolean useNoiseSuppressor = true;
    public static boolean useEchoCanceler = true;

    public interface StatusListener {
        void onStateChanged(boolean micActive, boolean recording, String statusMsg);
        void onAudioLevel(int level);
        void onRecordingSaved();
    }

    public static StatusListener listener;

    private AudioRecord audioRecord;
    private AudioTrack audioTrack;
    private NoiseSuppressor noiseSuppressor;
    private AcousticEchoCanceler echoCanceler;
    private Thread audioThread;

    private MediaSessionCompat mediaSession;
    private FileOutputStream wavOutputStream;
    private File currentWavFile;
    private long totalAudioLen = 0;

    private final BroadcastReceiver btReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(action) ||
                    BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                if (isMicActive) {
                    stopMicTransfer("Bluetooth Disconnected - Auto Stopped");
                }
            } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                notifyListener("Bluetooth Connected - Tap Earbud or Mic to Start");
                updateNotification();
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        setupMediaSession();

        IntentFilter filter = new IntentFilter();
        filter.addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        ContextCompat.registerReceiver(this, btReceiver, filter, ContextCompat.RECEIVER_EXPORTED);
    }

    private void setupMediaSession() {
        mediaSession = new MediaSessionCompat(this, "SmicSession");
        mediaSession.setFlags(MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS | MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS);
        mediaSession.setCallback(new MediaSessionCompat.Callback() {
            @Override
            public void onPlay() {
                if (!isMicActive) startMicTransfer();
            }

            @Override
            public void onPause() {
                if (isMicActive) stopMicTransfer("Paused via Earbud");
            }

            @Override
            public boolean onMediaButtonEvent(Intent mediaButtonIntent) {
                KeyEvent event = mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                if (event != null && event.getAction() == KeyEvent.ACTION_DOWN) {
                    int code = event.getKeyCode();
                    if (code == KeyEvent.KEYCODE_HEADSETHOOK ||
                            code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                            code == KeyEvent.KEYCODE_MEDIA_PLAY ||
                            code == KeyEvent.KEYCODE_MEDIA_PAUSE) {
                        toggleMic();
                        return true;
                    }
                }
                return super.onMediaButtonEvent(mediaButtonIntent);
            }
        });
        updatePlaybackState(false);
        mediaSession.setActive(true);
    }

    private void updatePlaybackState(boolean active) {
        PlaybackStateCompat.Builder stateBuilder = new PlaybackStateCompat.Builder()
                .setActions(PlaybackStateCompat.ACTION_PLAY |
                        PlaybackStateCompat.ACTION_PAUSE |
                        PlaybackStateCompat.ACTION_PLAY_PAUSE)
                .setState(active ? PlaybackStateCompat.STATE_PLAYING : PlaybackStateCompat.STATE_PAUSED,
                        PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1.0f);
        mediaSession.setPlaybackState(stateBuilder.build());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForegroundCompat();

        if (intent != null && intent.getAction() != null) {
            switch (intent.getAction()) {
                case ACTION_TOGGLE_MIC:
                    toggleMic();
                    break;
                case ACTION_TOGGLE_RECORD:
                    toggleRecording();
                    break;
                case ACTION_UPDATE_SETTINGS:
                    applyAudioEffects();
                    break;
                case ACTION_STOP_SERVICE:
                    stopMicTransfer("Stopped");
                    stopSelf();
                    break;
            }
        }
        return START_STICKY;
    }

    private void startForegroundCompat() {
        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void toggleMic() {
        if (isMicActive) {
            stopMicTransfer("Standby (Tap Mic or Earbud)");
        } else {
            startMicTransfer();
        }
    }

    @SuppressLint("MissingPermission")
    private void startMicTransfer() {
        if (isMicActive) return;

        int minBufSize = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
        );
        int bufferSize = Math.max(minBufSize, 2048);

        try {
            audioRecord = new AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
            );

            audioTrack = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setBufferSizeInBytes(bufferSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();

            applyAudioEffects();

            audioRecord.startRecording();
            audioTrack.play();
            isMicActive = true;
            playBeep(true);
            updatePlaybackState(true);
            updateNotification();
            notifyListener("Live: Transmitting to Bluetooth");

            audioThread = new Thread(() -> {
                short[] buffer = new short[bufferSize / 2];
                byte[] byteBuffer = new byte[bufferSize];

                while (isMicActive && audioRecord != null) {
                    int read = audioRecord.read(buffer, 0, buffer.length);
                    if (read > 0) {
                        double sum = 0;
                        for (int i = 0; i < read; i++) {
                            int val = (int) (buffer[i] * micGain);
                            if (val > 32767) val = 32767;
                            if (val < -32768) val = -32768;
                            buffer[i] = (short) val;
                            sum += Math.abs(buffer[i]);

                            byteBuffer[i * 2] = (byte) (buffer[i] & 0x00FF);
                            byteBuffer[i * 2 + 1] = (byte) ((buffer[i] >> 8) & 0xFF);
                        }

                        if (audioTrack != null) {
                            audioTrack.write(buffer, 0, read);
                        }

                        if (isRecording && wavOutputStream != null) {
                            try {
                                wavOutputStream.write(byteBuffer, 0, read * 2);
                                totalAudioLen += read * 2;
                            } catch (IOException ignored) {}
                        }

                        int avg = (int) (sum / read);
                        int level = Math.min(100, (avg * 100) / 10000);
                        if (listener != null) {
                            listener.onAudioLevel(level);
                        }
                    }
                }
            });
            audioThread.start();

        } catch (Exception e) {
            stopMicTransfer("Error starting mic");
        }
    }

    private void stopMicTransfer(String reason) {
        if (isRecording) {
            stopRecording();
        }
        boolean wasActive = isMicActive;
        isMicActive = false;

        try {
            if (audioRecord != null) {
                audioRecord.stop();
                audioRecord.release();
                audioRecord = null;
            }
            if (audioTrack != null) {
                audioTrack.stop();
                audioTrack.release();
                audioTrack = null;
            }
            if (noiseSuppressor != null) {
                noiseSuppressor.release();
                noiseSuppressor = null;
            }
            if (echoCanceler != null) {
                echoCanceler.release();
                echoCanceler = null;
            }
        } catch (Exception ignored) {}

        if (wasActive) {
            playBeep(false);
        }
        updatePlaybackState(false);
        updateNotification();
        if (listener != null) {
            listener.onAudioLevel(0);
        }
        notifyListener(reason);
    }

    private void applyAudioEffects() {
        if (audioRecord == null) return;
        int sessionId = audioRecord.getAudioSessionId();

        if (NoiseSuppressor.isAvailable()) {
            if (noiseSuppressor == null) {
                noiseSuppressor = NoiseSuppressor.create(sessionId);
            }
            if (noiseSuppressor != null) {
                noiseSuppressor.setEnabled(useNoiseSuppressor);
            }
        }
        if (AcousticEchoCanceler.isAvailable()) {
            if (echoCanceler == null) {
                echoCanceler = AcousticEchoCanceler.create(sessionId);
            }
            if (echoCanceler != null) {
                echoCanceler.setEnabled(useEchoCanceler);
            }
        }
    }

    private void toggleRecording() {
        if (isRecording) {
            stopRecording();
        } else {
            if (!isMicActive) {
                startMicTransfer();
            }
            startRecording();
        }
    }

    private void startRecording() {
        try {
            File dir = new File(getExternalFilesDir(null), "Recordings");
            if (!dir.exists()) dir.mkdirs();

            String timeStamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(new Date());
            currentWavFile = new File(dir, "Smic_" + timeStamp + ".wav");
            wavOutputStream = new FileOutputStream(currentWavFile);
            wavOutputStream.write(new byte[44]); // Placeholder for WAV header
            totalAudioLen = 0;
            isRecording = true;
            notifyListener("Live & Recording...");
            updateNotification();
        } catch (IOException e) {
            isRecording = false;
        }
    }

    private void stopRecording() {
        if (!isRecording) return;
        isRecording = false;
        try {
            if (wavOutputStream != null) {
                wavOutputStream.flush();
                wavOutputStream.close();
                wavOutputStream = null;
            }
            if (currentWavFile != null && currentWavFile.exists()) {
                writeWavHeader(currentWavFile, totalAudioLen, SAMPLE_RATE, 1, 16);
                if (listener != null) {
                    listener.onRecordingSaved();
                }
            }
        } catch (IOException ignored) {}
        notifyListener(isMicActive ? "Live: Transmitting to Bluetooth" : "Standby");
        updateNotification();
    }

    private void writeWavHeader(File file, long totalAudioLen, long sampleRate, int channels, int bitsPerSample) throws IOException {
        long totalDataLen = totalAudioLen + 36;
        long byteRate = sampleRate * channels * bitsPerSample / 8;

        byte[] header = new byte[44];
        header[0] = 'R'; header[1] = 'I'; header[2] = 'F'; header[3] = 'F';
        header[4] = (byte) (totalDataLen & 0xff);
        header[5] = (byte) ((totalDataLen >> 8) & 0xff);
        header[6] = (byte) ((totalDataLen >> 16) & 0xff);
        header[7] = (byte) ((totalDataLen >> 24) & 0xff);
        header[8] = 'W'; header[9] = 'A'; header[10] = 'V'; header[11] = 'E';
        header[12] = 'f'; header[13] = 'm'; header[14] = 't'; header[15] = ' ';
        header[16] = 16; header[17] = 0; header[18] = 0; header[19] = 0;
        header[20] = 1; header[21] = 0;
        header[22] = (byte) channels; header[23] = 0;
        header[24] = (byte) (sampleRate & 0xff);
        header[25] = (byte) ((sampleRate >> 8) & 0xff);
        header[26] = (byte) ((sampleRate >> 16) & 0xff);
        header[27] = (byte) ((sampleRate >> 24) & 0xff);
        header[28] = (byte) (byteRate & 0xff);
        header[29] = (byte) ((byteRate >> 8) & 0xff);
        header[30] = (byte) ((byteRate >> 16) & 0xff);
        header[31] = (byte) ((byteRate >> 24) & 0xff);
        header[32] = (byte) (channels * bitsPerSample / 8); header[33] = 0;
        header[34] = (byte) bitsPerSample; header[35] = 0;
        header[36] = 'd'; header[37] = 'a'; header[38] = 't'; header[39] = 'a';
        header[40] = (byte) (totalAudioLen & 0xff);
        header[41] = (byte) ((totalAudioLen >> 8) & 0xff);
        header[42] = (byte) ((totalAudioLen >> 16) & 0xff);
        header[43] = (byte) ((totalAudioLen >> 24) & 0xff);

        try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            raf.seek(0);
            raf.write(header);
        }
    }

    private void playBeep(boolean on) {
        try {
            ToneGenerator toneGen = new ToneGenerator(AudioManager.STREAM_MUSIC, 70);
            toneGen.startTone(on ? ToneGenerator.TONE_PROP_BEEP : ToneGenerator.TONE_PROP_BEEP2, 120);
        } catch (Exception ignored) {}
    }

    private void notifyListener(String msg) {
        if (listener != null) {
            listener.onStateChanged(isMicActive, isRecording, msg);
        }
    }

    private Notification buildNotification() {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE);

        Intent toggleIntent = new Intent(this, MicService.class).setAction(ACTION_TOGGLE_MIC);
        PendingIntent togglePending = PendingIntent.getService(this, 1, toggleIntent, PendingIntent.FLAG_IMMUTABLE);

        Intent stopIntent = new Intent(this, MicService.class).setAction(ACTION_STOP_SERVICE);
        PendingIntent stopPending = PendingIntent.getService(this, 2, stopIntent, PendingIntent.FLAG_IMMUTABLE);

        String statusText = isMicActive ? (isRecording ? "Live & Recording" : "Mic is LIVE") : "Standby (Tap Earbud to Start)";

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Smic")
                .setContentText(statusText)
                .setSmallIcon(R.drawable.logo)
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .addAction(0, isMicActive ? "Mute" : "Start Mic", togglePending)
                .addAction(0, "Exit", stopPending)
                .build();
    }

    private void updateNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIFICATION_ID, buildNotification());
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Smic Live Service", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(channel);
        }
    }

    @Override
    public void onDestroy() {
        stopMicTransfer("Stopped");
        try {
            unregisterReceiver(btReceiver);
        } catch (Exception ignored) {}
        if (mediaSession != null) {
            mediaSession.setActive(false);
            mediaSession.release();
        }
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
    }
