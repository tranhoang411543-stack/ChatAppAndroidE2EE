package com.chatapp.android.call;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.Ringtone;
import android.media.RingtoneManager;

import java.util.function.Consumer;

final class CallAudio implements AutoCloseable {
    enum RouteResult { APPLIED, NO_OUTPUT, REJECTED }

    private final AudioManager audio;
    private final AudioFocusRequest focus;
    private final int previousMode;
    private final AudioManager.OnCommunicationDeviceChangedListener routeListener;
    private int lastNonSpeakerId = -1;
    private boolean routeRequested;

    CallAudio(Context context, Consumer<Boolean> onSpeakerChanged) {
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
        routeListener = device -> {
            rememberNonSpeaker(device);
            onSpeakerChanged.accept(isSpeaker(device));
        };
        try {
            audio.setMode(AudioManager.MODE_IN_COMMUNICATION);
            audio.addOnCommunicationDeviceChangedListener(context.getMainExecutor(), routeListener);
        } catch (RuntimeException error) {
            restoreAudioModeAndFocus();
            throw error;
        }
    }

    RouteResult setSpeaker(boolean enabled) {
        rememberNonSpeaker(audio.getCommunicationDevice());
        AudioDeviceInfo route = findRoute(enabled);
        if (route == null) return RouteResult.NO_OUTPUT;
        if (!audio.setCommunicationDevice(route)) return RouteResult.REJECTED;
        routeRequested = true;
        return RouteResult.APPLIED;
    }

    boolean isSpeakerActive() {
        return isSpeaker(audio.getCommunicationDevice());
    }

    private AudioDeviceInfo findRoute(boolean speaker) {
        AudioDeviceInfo fallback = null;
        for (AudioDeviceInfo device : audio.getAvailableCommunicationDevices()) {
            if (speaker) {
                if (device.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) return device;
            } else if (!isSpeaker(device)) {
                if (device.getId() == lastNonSpeakerId) return device;
                if (fallback == null || device.getType() == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) fallback = device;
            }
        }
        return fallback;
    }

    private void rememberNonSpeaker(AudioDeviceInfo device) {
        if (device != null && !isSpeaker(device)) lastNonSpeakerId = device.getId();
    }

    private static boolean isSpeaker(AudioDeviceInfo device) {
        return device != null && (device.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                || device.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE);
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
        try {
            audio.removeOnCommunicationDeviceChangedListener(routeListener);
            if (routeRequested) audio.clearCommunicationDevice();
        } finally {
            restoreAudioModeAndFocus();
        }
    }

    private void restoreAudioModeAndFocus() {
        try {
            if (audio.getMode() == AudioManager.MODE_IN_COMMUNICATION) audio.setMode(previousMode);
        } finally {
            audio.abandonAudioFocusRequest(focus);
        }
    }
}
