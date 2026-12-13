package app.opendisplay.android;

import android.content.Context;
import android.util.Base64;
import android.view.Surface;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import app.opendisplay.android.protocol.AndroidDesktopInput;
import app.opendisplay.android.protocol.AndroidStylusInput;
import app.opendisplay.android.protocol.LengthPrefixedProtocol;
import app.opendisplay.android.protocol.MacControlMessage;
import app.opendisplay.android.protocol.BinaryFrameHeaderV2;
import app.opendisplay.android.protocol.UdpMediaProtocol;

public final class OpenDisplayServer implements NsdAdvertiser.Listener {
    private static final int PORT = 9000;

    private final Listener listener;
    private final ExecutorService transportEvents = Executors.newSingleThreadExecutor();
    private final ExecutorService decoderWorker = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final String installId;
    private final NsdAdvertiser advertiser;
    private final ReceiverTransport transport;
    private final ReceiverConnectionCoordinator connectionCoordinator;
    private final ReceiverProtocolSession protocolSession = new ReceiverProtocolSession();
    private final FrameSizeMetrics frameSizeMetrics = new FrameSizeMetrics();
    private final FrameAllocationMetrics frameAllocationMetrics =
            new FrameAllocationMetrics();
    private final AndroidPowerMetrics powerMetrics;
    private final AndroidDropTracker androidDropTracker = new AndroidDropTracker();
    private DecoderLowLatencyMode decoderLowLatencyMode = DecoderLowLatencyMode.AUTO;
    private volatile boolean wifiAdvertisingEnabled;
    private volatile int listeningPort;
    private volatile DisplaySpec displaySpec;
    private volatile boolean running;
    private Surface surface;
    private volatile H264SurfaceDecoder decoder;
    private volatile DecoderRuntimeInfo decoderRuntimeInfo;
    private volatile long decoderGeneration;
    private volatile long decoderSessionEpoch;
    private volatile long decoderConfigVersion;
    private volatile boolean decoderAwaitingFreshConfig;
    private volatile long streamingGeneration;
    private volatile Double clockOffsetMs;
    private final ClockOffsetEstimator clockEstimator = new ClockOffsetEstimator(8);
    private int renderedFrames;
    private int decodedFrames;
    private int receivedFrames;
    private int submittedToMediaCodecFrames;
    private int pendingSlotReplaceCount;
    private int referenceChainBreakCount;
    private int keyframeRequestCount;
    private int keyframeReceivedCount;
    private long awaitingKeyframeDurationMs;
    private long decoderRecoveryStartedAtMs;
    private int queueDepthAndroid;
    private long latestFrameAgeMsSum;
    private int latestFrameAgeSamples;
    private MetricDistribution frameAgeDistribution = new MetricDistribution(240);
    private long endToEndLatencyMsSum;
    private int endToEndLatencySamples;
    private long decodeLatencyMsSum;
    private int decodeLatencySamples;
    private long metricsWindowStartMs;
    private double lastRttMs;
    private double lastInputP50Ms;
    private double lastInputP95Ms;
    private int lastMacRequestedFps = 60;
    private int lastMacCaptureFps;
    private int lastMacActualVirtualDisplayRefreshRate = 60;
    private int lastMacEncodedFps;
    private int lastMacSentFps;
    private int lastMacAverageFrameSize;
    private int lastMacEncodeLatencyMs;
    private int lastMacQueueDepth;
    private int lastMacPendingEncodes;
    private int lastMacTotalPendingWork;
    private int lastMacPendingEncodePeak;
    private int lastMacDroppedFrames;
    private String lastMacTransport = "wifi";
    private VideoStreamConfig currentStreamConfig = VideoStreamConfig.DEFAULT;
    private final BoundedOrderedQueue<QueuedVideoFrame> pendingVideoFrames =
            new BoundedOrderedQueue<>(FrameQueuePolicy.MAX_PENDING_FRAMES);
    private final ReferenceChainRecovery referenceChainRecovery =
            new ReferenceChainRecovery();
    private final DecodeWorkerState decodeWorkerState = new DecodeWorkerState();
    private volatile long lastVideoReceivedMs;
    private volatile long lastFrameRenderedMs;
    private volatile long lastDecoderRecoveryMs;
    private volatile String lastConnectedPeerHost;
    private volatile UdpAudioPlayer udpAudioPlayer;
    private final UdpMediaLifecycleSlot udpMediaSlot = new UdpMediaLifecycleSlot();
    private final AndroidStylusInput stylusInput = new AndroidStylusInput();
    private final AndroidDesktopInput desktopInput = new AndroidDesktopInput();

    private static final class QueuedVideoFrame {
        final long generation;
        final VideoFramePacket frame;

        QueuedVideoFrame(long generation, VideoFramePacket frame) {
            this.generation = generation;
            this.frame = frame;
        }
    }

    public interface Listener {
        void onStatus(OpenDisplayServer source, String status);
        void onConnected(OpenDisplayServer source, boolean connected);
        void onStreaming(OpenDisplayServer source, boolean streaming);
        void onConnectionState(OpenDisplayServer source, ReceiverConnectionStateSnapshot state);
        void onCursor(OpenDisplayServer source, CursorPositionUpdate position);
        void onCursorImage(OpenDisplayServer source, byte[] png, double anchorX, double anchorY,
                           double normalizedWidth, double normalizedHeight);
        void onStreamConfig(OpenDisplayServer source, VideoStreamConfig config);
        void onTransportChanged(OpenDisplayServer source, String transport);
        float currentDisplayRefreshRate();
        float requestedSurfaceFrameRate();
        String surfaceFrameRateApplyResult();
        WifiLowLatencyLifecycle.Snapshot wifiLowLatencySnapshot();
        void onMetrics(OpenDisplayServer source, StreamMetrics metrics);
    }

    public OpenDisplayServer(Context context, DisplaySpec displaySpec, Listener listener) throws java.io.IOException, java.security.GeneralSecurityException {
        this(context, displaySpec, listener, createTransport(context), true);
    }

    public OpenDisplayServer(Context context, DisplaySpec displaySpec, Listener listener,
                             boolean wifiAdvertisingEnabled) throws java.io.IOException, java.security.GeneralSecurityException {
        this(context, displaySpec, listener, createTransport(context),
                wifiAdvertisingEnabled);
    }

    private static ReceiverTransport createTransport(Context context) throws java.io.IOException, java.security.GeneralSecurityException {
        if (AndroidSecuritySettings.legacyEnabled(context)) {
            return new UsbAccessoryReceiverTransport.Composite(
                    WifiTcpReceiverTransport.legacy(PORT),
                    UsbAccessoryReceiverTransport.legacy());
        }
        AndroidSecurityStore store = AndroidSecurityStore.get(context);
        SecureSocketAdmission admission = new SecureSocketAdmission(store.key, store.certificate, store.pairing);
        return new UsbAccessoryReceiverTransport.Composite(
                new WifiTcpReceiverTransport(PORT, admission),
                new UsbAccessoryReceiverTransport(admission));
    }

    public void cancelPendingAdmissions() {
        if (transport instanceof UsbAccessoryReceiverTransport.Composite) {
            ((UsbAccessoryReceiverTransport.Composite) transport).cancelPendingAdmissions();
        } else if (transport instanceof WifiTcpReceiverTransport) {
            ((WifiTcpReceiverTransport) transport).cancelPendingAdmissions();
        } else if (transport instanceof UsbAccessoryReceiverTransport) {
            ((UsbAccessoryReceiverTransport) transport).cancelPendingAdmissions();
        }
    }

    public void revokePeer(String id) {
        if (transport instanceof UsbAccessoryReceiverTransport.Composite) {
            ((UsbAccessoryReceiverTransport.Composite) transport).revokePeer(id);
        } else if (transport instanceof WifiTcpReceiverTransport) {
            ((WifiTcpReceiverTransport) transport).revokePeer(id);
        } else if (transport instanceof UsbAccessoryReceiverTransport) {
            ((UsbAccessoryReceiverTransport) transport).revokePeer(id);
        }
    }

    public boolean attachUsbAccessory(android.hardware.usb.UsbManager manager,
                                      android.hardware.usb.UsbAccessory accessory) {
        if (!running) return false;
        if (transport instanceof UsbAccessoryReceiverTransport.Composite) {
            return ((UsbAccessoryReceiverTransport.Composite) transport).usb.openAccessory(manager, accessory);
        }
        if (transport instanceof UsbAccessoryReceiverTransport) {
            return ((UsbAccessoryReceiverTransport) transport).openAccessory(manager, accessory);
        }
        return false;
    }

    public boolean isUsbAccessoryAttached(android.hardware.usb.UsbAccessory accessory) {
        if (!running) return false;
        if (transport instanceof UsbAccessoryReceiverTransport.Composite) {
            return ((UsbAccessoryReceiverTransport.Composite) transport).usb.isAccessoryAttached(accessory);
        }
        if (transport instanceof UsbAccessoryReceiverTransport) {
            return ((UsbAccessoryReceiverTransport) transport).isAccessoryAttached(accessory);
        }
        return false;
    }

    public void detachUsbAccessory(android.hardware.usb.UsbAccessory accessory) {
        if (transport instanceof UsbAccessoryReceiverTransport.Composite) {
            ((UsbAccessoryReceiverTransport.Composite) transport).usb.detachAccessory(accessory);
        } else if (transport instanceof UsbAccessoryReceiverTransport) {
            ((UsbAccessoryReceiverTransport) transport).detachAccessory(accessory);
        }
    }

    OpenDisplayServer(Context context, DisplaySpec displaySpec, Listener listener,
                      ReceiverTransport transport) {
        this(context, displaySpec, listener, transport, true);
    }

    OpenDisplayServer(Context context, DisplaySpec displaySpec, Listener listener,
                      ReceiverTransport transport, boolean wifiAdvertisingEnabled) {
        this.displaySpec = displaySpec;
        this.listener = listener;
        this.transport = transport;
        this.powerMetrics = new AndroidPowerMetrics(context);
        this.installId = InstallId.get(context);
        this.advertiser = new NsdAdvertiser(context, this);
        this.wifiAdvertisingEnabled = wifiAdvertisingEnabled;
        this.connectionCoordinator = new ReceiverConnectionCoordinator(
                new ReceiverConnectionCoordinator.Actions() {
                    @Override
                    public void resetQueuedFrames() {
                        OpenDisplayServer.this.resetQueuedFrames();
                    }

                    @Override
                    public void releaseDecoder() {
                        OpenDisplayServer.this.releaseDecoder();
                    }

                    @Override
                    public void setConnected(boolean connected) {
                        listener.onConnected(OpenDisplayServer.this, connected);
                    }

                    @Override
                    public void stopStreaming() {
                        listener.onStreaming(OpenDisplayServer.this, false);
                    }

                    @Override
                    public void onConnectionState(ReceiverConnectionStateSnapshot state) {
                        listener.onConnectionState(OpenDisplayServer.this, state);
                        if (protocolSession.isNegotiatedV2()) {
                            sendJson(LengthPrefixedProtocol.connectionStateJson(
                                    state.state.name(),
                                    state.reason,
                                    state.enteredAtMs,
                                    state.generation,
                                    state.sessionEpoch,
                                    state.configVersion));
                        }
                    }
                });
    }

    /** Preserve the authenticated socket while the Activity has no video surface. */
    public void updateOutputSurface(Surface nextSurface) {
        executeTransportEvent(() -> {
            synchronized (this) {
                surface = nextSurface;
                // Codec errors already queued from the destroyed surface must
                // not be treated as an HEVC failure of the replacement decoder.
                surfaceDecoderEpoch++;
            }
            streamingGeneration = 0;
            resetQueuedFrames();
            releaseDecoder();
            long generation = connectionCoordinator.currentGeneration();
            if (nextSurface != null && nextSurface.isValid()
                    && connectionCoordinator.isCurrent(generation)) {
                lastFrameRenderedMs = System.currentTimeMillis();
                long sessionEpoch = protocolSession.sessionEpoch();
                long configVersion = protocolSession.configVersion();
                if (protocolSession.matchesIdentity(sessionEpoch, configVersion)) {
                    configureDecoderForIdentity(generation, sessionEpoch,
                            configVersion, VideoStreamConfig.DEFAULT, currentStreamConfig);
                } else {
                    replaceDecoder(generation);
                    requestKeyframe();
                }
            }
        });
    }

    public void start(Surface surface) {
        synchronized (this) {
            if (running) {
                return;
            }
            running = true;
            udpMediaSlot.markStarted();
        }
        this.surface = surface;
        metricsWindowStartMs = System.currentTimeMillis();
        transport.start(new ReceiverTransport.Listener() {
            @Override
            public void onListening(int port) {
                executeTransportEvent(() -> {
                    listeningPort = port;
                    if (wifiAdvertisingEnabled) {
                        startWifiAdvertising(port);
                    }
                    listener.onStatus(OpenDisplayServer.this, "正在监听 :" + port + " / " + transport.name());
                });
            }

            @Override
            public void onListenerError(String message) {
                executeTransportEvent(() -> listener.onStatus(OpenDisplayServer.this, message));
            }

            @Override
            public void onAdmissionRejected(String diagnostic) {
                // Admission errors are diagnostics only: never overwrite the
                // status of an unrelated authenticated application session.
                android.util.Log.w("DisplayWeave", "Secure admission rejected: " + diagnostic);
                if (diagnostic != null && diagnostic.contains("证书")) {
                    executeTransportEvent(() -> {
                        if (!connectionCoordinator.isCurrent(
                                connectionCoordinator.currentGeneration())) {
                            listener.onStatus(OpenDisplayServer.this, diagnostic);
                        }
                    });
                }
            }

            @Override
            public void onConnected(long generation, String peer) {
                executeTransportEvent(() -> {
                    if (!connectionCoordinator.onConnected(generation, "socketAccepted")) {
                        return;
                    }
                    stopUdpMediaSession();
                    stopAudioPlayer();
                    stylusInput.reset();
                    desktopInput.reset();
                    lastConnectedPeerHost = peer;
                    protocolSession.onConnected(generation);
                    frameSizeMetrics.resetCurrent();
                    resetClockSynchronization();
                    lastVideoReceivedMs = 0;
                    lastFrameRenderedMs = System.currentTimeMillis();
                    lastDecoderRecoveryMs = 0;
                    streamingGeneration = 0;
                    decoderRuntimeInfo = null;
                    replaceDecoder(generation);
                    listener.onStatus(OpenDisplayServer.this, "Mac 已连接：" + peer);
                    sendHello();
                });
            }

            @Override
            public void onPayload(long generation, byte[] payload) {
                executeTransportEvent(() -> {
                    if (connectionCoordinator.isCurrent(generation)) {
                        handleTransportPayload(generation, payload, payload.length, null);
                    }
                });
            }

            @Override
            public void onFrame(long generation, FrameBufferPool.Lease borrowed) {
                if (!running) return;
                // Do not hide this task inside a lambda: shutdownNow must be able
                // to release queued leases that never reach the event worker.
                OwnedFrameTask task = new OwnedFrameTask(borrowed, frame -> {
                    if (running && connectionCoordinator.isCurrent(generation)) {
                        handleTransportPayload(generation, frame.bytes(), frame.length, frame);
                    }
                });
                try {
                    transportEvents.execute(task);
                } catch (java.util.concurrent.RejectedExecutionException ignored) {
                    task.close();
                }
            }

            @Override
            public void onFrameLengthRejected(
                    long generation, String reason, int frameBytes, int maximumBytes) {
                executeTransportEvent(() -> {
                    if (!connectionCoordinator.isCurrent(generation)) {
                        return;
                    }
                    LengthPrefixedProtocol.FrameLengthFailure failure;
                    try {
                        failure = LengthPrefixedProtocol.FrameLengthFailure.valueOf(
                                reason.toUpperCase(java.util.Locale.US));
                    } catch (IllegalArgumentException error) {
                        failure = LengthPrefixedProtocol.FrameLengthFailure.INVALID_LENGTH;
                    }
                    frameSizeMetrics.recordRejected(failure);
                    recordDrop(AndroidDropReason.INVALID_FRAME_LENGTH,
                            generation, null);
                    android.util.Log.w("DisplayWeave",
                            "frame length rejected generation=" + generation
                                    + " reason=" + reason
                                    + " frameBytes=" + frameBytes
                                    + " maximumBytes=" + maximumBytes);
                });
            }

            @Override
            public void onTransportDrop(long generation, String reason) {
                executeTransportEvent(() -> {
                    if (!connectionCoordinator.isCurrent(generation)) {
                        return;
                    }
                    AndroidDropReason classified = "transportWriteFailure".equals(reason)
                            ? AndroidDropReason.TRANSPORT_WRITE_FAILURE
                            : AndroidDropReason.TRANSPORT_READ_FAILURE;
                    recordDrop(classified, generation, null);
                });
            }

            @Override
            public void onDisconnected(long generation) {
                executeTransportEvent(() -> {
                    if (!connectionCoordinator.onDisconnected(generation, "readerExited")) {
                        return;
                    }
                    stopUdpMediaSession();
                    stopAudioPlayer();
                    stylusInput.reset();
                    desktopInput.reset();
                    resetClockSynchronization();
                    lastVideoReceivedMs = 0;
                });
            }

            @Override
            public void onError(long generation, String message) {
                executeTransportEvent(() -> {
                    if (connectionCoordinator.onError(generation, message)) {
                        stopUdpMediaSession();
                        stopAudioPlayer();
                        listener.onStatus(OpenDisplayServer.this, message);
                    }
                });
            }
        });
        timer.scheduleWithFixedDelay(this::sendPingIfConnected, 2, 2, TimeUnit.SECONDS);
        timer.scheduleWithFixedDelay(this::publishStatsSafely, 1, 1, TimeUnit.SECONDS);
    }

    public synchronized void setDecoderLowLatencyMode(DecoderLowLatencyMode mode) {
        if (running) {
            throw new IllegalStateException(
                    "decoder low-latency mode must be set before start");
        }
        decoderLowLatencyMode = mode == null ? DecoderLowLatencyMode.AUTO : mode;
    }

    public void stop() {
        synchronized (this) {
            running = false;
        }
        udpMediaSlot.markStoppedAndClose();
        stopAudioPlayer();
        AndroidSecurityStore.stopPairingIfLoaded();
        listeningPort = 0;
        advertiser.stop();
        transport.stop(LengthPrefixedProtocol.goodbyeJson().getBytes(StandardCharsets.UTF_8));
        resetQueuedFrames();
        for (Runnable pending : transportEvents.shutdownNow()) {
            if (pending instanceof OwnedFrameTask) ((OwnedFrameTask) pending).close();
        }
        stopUdpMediaSession();
        stopAudioPlayer();
        releaseDecoder();
        decoderWorker.shutdown();
        timer.shutdownNow();
    }

    public void updateDisplay(DisplaySpec spec) {
        displaySpec = spec;
        executeTransportEvent(this::sendHello);
    }

    public synchronized void enableWifiAdvertising() {
        if (wifiAdvertisingEnabled) {
            return;
        }
        wifiAdvertisingEnabled = true;
        if (running && listeningPort > 0) {
            startWifiAdvertising(listeningPort);
        }
    }

    private void startWifiAdvertising(int port) {
        try {
            advertiser.start("DisplayWeave Android", installId, port, transport.secure());
        } catch (SecurityException error) {
            listener.onStatus(this, "WiFi 广播等待附近设备权限；USB 仍可使用");
        }
    }

    public void sendTouch(String phase, double x, double y) {
        Double offset = clockOffsetMs;
        Double macTime = offset == null ? null : LengthPrefixedProtocol.nowMs() + offset;
        sendJson(LengthPrefixedProtocol.touchJson(phase, x, y, macTime));
    }

    public void sendScroll(double dx, double dy) {
        sendJson(LengthPrefixedProtocol.scrollJson(dx, dy));
    }

    public AndroidStylusInput stylusInput() {
        return stylusInput;
    }

    public AndroidDesktopInput desktopInput() {
        return desktopInput;
    }

    public boolean isDesktopInputActive() {
        return desktopInput.isGranted();
    }

    public void sendControlMessage(String json) {
        if (json != null && !json.isEmpty()) {
            sendJson(json);
        }
    }

    public void sendControlMessages(java.util.List<String> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        for (String msg : messages) {
            if (msg != null && !msg.isEmpty()) {
                sendJson(msg);
            }
        }
    }

    private void executeTransportEvent(Runnable event) {
        if (!running) {
            return;
        }
        try {
            transportEvents.execute(() -> {
                if (running) {
                    event.run();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // stop() may race with a final transport callback.
        }
    }

    private void enqueueVideoFrame(long generation, byte[] payload, FrameBufferPool.Lease lease) {
        if (!connectionCoordinator.isCurrent(generation)) {
            return;
        }
        VideoFramePacket frame;
        try {
            frame = lease == null
                    ? VideoFramePacket.parse(payload, System.currentTimeMillis(), currentStreamConfig)
                    : VideoFramePacket.parse(lease, System.currentTimeMillis(), currentStreamConfig);
        } catch (BinaryFrameHeaderV2.ParseException error) {
            AndroidDropReason reason = error.failure
                    == BinaryFrameHeaderV2.Failure.INVALID_PAYLOAD_LENGTH
                    || error.failure == BinaryFrameHeaderV2.Failure.OVERSIZE_PAYLOAD
                    ? AndroidDropReason.INVALID_FRAME_LENGTH
                    : AndroidDropReason.MALFORMED_ANNEX_B;
            recordDrop(reason, generation, null);
            return;
        }
        boolean transferred = false;
        try {
            VideoFrameTelemetry telemetry = frame.telemetry;
            if (frame.binaryHeaderV2 && !protocolSession.isNegotiatedV2()) {
                recordDrop(AndroidDropReason.MALFORMED_ANNEX_B, generation, telemetry);
                return;
            }
            if (!frame.hasAnnexBPayload()) {
                recordDrop(AndroidDropReason.MALFORMED_ANNEX_B, generation, telemetry);
                return;
            }
            lastVideoReceivedMs = System.currentTimeMillis();
            AndroidDropReason rejection =
                    protocolSession.frameRejectionReason(generation, telemetry);
            if (rejection != null) {
                if (rejection != AndroidDropReason.STALE_CONNECTION_GENERATION) {
                    recordDrop(rejection, generation, telemetry);
                }
                return;
            }
            if (!frame.codecMatches(currentStreamConfig)) {
                recordDrop(AndroidDropReason.MALFORMED_ANNEX_B, generation, telemetry);
                return;
            }
            if (!protocolSession.acceptFrame(generation, telemetry)) {
                recordDrop(AndroidDropReason.STALE_CONFIG_VERSION, generation, telemetry);
                return;
            }
            frameSizeMetrics.recordFrame(
                    frame.payloadLength, frame.keyframe);
            synchronized (this) {
                if (!running || !connectionCoordinator.isCurrent(generation)) return;
                receivedFrames++;
                if (frame.keyframe) {
                    keyframeReceivedCount++;
                }
                if (surface == null || decoderAwaitingFreshConfig) {
                    recordDrop(surface == null
                                    ? AndroidDropReason.SURFACE_UNAVAILABLE
                                    : AndroidDropReason.CODEC_RECONFIGURE_DROP,
                            generation, telemetry);
                    return;
                }
                boolean wasAwaitingKeyframe = referenceChainRecovery.isAwaitingKeyframe();
                if (referenceChainRecovery.shouldReject(
                        frame.keyframe, System.currentTimeMillis())) {
                    recordDrop(AndroidDropReason.AWAITING_KEYFRAME_REJECTED,
                            generation, telemetry);
                    return;
                }
                if (wasAwaitingKeyframe && frame.keyframe) {
                    awaitingKeyframeDurationMs +=
                            referenceChainRecovery.lastCompletedDurationMs();
                }
                if (!pendingVideoFrames.offer(new QueuedVideoFrame(generation, frame))) {
                    pendingSlotReplaceCount++;
                    for (QueuedVideoFrame dropped : pendingVideoFrames.clearAndReturn()) {
                        try (VideoFramePacket discarded = dropped.frame) {
                            recordDrop(AndroidDropReason.LATEST_SLOT_REPLACED,
                                     dropped.generation, discarded.telemetry);
                        }
                    }
                    queueDepthAndroid = 0;
                    if (!frame.keyframe) {
                        breakReferenceChain(generation, telemetry);
                        return;
                    }
                    pendingVideoFrames.offer(new QueuedVideoFrame(generation, frame));
                }
                transferred = true;
                queueDepthAndroid = pendingVideoFrames.size();
                if (decodeWorkerState.markFrameAvailable()) {
                    scheduleFrameDrain();
                }
            }
        } finally {
            if (!transferred) frame.close();
        }
    }

    static boolean executeDecoderTask(
            java.util.concurrent.Executor worker, Runnable task, Runnable onRejected) {
        try {
            worker.execute(task);
            return true;
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            if (onRejected != null) {
                onRejected.run();
            }
            return false;
        }
    }

    private void scheduleFrameDrain() {
        executeDecoderTask(decoderWorker, this::drainLatestVideoFrames, this::resetQueuedFrames);
    }

    private void drainLatestVideoFrames() {
        boolean requestRecovery = false;
        try {
            while (running) {
                QueuedVideoFrame queued;
                synchronized (this) {
                    queued = pendingVideoFrames.poll();
                    queueDepthAndroid = pendingVideoFrames.size();
                    if (queued == null) {
                        return;
                    }
                }
                try (VideoFramePacket frame = queued.frame) {
                    if (connectionCoordinator.isCurrent(queued.generation)) {
                        queueFrameIfCurrentDecoder(queued.generation, frame);
                    }
                }
            }
        } catch (RuntimeException error) {
            android.util.Log.e(
                    "DisplayWeave", "decoder worker dropped a malformed frame", error);
            requestRecovery = true;
        } finally {
            boolean reschedule;
            synchronized (this) {
                reschedule = decodeWorkerState.markIdleAndCheckForPendingFrame(
                        running && !pendingVideoFrames.isEmpty());
            }
            if (reschedule) {
                scheduleFrameDrain();
            }
            if (requestRecovery) {
                requestKeyframe();
            }
        }
    }

    private void handleTransportPayload(long generation, byte[] payload, int length,
                                        FrameBufferPool.Lease lease) {
        frameAllocationMetrics.recordTransportFrame(
                lease == null ? length : lease.allocatedBytes, lease != null && lease.reused);
        if (LengthPrefixedProtocol.isPureJsonControl(payload, length)) {
            handleMacJson(generation, new String(payload, 0, length, StandardCharsets.UTF_8));
        } else {
            enqueueVideoFrame(generation, payload, lease);
        }
    }

    private void handleMacJson(long generation, String json) {
        if (!connectionCoordinator.isCurrent(generation)) {
            return;
        }
        if (json.contains("\"audioFrame\"")) {
            UdpMediaProtocol.AudioPayload tcpAudio =
                    UdpMediaProtocol.TcpAudioFrame.decodeJson(json);
            if (tcpAudio != null) {
                handleIncomingAudio(generation, tcpAudio, false);
                return;
            }
            if (json.length() > UdpMediaProtocol.TcpAudioFrame.MAX_CONTROL_BYTES) {
                return;
            }
        }
        String messageType = "unknown";
        boolean streamConfigCommitted = false;
        try {
            JSONObject object = new JSONObject(json);
            String type = object.optString("type", "");
            messageType = type;
            if (UdpMediaProtocol.TcpAudioFrame.MESSAGE_TYPE.equals(type)) {
                return;
            }
            if ("ping".equals(type)) {
                double t = object.optDouble("t", 0);
                MacPingMetrics macMetrics = MacPingMetrics.parse(
                        json, lastInputP50Ms, lastInputP95Ms, lastMacRequestedFps);
                lastInputP50Ms = macMetrics.inputP50Ms;
                lastInputP95Ms = macMetrics.inputP95Ms;
                lastMacRequestedFps = macMetrics.requestedFps;
                lastMacCaptureFps = object.optInt("capFps", lastMacCaptureFps);
                lastMacActualVirtualDisplayRefreshRate = object.optInt(
                        "actualVirtualDisplayRefreshRate",
                        lastMacActualVirtualDisplayRefreshRate);
                lastMacEncodedFps = object.optInt("encodedFps", lastMacEncodedFps);
                lastMacSentFps = object.optInt("sentFps", lastMacSentFps);
                lastMacAverageFrameSize = object.optInt("averageFrameSize", lastMacAverageFrameSize);
                lastMacEncodeLatencyMs = (int) Math.round(object.optDouble(
                        "encodeLatencyMs", lastMacEncodeLatencyMs));
                lastMacQueueDepth = object.has("queueDepthMac")
                        ? object.optInt("queueDepthMac", lastMacQueueDepth)
                        : object.optInt("pending", lastMacQueueDepth);
                lastMacPendingEncodes = object.optInt(
                        "pendingEncodesMac", lastMacPendingEncodes);
                lastMacTotalPendingWork = object.optInt(
                        "totalPendingWorkMac",
                        lastMacQueueDepth + lastMacPendingEncodes);
                lastMacPendingEncodePeak = object.optInt(
                        "pendingEncodePeak", lastMacPendingEncodePeak);
                lastMacDroppedFrames = object.has("droppedFramesMac")
                        ? object.optInt("droppedFramesMac", lastMacDroppedFrames)
                        : object.optInt("drops", lastMacDroppedFrames);
                sendJson(LengthPrefixedProtocol.pongJson(t, LengthPrefixedProtocol.nowMs()));
            } else if ("pong".equals(type)) {
                double t1 = object.optDouble("t", 0);
                double mt = object.optDouble("mt", 0);
                double t2 = LengthPrefixedProtocol.nowMs();
                double rtt = t2 - t1;
                if (rtt >= 0 && rtt < 2000) {
                    clockOffsetMs = mt - (t1 + t2) / 2.0;
                    lastRttMs = rtt;
                }
                if (object.has("mr") && object.has("ms")) {
                    clockEstimator.addSample(
                            t1, object.optDouble("mr"), object.optDouble("ms"), t2);
                    if (clockEstimator.state() == ClockOffsetEstimator.State.STABLE) {
                        clockOffsetMs = (double) clockEstimator.offsetMs();
                    }
                }
            } else if ("cursor".equals(type)) {
                MacControlMessage cursor = MacControlMessage.parse(json);
                listener.onCursor(this, new CursorPositionUpdate(cursor.x, cursor.y, cursor.visible,
                        () -> running && connectionCoordinator.isCurrent(generation)));
            } else if ("cursorImg".equals(type)) {
                MacControlMessage cursor = MacControlMessage.parse(json);
                if (cursor.pngBase64 == null || cursor.pngBase64.length() > (CursorImagePolicy.MAX_BYTES + 2) / 3 * 4) return;
                byte[] png = Base64.decode(cursor.pngBase64, Base64.DEFAULT);
                listener.onCursorImage(this, png, cursor.anchorX, cursor.anchorY,
                        cursor.normalizedWidth, cursor.normalizedHeight);
            } else if ("streamConfig".equals(type)) {
                    int protocolVersion = object.optInt("protocolVersion", 1);
                    long sessionEpoch = object.optLong("sessionEpoch", 0);
                    long configVersion = object.optLong("configVersion", 0);
                    DisplaySpec activeDisplaySpec = displaySpec;
                    if (activeDisplaySpec == null) {
                        throw new IllegalStateException("streamConfig received without display spec");
                    }
                    VideoStreamConfig config = VideoStreamConfig.from(
                            object.optString("codec", "h264"),
                            object.optInt("fps", 60),
                            object.optInt("width", activeDisplaySpec.pixelsWide),
                            object.optInt("height", activeDisplaySpec.pixelsHigh),
                            object.optInt("bitrate", 0),
                            object.optString("colorSpace", VideoStreamConfig.COLOR_SPACE_SRGB));
                    if (config.width <= 0 || config.height <= 0
                            || config.width > 8192 || config.height > 8192
                            || (long) config.width * config.height > 33_554_432L) {
                        throw new IllegalArgumentException(
                                "invalid stream dimensions " + config.width + "x" + config.height);
                    }
                    boolean requestedV2 = protocolVersion >= 2;
                    int negotiatedMaxFrameBytes = LengthPrefixedProtocol.LEGACY_MAX_FRAME_BYTES;
                    if (requestedV2) {
                        int requestedMaxFrameBytes = object.optInt(
                                "maxFrameBytes",
                                LengthPrefixedProtocol.V2_DEFAULT_MAX_FRAME_BYTES);
                        negotiatedMaxFrameBytes =
                                LengthPrefixedProtocol.negotiatedV2FrameLimit(
                                        requestedMaxFrameBytes);
                    }
                    if (!protocolSession.acceptStreamConfig(
                            generation, protocolVersion, sessionEpoch, configVersion)) {
                        android.util.Log.w("DisplayWeave", "rejected stale/invalid streamConfig"
                                + " generation=" + generation
                                + " sessionEpoch=" + sessionEpoch
                                + " configVersion=" + configVersion);
                        return;
                    }
                    stopUdpMediaSessionIfEpochMismatch(sessionEpoch);
                    streamConfigCommitted = true;
                    transport.setMaxFrameBytes(generation, negotiatedMaxFrameBytes);
                    resetQueuedFrames();
                    if (protocolSession.isNegotiatedV2()) {
                        connectionCoordinator.transition(
                                generation,
                                ReceiverConnectionState.HELLO_ACCEPTED,
                                "protocolV2Selected",
                                sessionEpoch,
                                configVersion);
                    }
                    connectionCoordinator.transition(
                            generation,
                            ReceiverConnectionState.STREAM_CONFIG_RECEIVED,
                            "streamConfigReceived",
                            sessionEpoch,
                            configVersion);
                    VideoStreamConfig previousConfig = currentStreamConfig;
                    currentStreamConfig = config;
                    lastMacTransport = object.optString("transport", lastMacTransport);
                    listener.onTransportChanged(this, lastMacTransport);
                    listener.onStreamConfig(this, config);
                    streamingGeneration = 0;
                    if (protocolSession.isNegotiatedV2()) {
                        sendJson(LengthPrefixedProtocol.streamConfigAckJson(
                                sessionEpoch,
                                configVersion,
                                true,
                                config.codec,
                                config.fps,
                                config.width,
                                config.height,
                                surface != null && surface.isValid()));
                        connectionCoordinator.transition(
                                generation,
                                ReceiverConnectionState.STREAM_CONFIG_ACCEPTED,
                                "streamConfigAckSent",
                                sessionEpoch,
                                configVersion);
                    }
                    connectionCoordinator.transition(
                            generation,
                            ReceiverConnectionState.DECODER_CONFIGURING,
                            "streamConfigApplied",
                            sessionEpoch,
                            configVersion);
                    configureDecoderForIdentity(
                            generation, sessionEpoch, configVersion, previousConfig, config);
            } else if ("inputConfig".equals(type)) {
                boolean secure = transport.secure();
                stylusInput.configureFromInputConfig(secure, json);
                desktopInput.configureFromInputConfig(secure, json);
            } else if ("udpMediaConfig".equals(type)) {
                UdpMediaProtocol.ConfigMessage udpCfg = UdpMediaProtocol.ConfigMessage.parseJson(json);
                if (udpCfg != null
                        && "wifi".equalsIgnoreCase(transport.name())
                        && protocolSession.acceptUdpMediaEpoch(generation, udpCfg.sessionEpoch)) {
                    final String peerHost;
                    synchronized (this) {
                        if (!running || !connectionCoordinator.isCurrent(generation)) {
                            return;
                        }
                        peerHost = lastConnectedPeerHost;
                    }
                    try {
                        UdpMediaReceiverSession session = udpMediaSlot.configure(
                                generation,
                                udpCfg,
                                peerHost,
                                new UdpMediaReceiverSession.Listener() {
                                    @Override
                                    public void onFrameReady(
                                            long gen,
                                            long epoch,
                                            UdpMediaProtocol.FrameEnvelope frame) {
                                        UdpMediaLifecycleSlot.FrameDispatch dispatch = udpMediaSlot.dispatchFrame(
                                                transportEvents, gen, udpCfg, frame.isKeyframe, () -> {
                                            if (running) {
                                                handleUdpFrame(gen, epoch, frame);
                                            }
                                        });
                                        if (dispatch == UdpMediaLifecycleSlot.FrameDispatch.DROPPED_NEEDS_KEYFRAME) {
                                            onKeyframeNeeded(gen, epoch, "udp-frame-backlog");
                                        }
                                    }

                                    @Override
                                    public void onKeyframeNeeded(
                                            long gen, long epoch, String reason) {
                                        executeTransportEvent(() -> {
                                            if (udpMediaSlot.matchesConfiguration(gen, udpCfg)
                                                    && connectionCoordinator.isCurrent(gen)
                                                    && protocolSession.sessionEpoch() == epoch) {
                                                requestKeyframe();
                                            }
                                        });
                                    }

                                    @Override
                                    public void onCursor(
                                            long gen,
                                            long epoch,
                                            UdpMediaProtocol.CursorPayload cursor) {
                                        if (udpMediaSlot.matchesConfiguration(gen, udpCfg)) {
                                            handleUdpCursor(gen, epoch, udpCfg, cursor);
                                        }
                                    }

                                    @Override
                                    public void onAudio(
                                            long gen,
                                            long epoch,
                                            UdpMediaProtocol.AudioPayload audio) {
                                        if (running && udpMediaSlot.matchesConfiguration(gen, udpCfg)
                                                && connectionCoordinator.isCurrent(gen)
                                                && protocolSession.sessionEpoch() == epoch) {
                                            handleIncomingAudio(gen, audio, true);
                                        }
                                    }
                                },
                                () -> running
                                        && connectionCoordinator.isCurrent(generation)
                                        && protocolSession.sessionEpoch() == udpCfg.sessionEpoch);
                        if (session != null) {
                            UdpAudioPlayer activeAudio = udpAudioPlayer;
                            if (activeAudio != null) {
                                activeAudio.updateVideoPipelineMode(true, -1.0);
                            }
                            sendJson(UdpMediaProtocol.ConfigMessage.readyJson(
                                    udpCfg.sessionEpoch, session.localPort()));
                        }
                    } catch (java.io.IOException error) {
                        android.util.Log.w("DisplayWeave", "UDP media receiver start failed", error);
                    }
                }
            }
        } catch (Exception error) {
            android.util.Log.e(
                    "DisplayWeave", "failed to handle Mac message type=" + messageType, error);
            if (streamConfigCommitted && connectionCoordinator.isCurrent(generation)) {
                requestKeyframe();
            }
        }
    }

    private void sendHello() {
        DisplaySpec spec = displaySpec;
        if (spec == null) {
            return;
        }
        String activeTransport = transport.name();
        if (activeTransport == null || activeTransport.isEmpty()) {
            activeTransport = spec.transport;
        }
        sendJson(LengthPrefixedProtocol.helloJson(
                spec.pixelsWide,
                spec.pixelsHigh,
                spec.scale,
                spec.refreshRate,
                spec.maxFps,
                spec.supportedCodecs,
                spec.preferredCodec,
                spec.deviceModel,
                spec.androidSdk,
                activeTransport,
                "Android",
                installId,
                spec.millimetersWide,
                spec.millimetersHigh,
                transport.secure(),
                spec.audioOpusSupported,
                spec.wideColorGamut));
        long generation = connectionCoordinator.currentGeneration();
        if (protocolSession.isNegotiatedV2()) {
            connectionCoordinator.transition(
                    generation,
                    ReceiverConnectionState.HELLO_SENT,
                    "helloSent",
                    protocolSession.sessionEpoch(),
                    protocolSession.configVersion());
        } else {
            connectionCoordinator.transition(
                    generation,
                    ReceiverConnectionState.HELLO_SENT,
                    "helloSent");
        }
    }

    private void sendPingIfConnected() {
        sendJson(LengthPrefixedProtocol.pingJson(LengthPrefixedProtocol.nowMs()));
    }

    boolean hasActiveUdpMediaSessionForTest() {
        return udpMediaSlot.hasActiveResources() || udpAudioPlayer != null;
    }

    private void stopUdpMediaSessionIfEpochMismatch(long expectedSessionEpoch) {
        if (udpMediaSlot.stopIfEpochMismatch(expectedSessionEpoch)) {
            UdpAudioPlayer activeAudio = udpAudioPlayer;
            if (activeAudio != null) {
                activeAudio.updateVideoPipelineMode(false, -1.0);
            }
        }
    }

    private void stopUdpMediaSession() {
        udpMediaSlot.stop();
        UdpAudioPlayer activeAudio = udpAudioPlayer;
        if (activeAudio != null) {
            activeAudio.updateVideoPipelineMode(false, -1.0);
        }
    }

    private void stopAudioPlayer() {
        UdpAudioPlayer activeAudio;
        synchronized (this) {
            activeAudio = udpAudioPlayer;
            udpAudioPlayer = null;
        }
        if (activeAudio != null) {
            activeAudio.close();
        }
    }

    private void handleIncomingAudio(
            long generation, UdpMediaProtocol.AudioPayload audio, boolean fromUdp) {
        if (audio == null || !running || !connectionCoordinator.isCurrent(generation)) {
            return;
        }
        UdpAudioPlayer player;
        synchronized (this) {
            if (!running || !connectionCoordinator.isCurrent(generation)) {
                return;
            }
            if (udpAudioPlayer == null) {
                udpAudioPlayer = new UdpAudioPlayer();
            }
            player = udpAudioPlayer;
        }
        player.updateVideoPipelineMode(fromUdp, -1.0);
        player.offer(audio);
    }

    private void handleUdpCursor(
            long generation,
            long sessionEpoch,
            UdpMediaProtocol.ConfigMessage config,
            UdpMediaProtocol.CursorPayload cursor) {
        if (cursor == null || !running) {
            return;
        }
        BooleanSupplier isCurrent = () -> running
                && connectionCoordinator.isCurrent(generation)
                && protocolSession.sessionEpoch() == sessionEpoch
                && udpMediaSlot.matchesConfiguration(generation, config);
        boolean accepted = udpMediaSlot.acceptCursorSequence(cursor.sequence, isCurrent);
        if (!accepted) {
            return;
        }
        listener.onCursor(this, new CursorPositionUpdate(
                cursor.normalizedX, cursor.normalizedY, cursor.visible, isCurrent));
    }

    private void handleUdpFrame(
            long generation,
            long sessionEpoch,
            UdpMediaProtocol.FrameEnvelope envelope) {
        if (!connectionCoordinator.isCurrent(generation)
                || protocolSession.sessionEpoch() != sessionEpoch) {
            return;
        }
        VideoStreamConfig activeConfig = currentStreamConfig;
        int flags = (activeConfig != null && activeConfig.isHevc())
                ? BinaryFrameHeaderV2.FLAG_HEVC
                : BinaryFrameHeaderV2.FLAG_H264;
        if (envelope.isKeyframe) {
            flags |= BinaryFrameHeaderV2.FLAG_KEYFRAME | BinaryFrameHeaderV2.FLAG_CODEC_CONFIG;
        }
        long lastSeq = protocolSession.lastFrameSequence();
        Long resolvedSeq = udpMediaSlot.nextFrameSequence(envelope.frameId, lastSeq);
        if (resolvedSeq == null) {
            return;
        }
        long candidateSeq = resolvedSeq;
        long configVer = envelope.configVersion > 0
                ? envelope.configVersion
                : Math.max(1L, protocolSession.configVersion());
        long capMs = Math.max(0L, envelope.captureTimestampMs);
        long sndMs = capMs;
        try {
            byte[] dwv2 = BinaryFrameHeaderV2.encode(
                    flags,
                    sessionEpoch,
                    configVer,
                    candidateSeq,
                    capMs,
                    sndMs,
                    envelope.annexB);
            enqueueVideoFrame(generation, dwv2, null);
        } catch (IllegalArgumentException ignored) {
        }
    }

    private synchronized void resetClockSynchronization() {
        clockEstimator.reset();
        clockOffsetMs = null;
        lastRttMs = 0;
    }

    private void sendJson(String json) {
        long generation = connectionCoordinator.currentGeneration();
        if (connectionCoordinator.isCurrent(generation)) {
            transport.send(generation, json.getBytes(StandardCharsets.UTF_8));
        }
    }

    private synchronized void resetQueuedFrames() {
        for (QueuedVideoFrame pending : pendingVideoFrames.clearAndReturn()) {
            pending.frame.close();
        }
        referenceChainRecovery.reset();
        decoderRecoveryStartedAtMs = 0;
        queueDepthAndroid = 0;
        decodeWorkerState.markQueueReset();
    }

    private void breakReferenceChain(
            long generation, VideoFrameTelemetry telemetry) {
        if (!referenceChainRecovery.breakChain(System.currentTimeMillis())) {
            return;
        }
        referenceChainBreakCount++;
        recordDrop(AndroidDropReason.REFERENCE_CHAIN_BROKEN,
                generation, telemetry);
        requestKeyframe();
    }

    private synchronized void replaceDecoder(long generation) {
        releaseDecoder();
        if (!running || surface == null || !connectionCoordinator.isCurrent(generation)) {
            return;
        }
        decoderGeneration = generation;
        decoderSessionEpoch = 0;
        decoderConfigVersion = 0;
        decoderAwaitingFreshConfig = false;
        decoder = new H264SurfaceDecoder(
                surface, new GenerationDecoderListener(generation, 0, 0),
                decoderLowLatencyMode);
    }

    private void configureDecoderForIdentity(
            long generation, long sessionEpoch, long configVersion,
            VideoStreamConfig previousConfig, VideoStreamConfig config) {
        H264SurfaceDecoder previous;
        GenerationDecoderListener nextListener =
                new GenerationDecoderListener(generation, sessionEpoch, configVersion);
        synchronized (this) {
            if (!running || surface == null || !connectionCoordinator.isCurrent(generation)
                    || !protocolSession.matchesIdentity(sessionEpoch, configVersion)) {
                return;
            }
            previous = decoder;
            decoderGeneration = generation;
            decoderSessionEpoch = sessionEpoch;
            decoderConfigVersion = configVersion;
            if (previous != null
                    && !decoderAwaitingFreshConfig
                    && !DecoderReconfigurationPolicy.requiresReplacement(
                            previousConfig, config)
                    && previous.rebindIfConfigured(nextListener)) {
                return;
            }
            decoder = null;
            decoderAwaitingFreshConfig = false;
        }

        // MediaCodec.stop()/release() can block in vendor code. Keep that work
        // off the serialized transport-event executor so Ack, ping and newer
        // stream configurations remain observable and bounded.
        executeDecoderTask(decoderWorker, () -> {
            if (previous != null) {
                previous.release();
            }
            H264SurfaceDecoder next;
            synchronized (OpenDisplayServer.this) {
                if (!running || surface == null || !connectionCoordinator.isCurrent(generation)
                        || !protocolSession.matchesIdentity(sessionEpoch, configVersion)
                        || decoder != null
                        || decoderAwaitingFreshConfig) {
                    return;
                }
                next = new H264SurfaceDecoder(
                        surface, nextListener, decoderLowLatencyMode);
                decoder = next;
            }
            next.applyStreamConfig(
                    config.codec, config.fps, config.width, config.height, config.colorSpace);
        }, () -> {
            if (previous != null) {
                previous.release();
            }
        });
    }

    private void releaseDecoder() {
        H264SurfaceDecoder activeDecoder;
        synchronized (this) {
            activeDecoder = detachDecoder();
        }
        if (activeDecoder != null) {
            executeDecoderTask(decoderWorker, activeDecoder::release, activeDecoder::release);
        }
    }

    private H264SurfaceDecoder detachDecoder() {
        H264SurfaceDecoder activeDecoder = decoder;
        decoder = null;
        decoderRuntimeInfo = null;
        decoderGeneration = 0;
        decoderSessionEpoch = 0;
        decoderConfigVersion = 0;
        decoderAwaitingFreshConfig = false;
        return activeDecoder;
    }

    private synchronized void queueFrameIfCurrentDecoder(
            long generation, VideoFramePacket frame) {
        if (!running) {
            return;
        }
        VideoFrameTelemetry telemetry = frame.telemetry;
        H264SurfaceDecoder activeDecoder = decoder;
        if (activeDecoder == null) {
            recordDrop(surface == null
                            ? AndroidDropReason.SURFACE_UNAVAILABLE
                            : AndroidDropReason.CODEC_RECONFIGURE_DROP,
                    generation, telemetry);
            return;
        }
        if (decoderGeneration != generation) {
            return;
        }
        if (decoderAwaitingFreshConfig) {
            recordDrop(AndroidDropReason.CODEC_RECONFIGURE_DROP,
                    generation, telemetry);
            return;
        }
        if (!protocolSession.matchesIdentity(
                decoderSessionEpoch, decoderConfigVersion)) {
            AndroidDropReason reason = telemetry != null
                    && telemetry.sessionEpoch != protocolSession.sessionEpoch()
                    ? AndroidDropReason.STALE_SESSION_EPOCH
                    : AndroidDropReason.STALE_CONFIG_VERSION;
            recordDrop(reason, generation, telemetry);
            return;
        }
        if (!protocolSession.matchesCurrentFrame(telemetry)) {
            recordDrop(AndroidDropReason.STALE_CONFIG_VERSION,
                    generation, telemetry);
            return;
        }
        activeDecoder.queueFrame(frame);
    }

    private void recordDrop(AndroidDropReason reason, long generation,
                            VideoFrameTelemetry telemetry) {
        if (reason == null) {
            return;
        }
        long sessionEpoch = telemetry != null && telemetry.sessionEpoch >= 0
                ? telemetry.sessionEpoch : protocolSession.sessionEpoch();
        long configVersion = telemetry != null && telemetry.configVersion >= 0
                ? telemetry.configVersion : protocolSession.configVersion();
        long frameSequence = telemetry != null && telemetry.frameSequence >= 0
                ? telemetry.frameSequence : 0;
        androidDropTracker.record(reason, new AndroidDropTracker.Context(
                generation, sessionEpoch, configVersion, frameSequence,
                currentStreamConfig.codec, lastMacTransport));
    }

    private synchronized boolean releaseCodecForRecovery(
            long generation, boolean requireFreshConfig) {
        if (!running || decoder == null || decoderGeneration != generation
                || decoderAwaitingFreshConfig
                || !protocolSession.matchesIdentity(
                        decoderSessionEpoch, decoderConfigVersion)) {
            return false;
        }
        resetQueuedFrames();
        H264SurfaceDecoder activeDecoder = decoder;
        final long sessionEpoch = decoderSessionEpoch;
        final long configVersion = decoderConfigVersion;
        final VideoStreamConfig config = currentStreamConfig;
        final GenerationDecoderListener nextListener =
                new GenerationDecoderListener(generation, sessionEpoch, configVersion);
        decoder = null;
        decoderAwaitingFreshConfig = requireFreshConfig;
        return executeDecoderTask(decoderWorker, () -> {
            activeDecoder.release();
            if (!DecoderStallRecoveryPolicy.shouldRecreateDecoderInPlace(requireFreshConfig)) {
                return;
            }
            H264SurfaceDecoder next;
            synchronized (OpenDisplayServer.this) {
                if (!running || surface == null
                        || !connectionCoordinator.isCurrent(generation)
                        || !protocolSession.matchesIdentity(sessionEpoch, configVersion)
                        || decoder != null
                        || decoderAwaitingFreshConfig) {
                    return;
                }
                next = new H264SurfaceDecoder(
                        surface, nextListener, decoderLowLatencyMode);
                decoder = next;
            }
            next.applyStreamConfig(
                    config.codec, config.fps, config.width, config.height, config.colorSpace);
        }, activeDecoder::release);
    }

    private int surfaceDecoderEpoch;

    private final class GenerationDecoderListener implements H264SurfaceDecoder.Listener {
        private final long generation;
        private final long sessionEpoch;
        private final long configVersion;
        private final int surfaceEpoch;

        GenerationDecoderListener(long generation, long sessionEpoch, long configVersion) {
            this.generation = generation;
            this.sessionEpoch = sessionEpoch;
            this.configVersion = configVersion;
            this.surfaceEpoch = surfaceDecoderEpoch;
        }

        private boolean isCurrentIdentity() {
            return surfaceEpoch == surfaceDecoderEpoch
                    && connectionCoordinator.isCurrent(generation)
                    && protocolSession.matchesIdentity(sessionEpoch, configVersion);
        }

        @Override
        public void onDecoderStatus(String status) {
            executeTransportEvent(() -> {
                if (isCurrentIdentity()) {
                    OpenDisplayServer.this.onDecoderStatus(generation, status);
                }
            });
        }

        @Override
        public void onDecoderReady(DecoderRuntimeInfo info) {
            executeTransportEvent(() -> {
                if (isCurrentIdentity()) {
                    OpenDisplayServer.this.onDecoderReady(generation, info);
                }
            });
        }

        @Override
        public void onDecoderConfigurationFailed(DecoderRuntimeInfo info) {
            executeTransportEvent(() -> {
                if (isCurrentIdentity()) {
                    decoderRuntimeInfo = info;
                    android.util.Log.w("DisplayWeaveDecoder",
                            "decoder configure failed generation=" + generation
                                    + " decoder=" + info.decoderName
                                    + " fallbackReason=" + info.fallbackReason);
                }
            });
        }

        @Override
        public void onDecoderNeedsKeyframe() {
            executeTransportEvent(() -> {
                if (isCurrentIdentity()) {
                    OpenDisplayServer.this.onDecoderNeedsKeyframe(generation);
                }
            });
        }

        @Override
        public void onDecoderCodecFailure(String codec, String message) {
            executeTransportEvent(() -> {
                if (isCurrentIdentity()) {
                    OpenDisplayServer.this.onDecoderCodecFailure(generation, codec, message);
                }
            });
        }

        @Override
        public void onDecoderFrameDropped(
                AndroidDropReason reason, VideoFrameTelemetry telemetry) {
            executeTransportEvent(() -> {
                if (isCurrentIdentity()) {
                    OpenDisplayServer.this.onDecoderFrameDropped(
                            generation, reason, telemetry);
                }
            });
        }

        @Override
        public void onDecoderFrameSubmitted() {
            executeTransportEvent(() -> {
                if (isCurrentIdentity()) {
                    OpenDisplayServer.this.onDecoderFrameSubmitted(generation);
                }
            });
        }

        @Override
        public void onDecoderPendingQueueOverflow() {
            executeTransportEvent(() -> {
                if (isCurrentIdentity()) {
                    OpenDisplayServer.this.onDecoderPendingQueueOverflow(generation);
                }
            });
        }

        @Override
        public void onDecoderRecoveryStarted() {
            executeTransportEvent(() -> {
                if (isCurrentIdentity()) {
                    OpenDisplayServer.this.onDecoderRecoveryStarted(generation);
                }
            });
        }

        @Override
        public void onDecoderRecoveryCompleted(long durationMs) {
            executeTransportEvent(() -> {
                if (isCurrentIdentity()) {
                    OpenDisplayServer.this.onDecoderRecoveryCompleted(
                            generation, durationMs);
                }
            });
        }

        @Override
        public void onDecoderFrameDecoded() {
            executeTransportEvent(() -> {
                if (isCurrentIdentity()) {
                    OpenDisplayServer.this.onDecoderFrameDecoded(generation);
                }
            });
        }

        @Override
        public void onDecoderFrameRendered(VideoFrameTelemetry telemetry) {
            executeTransportEvent(() -> {
                if (isCurrentIdentity()) {
                    OpenDisplayServer.this.onDecoderFrameRendered(generation, telemetry);
                }
            });
        }
    }

    private void onDecoderStatus(long generation, String status) {
        if (!connectionCoordinator.isCurrent(generation)) {
            return;
        }
        android.util.Log.i("DisplayWeaveDecoder", "generation=" + generation
                + " status=" + status);
        if (status.contains("失败") || status.contains("异常")
                || status.contains("过大") || status.startsWith("无法")) {
            listener.onStatus(this, status);
        }
    }

    private void onDecoderReady(long generation, DecoderRuntimeInfo info) {
        long sessionEpoch = protocolSession.sessionEpoch();
        long configVersion = protocolSession.configVersion();
        if (!connectionCoordinator.transition(
                generation, ReceiverConnectionState.DECODER_READY, "mediaCodecStarted",
                sessionEpoch, configVersion)) {
            return;
        }
        decoderRuntimeInfo = info;
        if (protocolSession.isNegotiatedV2()) {
            sendJson(LengthPrefixedProtocol.decoderReadyJson(
                    sessionEpoch,
                    configVersion,
                    info.codec,
                    info.decoderName,
                    info.hardwareAccelerated,
                    info.softwareOnly,
                    info.vendor,
                    info.lowLatencySupported,
                    info.lowLatencyEnabled,
                    info.configureSuccess,
                    info.selectedDecoderMaxFps,
                    info.fallbackReason));
        }
        connectionCoordinator.transition(
                generation, ReceiverConnectionState.WAITING_FIRST_FRAME, "decoderReady",
                sessionEpoch, configVersion);
    }

    private void onDecoderNeedsKeyframe(long generation) {
        if (!connectionCoordinator.isCurrent(generation)) {
            return;
        }
        requestKeyframe();
    }

    private synchronized void requestKeyframe() {
        keyframeRequestCount++;
        sendJson(LengthPrefixedProtocol.keyframeRequestJson());
    }

    private synchronized void onDecoderFrameSubmitted(long generation) {
        if (connectionCoordinator.isCurrent(generation)) {
            submittedToMediaCodecFrames++;
        }
    }

    private synchronized void onDecoderPendingQueueOverflow(long generation) {
        if (connectionCoordinator.isCurrent(generation)) {
            pendingSlotReplaceCount++;
        }
    }

    private synchronized void onDecoderRecoveryStarted(long generation) {
        if (connectionCoordinator.isCurrent(generation)) {
            referenceChainBreakCount++;
            if (decoderRecoveryStartedAtMs == 0) {
                decoderRecoveryStartedAtMs = System.currentTimeMillis();
            }
        }
    }

    private synchronized void onDecoderRecoveryCompleted(
            long generation, long durationMs) {
        if (connectionCoordinator.isCurrent(generation)) {
            if (decoderRecoveryStartedAtMs > 0) {
                awaitingKeyframeDurationMs += Math.max(
                        0, System.currentTimeMillis() - decoderRecoveryStartedAtMs);
            }
            decoderRecoveryStartedAtMs = 0;
        }
    }

    private void onDecoderCodecFailure(long generation, String codec, String message) {
        if (!connectionCoordinator.isCurrent(generation)) {
            return;
        }
        boolean negotiatedV2 = protocolSession.isNegotiatedV2();
        boolean requireFreshConfig =
                DecoderStallRecoveryPolicy.requiresFreshStreamConfigForCodecFailure(
                        negotiatedV2, codec);
        if (!releaseCodecForRecovery(generation, requireFreshConfig)) {
            return;
        }
        streamingGeneration = 0;
        connectionCoordinator.transition(
                generation, ReceiverConnectionState.RECOVERING, "decoderCodecFailure",
                protocolSession.sessionEpoch(), protocolSession.configVersion());
        String fallbackStatus = CodecFallbackStatus.messageForCodecFailure(codec);
        if (fallbackStatus != null) {
            listener.onStatus(this, fallbackStatus);
        }
        if ("hevc".equalsIgnoreCase(codec)) {
            sendJson(LengthPrefixedProtocol.codecFailureJson(codec, message));
        } else {
            sendJson(LengthPrefixedProtocol.decoderResetRequestJson(negotiatedV2));
        }
    }

    private synchronized void onDecoderFrameDropped(
            long generation, AndroidDropReason reason,
            VideoFrameTelemetry telemetry) {
        if (!connectionCoordinator.isCurrent(generation)) {
            return;
        }
        recordDrop(reason, generation, telemetry);
    }

    private synchronized void onDecoderFrameDecoded(long generation) {
        if (!connectionCoordinator.isCurrent(generation)) {
            return;
        }
        decodedFrames++;
    }

    private synchronized void onDecoderFrameRendered(
            long generation, VideoFrameTelemetry telemetry) {
        if (!connectionCoordinator.isCurrent(generation)) {
            return;
        }
        if (!protocolSession.matchesCurrentFrame(telemetry)) {
            return;
        }
        if (streamingGeneration != generation) {
            streamingGeneration = generation;
            long sessionEpoch = protocolSession.sessionEpoch();
            long configVersion = protocolSession.configVersion();
            connectionCoordinator.transition(
                    generation, ReceiverConnectionState.STREAMING, "firstFrameRendered",
                    sessionEpoch, configVersion);
            if (protocolSession.isNegotiatedV2()) {
                sendJson(LengthPrefixedProtocol.firstFrameRenderedJson(
                        sessionEpoch, configVersion, telemetry.frameSequence));
            }
            listener.onStreaming(this, true);
        }
        renderedFrames++;
        long now = System.currentTimeMillis();
        lastFrameRenderedMs = now;
        if (telemetry != null) {
            UdpAudioPlayer activeAudio = udpAudioPlayer;
            if (telemetry.captureMacMs > 0 && activeAudio != null) {
                double renderMonoMs = android.os.SystemClock.elapsedRealtime();
                activeAudio.recordVideoRender(telemetry.captureMacMs, renderMonoMs);
            }
            long frameAgeMs = telemetry.latestFrameAgeMs(now);
            latestFrameAgeMsSum += frameAgeMs;
            latestFrameAgeSamples++;
            frameAgeDistribution.add(frameAgeMs);
            Double stableOffset = stableOffsetOrNull(clockEstimator);
            long endToEndLatencyMs = telemetry.endToEndLatencyMs(now, stableOffset);
            if (endToEndLatencyMs >= 0) {
                this.endToEndLatencyMsSum += endToEndLatencyMs;
                endToEndLatencySamples++;
            }
            long decodeLatencyMs = telemetry.decodeLatencyMs(now, stableOffset);
            if (decodeLatencyMs >= 0) {
                this.decodeLatencyMsSum += decodeLatencyMs;
                decodeLatencySamples++;
            }
        }
        publishStatsIfDue(now);
    }

    private void publishStatsIfDue() {
        publishStatsIfDue(System.currentTimeMillis());
    }

    private void publishStatsSafely() {
        executeTransportEvent(() -> {
            try {
                recoverDecoderIfStalled(System.currentTimeMillis());
                publishStatsIfDue();
            } catch (RuntimeException error) {
                android.util.Log.w("DisplayWeave", "stats publication failed", error);
            }
        });
    }

    private void recoverDecoderIfStalled(long nowMs) {
        long generation = connectionCoordinator.currentGeneration();
        if (!running || surface == null || !connectionCoordinator.isCurrent(generation)
                || !DecoderStallRecoveryPolicy.shouldRecover(
                nowMs, lastVideoReceivedMs, lastFrameRenderedMs, lastDecoderRecoveryMs)) {
            return;
        }
        lastDecoderRecoveryMs = nowMs;
        boolean negotiatedV2 = protocolSession.isNegotiatedV2();
        boolean requireFreshConfig =
                DecoderStallRecoveryPolicy.requiresFreshStreamConfigForStall(negotiatedV2);
        if (!releaseCodecForRecovery(generation, requireFreshConfig)) {
            return;
        }
        streamingGeneration = 0;
        connectionCoordinator.transition(
                generation, ReceiverConnectionState.RECOVERING, "decoderStalled");
        listener.onStatus(this, "检测到画面停滞，正在重建解码器…");
        sendJson(LengthPrefixedProtocol.decoderResetRequestJson(negotiatedV2));
    }

    private synchronized void publishStatsIfDue(long now) {
        long elapsed = now - metricsWindowStartMs;
        if (shouldPublishStats(elapsed)) {
            int receivedFrameCount = receivedFrames;
            int decodedFrameCount = decodedFrames;
            int renderedFrameCount = renderedFrames;
            int submittedFrameCount = submittedToMediaCodecFrames;
            int slotReplaceCount = pendingSlotReplaceCount;
            int chainBreakCount = referenceChainBreakCount;
            int requestedKeyframeCount = keyframeRequestCount;
            int receivedKeyframeCount = keyframeReceivedCount;
            long recoveryDurationMs = awaitingKeyframeDurationMs
                    + referenceChainRecovery.consumeDurationMs(now);
            if (decoderRecoveryStartedAtMs > 0) {
                recoveryDurationMs += Math.max(0, now - decoderRecoveryStartedAtMs);
                decoderRecoveryStartedAtMs = now;
            }
            int renderedFps = (int) Math.round(renderedFrames * 1000.0 / elapsed);
            int decodedFps = (int) Math.round(decodedFrames * 1000.0 / elapsed);
            int receivedFps = (int) Math.round(receivedFrames * 1000.0 / elapsed);
            UdpMediaReceiverSession activeUdp = udpMediaSlot.activeSession();
            if (activeUdp != null) {
                activeUdp.updateTelemetry(lastRttMs, queueDepthAndroid * 8, renderedFps);
            }
            AndroidDropTracker.Snapshot dropSnapshot =
                    androidDropTracker.snapshotAndResetWindow();
            int dropped = (int) Math.min(
                    dropSnapshot.windowDropCount, Integer.MAX_VALUE);
            int latestFrameAgeMs = averageAndResetLatestFrameAge();
            int endToEndLatencyMs = averageAndResetEndToEndLatency();
            int decodeLatencyMs = averageAndResetDecodeLatency();
            MetricDistribution completedFrameAges = frameAgeDistribution;
            frameAgeDistribution = new MetricDistribution(240);
            renderedFrames = 0;
            decodedFrames = 0;
            receivedFrames = 0;
            submittedToMediaCodecFrames = 0;
            pendingSlotReplaceCount = 0;
            referenceChainBreakCount = 0;
            keyframeRequestCount = 0;
            keyframeReceivedCount = 0;
            awaitingKeyframeDurationMs = 0;
            metricsWindowStartMs = now;
            float actualAndroidHz = listener.currentDisplayRefreshRate();
            float requestedSurfaceFps = listener.requestedSurfaceFrameRate();
            String frameRateApplyResult = listener.surfaceFrameRateApplyResult();
            WifiLowLatencyLifecycle.Snapshot wifiLowLatency =
                    listener.wifiLowLatencySnapshot();
            listener.onMetrics(this, new StreamMetrics(
                    receivedFps,
                    renderedFps,
                    decodedFps,
                    lastRttMs,
                    lastInputP50Ms,
                    lastMacCaptureFps,
                    currentStreamConfig.fps,
                    currentStreamConfig.codec,
                    currentStreamConfig.bitrate,
                    dropped,
                    queueDepthAndroid,
                    actualAndroidHz,
                    latestFrameAgeMs,
                    endToEndLatencyMs,
                    decodeLatencyMs,
                    lastMacActualVirtualDisplayRefreshRate,
                    lastMacEncodedFps,
                    lastMacSentFps,
                    lastMacAverageFrameSize,
                    lastMacEncodeLatencyMs,
                    lastMacQueueDepth,
                    lastMacDroppedFrames,
                    lastMacTransport));
            boolean stableClock = clockEstimator.state() == ClockOffsetEstimator.State.STABLE;
            DisplaySpec spec = displaySpec;
            FrameSizeMetrics.Snapshot frameSizes = frameSizeMetrics.snapshot();
            FrameAllocationMetrics.Snapshot frameAllocations =
                    frameAllocationMetrics.snapshotAndResetWindow();
            AndroidPowerMetrics.Snapshot power = powerMetrics.sample();
            DecoderRuntimeInfo runtimeInfo = decoderRuntimeInfo;
            ReceiverStatsSnapshot snapshot = new ReceiverStatsSnapshot(
                    now,
                    spec == null ? "" : spec.deviceModel,
                    lastMacTransport,
                    currentStreamConfig.codec,
                    currentStreamConfig.width,
                    currentStreamConfig.height,
                    lastMacRequestedFps,
                    requestedSurfaceFps,
                    actualAndroidHz,
                    receivedFps,
                    decodedFps,
                    renderedFps,
                    receivedFrameCount,
                    submittedFrameCount,
                    slotReplaceCount,
                    chainBreakCount,
                    recoveryDurationMs,
                    requestedKeyframeCount,
                    receivedKeyframeCount,
                    decodedFrameCount,
                    renderedFrameCount,
                    lastRttMs > 0 ? lastRttMs : null,
                    stableClock ? (double) clockEstimator.offsetMs() : null,
                    stableClock ? (double) clockEstimator.confidenceMs() : null,
                    stableClock ? lastRttMs : null,
                    stableClock ? "stable" : "estimating",
                    completedFrameAges.size() == 0 ? null : (double) latestFrameAgeMs,
                    missingAsNull(completedFrameAges.latest()),
                    missingAsNull(completedFrameAges.p50()),
                    missingAsNull(completedFrameAges.p95()),
                    missingAsNull(completedFrameAges.p99()),
                    stableClock && endToEndLatencyMs > 0 ? (double) endToEndLatencyMs : null,
                    stableClock && decodeLatencyMs > 0 ? (double) decodeLatencyMs : null,
                    queueDepthAndroid,
                    dropped,
                    lastMacPendingEncodes,
                    lastMacTotalPendingWork,
                    lastMacPendingEncodePeak,
                    lastInputP50Ms > 0 ? lastInputP50Ms : null,
                    lastInputP95Ms > 0 ? lastInputP95Ms : null,
                    frameSizes.currentFrameBytes,
                    frameSizes.maxFrameBytesObserved,
                    frameSizes.currentKeyframeBytes,
                    frameSizes.maxKeyframeBytesObserved,
                    frameSizes.oversizeFrameCount,
                    frameSizes.invalidFrameLengthCount,
                    frameAllocations.allocatedFrameBytes,
                    frameAllocations.bufferReuseCount,
                    frameAllocations.bufferPoolMiss,
                    frameAllocations.gcCount,
                    frameAllocations.gcTimeMs,
                    power.thermalStatus,
                    power.powerSaver,
                    power.batteryTemperature,
                    power.batteryLevel,
                    power.charging,
                    runtimeInfo == null ? null : runtimeInfo.decoderName,
                    runtimeInfo == null ? null : runtimeInfo.hardwareAccelerated,
                    runtimeInfo == null ? null : runtimeInfo.softwareOnly,
                    runtimeInfo == null ? null : runtimeInfo.vendor,
                    runtimeInfo == null ? null : runtimeInfo.lowLatencySupported,
                    runtimeInfo == null ? null : runtimeInfo.lowLatencyEnabled,
                    runtimeInfo == null ? null : runtimeInfo.configureSuccess,
                    runtimeInfo == null ? null : runtimeInfo.selectedDecoderMaxFps,
                    runtimeInfo == null ? null : runtimeInfo.fallbackReason,
                    decoderLowLatencyMode.key,
                    frameRateApplyResult,
                    wifiLowLatency == null ? "auto" : wifiLowLatency.mode,
                    wifiLowLatency != null && wifiLowLatency.requested,
                    wifiLowLatency != null && wifiLowLatency.acquired,
                    wifiLowLatency != null && wifiLowLatency.active,
                    wifiLowLatency == null
                            ? "stateUnavailable" : wifiLowLatency.releaseReason,
                    dropSnapshot);
            sendJson(snapshot.toJson());
        }
    }

    static boolean shouldPublishStats(long elapsedMs) {
        return elapsedMs >= 1000;
    }

    static Double stableOffsetOrNull(ClockOffsetEstimator estimator) {
        return estimator.state() == ClockOffsetEstimator.State.STABLE
                ? (double) estimator.offsetMs()
                : null;
    }

    private static Long missingAsNull(long value) {
        return value == MetricDistribution.MISSING_MS ? null : value;
    }

    static final class MacPingMetrics {
        final double inputP50Ms;
        final double inputP95Ms;
        final int requestedFps;

        MacPingMetrics(double inputP50Ms, double inputP95Ms, int requestedFps) {
            this.inputP50Ms = inputP50Ms;
            this.inputP95Ms = inputP95Ms;
            this.requestedFps = requestedFps;
        }

        static MacPingMetrics parse(String json, double previousP50,
                                    double previousP95, int previousRequestedFps) {
            double p50 = number(json, "inputP50Ms", number(json, "inp50", previousP50));
            double p95 = number(json, "inputP95Ms", number(json, "inp95", previousP95));
            int requestedFps = (int) Math.round(number(
                    json, "requestedFps", previousRequestedFps));
            return new MacPingMetrics(p50, p95, requestedFps);
        }

        private static double number(String json, String field, double fallback) {
            String key = "\"" + field + "\":";
            int start = json.indexOf(key);
            if (start < 0) {
                return fallback;
            }
            start += key.length();
            while (start < json.length() && Character.isWhitespace(json.charAt(start))) {
                start++;
            }
            int end = start;
            while (end < json.length()) {
                char c = json.charAt(end);
                if ((c < '0' || c > '9') && c != '-' && c != '+' && c != '.'
                        && c != 'e' && c != 'E') {
                    break;
                }
                end++;
            }
            try {
                if (end == start) {
                    return fallback;
                }
                double parsed = Double.parseDouble(json.substring(start, end));
                return Double.isFinite(parsed) ? parsed : fallback;
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
    }

    private int averageAndResetLatestFrameAge() {
        int average = averageMs(latestFrameAgeMsSum, latestFrameAgeSamples);
        latestFrameAgeMsSum = 0;
        latestFrameAgeSamples = 0;
        return average;
    }

    private int averageAndResetEndToEndLatency() {
        int average = averageMs(endToEndLatencyMsSum, endToEndLatencySamples);
        endToEndLatencyMsSum = 0;
        endToEndLatencySamples = 0;
        return average;
    }

    private int averageAndResetDecodeLatency() {
        int average = averageMs(decodeLatencyMsSum, decodeLatencySamples);
        decodeLatencyMsSum = 0;
        decodeLatencySamples = 0;
        return average;
    }

    private static int averageMs(long sum, int samples) {
        if (samples <= 0) {
            return 0;
        }
        return (int) Math.round(sum / (double) samples);
    }

    @Override
    public void onNsdStatus(String status) {
        if (!running) {
            return;
        }
        listener.onStatus(this, status);
    }

    static final class UdpMediaLifecycleSlot {
        private boolean running;
        private UdpMediaReceiverSession session;
        private UdpAudioPlayer audioPlayer;
        private long frameSequenceOffset;
        private Long lastCursorSequence;
        private int pendingFrameDeliveries;
        private int deliveryEpoch;
        private static final int MAX_PENDING_FRAME_DELIVERIES = 2;
        private final UdpMediaBacklogPolicy frameBacklog =
                new UdpMediaBacklogPolicy(MAX_PENDING_FRAME_DELIVERIES);
        private boolean awaitingKeyframeAfterDrop;

        synchronized void markStarted() {
            running = true;
        }

        UdpMediaReceiverSession configure(
                long generation, UdpMediaProtocol.ConfigMessage config, String host,
                UdpMediaReceiverSession.Listener listener, BooleanSupplier identityCheck)
                throws java.io.IOException {
            synchronized (this) {
                if (!running || !identityCheck.getAsBoolean()) return null;
                if (session != null && session.matchesConfiguration(generation, config)) {
                    // A duplicate control must preserve packet counters, replay state,
                    // and the socket; restarting here would reuse AES-GCM nonces.
                    return session.isActive() ? session : null;
                }
            }
            UdpMediaReceiverSession candidate = UdpMediaReceiverSession.start(
                    generation, config, host, listener);
            return adopt(candidate, null, identityCheck) ? candidate : null;
        }

        synchronized boolean matchesConfiguration(long generation, UdpMediaProtocol.ConfigMessage config) {
            return running && session != null && session.isActive()
                    && session.matchesConfiguration(generation, config);
        }

        enum FrameDispatch { DISPATCHED, DROPPED, DROPPED_NEEDS_KEYFRAME, CLOSED }

        FrameDispatch dispatchFrame(java.util.concurrent.Executor executor, long generation,
                                    UdpMediaProtocol.ConfigMessage config, boolean isKeyframe,
                                    Runnable work) {
            return dispatchFrame(executor, generation, config, isKeyframe, System.nanoTime(), work);
        }

        /**
         * A momentary decoder backlog drops frames and asks once for a keyframe;
         * predictive frames wait for it. Only a backlog that does not drain within
         * the sustained window closes UDP so the sender's silence deadline restores TCP.
         */
        FrameDispatch dispatchFrame(java.util.concurrent.Executor executor, long generation,
                                    UdpMediaProtocol.ConfigMessage config, boolean isKeyframe,
                                    long nowNs, Runnable work) {
            UdpMediaReceiverSession owner;
            final int epoch;
            synchronized (this) {
                if (!matchesConfiguration(generation, config)) return FrameDispatch.CLOSED;
                owner = session;
                switch (frameBacklog.evaluate(pendingFrameDeliveries, nowNs)) {
                    case RETIRE:
                        owner.close();
                        return FrameDispatch.CLOSED;
                    case DROP:
                        if (awaitingKeyframeAfterDrop) return FrameDispatch.DROPPED;
                        awaitingKeyframeAfterDrop = true;
                        return FrameDispatch.DROPPED_NEEDS_KEYFRAME;
                    default:
                        if (awaitingKeyframeAfterDrop && !isKeyframe) return FrameDispatch.DROPPED;
                        awaitingKeyframeAfterDrop = false;
                }
                pendingFrameDeliveries++;
                epoch = deliveryEpoch;
            }
            try {
                executor.execute(() -> {
                    try {
                        if (matchesConfiguration(generation, config)) work.run();
                    } finally {
                        synchronized (UdpMediaLifecycleSlot.this) {
                            if (deliveryEpoch == epoch) pendingFrameDeliveries--;
                        }
                    }
                });
                return FrameDispatch.DISPATCHED;
            } catch (java.util.concurrent.RejectedExecutionException rejected) {
                synchronized (this) {
                    if (deliveryEpoch == epoch) pendingFrameDeliveries--;
                }
                owner.close();
                return FrameDispatch.CLOSED;
            }
        }

        /** Drops in-flight hand-offs so a replacement session does not inherit them. */
        private void resetDeliveryAccounting() {
            pendingFrameDeliveries = 0;
            deliveryEpoch++;
            frameBacklog.reset();
            awaitingKeyframeAfterDrop = false;
        }

        void markStoppedAndClose() {
            UdpMediaReceiverSession activeSession;
            UdpAudioPlayer activeAudio;
            synchronized (this) {
                running = false;
                activeSession = session;
                session = null;
                activeAudio = audioPlayer;
                audioPlayer = null;
                frameSequenceOffset = 0;
                lastCursorSequence = null;
                resetDeliveryAccounting();
            }
            closeQuietly(activeSession, activeAudio);
        }

        boolean adopt(
                UdpMediaReceiverSession candidateSession,
                UdpAudioPlayer candidateAudio,
                BooleanSupplier identityCheck) {
            UdpMediaReceiverSession displacedSession = null;
            UdpAudioPlayer displacedAudio = null;
            boolean adopted;
            synchronized (this) {
                adopted = running
                        && candidateSession != null
                        && identityCheck != null
                        && identityCheck.getAsBoolean();
                if (adopted) {
                    displacedSession = session;
                    displacedAudio = audioPlayer;
                    session = candidateSession;
                    audioPlayer = candidateAudio;
                    lastCursorSequence = null;
                    resetDeliveryAccounting();
                }
            }
            closeQuietly(displacedSession, displacedAudio);
            if (!adopted) {
                closeQuietly(candidateSession, candidateAudio);
            }
            return adopted;
        }

        void stop() {
            UdpMediaReceiverSession activeSession;
            UdpAudioPlayer activeAudio;
            synchronized (this) {
                activeSession = session;
                session = null;
                activeAudio = audioPlayer;
                audioPlayer = null;
                frameSequenceOffset = 0;
                lastCursorSequence = null;
                resetDeliveryAccounting();
            }
            closeQuietly(activeSession, activeAudio);
        }

        boolean stopIfEpochMismatch(long expectedSessionEpoch) {
            UdpMediaReceiverSession activeSession = null;
            UdpAudioPlayer activeAudio = null;
            synchronized (this) {
                if (session != null && session.sessionEpoch != expectedSessionEpoch) {
                    activeSession = session;
                    session = null;
                    activeAudio = audioPlayer;
                    audioPlayer = null;
                    frameSequenceOffset = 0;
                    lastCursorSequence = null;
                    resetDeliveryAccounting();
                }
            }
            closeQuietly(activeSession, activeAudio);
            return activeSession != null || activeAudio != null;
        }

        synchronized UdpMediaReceiverSession activeSession() {
            return session;
        }

        synchronized boolean hasActiveResources() {
            return session != null || audioPlayer != null;
        }

        synchronized boolean shouldDeliverAudio(
                UdpAudioPlayer ownerAudio, BooleanSupplier identityCheck) {
            return running
                    && ownerAudio != null
                    && audioPlayer == ownerAudio
                    && identityCheck != null
                    && identityCheck.getAsBoolean();
        }

        synchronized boolean acceptCursorSequence(
                long sequence, BooleanSupplier identityCheck) {
            if (!running || identityCheck == null || !identityCheck.getAsBoolean()) {
                return false;
            }
            if (lastCursorSequence != null
                    && Long.compareUnsigned(sequence, lastCursorSequence) <= 0) {
                return false;
            }
            lastCursorSequence = sequence;
            return true;
        }

        synchronized Long nextFrameSequence(long frameId, long lastSeq) {
            if (!running) {
                return null;
            }
            long candidateSeq = frameId + frameSequenceOffset;
            if (candidateSeq <= lastSeq) {
                frameSequenceOffset = (lastSeq - frameId) + 1L;
                candidateSeq = frameId + frameSequenceOffset;
            }
            return candidateSeq;
        }

        private static void closeQuietly(
                UdpMediaReceiverSession sessionToClose,
                UdpAudioPlayer audioToClose) {
            if (sessionToClose != null) {
                sessionToClose.close();
            }
            if (audioToClose != null) {
                audioToClose.close();
            }
        }
    }
}
