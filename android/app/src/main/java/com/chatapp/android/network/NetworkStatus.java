package com.chatapp.android.network;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;

/** Shared check for whether the active network can attempt API requests. */
public final class NetworkStatus {
    private NetworkStatus() {
    }

    public static boolean hasInternetNetwork(Context context) {
        if (context == null) return false;
        ConnectivityManager manager = context.getApplicationContext()
                .getSystemService(ConnectivityManager.class);
        if (manager == null) return false;
        Network active = manager.getActiveNetwork();
        NetworkCapabilities capabilities = active == null ? null : manager.getNetworkCapabilities(active);
        return capabilities != null
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }
}
