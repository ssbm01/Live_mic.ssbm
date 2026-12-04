package com.btmic.live;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.materialswitch.MaterialSwitch;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

public class MainActivity extends AppCompatActivity implements MicService.StatusListener {

    private static final int PERMISSION_REQ_CODE = 200;

    private TextView tvBtStatus, tvMicState, tvVolumeLabel, tvGainLabel;
    private ProgressBar audioLevelBar;
    private MaterialButton btnToggleMic, btnToggleRecord;
    private SeekBar seekVolume, seekGain;
    private MaterialSwitch switchNoise, switchEcho;
    private ListView listRecordings;

    private AudioManager audioManager;
    private MediaPlayer mediaPlayer;
    private final List<File> recordingFiles = new ArrayList<>();
    private ArrayAdapter<String> recordingsAdapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);

        initViews();
        setupControls();
        checkPermissionsAndStartService();
        loadRecordings();
    }

    private void initViews() {
        tvBtStatus = findViewById(R.id.tvBtStatus);
        tvMicState = findViewById(R.id.tvMicState);
        tvVolumeLabel = findViewById(R.id.tvVolumeLabel);
        tvGainLabel = findViewById(R.id.tvGainLabel);
        audioLevelBar = findViewById(R.id.audioLevelBar);
        btnToggleMic = findViewById(R.id.btnToggleMic);
        btnToggleRecord = findViewById(R.id.btnToggleRecord);
        seekVolume = findViewById(R.id.seekVolume);
        seekGain = findViewById(R.id.seekGain);
        switchNoise = findViewById(R.id.switchNoise);
        switchEcho = findViewById(R.id.switchEcho);
        listRecordings = findViewById(R.id.listRecordings);
    }

    private void setupControls() {
        btnToggleMic.setOnClickListener(v -> sendServiceAction(MicService.ACTION_TOGGLE_MIC));
        btnToggleRecord.setOnClickListener(v -> sendServiceAction(MicService.ACTION_TOGGLE_RECORD));

        int maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
        seekVolume.setMax(maxVol);
        seekVolume.setProgress(curVol);
        tvVolumeLabel.setText(String.format(Locale.getDefault(), "Output Volume: %d%%", (curVol * 100) / Math.max(1, maxVol)));

        seekVolume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, progress, 0);
                }
                tvVolumeLabel.setText(String.format(Locale.getDefault(), "Output Volume: %d%%", (progress * 100) / Math.max(1, maxVol)));
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });

        seekGain.setProgress((int) (MicService.micGain * 10));
        tvGainLabel.setText(String.format(Locale.getDefault(), "Mic Boost (Gain): %.1fx", MicService.micGain));
        seekGain.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                float gain = Math.max(0.2f, progress / 10.0f);
                MicService.micGain = gain;
                tvGainLabel.setText(String.format(Locale.getDefault(), "Mic Boost (Gain): %.1fx", gain));
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });

        switchNoise.setChecked(MicService.useNoiseSuppressor);
        switchNoise.setOnCheckedChangeListener((btn, isChecked) -> {
            MicService.useNoiseSuppressor = isChecked;
            sendServiceAction(MicService.ACTION_UPDATE_SETTINGS);
        });

        switchEcho.setChecked(MicService.useEchoCanceler);
        switchEcho.setOnCheckedChangeListener((btn, isChecked) -> {
            MicService.useEchoCanceler = isChecked;
            sendServiceAction(MicService.ACTION_UPDATE_SETTINGS);
        });

        listRecordings.setOnItemClickListener((parent, view, position, id) -> {
            if (position < recordingFiles.size()) {
                showRecordingOptions(recordingFiles.get(position));
            }
        });
    }

    private void checkPermissionsAndStartService() {
        List<String> perms = new ArrayList<>();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS);
        }

        if (!perms.isEmpty()) {
            ActivityCompat.requestPermissions(this, perms.toArray(new String[0]), PERMISSION_REQ_CODE);
        } else {
            startStandbyService();
        }
    }

    private void startStandbyService() {
        Intent serviceIntent = new Intent(this, MicService.class);
        ContextCompat.startForegroundService(this, serviceIntent);
        updateBluetoothStatus();
    }

    private void sendServiceAction(String action) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            checkPermissionsAndStartService();
            return;
        }
        Intent intent = new Intent(this, MicService.class);
        intent.setAction(action);
        ContextCompat.startForegroundService(this, intent);
    }

    @SuppressLint("MissingPermission")
    private void updateBluetoothStatus() {
        String btName = null;
        AudioDeviceInfo[] devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        for (AudioDeviceInfo device : devices) {
            int type = device.getType();
            if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && type == AudioDeviceInfo.TYPE_BLE_HEADSET)) {
                CharSequence name = device.getProductName();
                btName = (name != null && name.length() > 0) ? name.toString() : "Bluetooth Audio";
                break;
            }
        }

        if (btName != null) {
            tvBtStatus.setText("Connected: " + btName);
            tvBtStatus.setTextColor(0xFF16A34A);
        } else {
            tvBtStatus.setText("Bluetooth: Not Connected");
            tvBtStatus.setTextColor(0xFFEF4444);
        }
    }

    private void loadRecordings() {
        recordingFiles.clear();
        List<String> names = new ArrayList<>();
        File dir = new File(getExternalFilesDir(null), "Recordings");
        if (dir.exists()) {
            File[] files = dir.listFiles((d, name) -> name.endsWith(".wav"));
            if (files != null) {
                Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                for (File f : files) {
                    recordingFiles.add(f);
                    names.add(f.getName());
                }
            }
        }
        if (names.isEmpty()) {
            names.add("No recordings yet");
        }
        recordingsAdapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, names);
        listRecordings.setAdapter(recordingsAdapter);
    }

    private void showRecordingOptions(File file) {
        String[] options = {"Play Audio", "Rename", "Share", "Delete"};
        new AlertDialog.Builder(this)
                .setTitle(file.getName())
                .setItems(options, (dialog, which) -> {
                    switch (which) {
                        case 0: playRecording(file); break;
                        case 1: renameRecording(file); break;
                        case 2: shareRecording(file); break;
                        case 3:
                            if (file.delete()) {
                                Toast.makeText(this, "Deleted", Toast.LENGTH_SHORT).show();
                                loadRecordings();
                            }
                            break;
                    }
                })
                .show();
    }

    private void playRecording(File file) {
        stopPlayer();
        mediaPlayer = new MediaPlayer();
        try {
            mediaPlayer.setDataSource(file.getAbsolutePath());
            mediaPlayer.prepare();
            mediaPlayer.start();
            Toast.makeText(this, "Playing: " + file.getName(), Toast.LENGTH_SHORT).show();
        } catch (IOException e) {
            Toast.makeText(this, "Cannot play file", Toast.LENGTH_SHORT).show();
        }
    }

    private void stopPlayer() {
        if (mediaPlayer != null) {
            try {
                if (mediaPlayer.isPlaying()) mediaPlayer.stop();
                mediaPlayer.release();
            } catch (Exception ignored) {}
            mediaPlayer = null;
        }
    }

    private void renameRecording(File file) {
        EditText input = new EditText(this);
        input.setText(file.getName().replace(".wav", ""));
        new AlertDialog.Builder(this)
                .setTitle("Rename Recording")
                .setView(input)
                .setPositiveButton("Save", (d, w) -> {
                    String newName = input.getText().toString().trim();
                    if (!newName.isEmpty()) {
                        if (!newName.endsWith(".wav")) newName += ".wav";
                        File newFile = new File(file.getParent(), newName);
                        if (file.renameTo(newFile)) {
                            loadRecordings();
                        }
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void shareRecording(File file) {
        Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".provider", file);
        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType("audio/wav");
        share.putExtra(Intent.EXTRA_STREAM, uri);
        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(share, "Share Recording"));
    }

    @Override
    protected void onResume() {
        super.onResume();
        MicService.listener = this;
        updateBluetoothStatus();
        updateUiButtons(MicService.isMicActive, MicService.isRecording);
    }

    @Override
    protected void onPause() {
        super.onPause();
        MicService.listener = null;
        stopPlayer();
    }

    private void updateUiButtons(boolean micActive, boolean recording) {
        btnToggleMic.setText(micActive ? "Stop Mic" : "Start Mic");
        btnToggleMic.setBackgroundTintList(ContextCompat.getColorStateList(this,
                micActive ? android.R.color.holo_orange_dark : android.R.color.holo_blue_dark));
        btnToggleRecord.setText(recording ? "Stop Rec" : "Record");
    }

    @Override
    public void onStateChanged(boolean micActive, boolean recording, String statusMsg) {
        runOnUiThread(() -> {
            tvMicState.setText("Status: " + statusMsg);
            updateUiButtons(micActive, recording);
            updateBluetoothStatus();
        });
    }

    @Override
    public void onAudioLevel(int level) {
        runOnUiThread(() -> audioLevelBar.setProgress(level));
    }

    @Override
    public void onRecordingSaved() {
        runOnUiThread(() -> {
            Toast.makeText(this, "Recording Saved!", Toast.LENGTH_SHORT).show();
            loadRecordings();
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERMISSION_REQ_CODE) {
            startStandbyService();
        }
    }
          }
