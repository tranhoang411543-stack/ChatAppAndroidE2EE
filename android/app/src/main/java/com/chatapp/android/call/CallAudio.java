package com.chatapp.android.call;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.Ringtone;
import android.media.RingtoneManager;

final class CallAudio implements AutoCloseable {
    private final AudioManager audio;
    private final AudioFocusRequest focus;
    private final int previousMode;
    private boolean speakerSelected;

    CallAudio(Context context) {
        audio = context.getSystemService(AudioManager.class);
        previousMode = audio.getMode();
        if (previousMode == AudioManager.MODE_IN_CALL || previousMode == AudioManager.MODE_RINGTONE) {
            throw new IllegalStateException("Audio reserved by a system call.");
        }
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setOnAudioFocusChangeListener(change -> { })
                .build();
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            throw new IllegalStateException("Cannot acquire call audio focus.");
        }
        try {
            audio.setMode(AudioManager.MODE_IN_COMMUNICATION);
        } catch (RuntimeException error) {
            audio.abandonAudioFocusRequest(focus);
            throw error;
        }
    }

    boolean setSpeaker(boolean enabled) {
        if (!enabled) {
            if (speakerSelected) audio.clearCommunicationDevice();
            speakerSelected = false;
            return true;
        }
        for (AudioDeviceInfo device : audio.getAvailableCommunicationDevices()) {
            if (device.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER && audio.setCommunicationDevice(device)) {
                speakerSelected = true;
                return true;
            }
        }
        return false;
    }

    static Ringtone ring(Context context) {
        Ringtone ringtone = RingtoneManager.getRingtone(context, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE));
        if (ringtone != null) {
            ringtone.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build());
            ringtone.setLooping(true);
            ringtone.play();
        }
        return ringtone;
    }

    @Override public void close() {
        if (speakerSelected) audio.clearCommunicationDevice();
        if (audio.getMode() == AudioManager.MODE_IN_COMMUNICATION) audio.setMode(previousMode);
        audio.abandonAudioFocusRequest(focus);
    }
}
