package com.chatapp.android.call;

import com.chatapp.android.model.Models;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.webrtc.IceCandidate;

import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;

/** A session description and the ICE candidates discovered while preparing that description. */
record CallSignal(String sdp, List<IceCandidate> candidates) {
    static final int MAX_CANDIDATES = 96;

    static CallSignal openOffer(Models.DirectCall invitation, byte[] key)
            throws GeneralSecurityException, JSONException {
        return decode(DirectCallCrypto.open(DirectCallCrypto.Binding.forInvitation(invitation),
                DirectCallCrypto.Signal.OFFER, invitation.callerDeviceId(), invitation.offer(), key));
    }

    String encode() throws JSONException {
        JSONArray items = new JSONArray();
        for (IceCandidate candidate : candidates) {
            items.put(new JSONObject().put("mid", candidate.sdpMid).put("line", candidate.sdpMLineIndex)
                    .put("candidate", candidate.sdp));
        }
        return new JSONObject().put("sdp", sdp).put("candidates", items).toString();
    }

    static CallSignal decode(String plaintext) throws JSONException {
        JSONObject envelope = new JSONObject(plaintext);
        String sdp = envelope.getString("sdp");
        if (!hasFingerprint(sdp)) throw new JSONException("SDP fingerprint is missing.");
        JSONArray items = envelope.getJSONArray("candidates");
        if (items.length() > MAX_CANDIDATES) throw new JSONException("Too many ICE candidates.");
        List<IceCandidate> candidates = new ArrayList<>(items.length());
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.getJSONObject(i);
            int line = item.getInt("line");
            String mid = item.optString("mid", null);
            String text = item.getString("candidate");
            if (line < 0 || line > 15 || (mid != null && mid.length() > 64) || text.length() > 2048 ||
                    !text.startsWith("candidate:")) throw new JSONException("Invalid ICE candidate.");
            candidates.add(new IceCandidate(mid, line, text));
        }
        return new CallSignal(sdp, List.copyOf(candidates));
    }

    static boolean hasFingerprint(String sdp) {
        return sdp != null && sdp.startsWith("v=0") && sdp.contains("\na=fingerprint:sha-256 ");
    }
}
