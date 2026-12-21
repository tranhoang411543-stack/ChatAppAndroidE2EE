package com.chatapp.android.call;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.chatapp.android.model.Models;

import org.webrtc.AudioSource;
import org.webrtc.AudioTrack;
import org.webrtc.Camera1Enumerator;
import org.webrtc.Camera2Enumerator;
import org.webrtc.CameraEnumerator;
import org.webrtc.CameraVideoCapturer;
import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.MediaStreamTrack;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RendererCommon;
import org.webrtc.RtpTransceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.SurfaceViewRenderer;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;
import org.webrtc.audio.JavaAudioDeviceModule;

import java.util.ArrayList;
import java.util.List;

/** Owns one native PeerConnection. Control callbacks are serialized on Android's main thread. */
final class WebRtcCall implements AutoCloseable {
    interface Listener {
        void onLocalSignal(CallSignal signal);
        void onConnectionState(PeerConnection.PeerConnectionState state);
        void onMediaFailure(String phase);
        default void onRemoteVideoReady() { }
    }

    private static final long ICE_GATHERING_LIMIT_MS = 8_000L;
    private static boolean initialized;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Listener listener;
    private final SurfaceViewRenderer localSurface;
    private final SurfaceViewRenderer remoteSurface;
    private final List<IceCandidate> gathered = new ArrayList<>();
    private final Runnable gatheringDeadline = () -> emitLocalSdp(true);
    private PeerConnectionFactory factory;
    private JavaAudioDeviceModule audioModule;
    private PeerConnection peer;
    private EglBase egl;
    private AudioSource audioSource;
    private AudioTrack audioTrack;
    private VideoSource videoSource;
    private VideoTrack localVideo;
    private VideoTrack remoteVideo;
    private SurfaceTextureHelper texture;
    private CameraVideoCapturer capture;
    private boolean localSurfaceReady;
    private boolean remoteSurfaceReady;
    private boolean localDescriptionSet;
    private String localSdp;
    private boolean localSdpSent;
    private boolean closed;

    static WebRtcCall create(Context app, List<Models.CallIceServer> configuration,
            SurfaceViewRenderer local, SurfaceViewRenderer remote, Listener listener) {
        WebRtcCall call = prepare(app, local, remote, listener);
        try {
            call.configurePeer(configuration);
            return call;
        } catch (RuntimeException | LinkageError failure) {
            call.close();
            throw failure;
        }
    }

    static WebRtcCall prepare(Context app, SurfaceViewRenderer local, SurfaceViewRenderer remote, Listener listener) {
        WebRtcCall call = new WebRtcCall(local, remote, listener);
        try {
            call.openTracks(app);
            return call;
        } catch (RuntimeException | LinkageError failure) {
            call.close();
            throw failure;
        }
    }

    private WebRtcCall(SurfaceViewRenderer localSurface, SurfaceViewRenderer remoteSurface, Listener listener) {
        this.localSurface = localSurface;
        this.remoteSurface = remoteSurface;
        this.listener = listener;
    }

    private void openTracks(Context app) {
        if (!initialized) {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app)
                    .createInitializationOptions());
            initialized = true;
        }
        audioModule = JavaAudioDeviceModule.builder(app).createAudioDeviceModule();
        PeerConnectionFactory.Builder builder = PeerConnectionFactory.builder().setAudioDeviceModule(audioModule);
        if (localSurface != null) {
            egl = EglBase.create();
            builder.setVideoEncoderFactory(new DefaultVideoEncoderFactory(egl.getEglBaseContext(), true, true))
                    .setVideoDecoderFactory(new DefaultVideoDecoderFactory(egl.getEglBaseContext()));
        }
        factory = builder.createPeerConnectionFactory();
        audioSource = factory.createAudioSource(new MediaConstraints());
        audioTrack = factory.createAudioTrack("call-audio", audioSource);
        if (localSurface != null) startCamera(app);
    }

    void configurePeer(List<Models.CallIceServer> configuration) {
        List<PeerConnection.IceServer> servers = new ArrayList<>(configuration.size());
        for (Models.CallIceServer item : configuration) {
            if (item.urls().isEmpty()) continue;
            servers.add(PeerConnection.IceServer.builder(item.urls()).setUsername(item.username())
                    .setPassword(item.credential()).createIceServer());
        }
        PeerConnection.RTCConfiguration rtc = new PeerConnection.RTCConfiguration(servers);
        rtc.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        rtc.rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE;
        rtc.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE;
        rtc.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE;
        peer = factory.createPeerConnection(rtc, new PeerObserver());
        if (peer == null) throw new IllegalStateException("Cannot create peer connection.");
        peer.addTrack(audioTrack, List.of("call-media"));
        if (localVideo != null) peer.addTrack(localVideo, List.of("call-media"));
    }

    private void startCamera(Context app) {
        localSurface.init(egl.getEglBaseContext(), null);
        localSurfaceReady = true;
        localSurface.setMirror(true);
        localSurface.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL);
        remoteSurface.init(egl.getEglBaseContext(), new RendererCommon.RendererEvents() {
            @Override public void onFirstFrameRendered() {
                main.post(() -> { if (!closed) listener.onRemoteVideoReady(); });
            }
            @Override public void onFrameResolutionChanged(int width, int height, int rotation) { }
        });
        remoteSurfaceReady = true;
        remoteSurface.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL);
        CameraEnumerator cameras = Camera2Enumerator.isSupported(app)
                ? new Camera2Enumerator(app) : new Camera1Enumerator(true);
        String[] names = cameras.getDeviceNames();
        for (boolean front : new boolean[] {true, false}) {
            for (String name : names) {
                if (cameras.isFrontFacing(name) != front) continue;
                capture = cameras.createCapturer(name, new CameraEvents());
                if (capture != null) break;
            }
            if (capture != null) break;
        }
        if (capture == null) throw new IllegalStateException("Cannot open a video camera.");
        texture = SurfaceTextureHelper.create("CallCamera", egl.getEglBaseContext());
        videoSource = factory.createVideoSource(false);
        capture.initialize(texture, app, videoSource.getCapturerObserver());
        localVideo = factory.createVideoTrack("call-video", videoSource);
        localVideo.addSink(localSurface);
        capture.startCapture(640, 480, 24);
    }

    void offer() {
        peer.createOffer(new SdpCallback() {
            @Override public void onCreateSuccess(SessionDescription sdp) { main.post(() -> setLocal(sdp)); }
        }, new MediaConstraints());
    }

    void answer(CallSignal signal) {
        setRemote(SessionDescription.Type.OFFER, signal, () -> peer.createAnswer(new SdpCallback() {
            @Override public void onCreateSuccess(SessionDescription answer) { main.post(() -> setLocal(answer)); }
        }, new MediaConstraints()));
    }

    void applyAnswer(CallSignal signal) {
        setRemote(SessionDescription.Type.ANSWER, signal, () -> { });
    }

    void setMuted(boolean muted) {
        if (closed) return;
        audioTrack.setEnabled(!muted);
        audioModule.setMicrophoneMute(muted);
    }

    private void setRemote(SessionDescription.Type type, CallSignal signal, Runnable continuation) {
        if (closed) return;
        peer.setRemoteDescription(new SdpCallback() {
            @Override public void onSetSuccess() {
                main.post(() -> {
                    if (closed) return;
                    for (IceCandidate candidate : signal.candidates()) peer.addIceCandidate(candidate);
                    continuation.run();
                });
            }
        }, new SessionDescription(type, signal.sdp()));
    }

    private void setLocal(SessionDescription sdp) {
        if (closed) return;
        localSdp = sdp.description;
        peer.setLocalDescription(new SdpCallback() {
            @Override public void onSetSuccess() {
                main.post(() -> {
                    if (closed) return;
                    localDescriptionSet = true;
                    main.postDelayed(gatheringDeadline, ICE_GATHERING_LIMIT_MS);
                    emitLocalSdp(false);
                });
            }
        }, sdp);
    }

    private void emitLocalSdp(boolean deadline) {
        if (closed || !localDescriptionSet || localSdpSent ||
                (!deadline && peer.iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE)) return;
        localSdpSent = true;
        main.removeCallbacks(gatheringDeadline);
        if (!CallSignal.hasFingerprint(localSdp)) listener.onMediaFailure("Local SDP has no DTLS fingerprint.");
        else listener.onLocalSignal(new CallSignal(localSdp, List.copyOf(gathered)));
    }

    private void reportFailure(String phase) {
        main.post(() -> { if (!closed) listener.onMediaFailure(phase); });
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        main.removeCallbacks(gatheringDeadline);
        if (capture != null && texture != null) {
            try {
                capture.stopCapture();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        if (localVideo != null) localVideo.removeSink(localSurface);
        if (remoteVideo != null) remoteVideo.removeSink(remoteSurface);
        if (peer != null) peer.dispose();
        if (capture != null) capture.dispose();
        if (texture != null) texture.dispose();
        if (localVideo != null) localVideo.dispose();
        if (videoSource != null) videoSource.dispose();
        if (audioTrack != null) audioTrack.dispose();
        if (audioSource != null) audioSource.dispose();
        if (localSurfaceReady) localSurface.release();
        if (remoteSurfaceReady) remoteSurface.release();
        if (factory != null) factory.dispose();
        if (audioModule != null) audioModule.release();
        if (egl != null) egl.release();
    }

    private abstract class SdpCallback implements SdpObserver {
        @Override public void onCreateSuccess(SessionDescription sdp) { }
        @Override public void onSetSuccess() { }
        @Override public void onCreateFailure(String reason) { reportFailure("Failed to create a session description."); }
        @Override public void onSetFailure(String reason) { reportFailure("Failed to apply a session description."); }
    }

    private final class PeerObserver implements PeerConnection.Observer {
        @Override public void onConnectionChange(PeerConnection.PeerConnectionState state) {
            main.post(() -> { if (!closed) listener.onConnectionState(state); });
        }
        @Override public void onIceGatheringChange(PeerConnection.IceGatheringState state) {
            if (state == PeerConnection.IceGatheringState.COMPLETE) main.post(() -> emitLocalSdp(false));
        }
        @Override public void onTrack(RtpTransceiver transceiver) {
            if (remoteSurface == null) return;
            MediaStreamTrack track = transceiver.getReceiver().track();
            if (track instanceof VideoTrack video) {
                main.post(() -> {
                    if (closed || remoteVideo == video) return;
                    if (remoteVideo != null) remoteVideo.removeSink(remoteSurface);
                    remoteVideo = video;
                    video.addSink(remoteSurface);
                });
            }
        }
        @Override public void onSignalingChange(PeerConnection.SignalingState state) { }
        @Override public void onIceConnectionChange(PeerConnection.IceConnectionState state) { }
        @Override public void onIceConnectionReceivingChange(boolean receiving) { }
        @Override public void onIceCandidate(IceCandidate candidate) {
            main.post(() -> {
                if (!closed && !localSdpSent && gathered.size() < CallSignal.MAX_CANDIDATES) gathered.add(candidate);
            });
        }
        @Override public void onIceCandidatesRemoved(IceCandidate[] candidates) { }
        @Override public void onAddStream(MediaStream stream) { }
        @Override public void onRemoveStream(MediaStream stream) { }
        @Override public void onDataChannel(DataChannel channel) { }
        @Override public void onRenegotiationNeeded() { }
    }

    private final class CameraEvents implements CameraVideoCapturer.CameraEventsHandler {
        @Override public void onCameraError(String message) { reportFailure("Could not open the camera."); }
        @Override public void onCameraDisconnected() { reportFailure("Camera disconnected."); }
        @Override public void onCameraFreezed(String message) { reportFailure("Camera capture froze."); }
        @Override public void onCameraOpening(String name) { }
        @Override public void onFirstFrameAvailable() { }
        @Override public void onCameraClosed() { }
    }
}
