package com.chatapp.android.call;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import java.util.UUID;

public final class DeclineCallReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (!IncomingCallNotification.DECLINE.equals(intent.getAction())) return;
        UUID id = IncomingCallNotification.callId(intent);
        if (id == null) return;
        IncomingCallNotification.dismiss(context, id);
        IncomingCallWorker.enqueue(context, id, intent.getLongExtra(IncomingCallNotification.EXPIRES_AT, 0), true);
    }
}
