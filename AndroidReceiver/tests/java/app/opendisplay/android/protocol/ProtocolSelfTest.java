package app.opendisplay.android.protocol;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;

import app.opendisplay.android.ControlMessageWriter;
import app.opendisplay.android.ReceiverStatsSnapshot;
import app.opendisplay.android.AndroidDropReason;
import app.opendisplay.android.AndroidDropTracker;
import app.opendisplay.android.ScrollGestureTracker;
import app.opendisplay.android.TouchGestureCoordinator;
import app.opendisplay.android.TouchEventMapper;
import app.opendisplay.android.UdpMediaReceiverSession;

public final class ProtocolSelfTest {
    public static void main(String[] args) throws Exception {
        WireContractSelfTest.run();
        testLengthPrefixedRoundTrip();
        testNegotiatedFrameSizeLimits();
        testJsonClassification();
        testHelloJsonIncludesDisplayCapabilities();
        testHelloJsonAdvertisesNegotiatedProtocolV2();
        testBinaryFrameHeaderV2RoundTrip();
        testBinaryFrameHeaderV2RejectsMalformedInput();
        testBinaryFrameHeaderV2LegacyFallback();
        testStreamConfigJson();
        testProtocolV2ProgressMessages();
        testDecoderResetRequestPreservesLegacyAndRequestsFreshV2Config();
        testGoodbyeJson();
        testReceiverStatsJsonUsesCanonicalFieldsAndNulls();
        testStatsJsonRejectsNonFiniteNumbers();
        testAnnexBTelemetryAndNalus();
        testAnnexBSinglePassSummaryUsesPayloadRanges();
        testAnnexBFindsHevcParameterSets();
        testSpsParser();
        testSpsParserRejectsMalformedInput();
        testMacCursorControlMessage();
        testTouchPointerIndexIsSafe();
        testScrollJson();
        testScrollGestureTrackerProducesPixelDeltas();
        testTouchGestureCoordinatorDefersTapUntilGestureIsKnown();
        testTouchGestureCoordinatorCancelsPendingTapForScroll();
        testControlMessageWriterDoesNotWriteOnCallerThread();
        testUdpMediaHeaderAndKeyDerivation();
        testUdpSharedGoldenVectors();
        testUdpMediaFecReassemblyAndJitterBuffer();
        testUdpMediaMultiBlockParityBeforeDataAndRollover();
        testUdpReassemblerKeepsInWindowPredecessor();
        testUdpSingleBlockParityCompletesFrame();
        testUdpMediaJitterGapDropsPFramesAndArrivalEstimator();
        testUdpMediaReceiverSessionLoopback();
        testUdpCursorAndAudioCodecsAndSessionLoopback();
        testAndroidStylusInputTranslation();
        testAndroidDesktopInputTranslation();
        System.out.println("ProtocolSelfTest PASS");
    }

    private static void testLengthPrefixedRoundTrip() throws Exception {
        byte[] encoded = LengthPrefixedProtocol.encode("hello".getBytes("UTF-8"));
        byte[] decoded = LengthPrefixedProtocol.read(new ByteArrayInputStream(encoded));
        assertEquals("hello", new String(decoded, "UTF-8"));
    }

    private static void testNegotiatedFrameSizeLimits() throws Exception {
        int largerThanLegacy = LengthPrefixedProtocol.LEGACY_MAX_FRAME_BYTES + 1;
        byte[] payload = new byte[largerThanLegacy];
        byte[] framed = LengthPrefixedProtocol.encode(payload);

        assertFrameLengthFailure(
                framed,
                LengthPrefixedProtocol.LEGACY_MAX_FRAME_BYTES,
                LengthPrefixedProtocol.FrameLengthFailure.OVERSIZE);
        assertEquals(largerThanLegacy,
                LengthPrefixedProtocol.read(
                        new ByteArrayInputStream(framed),
                        LengthPrefixedProtocol.V2_DEFAULT_MAX_FRAME_BYTES).length);

        assertFrameLengthFailure(
                lengthHeader(LengthPrefixedProtocol.V2_DEFAULT_MAX_FRAME_BYTES + 1),
                LengthPrefixedProtocol.V2_DEFAULT_MAX_FRAME_BYTES,
                LengthPrefixedProtocol.FrameLengthFailure.OVERSIZE);
        assertFrameLengthFailure(
                lengthHeader(LengthPrefixedProtocol.ABSOLUTE_MAX_FRAME_BYTES + 1),
                LengthPrefixedProtocol.ABSOLUTE_MAX_FRAME_BYTES,
                LengthPrefixedProtocol.FrameLengthFailure.ABSOLUTE_LIMIT);
        assertFrameLengthFailure(
                lengthHeader(0),
                LengthPrefixedProtocol.V2_DEFAULT_MAX_FRAME_BYTES,
                LengthPrefixedProtocol.FrameLengthFailure.INVALID_LENGTH);
        assertEquals(LengthPrefixedProtocol.LEGACY_MAX_FRAME_BYTES,
                LengthPrefixedProtocol.streamConfigFrameLimit(
                        "{\"type\":\"streamConfig\"}".getBytes("UTF-8")));
        assertEquals(LengthPrefixedProtocol.V2_DEFAULT_MAX_FRAME_BYTES,
                LengthPrefixedProtocol.streamConfigFrameLimit(
                        ("{\"type\":\"streamConfig\",\"protocolVersion\":2,"
                                + "\"maxFrameBytes\":8388608}").getBytes("UTF-8")));
        assertEquals(-1, LengthPrefixedProtocol.streamConfigFrameLimit(
                "{\"type\":\"ping\"}".getBytes("UTF-8")));
    }

    private static void testJsonClassification() {
        assertTrue(LengthPrefixedProtocol.isPureJsonControl("{\"type\":\"ping\"}".getBytes()));
        assertFalse(LengthPrefixedProtocol.isPureJsonControl(new byte[] {'{', 0, 0, 0, 1, 0x65}));
    }

    private static void testHelloJsonIncludesDisplayCapabilities() {
        String json = LengthPrefixedProtocol.helloJson(
                2560,
                1600,
                2.0,
                120,
                120,
                new String[] {"hevc", "h264"},
                "hevc",
                "Android Tablet",
                35,
                "wifi",
                "Android",
                "install-1");
        assertContains(json, "\"type\":\"hello\"");
        assertContains(json, "\"pixelsWide\":2560");
        assertContains(json, "\"pixelsHigh\":1600");
        assertContains(json, "\"scale\":2.000");
        assertContains(json, "\"refreshRate\":120");
        assertContains(json, "\"maxFps\":120");
        assertContains(json, "\"supportedCodecs\":[\"hevc\",\"h264\"]");
        assertContains(json, "\"preferredCodec\":\"hevc\"");
        assertContains(json, "\"deviceModel\":\"Android Tablet\"");
        assertContains(json, "\"androidSdk\":35");
        assertContains(json, "\"transport\":\"wifi\"");
        assertContains(json, "\"device\":\"Android\"");
        assertContains(json, "\"id\":\"install-1\"");
    }

    private static void testHelloJsonAdvertisesNegotiatedProtocolV2() {
        String wifiJson = LengthPrefixedProtocol.helloJson(
                2560, 1600, 2.0, 120, 120,
                new String[] {"hevc", "h264"}, "hevc", "Android Tablet", 35,
                "wifi", "Android", "install-1");
        assertContains(wifiJson, "\"protocolVersion\":2");
        assertContains(wifiJson, "\"maxFrameBytes\":8388608");
        assertContains(wifiJson, "\"panel\":{\"pixelsWide\":2560,\"pixelsHigh\":1600,\"scale\":2.000}");
        assertContains(wifiJson, "\"inputCaps\":[\"pencil-v1\"]");
        assertContains(wifiJson, "\"capabilities\":[\"streamConfigAck\",\"decoderReady\","
                + "\"firstFrameRendered\",\"sessionEpoch\",\"configVersion\","
                + "\"frameSequence\",\"maxFrameBytes\",\"binaryFrameHeaderV2\","
                + "\"udpMediaV1\",\"udpCursorV1\",\"udpAudioV1\",\"tcpAudioV1\"]");

        int[] mm = LengthPrefixedProtocol.computePhysicalMillimeters(2560, 1600, 254.0, 254.0);
        assertTrue(mm != null);
        assertEquals(256, mm[0]);
        assertEquals(160, mm[1]);
        assertEquals(null, LengthPrefixedProtocol.computePhysicalMillimeters(2560, 1600, 49.9, 254.0));
        assertEquals(null, LengthPrefixedProtocol.computePhysicalMillimeters(2560, 1600, 254.0, 1000.1));
        assertEquals(null, LengthPrefixedProtocol.computePhysicalMillimeters(2560, 1600, Double.NaN, 254.0));
        assertEquals(null, LengthPrefixedProtocol.computePhysicalMillimeters(2560, 1600, Double.POSITIVE_INFINITY, 254.0));

        String encryptedWifiJson = LengthPrefixedProtocol.helloJson(
                2560, 1600, 2.0, 120, 120,
                new String[] {"hevc", "h264"}, "hevc", "Android Tablet", 35,
                "wifi", "Android", "install-1", mm[0], mm[1], true);
        assertContains(encryptedWifiJson,
                "\"panel\":{\"pixelsWide\":2560,\"pixelsHigh\":1600,\"scale\":2.000,"
                        + "\"millimetersWide\":256,\"millimetersHigh\":160}");
        assertContains(encryptedWifiJson,
                "\"inputCaps\":[\"pencil-v1\",\"pencil-v2\",\"mac-input-v1\"]");

        String opusP3WifiJson = LengthPrefixedProtocol.helloJson(
                2560, 1600, 2.0, 120, 120,
                new String[] {"hevc", "h264"}, "hevc", "Android Tablet", 35,
                "wifi", "Android", "install-1", mm[0], mm[1], true, true, true);
        assertContains(opusP3WifiJson, "\"audioOpusV1\"");
        assertContains(opusP3WifiJson, "\"displayP3\"");
        assertContains(opusP3WifiJson, "\"tcpAudioV1\"");

        String usbJson = LengthPrefixedProtocol.helloJson(
                2560, 1600, 2.0, 120, 120,
                new String[] {"hevc", "h264"}, "hevc", "Android Tablet", 35,
                "usb", "Android", "install-1");
        assertContains(usbJson, "\"capabilities\":[\"streamConfigAck\",\"decoderReady\","
                + "\"firstFrameRendered\",\"sessionEpoch\",\"configVersion\","
                + "\"frameSequence\",\"maxFrameBytes\",\"binaryFrameHeaderV2\",\"tcpAudioV1\"]");
        assertFalse(usbJson.contains("\"udpMediaV1\""));
        assertFalse(usbJson.contains("\"udpCursorV1\""));
        assertFalse(usbJson.contains("\"udpAudioV1\""));

        String usbOpusP3Json = LengthPrefixedProtocol.helloJson(
                2560, 1600, 2.0, 120, 120,
                new String[] {"hevc", "h264"}, "hevc", "Android Tablet", 35,
                "usb", "Android", "install-1", null, null, false, true, true);
        assertContains(usbOpusP3Json, "\"tcpAudioV1\"");
        assertContains(usbOpusP3Json, "\"audioOpusV1\"");
        assertContains(usbOpusP3Json, "\"displayP3\"");
    }

    private static void testBinaryFrameHeaderV2RoundTrip() throws Exception {
        byte[] payload = new byte[] {0, 0, 0, 1, 0x65, 1, 2, 3};
        int flags = BinaryFrameHeaderV2.FLAG_KEYFRAME
                | BinaryFrameHeaderV2.FLAG_CODEC_CONFIG
                | BinaryFrameHeaderV2.FLAG_H264;
        byte[] encoded = BinaryFrameHeaderV2.encode(
                flags, 8, 12, 44, 1_000, 1_010, payload);
        BinaryFrameHeaderV2.Parsed parsed = BinaryFrameHeaderV2.parse(encoded);
        assertTrue(parsed.frame == encoded);
        assertEquals(BinaryFrameHeaderV2.HEADER_BYTES, parsed.payloadOffset);
        assertEquals(payload.length, parsed.payloadLength);
        assertEquals(8L, parsed.sessionEpoch);
        assertEquals(12L, parsed.configVersion);
        assertEquals(44L, parsed.frameSequence);
        assertEquals(1_000L, parsed.captureTimestampMs);
        assertEquals(1_010L, parsed.sendTimestampMs);
        assertTrue(parsed.isKeyframe());
        assertTrue(parsed.hasCodecConfig());
        assertTrue(parsed.isH264());
        assertFalse(parsed.isHevc());
        for (int i = 0; i < payload.length; i++) {
            assertEquals(payload[i], encoded[parsed.payloadOffset + i]);
        }
    }

    private static void testBinaryFrameHeaderV2RejectsMalformedInput() throws Exception {
        byte[] payload = new byte[] {0, 0, 0, 1, 0x26};
        byte[] valid = BinaryFrameHeaderV2.encode(
                BinaryFrameHeaderV2.FLAG_KEYFRAME | BinaryFrameHeaderV2.FLAG_HEVC,
                1, 1, 1, 10, 20, payload);

        byte[] unknownVersion = valid.clone();
        unknownVersion[4] = 3;
        assertBinaryFailure(unknownVersion, BinaryFrameHeaderV2.Failure.UNKNOWN_VERSION);

        byte[] invalidHeaderLength = valid.clone();
        invalidHeaderLength[6] = 0;
        invalidHeaderLength[7] = 48;
        assertBinaryFailure(
                invalidHeaderLength, BinaryFrameHeaderV2.Failure.INVALID_HEADER_LENGTH);

        byte[] conflictingCodecFlags = valid.clone();
        conflictingCodecFlags[5] |= BinaryFrameHeaderV2.FLAG_H264;
        assertBinaryFailure(conflictingCodecFlags, BinaryFrameHeaderV2.Failure.INVALID_FLAGS);

        byte[] invalidPayloadLength = valid.clone();
        ByteBuffer.wrap(invalidPayloadLength)
                .order(ByteOrder.BIG_ENDIAN)
                .putInt(48, payload.length + 1);
        assertBinaryFailure(
                invalidPayloadLength, BinaryFrameHeaderV2.Failure.INVALID_PAYLOAD_LENGTH);

        byte[] oversize = java.util.Arrays.copyOf(
                valid,
                BinaryFrameHeaderV2.HEADER_BYTES
                        + LengthPrefixedProtocol.ABSOLUTE_MAX_FRAME_BYTES + 1);
        ByteBuffer.wrap(oversize)
                .order(ByteOrder.BIG_ENDIAN)
                .putInt(48, LengthPrefixedProtocol.ABSOLUTE_MAX_FRAME_BYTES + 1);
        assertBinaryFailure(oversize, BinaryFrameHeaderV2.Failure.OVERSIZE_PAYLOAD);

        assertBinaryFailure(
                java.util.Arrays.copyOf(valid, 20),
                BinaryFrameHeaderV2.Failure.TRUNCATED_HEADER);
    }

    private static void testBinaryFrameHeaderV2LegacyFallback() {
        byte[] legacy = "{\"cap\":10,\"snd\":20}\u0000\u0000\u0000\u0001e"
                .getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        assertFalse(BinaryFrameHeaderV2.looksLikeBinary(legacy));
        assertTrue(AnnexB.firstStartCode(legacy) > 0);
    }

    private static void assertBinaryFailure(
            byte[] frame, BinaryFrameHeaderV2.Failure expected) throws Exception {
        try {
            BinaryFrameHeaderV2.parse(frame);
            throw new AssertionError("expected binary header failure " + expected);
        } catch (BinaryFrameHeaderV2.ParseException error) {
            assertEquals(expected.name(), error.failure.name());
        }
    }

    private static void testProtocolV2ProgressMessages() {
        String ack = LengthPrefixedProtocol.streamConfigAckJson(
                8, 12, true, "hevc", 120, 2560, 1600, true);
        assertContains(ack, "\"type\":\"streamConfigAck\"");
        assertContains(ack, "\"sessionEpoch\":8");
        assertContains(ack, "\"configVersion\":12");
        assertContains(ack, "\"accepted\":true");
        assertContains(ack, "\"surfaceValid\":true");

        String ready = LengthPrefixedProtocol.decoderReadyJson(
                8, 12, "hevc", "c2.vendor.hevc.decoder", true,
                false, true, true, true, true, 90, "");
        assertContains(ready, "\"type\":\"decoderReady\"");
        assertContains(ready, "\"decoderName\":\"c2.vendor.hevc.decoder\"");
        assertContains(ready, "\"hardwareAccelerated\":true");
        assertContains(ready, "\"vendor\":true");
        assertContains(ready, "\"lowLatencySupported\":true");
        assertContains(ready, "\"lowLatencyEnabled\":true");
        assertContains(ready, "\"configureSuccess\":true");
        assertContains(ready, "\"selectedDecoderMaxFps\":90");

        String first = LengthPrefixedProtocol.firstFrameRenderedJson(8, 12, 41);
        assertContains(first, "\"type\":\"firstFrameRendered\"");
        assertContains(first, "\"frameSequence\":41");

        String state = LengthPrefixedProtocol.connectionStateJson(
                "WAITING_FIRST_FRAME", "decoderReady", 1234, 3, 8, 12);
        assertContains(state, "\"type\":\"connectionState\"");
        assertContains(state, "\"state\":\"waitingFirstFrame\"");
        assertContains(state, "\"reason\":\"decoderReady\"");
        assertContains(state, "\"enteredAt\":1234");
        assertContains(state, "\"generation\":3");
    }

    private static byte[] lengthHeader(int length) {
        return ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(length).array();
    }

    private static void assertFrameLengthFailure(
            byte[] framed, int maximum, LengthPrefixedProtocol.FrameLengthFailure expected)
            throws Exception {
        try {
            LengthPrefixedProtocol.read(new ByteArrayInputStream(framed), maximum);
            throw new AssertionError("expected frame length failure " + expected);
        } catch (LengthPrefixedProtocol.FrameLengthException error) {
            assertEquals(expected.name(), error.failure.name());
            assertEquals(maximum, error.maximumBytes);
        } catch (IOException error) {
            throw new AssertionError("expected typed frame length failure", error);
        }
    }

    private static void testDecoderResetRequestPreservesLegacyAndRequestsFreshV2Config() {
        assertEquals("{\"type\":\"kf\"}",
                LengthPrefixedProtocol.decoderResetRequestJson(false));
        String negotiated = LengthPrefixedProtocol.decoderResetRequestJson(true);
        assertContains(negotiated, "\"type\":\"kf\"");
        assertContains(negotiated, "\"reason\":\"decoderReset\"");
        assertContains(negotiated, "\"streamConfigRequired\":true");
    }

    private static void testAnnexBSinglePassSummaryUsesPayloadRanges() {
        byte[] prefixed = new byte[] {
                '{', '}',
                0, 0, 0, 1, 0x67, 1, 2,
                0, 0, 0, 1, 0x68, 3,
                0, 0, 0, 1, 0x65, 4, 5
        };
        int offset = AnnexB.firstStartCode(prefixed);
        AnnexB.NalSummary summary = AnnexB.scan(
                prefixed, offset, prefixed.length - offset,
                false, -1, 7, 8, 5);
        assertTrue(summary.hasNalUnits);
        assertTrue(summary.hasCodecConfig());
        assertTrue(summary.isKeyframe);
        assertEquals(3, summary.nalUnitCount);
        assertTrue(summary.source == prefixed);
        assertEquals(0x67, Byte.toUnsignedInt(summary.copySps()[0]));
        assertEquals(0x68, Byte.toUnsignedInt(summary.copyPps()[0]));
    }

    private static void testStreamConfigJson() {
        String json = LengthPrefixedProtocol.streamConfigJson(
                "hevc",
                120,
                2560,
                1600,
                60_000_000,
                "main",
                "wifi");
        assertContains(json, "\"type\":\"streamConfig\"");
        assertContains(json, "\"codec\":\"hevc\"");
        assertContains(json, "\"fps\":120");
        assertContains(json, "\"width\":2560");
        assertContains(json, "\"height\":1600");
        assertContains(json, "\"bitrate\":60000000");
        assertContains(json, "\"profile\":\"main\"");
        assertContains(json, "\"transport\":\"wifi\"");
    }

    private static void testGoodbyeJson() {
        assertEquals("{\"type\":\"goodbye\"}", LengthPrefixedProtocol.goodbyeJson());
    }

    private static void testReceiverStatsJsonUsesCanonicalFieldsAndNulls() {
        AndroidDropTracker dropTracker = new AndroidDropTracker();
        dropTracker.record(AndroidDropReason.DECODER_INPUT_UNAVAILABLE,
                new AndroidDropTracker.Context(
                        3, 8, 12, 44, "hevc", "wifi"));
        ReceiverStatsSnapshot snapshot = new ReceiverStatsSnapshot(
                1234L, "Pixel \"Tablet\"\\Pro", "usb", "hevc",
                2560, 1600, 120, 120.0, 119.88,
                118, 117, 116,
                120, 119, 2, 1, 24, 1, 2, 118, 117,
                null,
                null, null, null, "estimating",
                8.25, 9L, 6L, 14L, 20L,
                null, null, 1, 2, 3, 5, 4, 3.5, 7.5,
                2048, 4096, 3072, 6144, 2, 3,
                8192, 4, 5, 6, 7,
                2, true, 36.5, 77, false,
                "c2.vendor.hevc.decoder", true, false, true,
                true, true, true, 90, "", "auto",
                "applied:streamConfig:window=120Hz,surface=onlyIfSeamless",
                "auto", true, true, true, "",
                dropTracker.snapshotAndResetWindow());
        String json = snapshot.toJson();
        assertContains(json, "\"type\":\"stats\"");
        assertContains(json, "\"timestamp\":1234");
        assertContains(json, "\"deviceModel\":\"Pixel \\\"Tablet\\\"\\\\Pro\"");
        assertContains(json, "\"actualAndroidDisplayRefreshRate\":119.88");
        assertContains(json, "\"requestedSurfaceFrameRate\":120.0");
        assertContains(json, "\"clockOffsetMs\":null");
        assertContains(json, "\"rttMs\":null");
        assertContains(json, "\"offsetConfidenceMs\":null");
        assertContains(json, "\"estimatedE2ELatencyMs\":null");
        assertContains(json, "\"sendToRenderEstimatedMs\":null");
        assertContains(json, "\"inputP95Ms\":7.5");
        assertContains(json, "\"pendingEncodesMac\":3");
        assertContains(json, "\"totalPendingWorkMac\":5");
        assertContains(json, "\"pendingEncodePeak\":4");
        assertContains(json, "\"receivedFrames\":120");
        assertContains(json, "\"submittedToMediaCodecFrames\":119");
        assertContains(json, "\"pendingSlotReplaceCount\":2");
        assertContains(json, "\"referenceChainBreakCount\":1");
        assertContains(json, "\"awaitingKeyframeDurationMs\":24");
        assertContains(json, "\"keyframeRequestCount\":1");
        assertContains(json, "\"keyframeReceivedCount\":2");
        assertContains(json, "\"decodedFrames\":118");
        assertContains(json, "\"renderedFrames\":117");
        assertContains(json, "\"currentFrameBytes\":2048");
        assertContains(json, "\"maxFrameBytesObserved\":4096");
        assertContains(json, "\"currentKeyframeBytes\":3072");
        assertContains(json, "\"maxKeyframeBytesObserved\":6144");
        assertContains(json, "\"oversizeFrameCount\":2");
        assertContains(json, "\"invalidFrameLengthCount\":3");
        assertContains(json, "\"allocatedFrameBytes\":8192");
        assertContains(json, "\"bufferReuseCount\":4");
        assertContains(json, "\"bufferPoolMiss\":5");
        assertContains(json, "\"gcCount\":6");
        assertContains(json, "\"gcTimeMs\":7");
        assertContains(json, "\"thermalStatus\":2");
        assertContains(json, "\"powerSaver\":true");
        assertContains(json, "\"batteryTemperature\":36.5");
        assertContains(json, "\"batteryLevel\":77");
        assertContains(json, "\"charging\":false");
        assertContains(json, "\"decoderName\":\"c2.vendor.hevc.decoder\"");
        assertContains(json, "\"selectedDecoderMaxFps\":90");
        assertContains(json, "\"hardwareAccelerated\":true");
        assertContains(json, "\"lowLatencyEnabled\":true");
        assertContains(json, "\"decoderConfigureSuccess\":true");
        assertContains(json, "\"decoderLowLatencyMode\":\"auto\"");
        assertContains(json, "\"frameRateApplyResult\":\"applied:streamConfig");
        assertContains(json, "\"wifiLowLatencyMode\":\"auto\"");
        assertContains(json, "\"wifiLowLatencyRequested\":true");
        assertContains(json, "\"wifiLowLatencyAcquired\":true");
        assertContains(json, "\"wifiLowLatencyActive\":true");
        assertContains(json, "\"androidDropCountsWindow\":{"
                + "\"decoderInputUnavailable\":1}");
        assertContains(json, "\"androidCongestionDrops\":1");
        assertContains(json, "\"androidLastDrop\":{"
                + "\"reason\":\"decoderInputUnavailable\"");
        assertContains(json, "\"frameSequence\":44");
        assertFalse(json.contains("\"null\""));
    }

    private static void testStatsJsonRejectsNonFiniteNumbers() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("nan", Double.NaN);
        values.put("positiveInfinity", Double.POSITIVE_INFINITY);
        values.put("negativeInfinity", Float.NEGATIVE_INFINITY);
        String json = LengthPrefixedProtocol.statsJson(values);
        assertContains(json, "\"nan\":null");
        assertContains(json, "\"positiveInfinity\":null");
        assertContains(json, "\"negativeInfinity\":null");
        assertFalse(json.contains(":NaN"));
        assertFalse(json.contains(":Infinity"));
        assertFalse(json.contains(":-Infinity"));
    }

    private static void testAnnexBTelemetryAndNalus() throws Exception {
        byte[] prefix = "{\"cap\":1,\"snd\":2}".getBytes("UTF-8");
        byte[] frame = concat(prefix, new byte[] {0, 0, 0, 1, 0x67, 1, 2},
                new byte[] {0, 0, 0, 1, 0x68, 3, 4});
        assertEquals("{\"cap\":1,\"snd\":2}", AnnexB.telemetryPrefix(frame));
        assertEquals(2, AnnexB.nalUnits(frame).size());
        assertEquals(7, AnnexB.findNalUnit(frame, 7)[0] & 0x1F);
    }

    private static void testAnnexBFindsHevcParameterSets() throws Exception {
        byte[] prefix = "{\"cap\":1,\"snd\":2}".getBytes("UTF-8");
        byte[] frame = concat(prefix,
                new byte[] {0, 0, 0, 1, (byte) (32 << 1), 1},
                new byte[] {0, 0, 0, 1, (byte) (33 << 1), 1},
                new byte[] {0, 0, 0, 1, (byte) (34 << 1), 1},
                new byte[] {0, 0, 0, 1, (byte) (19 << 1), 1});
        assertEquals(32, (AnnexB.findNalUnit(frame, 32, true)[0] >> 1) & 0x3F);
        assertEquals(33, (AnnexB.findNalUnit(frame, 33, true)[0] >> 1) & 0x3F);
        assertEquals(34, (AnnexB.findNalUnit(frame, 34, true)[0] >> 1) & 0x3F);
    }

    private static void testSpsParser() {
        byte[] sps = buildBaselineSps(1280, 720);
        SpsParser.Size size = SpsParser.parseDimensions(sps);
        assertEquals(1280, size.width);
        assertEquals(720, size.height);
    }

    private static void testSpsParserRejectsMalformedInput() {
        assertSpsParseFailure(new byte[] {0x67, 66, 0, 30});
        assertSpsParseFailure(new byte[] {
                0x67, 66, 0, 30, 0, 0, 0, 0, (byte) 0x80
        });
    }

    private static void assertSpsParseFailure(byte[] sps) {
        try {
            SpsParser.parseDimensions(sps);
            throw new AssertionError("expected controlled SPS parse failure");
        } catch (SpsParser.SpsParseException expected) {
            assertTrue(expected.getMessage() != null && !expected.getMessage().isEmpty());
        }
    }

    private static void testMacCursorControlMessage() {
        MacControlMessage cursor = MacControlMessage.parse(
                "{\"type\":\"cursor\",\"x\":0.2500,\"y\":0.7500,\"v\":1}");
        assertEquals("cursor", cursor.type);
        assertEquals(0.25, cursor.x);
        assertEquals(0.75, cursor.y);
        assertTrue(cursor.visible);

        MacControlMessage image = MacControlMessage.parse(
                "{\"type\":\"cursorImg\",\"nw\":0.01000,\"nh\":0.02000,\"ax\":0.100,\"ay\":0.200,\"png\":\"abcd\"}");
        assertEquals("cursorImg", image.type);
        assertEquals(0.01, image.normalizedWidth);
        assertEquals(0.02, image.normalizedHeight);
        assertEquals(0.1, image.anchorX);
        assertEquals(0.2, image.anchorY);
        assertEquals("abcd", image.pngBase64);
    }

    private static void testTouchPointerIndexIsSafe() {
        assertEquals(0, TouchEventMapper.safePointerIndex(TouchEventMapper.ACTION_MOVE, 2, 1));
        assertEquals(1, TouchEventMapper.safePointerIndex(TouchEventMapper.ACTION_UP, 99, 2));
        assertEquals(-1, TouchEventMapper.safePointerIndex(TouchEventMapper.ACTION_DOWN, 0, 0));
        assertEquals("moved", TouchEventMapper.phaseForAction(TouchEventMapper.ACTION_MOVE));
        assertEquals("ended", TouchEventMapper.phaseForAction(TouchEventMapper.ACTION_POINTER_UP));
        assertEquals(null, TouchEventMapper.phaseForAction(99));
    }

    private static void testScrollJson() {
        assertEquals("{\"type\":\"scroll\",\"dx\":12.500,\"dy\":-4.250}",
                LengthPrefixedProtocol.scrollJson(12.5, -4.25));
    }

    private static void testScrollGestureTrackerProducesPixelDeltas() {
        ScrollGestureTracker tracker = new ScrollGestureTracker();
        assertFalse(tracker.isActive());
        tracker.begin(100, 200, 2.0);
        assertTrue(tracker.isActive());
        ScrollGestureTracker.Delta first = tracker.move(130, 220);
        assertEquals(-15.0, first.dx);
        assertEquals(-10.0, first.dy);
        ScrollGestureTracker.Delta second = tracker.move(150, 210);
        assertEquals(-10.0, second.dx);
        assertEquals(5.0, second.dy);
        tracker.end();
        assertFalse(tracker.isActive());
        assertEquals(null, tracker.move(200, 200));
    }

    private static void testTouchGestureCoordinatorDefersTapUntilGestureIsKnown() {
        TouchGestureCoordinator touch = new TouchGestureCoordinator(0.01);
        assertEquals(0, touch.begin(0.5, 0.5).size());
        assertEquals(0, touch.move(0.505, 0.5).size());
        List<TouchGestureCoordinator.Event> tap = touch.end(0.505, 0.5);
        assertEquals(2, tap.size());
        assertEquals("began", tap.get(0).phase);
        assertEquals("ended", tap.get(1).phase);

        assertEquals(0, touch.begin(0.2, 0.2).size());
        List<TouchGestureCoordinator.Event> drag = touch.move(0.25, 0.2);
        assertEquals(2, drag.size());
        assertEquals("began", drag.get(0).phase);
        assertEquals("moved", drag.get(1).phase);
    }

    private static void testTouchGestureCoordinatorCancelsPendingTapForScroll() {
        TouchGestureCoordinator touch = new TouchGestureCoordinator(0.01);
        touch.begin(0.5, 0.5);
        assertEquals(0, touch.cancel().size());
    }

    private static void testControlMessageWriterDoesNotWriteOnCallerThread() throws Exception {
        List<Runnable> queued = new ArrayList<>();
        List<IOException> errors = new ArrayList<>();
        ControlMessageWriter writer = new ControlMessageWriter(queued::add, errors::add);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(writer.send(out, "{\"type\":\"touch\"}"));
        assertEquals(0, out.size());
        assertEquals(1, queued.size());
        queued.get(0).run();
        byte[] decoded = LengthPrefixedProtocol.read(new ByteArrayInputStream(out.toByteArray()));
        assertEquals("{\"type\":\"touch\"}", new String(decoded, "UTF-8"));
        assertEquals(0, errors.size());

        // Null, empty, and oversize (> MAX_CONTROL_BYTES) payloads must be rejected before queueing.
        queued.clear();
        assertFalse(writer.send(null, "{\"type\":\"touch\"}"));
        assertFalse(writer.send(out, null));
        assertFalse(writer.send(out, ""));
        assertEquals(1, errors.size());
        StringBuilder oversize = new StringBuilder(ControlMessageWriter.MAX_CONTROL_BYTES + 32);
        oversize.append("{\"type\":\"");
        while (oversize.length() <= ControlMessageWriter.MAX_CONTROL_BYTES) {
            oversize.append('x');
        }
        oversize.append("\"}");
        assertFalse(writer.send(out, oversize.toString()));
        assertEquals(0, queued.size());
        assertEquals(2, errors.size());

        // IOException during write and RejectedExecutionException on executor must surface to errorHandler.
        java.io.OutputStream failingOut = new java.io.OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("simulated write failure");
            }
        };
        assertTrue(writer.send(failingOut, "{\"type\":\"touch\"}"));
        assertEquals(1, queued.size());
        queued.get(0).run();
        assertEquals(3, errors.size());

        ControlMessageWriter rejectingWriter = new ControlMessageWriter(command -> {
            throw new java.util.concurrent.RejectedExecutionException("shut down");
        }, errors::add);
        assertFalse(rejectingWriter.send(out, "{\"type\":\"touch\"}"));
        assertEquals(4, errors.size());
    }

    private static byte[] buildBaselineSps(int width, int height) {
        BitWriter bits = new BitWriter();
        bits.writeByte(0x67);
        bits.writeByte(66);
        bits.writeByte(0);
        bits.writeByte(30);
        bits.writeUE(0);
        bits.writeUE(0);
        bits.writeUE(0);
        bits.writeUE(0);
        bits.writeUE(1);
        bits.writeBit(false);
        bits.writeUE(width / 16 - 1);
        bits.writeUE(height / 16 - 1);
        bits.writeBit(true);
        bits.writeBit(true);
        bits.writeBit(false);
        bits.writeBit(false);
        bits.writeBit(true);
        return bits.toByteArray();
    }

    private static byte[] concat(byte[]... chunks) {
        int len = 0;
        for (byte[] chunk : chunks) len += chunk.length;
        byte[] out = new byte[len];
        int offset = 0;
        for (byte[] chunk : chunks) {
            System.arraycopy(chunk, 0, out, offset, chunk.length);
            offset += chunk.length;
        }
        return out;
    }

    private static void assertTrue(boolean value) {
        if (!value) throw new AssertionError("expected true");
    }

    private static void assertFalse(boolean value) {
        if (value) throw new AssertionError("expected false");
    }

    private static void assertEquals(Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("expected " + expected + " but got " + actual);
        }
    }

    private static void assertContains(String value, String expectedSubstring) {
        if (!value.contains(expectedSubstring)) {
            throw new AssertionError("expected " + value + " to contain " + expectedSubstring);
        }
    }

    private static void testUdpMediaHeaderAndKeyDerivation() throws Exception {
        UdpMediaProtocol.Header header = new UdpMediaProtocol.Header(
                UdpMediaProtocol.CURRENT_VERSION,
                UdpMediaProtocol.PACKET_VIDEO_DATA,
                UdpMediaProtocol.FLAG_KEYFRAME | UdpMediaProtocol.FLAG_END_OF_FRAME,
                0x2A,
                1025,
                500_000L,
                42L,
                0,
                1);
        byte[] encodedHeader = header.encode();
        assertEquals(16, encodedHeader.length);
        UdpMediaProtocol.Header decodedHeader =
                UdpMediaProtocol.Header.decode(encodedHeader, encodedHeader.length);
        assertEquals(header.packetType, decodedHeader.packetType);
        assertEquals(header.flags, decodedHeader.flags);
        assertEquals(header.epochTag, decodedHeader.epochTag);
        assertEquals(header.packetSeq, decodedHeader.packetSeq);
        assertEquals(header.sendTimeUs, decodedHeader.sendTimeUs);
        assertEquals(header.frameId, decodedHeader.frameId);
        assertEquals(header.fragIndex, decodedHeader.fragIndex);
        assertEquals(header.fragCount, decodedHeader.fragCount);

        byte[] rootSecret = new byte[32];
        for (int i = 0; i < 32; i++) {
            rootSecret[i] = (byte) (i + 1);
        }
        UdpMediaProtocol.KeyMaterial km1 = UdpMediaProtocol.KeyMaterial.derive(rootSecret, 7L);
        UdpMediaProtocol.KeyMaterial km2 = UdpMediaProtocol.KeyMaterial.derive(rootSecret, 7L);
        assertTrue(java.util.Arrays.equals(km1.senderToReceiverKey, km2.senderToReceiverKey));
        assertTrue(java.util.Arrays.equals(km1.receiverToSenderKey, km2.receiverToSenderKey));
        assertFalse(java.util.Arrays.equals(km1.senderToReceiverKey, km1.receiverToSenderKey));

        UdpMediaProtocol.CryptoSession sender = new UdpMediaProtocol.CryptoSession(km1);
        UdpMediaProtocol.CryptoSession receiver = new UdpMediaProtocol.CryptoSession(km2);
        byte[] payload = "hello-udp-media-v1".getBytes("UTF-8");
        byte[] datagram = sender.seal(
                UdpMediaProtocol.DIR_SENDER_TO_RECEIVER,
                UdpMediaProtocol.PACKET_VIDEO_DATA,
                UdpMediaProtocol.FLAG_KEYFRAME,
                12_345L,
                1L,
                0,
                1,
                payload);

        // Tampered header AAD must be rejected without polluting the anti-replay window.
        byte[] tampered = datagram.clone();
        tampered[8] ^= 0x01;
        boolean rejectedTampered = false;
        try {
            receiver.open(tampered, tampered.length, UdpMediaProtocol.DIR_SENDER_TO_RECEIVER);
        } catch (java.security.GeneralSecurityException expected) {
            rejectedTampered = true;
        }
        assertTrue(rejectedTampered);
        assertFalse(receiver.replayWindow().hasAuthenticatedAny());

        // Authentic packet succeeds, and replay is rejected.
        UdpMediaProtocol.AuthenticatedPacket opened =
                receiver.open(datagram, datagram.length, UdpMediaProtocol.DIR_SENDER_TO_RECEIVER);
        assertEquals(1L, opened.extendedSequence);
        assertTrue(java.util.Arrays.equals(payload, opened.payload));

        boolean rejectedReplay = false;
        try {
            receiver.open(datagram, datagram.length, UdpMediaProtocol.DIR_SENDER_TO_RECEIVER);
        } catch (java.security.GeneralSecurityException expected) {
            rejectedReplay = true;
        }
        assertTrue(rejectedReplay);

        // 64-bit ROC rollover across 65535 -> 65536
        sender.setNextOutgoingSequenceForTesting(65535L);
        receiver.replayWindow().recordAuthenticated(65534L);
        byte[] pkt65535 = sender.seal(
                UdpMediaProtocol.DIR_SENDER_TO_RECEIVER,
                UdpMediaProtocol.PACKET_VIDEO_DATA,
                0, 20_000L, 2L, 0, 1, payload);
        byte[] pkt65536 = sender.seal(
                UdpMediaProtocol.DIR_SENDER_TO_RECEIVER,
                UdpMediaProtocol.PACKET_VIDEO_DATA,
                0, 21_000L, 3L, 0, 1, payload);
        assertEquals(65535L, receiver.open(
                pkt65535, pkt65535.length, UdpMediaProtocol.DIR_SENDER_TO_RECEIVER).extendedSequence);
        assertEquals(65536L, receiver.open(
                pkt65536, pkt65536.length, UdpMediaProtocol.DIR_SENDER_TO_RECEIVER).extendedSequence);
    }

    private static void testUdpSharedGoldenVectors() throws Exception {
        byte[] rootSecret = fromHex("0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20");
        UdpMediaProtocol.KeyMaterial km = UdpMediaProtocol.KeyMaterial.derive(rootSecret, 1L);
        assertTrue(java.util.Arrays.equals(
                fromHex("4f8faae469fe3bcb0d6dbbd28f85d016"), km.senderToReceiverKey));
        assertTrue(java.util.Arrays.equals(
                fromHex("18a311a1c1be2e1e8a3e4ecf"), km.senderToReceiverSalt));
        assertTrue(java.util.Arrays.equals(
                fromHex("92c66fff72ff4efe5dd1f1785f9cd2cb"), km.receiverToSenderKey));
        assertTrue(java.util.Arrays.equals(
                fromHex("b599336c4b890afc9f36192a"), km.receiverToSenderSalt));
        assertTrue(java.util.Arrays.equals(
                fromHex("18a311a1c1be2e1e8a3e4ece"),
                km.nonce(UdpMediaProtocol.DIR_SENDER_TO_RECEIVER, 1L)));
        assertTrue(java.util.Arrays.equals(
                fromHex("b599336ccb890afc9f36192b"),
                km.nonce(UdpMediaProtocol.DIR_RECEIVER_TO_SENDER, 1L)));

        byte[] hdrVideo = fromHex("4301002a0001e2400000000700000001");
        byte[] hdrCursor = fromHex("6801002b0001e26c0000000000000001");
        byte[] hdrAudio = fromHex("7001002c0001e2d00000000000000001");
        assertTrue(java.util.Arrays.equals(
                hdrVideo, UdpMediaProtocol.Header.decode(hdrVideo, hdrVideo.length).encode()));
        assertTrue(java.util.Arrays.equals(
                hdrCursor, UdpMediaProtocol.Header.decode(hdrCursor, hdrCursor.length).encode()));
        assertTrue(java.util.Arrays.equals(
                hdrAudio, UdpMediaProtocol.Header.decode(hdrAudio, hdrAudio.length).encode()));

        // Reject cursor/audio headers with non-(0,1) fragment bounds matching Swift UDPMediaHeader.decode.
        byte[] badCursorHdr = hdrCursor.clone();
        badCursorHdr[15] = 2; // fragCount = 2
        boolean rejectedBadCursorHdr = false;
        try {
            UdpMediaProtocol.Header.decode(badCursorHdr, badCursorHdr.length);
        } catch (IllegalArgumentException expected) {
            rejectedBadCursorHdr = true;
        }
        assertTrue(rejectedBadCursorHdr);

        byte[] cursorWire = fromHex("00000000000000093e8000003f40000001");
        UdpMediaProtocol.CursorPayload cursor = UdpMediaProtocol.CursorPayload.decode(cursorWire);
        assertEquals(9L, cursor.sequence);
        assertEquals(0.25f, cursor.normalizedX);
        assertEquals(0.75f, cursor.normalizedY);
        assertTrue(cursor.visible);
        assertTrue(java.util.Arrays.equals(cursorWire, cursor.encode()));

        // Reject visible byte != 0 && != 1 matching Swift UDPMediaCursorPayload.decode.
        byte[] badVisCursor = cursorWire.clone();
        badVisCursor[16] = 2;
        boolean rejectedBadVis = false;
        try {
            UdpMediaProtocol.CursorPayload.decode(badVisCursor);
        } catch (IllegalArgumentException expected) {
            rejectedBadVis = true;
        }
        assertTrue(rejectedBadVis);

        byte[] audioWire = fromHex("000000050000018bcfe568fabb8002001000f0ff2001e0fe");
        UdpMediaProtocol.AudioPayload audio = UdpMediaProtocol.AudioPayload.decode(audioWire);
        assertEquals(5L, audio.audioSeq);
        assertEquals(1_700_000_000_250L, audio.captureTimestampMs);
        assertEquals(48_000, audio.sampleRate);
        assertEquals(2, audio.channels);
        assertEquals(0, audio.formatFlags);
        assertTrue(java.util.Arrays.equals(fromHex("1000f0ff2001e0fe"), audio.pcmBytes));
        assertTrue(java.util.Arrays.equals(audioWire, audio.encode()));

        // Verify byte-for-byte AES-128-GCM ciphertext + tag identity with Swift CryptoKit!
        byte[] expectedSealedCursor = fromHex(
                "680100010001e26c000000000000000141b50a68db722cff9e1ddba583233c67b6e9959aa2dab518cc03f85fab198993f5");
        byte[] expectedSealedAudio = fromHex(
                "700100020001e2d0000000000000000147b523d307604918f82c3b7917edaf6aa4eb57df9b68b61d82b8d23ed8c2decb0a8fe2b7fef470b3");
        UdpMediaProtocol.CryptoSession sender = new UdpMediaProtocol.CryptoSession(km);
        UdpMediaProtocol.CryptoSession receiver = new UdpMediaProtocol.CryptoSession(km);
        assertTrue(java.util.Arrays.equals(
                expectedSealedCursor,
                sender.seal(
                        UdpMediaProtocol.DIR_SENDER_TO_RECEIVER,
                        UdpMediaProtocol.PACKET_CURSOR,
                        0, 123_500L, 0L, 0, 1, cursorWire)));
        assertTrue(java.util.Arrays.equals(
                expectedSealedAudio,
                sender.seal(
                        UdpMediaProtocol.DIR_SENDER_TO_RECEIVER,
                        UdpMediaProtocol.PACKET_AUDIO,
                        0, 123_600L, 0L, 0, 1, audioWire)));
        assertTrue(java.util.Arrays.equals(
                cursorWire,
                receiver.open(expectedSealedCursor, expectedSealedCursor.length,
                        UdpMediaProtocol.DIR_SENDER_TO_RECEIVER).payload));
        assertTrue(java.util.Arrays.equals(
                audioWire,
                receiver.open(expectedSealedAudio, expectedSealedAudio.length,
                        UdpMediaProtocol.DIR_SENDER_TO_RECEIVER).payload));
    }

    private static byte[] fromHex(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static void testUdpMediaFecReassemblyAndJitterBuffer() throws Exception {
        byte[] secret = UdpMediaProtocol.KeyMaterial.generateRootSecret();
        UdpMediaProtocol.KeyMaterial km = UdpMediaProtocol.KeyMaterial.derive(secret, 9L);
        UdpMediaProtocol.CryptoSession sender = new UdpMediaProtocol.CryptoSession(km);
        UdpMediaProtocol.CryptoSession receiver = new UdpMediaProtocol.CryptoSession(km);
        UdpMediaProtocol.Reassembler reassembler = new UdpMediaProtocol.Reassembler();
        UdpMediaProtocol.JitterBuffer jitterBuffer = new UdpMediaProtocol.JitterBuffer();

        byte[] annexB = new byte[2800];
        annexB[0] = 0;
        annexB[1] = 0;
        annexB[2] = 0;
        annexB[3] = 1;
        annexB[4] = 0x65;
        for (int i = 5; i < annexB.length; i++) {
            annexB[i] = (byte) ((i * 31) & 0xFF);
        }

        List<byte[]> shards = UdpMediaProtocol.makeDataFragments(annexB, 1_500L, 3L, 1000);
        assertEquals(3, shards.size());

        // Build XOR parity shard (row 0, coefficient = 1) across the 3 data shards
        int stride = shards.get(0).length;
        int lastLen = shards.get(2).length;
        byte[] parityPayload = new byte[stride];
        for (int col = 0; col < shards.size(); col++) {
            UdpMediaProtocol.GF256.addScaled(
                    parityPayload, shards.get(col), UdpMediaProtocol.GF256.coefficient(0, col));
        }
        UdpMediaProtocol.ParityDescriptor desc =
                new UdpMediaProtocol.ParityDescriptor(0, 3, 0, 1, lastLen);

        // Drop shard 1; deliver shard 0, shard 2, and parity shard 0
        byte[] dg0 = sender.seal(
                UdpMediaProtocol.DIR_SENDER_TO_RECEIVER,
                UdpMediaProtocol.PACKET_VIDEO_DATA,
                UdpMediaProtocol.FLAG_KEYFRAME,
                100_000L, 1L, 0, 3, shards.get(0));
        byte[] dg2 = sender.seal(
                UdpMediaProtocol.DIR_SENDER_TO_RECEIVER,
                UdpMediaProtocol.PACKET_VIDEO_DATA,
                UdpMediaProtocol.FLAG_KEYFRAME | UdpMediaProtocol.FLAG_END_OF_FRAME,
                100_000L, 1L, 2, 3, shards.get(2));
        byte[] dgParity = sender.seal(
                UdpMediaProtocol.DIR_SENDER_TO_RECEIVER,
                UdpMediaProtocol.PACKET_VIDEO_PARITY,
                UdpMediaProtocol.FLAG_KEYFRAME,
                100_000L, 1L, desc.encodedFragIndex(), desc.encodedFragCount(), parityPayload);

        long t0 = 1_000_000_000L;
        assertTrue(reassembler.ingest(
                receiver.open(dg0, dg0.length, UdpMediaProtocol.DIR_SENDER_TO_RECEIVER), t0) == null);
        assertTrue(reassembler.ingest(
                receiver.open(dg2, dg2.length, UdpMediaProtocol.DIR_SENDER_TO_RECEIVER), t0 + 500_000L) == null);

        // Out-of-order shard 2 arrival exposes missing shard 1 for NACK
        List<UdpMediaProtocol.NackPayload> nacks = reassembler.pollNacks(t0 + 600_000L, 10_000L);
        assertEquals(1, nacks.size());
        assertEquals(1, nacks.get(0).baseFragIndex);
        assertEquals(1, nacks.get(0).missingCount);

        // Parity arrives and completes frame 1 via FEC without waiting for NACK retransmit
        UdpMediaProtocol.FrameEnvelope env = reassembler.ingest(
                receiver.open(dgParity, dgParity.length, UdpMediaProtocol.DIR_SENDER_TO_RECEIVER),
                t0 + 1_000_000L);
        assertTrue(env != null);
        assertTrue(env.recoveredByFec);
        assertEquals(1_500L, env.captureTimestampMs);
        assertEquals(3L, env.configVersion);
        assertTrue(java.util.Arrays.equals(annexB, env.annexB));

        UdpMediaProtocol.JitterBuffer.PollResult poll = jitterBuffer.insert(env, t0 + 1_000_000L);
        assertEquals(1, poll.deliverable.size());
        assertEquals(1L, poll.deliverable.get(0).frameId);
    }

    private static void testUdpMediaReceiverSessionLoopback() throws Exception {
        byte[] secret = UdpMediaProtocol.KeyMaterial.generateRootSecret();
        long epoch = 11L;
        try (java.net.DatagramSocket mockSenderSocket =
                new java.net.DatagramSocket(new java.net.InetSocketAddress("127.0.0.1", 0))) {
            mockSenderSocket.setSoTimeout(500);
            int senderPort = mockSenderSocket.getLocalPort();
            String b64Secret = java.util.Base64.getEncoder().encodeToString(secret);
            String cfgJson = "{\"type\":\"udpMediaConfig\",\"version\":1,\"sessionEpoch\":"
                    + epoch + ",\"udpPort\":" + senderPort
                    + ",\"rootSecret\":\"" + b64Secret + "\",\"maxPayloadBytes\":1200}";
            UdpMediaProtocol.ConfigMessage cfg = UdpMediaProtocol.ConfigMessage.parseJson(cfgJson);
            assertTrue(cfg != null);

            java.util.concurrent.CountDownLatch frameLatch = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.atomic.AtomicReference<UdpMediaProtocol.FrameEnvelope> receivedRef =
                    new java.util.concurrent.atomic.AtomicReference<>();

            try (UdpMediaReceiverSession session = UdpMediaReceiverSession.start(
                    1L,
                    cfg,
                    "127.0.0.1",
                    new UdpMediaReceiverSession.Listener() {
                        @Override
                        public void onFrameReady(
                                long gen, long sesEpoch, UdpMediaProtocol.FrameEnvelope frame) {
                            receivedRef.set(frame);
                            frameLatch.countDown();
                        }

                        @Override
                        public void onKeyframeNeeded(long gen, long sesEpoch, String reason) {
                        }
                    })) {
                UdpMediaProtocol.KeyMaterial km = UdpMediaProtocol.KeyMaterial.derive(secret, epoch);
                UdpMediaProtocol.CryptoSession senderCrypto = new UdpMediaProtocol.CryptoSession(km);

                byte[] annexB = new byte[] {0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1f, 0, 0, 0, 1, 0x65, 1, 2, 3, 4};
                List<byte[]> shards = UdpMediaProtocol.makeDataFragments(annexB, 2_000L, 5L, 1200);
                byte[] dg = senderCrypto.seal(
                        UdpMediaProtocol.DIR_SENDER_TO_RECEIVER,
                        UdpMediaProtocol.PACKET_VIDEO_DATA,
                        UdpMediaProtocol.FLAG_KEYFRAME | UdpMediaProtocol.FLAG_END_OF_FRAME,
                        50_000L,
                        1L,
                        0,
                        1,
                        shards.get(0));
                java.net.DatagramPacket packet = new java.net.DatagramPacket(
                        dg, dg.length,
                        new java.net.InetSocketAddress("127.0.0.1", session.localPort()));
                mockSenderSocket.send(packet);

                assertTrue(frameLatch.await(2, java.util.concurrent.TimeUnit.SECONDS));
                UdpMediaProtocol.FrameEnvelope delivered = receivedRef.get();
                assertTrue(delivered != null);
                assertEquals(1L, delivered.frameId);
                assertEquals(2_000L, delivered.captureTimestampMs);
                assertEquals(5L, delivered.configVersion);
                assertTrue(java.util.Arrays.equals(annexB, delivered.annexB));
            }
        }
    }

    private static void testUdpMediaMultiBlockParityBeforeDataAndRollover() throws Exception {
        byte[] secret = UdpMediaProtocol.KeyMaterial.generateRootSecret();
        UdpMediaProtocol.KeyMaterial km = UdpMediaProtocol.KeyMaterial.derive(secret, 15L);
        UdpMediaProtocol.CryptoSession sender = new UdpMediaProtocol.CryptoSession(km);
        UdpMediaProtocol.CryptoSession receiver = new UdpMediaProtocol.CryptoSession(km);
        UdpMediaProtocol.Reassembler reassembler = new UdpMediaProtocol.Reassembler();

        // Build a 70-shard frame (block 0: 64 shards, block 1: 6 shards).
        byte[] annexB = new byte[55_500];
        annexB[0] = 0;
        annexB[1] = 0;
        annexB[2] = 0;
        annexB[3] = 1;
        annexB[4] = 0x65;
        for (int i = 5; i < annexB.length; i++) {
            annexB[i] = (byte) ((i * 37 + 11) & 0xFF);
        }
        List<byte[]> shards = UdpMediaProtocol.makeDataFragments(annexB, 3_333L, 7L, 800);
        assertEquals(70, shards.size());

        // Block 0 XOR parity across shards 0..63 (blockDataCount = 64 != totalCount = 70).
        int stride0 = shards.get(0).length;
        byte[] parity0 = new byte[stride0];
        for (int col = 0; col < 64; col++) {
            UdpMediaProtocol.GF256.addScaled(parity0, shards.get(col), 1);
        }
        UdpMediaProtocol.ParityDescriptor desc0 =
                new UdpMediaProtocol.ParityDescriptor(0, 64, 0, 1, shards.get(63).length);

        // Block 1 XOR parity across shards 64..69 (blockDataCount = 6).
        int stride1 = shards.get(64).length;
        byte[] parity1 = new byte[stride1];
        for (int col = 0; col < 6; col++) {
            UdpMediaProtocol.GF256.addScaled(parity1, shards.get(64 + col), 1);
        }
        UdpMediaProtocol.ParityDescriptor desc1 =
                new UdpMediaProtocol.ParityDescriptor(1, 6, 0, 1, shards.get(69).length);

        long t0 = 5_000_000_000L;
        // U6 critical check: deliver BOTH parity packets BEFORE any PACKET_VIDEO_DATA arrives!
        byte[] dgP0 = sender.seal(
                UdpMediaProtocol.DIR_SENDER_TO_RECEIVER,
                UdpMediaProtocol.PACKET_VIDEO_PARITY,
                UdpMediaProtocol.FLAG_KEYFRAME,
                100_000L, 10L, desc0.encodedFragIndex(), desc0.encodedFragCount(), parity0);
        byte[] dgP1 = sender.seal(
                UdpMediaProtocol.DIR_SENDER_TO_RECEIVER,
                UdpMediaProtocol.PACKET_VIDEO_PARITY,
                UdpMediaProtocol.FLAG_KEYFRAME,
                100_000L, 10L, desc1.encodedFragIndex(), desc1.encodedFragCount(), parity1);
        assertEquals(null, reassembler.ingest(
                receiver.open(dgP0, dgP0.length, UdpMediaProtocol.DIR_SENDER_TO_RECEIVER), t0));
        assertEquals(null, reassembler.ingest(
                receiver.open(dgP1, dgP1.length, UdpMediaProtocol.DIR_SENDER_TO_RECEIVER), t0 + 1_000L));

        // Drop shard 5 (in block 0) and shard 67 (in block 1); deliver the remaining 68 data shards.
        UdpMediaProtocol.FrameEnvelope completed = null;
        for (int i = 0; i < shards.size(); i++) {
            if (i == 5 || i == 67) {
                continue;
            }
            int flags = UdpMediaProtocol.FLAG_KEYFRAME
                    | (i == shards.size() - 1 ? UdpMediaProtocol.FLAG_END_OF_FRAME : 0);
            byte[] dg = sender.seal(
                    UdpMediaProtocol.DIR_SENDER_TO_RECEIVER,
                    UdpMediaProtocol.PACKET_VIDEO_DATA,
                    flags,
                    100_000L, 10L, i, shards.size(), shards.get(i));
            UdpMediaProtocol.FrameEnvelope env = reassembler.ingest(
                    receiver.open(dg, dg.length, UdpMediaProtocol.DIR_SENDER_TO_RECEIVER),
                    t0 + 2_000L + i * 100L);
            if (env != null) {
                // Must NOT complete early at shard 63 due to blockDataCount=64 poisoning!
                assertEquals(shards.size() - 1, i);
                completed = env;
            }
        }
        assertTrue(completed != null);
        assertTrue(completed.recoveredByFec);
        assertEquals(3_333L, completed.captureTimestampMs);
        assertEquals(7L, completed.configVersion);
        assertTrue(java.util.Arrays.equals(annexB, completed.annexB));

        // Conflicting totalCount must evict the poisoned frameId entry and flag keyframe request.
        byte[] conflict0 = sender.seal(
                UdpMediaProtocol.DIR_SENDER_TO_RECEIVER,
                UdpMediaProtocol.PACKET_VIDEO_DATA,
                0, 110_000L, 11L, 0, 4, shards.get(0));
        byte[] conflict1 = sender.seal(
                UdpMediaProtocol.DIR_SENDER_TO_RECEIVER,
                UdpMediaProtocol.PACKET_VIDEO_DATA,
                0, 110_000L, 11L, 1, 5, shards.get(1));
        assertEquals(null, reassembler.ingest(
                receiver.open(conflict0, conflict0.length, UdpMediaProtocol.DIR_SENDER_TO_RECEIVER),
                t0 + 50_000L));
        assertEquals(null, reassembler.ingest(
                receiver.open(conflict1, conflict1.length, UdpMediaProtocol.DIR_SENDER_TO_RECEIVER),
                t0 + 51_000L));
        assertTrue(reassembler.consumeKeyframeRequestFlag());

        // After eviction, clean shards for the same frameId=11 (2-shard frame) can reassemble cleanly!
        byte[] cleanFrame = new byte[700];
        cleanFrame[0] = 0;
        cleanFrame[1] = 0;
        cleanFrame[2] = 0;
        cleanFrame[3] = 1;
        cleanFrame[4] = 0x65;
        for (int i = 5; i < cleanFrame.length; i++) {
            cleanFrame[i] = (byte) (i & 0xFF);
        }
        List<byte[]> cleanShards = UdpMediaProtocol.makeDataFragments(cleanFrame, 4_000L, 7L, 400);
        assertEquals(2, cleanShards.size());
        byte[] c0 = sender.seal(
                UdpMediaProtocol.DIR_SENDER_TO_RECEIVER,
                UdpMediaProtocol.PACKET_VIDEO_DATA,
                UdpMediaProtocol.FLAG_KEYFRAME,
                112_000L, 11L, 0, 2, cleanShards.get(0));
        byte[] c1 = sender.seal(
                UdpMediaProtocol.DIR_SENDER_TO_RECEIVER,
                UdpMediaProtocol.PACKET_VIDEO_DATA,
                UdpMediaProtocol.FLAG_KEYFRAME | UdpMediaProtocol.FLAG_END_OF_FRAME,
                112_000L, 11L, 1, 2, cleanShards.get(1));
        assertEquals(null, reassembler.ingest(
                receiver.open(c0, c0.length, UdpMediaProtocol.DIR_SENDER_TO_RECEIVER), t0 + 60_000L));
        UdpMediaProtocol.FrameEnvelope recoveredClean = reassembler.ingest(
                receiver.open(c1, c1.length, UdpMediaProtocol.DIR_SENDER_TO_RECEIVER), t0 + 61_000L);
        assertTrue(recoveredClean != null);
        assertTrue(java.util.Arrays.equals(cleanFrame, recoveredClean.annexB));

        // 32-bit wrap-safe frameId ordering across 0xFFFFFFFE -> 0xFFFFFFFF -> 0 -> 1.
        assertTrue(UdpMediaProtocol.compareFrameId(0L, 0xFFFF_FFFFL) > 0);
        assertTrue(UdpMediaProtocol.compareFrameId(1L, 0xFFFF_FFFEL) > 0);
        assertTrue(UdpMediaProtocol.compareFrameId(0xFFFF_FFFEL, 0L) < 0);

        UdpMediaProtocol.JitterBuffer rolloverJitter = new UdpMediaProtocol.JitterBuffer();
        long[] rolloverIds = new long[] {0xFFFF_FFFEL, 0xFFFF_FFFFL, 0L, 1L};
        for (int idx = 0; idx < rolloverIds.length; idx++) {
            UdpMediaProtocol.FrameEnvelope env = new UdpMediaProtocol.FrameEnvelope(
                    rolloverIds[idx],
                    idx == 0,
                    1_000L + idx,
                    10_000L + idx,
                    1L,
                    cleanFrame,
                    t0 + idx * 1_000_000L,
                    false);
            UdpMediaProtocol.JitterBuffer.PollResult res =
                    rolloverJitter.insert(env, t0 + idx * 1_000_000L);
            assertEquals(1, res.deliverable.size());
            assertEquals(rolloverIds[idx], res.deliverable.get(0).frameId);
            assertFalse(res.needsKeyframe);
        }
    }

    private static void testUdpMediaJitterGapDropsPFramesAndArrivalEstimator() {
        UdpMediaProtocol.JitterBuffer jb = new UdpMediaProtocol.JitterBuffer();
        byte[] dummy = new byte[] {0, 0, 0, 1, 0x41, 1};
        long t0 = 10_000_000_000L;

        // 1. Frame 1 (IDR) decodes immediately.
        UdpMediaProtocol.JitterBuffer.PollResult r1 = jb.insert(
                new UdpMediaProtocol.FrameEnvelope(1L, true, 100L, 1000L, 1L, dummy, t0, false),
                t0);
        assertEquals(1, r1.deliverable.size());
        assertEquals(1L, r1.deliverable.get(0).frameId);
        assertFalse(r1.needsKeyframe);

        // 2. Frame 2 is lost; Frame 3 (P-frame) arrives at t0 + 5ms -> held waiting for Frame 2.
        long t3 = t0 + 5_000_000L;
        UdpMediaProtocol.JitterBuffer.PollResult r3 = jb.insert(
                new UdpMediaProtocol.FrameEnvelope(3L, false, 116L, 2000L, 1L, dummy, t3, false),
                t3);
        assertEquals(0, r3.deliverable.size());
        assertFalse(r3.needsKeyframe);

        // 3. Hold deadline (35ms) expires at t3 + 36ms: MUST NOT deliver unreferenced P-frame 3!
        UdpMediaProtocol.JitterBuffer.PollResult expired =
                jb.pollDeliverable(t3 + UdpMediaProtocol.JitterBuffer.FRAME_HOLD_DEADLINE_NS + 1_000_000L);
        assertEquals(0, expired.deliverable.size());
        assertTrue(expired.needsKeyframe);

        // 4. Subsequent P-frame 4 while chain is broken is immediately rejected & requests keyframe.
        long t4 = t3 + 40_000_000L;
        UdpMediaProtocol.JitterBuffer.PollResult r4 = jb.insert(
                new UdpMediaProtocol.FrameEnvelope(4L, false, 133L, 3000L, 1L, dummy, t4, false),
                t4);
        assertEquals(0, r4.deliverable.size());
        assertTrue(r4.needsKeyframe);

        // 5. Keyframe 5 arrives -> heals broken reference chain and delivers across the gap!
        long t5 = t3 + 50_000_000L;
        UdpMediaProtocol.JitterBuffer.PollResult r5 = jb.insert(
                new UdpMediaProtocol.FrameEnvelope(5L, true, 150L, 4000L, 1L, dummy, t5, false),
                t5);
        assertEquals(1, r5.deliverable.size());
        assertEquals(5L, r5.deliverable.get(0).frameId);
        assertFalse(r5.needsKeyframe);

        // 6. Contiguous P-frame 6 now delivers normally.
        long t6 = t5 + 8_000_000L;
        UdpMediaProtocol.JitterBuffer.PollResult r6 = jb.insert(
                new UdpMediaProtocol.FrameEnvelope(6L, false, 166L, 5000L, 1L, dummy, t6, false),
                t6);
        assertEquals(1, r6.deliverable.size());
        assertEquals(6L, r6.deliverable.get(0).frameId);
        assertFalse(r6.needsKeyframe);

        // 7. ArrivalEstimator: ignore out-of-order burst packets & reset hasCurrentBurst on pollFeedbackIfDue.
        UdpMediaProtocol.ArrivalEstimator est = new UdpMediaProtocol.ArrivalEstimator();
        // Burst 1: send=10_000us, arrival=10_000_000ns (10_000us)
        est.recordPacket(1L, 10_000L, 10_000_000L);
        // Burst 2: send=20_000us (+10ms), arrival=22_000_000ns (22_000us, +12ms -> +2000us queueing)
        est.recordPacket(3L, 20_000L, 22_000_000L);
        // Out-of-order packet 2 from Burst 1 (send=10_500us < 20_000us) arrives late at 23ms:
        // Must still count toward receivedInWindow (so lostCount == 0), without corrupting currentBurst!
        est.recordPacket(2L, 10_500L, 23_000_000L);

        UdpMediaProtocol.FeedbackPayload fb1 = est.pollFeedbackIfDue(45_000_000L, 2, 120);
        assertTrue(fb1 != null);
        assertEquals(3L, fb1.highestSeq);
        assertEquals(3L, fb1.receivedCount);
        assertEquals(0L, fb1.lostCount);
        // rawGrad = (22_000 - 10_000) - (20_000 - 10_000) = +2000us; EWMA = round(0.30 * 2000) = 600us.
        assertEquals(600, fb1.arrivalGradientUs);

        // Next burst after pollFeedbackIfDue: because hasCurrentBurst was reset to false,
        // packet 4 starts a clean burst at send=30_000us, arrival=32_000_000ns (32_000us, 0us extra gradient)
        // instead of computing dSend=0, dArr=0!
        est.recordPacket(4L, 30_000L, 32_000_000L);
        UdpMediaProtocol.FeedbackPayload fb2 = est.pollFeedbackIfDue(80_000_000L, 1, 120);
        assertTrue(fb2 != null);
        // dSend = 30_000 - 20_000 = 10_000us, dArr = 32_000 - 22_000 = 10_000us -> rawGrad = 0 -> EWMA = round(0.7 * 600) = 420.
        assertEquals(420, fb2.arrivalGradientUs);

        // A packet from the closed window must not rewind the next loss interval.
        UdpMediaProtocol.ArrivalEstimator loss = new UdpMediaProtocol.ArrivalEstimator();
        for (long seq = 1; seq <= 100; seq++) {
            if (seq == 50) continue;
            loss.recordPacket(seq, seq * 20_000L, seq * 20_000_000L);
        }
        UdpMediaProtocol.FeedbackPayload closed = loss.pollFeedbackIfDue(3_000_000_000L, 0, 60);
        assertTrue(closed != null);
        assertEquals(100L, closed.highestSeq);
        assertEquals(99L, closed.receivedCount);
        assertEquals(1L, closed.lostCount);
        loss.recordPacket(50L, 50L * 20_000L, 3_100_000_000L);
        loss.recordPacket(101L, 101L * 20_000L, 3_200_000_000L);
        UdpMediaProtocol.FeedbackPayload reopened = loss.pollFeedbackIfDue(3_300_000_000L, 0, 60);
        assertTrue(reopened != null);
        assertEquals(101L, reopened.highestSeq);
        assertEquals(0L, reopened.lostCount);
    }

    private static void testUdpReassemblerKeepsInWindowPredecessor() throws Exception {
        byte[] secret = UdpMediaProtocol.KeyMaterial.generateRootSecret();
        UdpMediaProtocol.KeyMaterial km = UdpMediaProtocol.KeyMaterial.derive(secret, 21L);
        UdpMediaProtocol.CryptoSession sender = new UdpMediaProtocol.CryptoSession(km);
        UdpMediaProtocol.CryptoSession receiver = new UdpMediaProtocol.CryptoSession(km);
        UdpMediaProtocol.Reassembler reassembler = new UdpMediaProtocol.Reassembler();

        byte[] older = annexBFixture(900, 0x41);
        byte[] newer = annexBFixture(900, 0x41);
        List<byte[]> olderShards = UdpMediaProtocol.makeDataFragments(older, 1_000L, 1L, 500);
        List<byte[]> newerShards = UdpMediaProtocol.makeDataFragments(newer, 1_008L, 1L, 1200);
        assertEquals(2, olderShards.size());
        assertEquals(1, newerShards.size());

        long t0 = 8_000_000_000L;
        assertEquals(null, reassembler.ingest(openVideo(
                sender, receiver, 0, 1L, 0, olderShards.size(), olderShards.get(0)), t0));
        UdpMediaProtocol.FrameEnvelope completedNewer = reassembler.ingest(openVideo(
                sender, receiver, UdpMediaProtocol.FLAG_END_OF_FRAME,
                2L, 0, newerShards.size(), newerShards.get(0)), t0 + 1_000L);
        assertTrue(completedNewer != null);
        assertEquals(2L, completedNewer.frameId);

        UdpMediaProtocol.FrameEnvelope completedOlder = reassembler.ingest(openVideo(
                sender, receiver, UdpMediaProtocol.FLAG_END_OF_FRAME,
                1L, 1, olderShards.size(), olderShards.get(1)), t0 + 2_000L);
        assertTrue(completedOlder != null);
        assertEquals(1L, completedOlder.frameId);
        assertTrue(java.util.Arrays.equals(older, completedOlder.annexB));

        assertEquals(null, reassembler.ingest(openVideo(
                sender, receiver, UdpMediaProtocol.FLAG_END_OF_FRAME,
                2L, 0, newerShards.size(), newerShards.get(0)), t0 + 3_000L));

        byte[] far = annexBFixture(32, 0x65);
        List<byte[]> farShards = UdpMediaProtocol.makeDataFragments(far, 2_000L, 1L, 1200);
        UdpMediaProtocol.FrameEnvelope completedFar = reassembler.ingest(openVideo(
                sender, receiver, UdpMediaProtocol.FLAG_KEYFRAME | UdpMediaProtocol.FLAG_END_OF_FRAME,
                20L, 0, farShards.size(), farShards.get(0)), t0 + 4_000L);
        assertTrue(completedFar != null);
        assertEquals(null, reassembler.ingest(openVideo(
                sender, receiver, UdpMediaProtocol.FLAG_END_OF_FRAME,
                3L, 0, farShards.size(), farShards.get(0)), t0 + 5_000L));
        UdpMediaProtocol.FrameEnvelope stillInWindow = reassembler.ingest(openVideo(
                sender, receiver, UdpMediaProtocol.FLAG_END_OF_FRAME,
                4L, 0, farShards.size(), farShards.get(0)), t0 + 6_000L);
        assertTrue(stillInWindow != null);
        assertEquals(4L, stillInWindow.frameId);
    }

    private static void testUdpSingleBlockParityCompletesFrame() throws Exception {
        byte[] secret = UdpMediaProtocol.KeyMaterial.generateRootSecret();
        UdpMediaProtocol.KeyMaterial km = UdpMediaProtocol.KeyMaterial.derive(secret, 22L);
        UdpMediaProtocol.CryptoSession sender = new UdpMediaProtocol.CryptoSession(km);
        UdpMediaProtocol.CryptoSession receiver = new UdpMediaProtocol.CryptoSession(km);
        UdpMediaProtocol.Reassembler reassembler = new UdpMediaProtocol.Reassembler();

        byte[] annexB = annexBFixture(180, 0x65);
        List<byte[]> shards = UdpMediaProtocol.makeDataFragments(annexB, 4_400L, 9L, 1200);
        assertEquals(1, shards.size());
        byte[] parity = new byte[shards.get(0).length];
        UdpMediaProtocol.GF256.addScaled(
                parity, shards.get(0), UdpMediaProtocol.GF256.coefficient(0, 0));
        UdpMediaProtocol.ParityDescriptor desc =
                new UdpMediaProtocol.ParityDescriptor(0, 1, 0, 1, shards.get(0).length);
        byte[] dgParity = sender.seal(
                UdpMediaProtocol.DIR_SENDER_TO_RECEIVER,
                UdpMediaProtocol.PACKET_VIDEO_PARITY,
                UdpMediaProtocol.FLAG_KEYFRAME,
                80_000L, 7L, desc.encodedFragIndex(), desc.encodedFragCount(), parity);
        UdpMediaProtocol.FrameEnvelope recovered = reassembler.ingest(
                receiver.open(dgParity, dgParity.length, UdpMediaProtocol.DIR_SENDER_TO_RECEIVER),
                9_000_000_000L);
        assertTrue(recovered != null);
        assertTrue(recovered.recoveredByFec);
        assertEquals(7L, recovered.frameId);
        assertEquals(4_400L, recovered.captureTimestampMs);
        assertEquals(9L, recovered.configVersion);
        assertTrue(java.util.Arrays.equals(annexB, recovered.annexB));
    }

    private static byte[] annexBFixture(int length, int nalType) {
        byte[] annexB = new byte[length];
        annexB[0] = 0;
        annexB[1] = 0;
        annexB[2] = 0;
        annexB[3] = 1;
        annexB[4] = (byte) nalType;
        for (int i = 5; i < annexB.length; i++) {
            annexB[i] = (byte) ((i * 17 + nalType) & 0xFF);
        }
        return annexB;
    }

    private static UdpMediaProtocol.AuthenticatedPacket openVideo(
            UdpMediaProtocol.CryptoSession sender,
            UdpMediaProtocol.CryptoSession receiver,
            int flags, long frameId, int fragIndex, int fragCount, byte[] shard) throws Exception {
        byte[] datagram = sender.seal(
                UdpMediaProtocol.DIR_SENDER_TO_RECEIVER,
                UdpMediaProtocol.PACKET_VIDEO_DATA,
                flags, 50_000L, frameId, fragIndex, fragCount, shard);
        return receiver.open(datagram, datagram.length, UdpMediaProtocol.DIR_SENDER_TO_RECEIVER);
    }

    private static void testUdpCursorAndAudioCodecsAndSessionLoopback() throws Exception {
        UdpMediaProtocol.CursorPayload cursor =
                new UdpMediaProtocol.CursorPayload(99L, 0.25f, 0.75f, true);
        byte[] encodedCursor = cursor.encode();
        assertEquals(UdpMediaProtocol.CursorPayload.BYTE_LENGTH, encodedCursor.length);
        UdpMediaProtocol.CursorPayload decodedCursor = UdpMediaProtocol.CursorPayload.decode(encodedCursor);
        assertEquals(99L, decodedCursor.sequence);
        assertEquals(0.25f, decodedCursor.normalizedX);
        assertEquals(0.75f, decodedCursor.normalizedY);
        assertTrue(decodedCursor.visible);

        boolean rejectedBadCursor = false;
        try {
            new UdpMediaProtocol.CursorPayload(1L, 1.5f, 0.5f, true);
        } catch (IllegalArgumentException expected) {
            rejectedBadCursor = true;
        }
        assertTrue(rejectedBadCursor);

        byte[] pcm = new byte[960]; // 5ms stereo 48kHz S16LE
        for (int i = 0; i < pcm.length; i++) {
            pcm[i] = (byte) (i & 0xFF);
        }
        UdpMediaProtocol.AudioPayload audio = new UdpMediaProtocol.AudioPayload(
                42L, 123_456L, 48_000, 2, UdpMediaProtocol.AudioPayload.FORMAT_S16LE_PCM, pcm);
        byte[] encodedAudio = audio.encode();
        assertEquals(UdpMediaProtocol.AudioPayload.HEADER_BYTES + pcm.length, encodedAudio.length);
        UdpMediaProtocol.AudioPayload decodedAudio = UdpMediaProtocol.AudioPayload.decode(encodedAudio);
        assertEquals(42L, decodedAudio.audioSeq);
        assertEquals(123_456L, decodedAudio.captureTimestampMs);
        assertEquals(48_000, decodedAudio.sampleRate);
        assertEquals(2, decodedAudio.channels);
        assertEquals(0, decodedAudio.formatFlags);
        assertTrue(java.util.Arrays.equals(pcm, decodedAudio.pcmBytes));

        // Reject oversize (>1152), unaligned stereo (odd byte count), and non-zero formatFlags.
        for (int badCase = 0; badCase < 4; badCase++) {
            boolean rejected = false;
            try {
                if (badCase == 0) {
                    new UdpMediaProtocol.AudioPayload(1L, 1L, 48_000, 2, 0, new byte[1156]);
                } else if (badCase == 1) {
                    new UdpMediaProtocol.AudioPayload(1L, 1L, 48_000, 2, 0, new byte[6]);
                } else if (badCase == 2) {
                    new UdpMediaProtocol.AudioPayload(1L, 1L, 48_000, 2, 2, new byte[8]);
                } else {
                    new UdpMediaProtocol.AudioPayload(1L, 1L, 44_100, 2, 1, new byte[7]);
                }
            } catch (IllegalArgumentException expected) {
                rejected = true;
            }
            assertTrue(rejected);
        }

        // Opus non-4-byte-aligned compressed payload + TcpAudioFrame <= 4 KiB roundtrip
        UdpMediaProtocol.AudioPayload opusPkt = new UdpMediaProtocol.AudioPayload(
                77L, 1_700_000_000_500L, 48_000, 2,
                UdpMediaProtocol.AudioPayload.FORMAT_OPUS,
                new byte[] {(byte) 0xF8, (byte) 0xFF, (byte) 0xFE, 1, 2, 3, 4});
        String tcpAudioJson = UdpMediaProtocol.TcpAudioFrame.encodeJson(opusPkt);
        assertTrue(tcpAudioJson != null && tcpAudioJson.length() <= UdpMediaProtocol.TcpAudioFrame.MAX_CONTROL_BYTES);
        UdpMediaProtocol.AudioPayload decodedTcpOpus = UdpMediaProtocol.TcpAudioFrame.decodeJson(tcpAudioJson);
        assertTrue(decodedTcpOpus != null);
        assertEquals(77L, decodedTcpOpus.audioSeq);
        assertEquals(UdpMediaProtocol.AudioPayload.FORMAT_OPUS, decodedTcpOpus.formatFlags);
        assertTrue(java.util.Arrays.equals(opusPkt.pcmBytes, decodedTcpOpus.pcmBytes));

        StringBuilder oversizeAudioJson = new StringBuilder(5_000);
        oversizeAudioJson.append("{\"type\":\"audioFrame\",\"payload\":\"");
        while (oversizeAudioJson.length() <= UdpMediaProtocol.TcpAudioFrame.MAX_CONTROL_BYTES) {
            oversizeAudioJson.append("AAAA");
        }
        oversizeAudioJson.append("\"}");
        assertEquals(null, UdpMediaProtocol.TcpAudioFrame.decodeJson(oversizeAudioJson.toString()));

        // Loopback through UdpMediaReceiverSession for PACKET_CURSOR (5) and PACKET_AUDIO (6).
        byte[] secret = UdpMediaProtocol.KeyMaterial.generateRootSecret();
        long epoch = 21L;
        try (java.net.DatagramSocket senderSock =
                new java.net.DatagramSocket(new java.net.InetSocketAddress("127.0.0.1", 0))) {
            String b64Secret = java.util.Base64.getEncoder().encodeToString(secret);
            String cfgJson = "{\"type\":\"udpMediaConfig\",\"version\":1,\"sessionEpoch\":"
                    + epoch + ",\"udpPort\":" + senderSock.getLocalPort()
                    + ",\"rootSecret\":\"" + b64Secret + "\",\"maxPayloadBytes\":1200}";
            UdpMediaProtocol.ConfigMessage cfg = UdpMediaProtocol.ConfigMessage.parseJson(cfgJson);
            java.util.concurrent.CountDownLatch cursorLatch = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch audioLatch = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.atomic.AtomicReference<UdpMediaProtocol.CursorPayload> gotCursor =
                    new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.atomic.AtomicReference<UdpMediaProtocol.AudioPayload> gotAudio =
                    new java.util.concurrent.atomic.AtomicReference<>();

            try (UdpMediaReceiverSession session = UdpMediaReceiverSession.start(
                    2L,
                    cfg,
                    "127.0.0.1",
                    new UdpMediaReceiverSession.Listener() {
                        @Override
                        public void onFrameReady(
                                long gen, long sesEpoch, UdpMediaProtocol.FrameEnvelope frame) {
                        }

                        @Override
                        public void onKeyframeNeeded(long gen, long sesEpoch, String reason) {
                        }

                        @Override
                        public void onCursor(
                                long gen, long sesEpoch, UdpMediaProtocol.CursorPayload c) {
                            gotCursor.set(c);
                            cursorLatch.countDown();
                        }

                        @Override
                        public void onAudio(
                                long gen, long sesEpoch, UdpMediaProtocol.AudioPayload a) {
                            gotAudio.set(a);
                            audioLatch.countDown();
                        }
                    })) {
                UdpMediaProtocol.CryptoSession senderCrypto =
                        new UdpMediaProtocol.CryptoSession(UdpMediaProtocol.KeyMaterial.derive(secret, epoch));
                byte[] dgCursor = senderCrypto.seal(
                        UdpMediaProtocol.DIR_SENDER_TO_RECEIVER,
                        UdpMediaProtocol.PACKET_CURSOR,
                        0, 60_000L, 0L, 0, 1, encodedCursor);
                byte[] dgAudio = senderCrypto.seal(
                        UdpMediaProtocol.DIR_SENDER_TO_RECEIVER,
                        UdpMediaProtocol.PACKET_AUDIO,
                        0, 61_000L, 42L, 0, 1, encodedAudio);
                java.net.InetSocketAddress dest =
                        new java.net.InetSocketAddress("127.0.0.1", session.localPort());
                senderSock.send(new java.net.DatagramPacket(dgCursor, dgCursor.length, dest));
                senderSock.send(new java.net.DatagramPacket(dgAudio, dgAudio.length, dest));

                assertTrue(cursorLatch.await(2, java.util.concurrent.TimeUnit.SECONDS));
                assertTrue(audioLatch.await(2, java.util.concurrent.TimeUnit.SECONDS));
                assertEquals(99L, gotCursor.get().sequence);
                assertEquals(42L, gotAudio.get().audioSeq);
                assertTrue(java.util.Arrays.equals(pcm, gotAudio.get().pcmBytes));
            }
        }
    }

    private static void testAndroidStylusInputTranslation() {
        AndroidStylusInput stylus = new AndroidStylusInput();

        // 1. Unnegotiated fallback: hover ignored, contact emits touch fallback.
        assertEquals(0, stylus.onMotionEvent(
                AndroidStylusInput.ACTION_HOVER_MOVE,
                AndroidStylusInput.TOOL_TYPE_STYLUS,
                500, 250, 1000, 1000, 0.0, 0.2, 0.0, 0.0, 0).size());
        List<String> fallbackDown = stylus.onMotionEvent(
                AndroidStylusInput.ACTION_DOWN,
                AndroidStylusInput.TOOL_TYPE_STYLUS,
                500, 250, 1000, 1000, 0.6, 0.2, 0.0, 0.0, 0);
        assertEquals(1, fallbackDown.size());
        assertEquals("{\"type\":\"touch\",\"phase\":\"began\",\"x\":0.5,\"y\":0.25}", fallbackDown.get(0));

        // Mid-stroke negotiation to pencil-v2 must NOT switch an in-flight touch stroke!
        stylus.configureFromInputConfig(true,
                "{\"type\":\"inputConfig\",\"inputCaps\":[\"pencil-v1\",\"pencil-v2\"],"
                        + "\"pencilActionStatus\":\"ready\","
                        + "\"pencilActionSession\":\"11111111-2222-4333-8444-555555555555\"}");
        List<String> fallbackUp = stylus.onMotionEvent(
                AndroidStylusInput.ACTION_UP,
                AndroidStylusInput.TOOL_TYPE_STYLUS,
                500, 250, 1000, 1000, 0.0, 0.2, 0.0, 0.0, 0);
        assertEquals(1, fallbackUp.size());
        assertEquals("{\"type\":\"touch\",\"phase\":\"ended\",\"x\":0.5,\"y\":0.25}", fallbackUp.get(0));

        // 2. Next hover & stroke use negotiated pencil-v2 over TLS; desktop-only inputConfig does not clobber!
        stylus.configureFromInputConfig(true,
                "{\"type\":\"inputConfig\",\"inputCaps\":[\"mac-input-v1\"],"
                        + "\"inputSession\":\"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\","
                        + "\"inputStatus\":\"ready\"}");
        assertTrue(stylus.isNegotiatedV2());
        assertTrue(stylus.isShortcutsAvailable());

        List<String> hoverIn = stylus.onMotionEvent(
                AndroidStylusInput.ACTION_HOVER_MOVE,
                AndroidStylusInput.TOOL_TYPE_STYLUS,
                250, 750, 1000, 1000, 0.8, Math.PI / 4.0, Math.PI / 2.0, 0.5, 0);
        assertEquals(1, hoverIn.size());
        assertContains(hoverIn.get(0), "\"type\":\"pencil2\"");
        assertContains(hoverIn.get(0), "\"phase\":\"hover\"");
        assertContains(hoverIn.get(0), "\"pressure\":0");
        assertContains(hoverIn.get(0), "\"azimuth\":0");
        assertContains(hoverIn.get(0), "\"tool\":\"pen\"");

        List<String> hoverExit = stylus.onMotionEvent(
                AndroidStylusInput.ACTION_HOVER_EXIT,
                AndroidStylusInput.TOOL_TYPE_STYLUS,
                250, 750, 1000, 1000, 0.0, 0.0, 0.0, 0.0, 0);
        assertEquals(1, hoverExit.size());
        assertEquals("{\"type\":\"proximity\",\"entering\":false,\"x\":0.25,\"y\":0.75}", hoverExit.get(0));

        // Eraser via secondary barrel button or TOOL_TYPE_ERASER.
        List<String> eraserDown = stylus.onMotionEvent(
                AndroidStylusInput.ACTION_DOWN,
                AndroidStylusInput.TOOL_TYPE_STYLUS,
                100, 200, 1000, 1000, 0.75, 0.0, 0.0, 0.0,
                AndroidStylusInput.BUTTON_STYLUS_SECONDARY);
        assertEquals(1, eraserDown.size());
        assertContains(eraserDown.get(0), "\"tool\":\"eraser\"");
        assertContains(eraserDown.get(0), "\"pressure\":0.75");

        List<String> cancelled = stylus.cancelActiveInput();
        assertEquals(1, cancelled.size());
        assertContains(cancelled.get(0), "\"phase\":\"cancel\"");
        assertContains(cancelled.get(0), "\"pressure\":0");

        // pencilAction monotonic sequence over TLS, rejected when unencrypted.
        assertEquals(
                "{\"type\":\"pencilAction\",\"inputSession\":\"11111111-2222-4333-8444-555555555555\",\"sequence\":1,\"action\":\"undo\"}",
                stylus.nextPencilActionJson(AndroidStylusInput.RemoteAction.UNDO));
        assertEquals(
                "{\"type\":\"pencilAction\",\"inputSession\":\"11111111-2222-4333-8444-555555555555\",\"sequence\":2,\"action\":\"redo\"}",
                stylus.nextPencilActionJson(AndroidStylusInput.RemoteAction.REDO));

        stylus.configureFromInputConfig(false,
                "{\"type\":\"inputConfig\",\"inputCaps\":[\"pencil-v1\",\"pencil-v2\"]}");
        assertTrue(stylus.isNegotiatedV1());
        assertFalse(stylus.isNegotiatedV2());
        assertEquals(null, stylus.nextPencilActionJson(AndroidStylusInput.RemoteAction.UNDO));
    }

    private static void testAndroidDesktopInputTranslation() {
        AndroidDesktopInput desktop = new AndroidDesktopInput();
        String grantJson = "{\"type\":\"inputConfig\",\"inputCaps\":[\"mac-input-v1\"],"
                + "\"inputSession\":\"11111111-2222-4333-8444-555555555555\","
                + "\"inputStatus\":\"ready\"}";

        // Must require TLS encryption.
        desktop.configureFromInputConfig(false, grantJson);
        assertFalse(desktop.isGranted());

        desktop.configureFromInputConfig(true, grantJson);
        assertTrue(desktop.isGranted());

        // Pencil-only inputConfig must NOT revoke active desktop session!
        desktop.configureFromInputConfig(true,
                "{\"type\":\"inputConfig\",\"inputCaps\":[\"pencil-v1\",\"pencil-v2\"],"
                        + "\"pencilActionStatus\":\"ready\","
                        + "\"pencilActionSession\":\"22222222-3333-4444-8555-666666666666\"}");
        assertTrue(desktop.isGranted());

        // Mouse primary double-click + scroll clamping.
        List<String> click1Down = desktop.onPointerEvent(
                AndroidDesktopInput.ACTION_BUTTON_PRESS,
                500, 500, 1000, 1000, AndroidDesktopInput.BUTTON_PRIMARY, 0, 0, 0, 1_000L);
        assertEquals(1, click1Down.size());
        assertContains(click1Down.get(0), "\"kind\":\"buttonDown\"");
        assertContains(click1Down.get(0), "\"button\":0,\"clicks\":1");
        desktop.onPointerEvent(
                AndroidDesktopInput.ACTION_BUTTON_RELEASE,
                500, 500, 1000, 1000, 0, 0, 0, 0, 1_050L);

        List<String> click2Down = desktop.onPointerEvent(
                AndroidDesktopInput.ACTION_BUTTON_PRESS,
                502, 501, 1000, 1000, AndroidDesktopInput.BUTTON_PRIMARY, 0, 0, 0, 1_200L);
        assertContains(click2Down.get(0), "\"button\":0,\"clicks\":2");
        desktop.onPointerEvent(
                AndroidDesktopInput.ACTION_BUTTON_RELEASE,
                502, 501, 1000, 1000, 0, 0, 0, 0, 1_240L);

        // Modifier keys emit "kind":"modifiers", NEVER forbidden keyDown/keyUp 54..63!
        String shiftDown = desktop.onKeyEvent(
                true, AndroidDesktopInput.KEYCODE_SHIFT_LEFT, AndroidDesktopInput.META_SHIFT_ON, 0);
        assertTrue(shiftDown != null);
        assertContains(shiftDown, "\"kind\":\"modifiers\",\"modifiers\":1");
        assertFalse(shiftDown.contains("\"keyCode\""));
        // Redundant modifier repeat with unchanged bitmask is suppressed.
        assertEquals(null, desktop.onKeyEvent(
                true, AndroidDesktopInput.KEYCODE_SHIFT_LEFT, AndroidDesktopInput.META_SHIFT_ON, 1));

        List<String> scroll = desktop.onPointerEvent(
                AndroidDesktopInput.ACTION_SCROLL,
                500, 500, 1000, 1000, 0, -200.0, 1.5, AndroidDesktopInput.META_SHIFT_ON, 1_300L);
        assertEquals(1, scroll.size());
        assertContains(scroll.get(0), "\"kind\":\"scroll\"");
        assertContains(scroll.get(0), "\"dx\":4096,\"dy\":60,\"modifiers\":1");

        // Key mapping checks: A (29 -> 0), NUMPAD_8 (152 -> 91, NOT 90/F20!), F20 (333 -> 90).
        assertEquals(Integer.valueOf(0), AndroidDesktopInput.mapAndroidKeyCodeToMac(29));
        assertEquals(Integer.valueOf(91), AndroidDesktopInput.mapAndroidKeyCodeToMac(152));
        assertEquals(Integer.valueOf(90), AndroidDesktopInput.mapAndroidKeyCodeToMac(333));

        // System-reserved keys (e.g. VOLUME_UP=24, BACK=4) return null so Android OS handles them.
        assertEquals(null, desktop.onKeyEvent(true, 24, 0, 0));
        assertEquals(null, desktop.onKeyEvent(true, 4, 0, 0));

        // Enforce 16 concurrent held keys cap, then releaseAll() clears held state cleanly.
        for (int i = 0; i < 16; i++) {
            String kd = desktop.onKeyEvent(true, 29 + i, AndroidDesktopInput.META_SHIFT_ON, 0);
            assertTrue(kd != null);
            assertContains(kd, "\"kind\":\"keyDown\"");
        }
        // 17th distinct key while 16 are held must be dropped.
        assertEquals(null, desktop.onKeyEvent(true, 29 + 16, AndroidDesktopInput.META_SHIFT_ON, 0));

        String rel = desktop.releaseAll();
        assertTrue(rel != null);
        assertContains(rel, "\"kind\":\"releaseAll\",\"modifiers\":0");
        assertEquals(null, desktop.releaseAll());
    }

    private static final class BitWriter {
        private final List<Boolean> bits = new ArrayList<>();

        void writeByte(int value) {
            for (int i = 7; i >= 0; i--) {
                writeBit(((value >> i) & 1) == 1);
            }
        }

        void writeBit(boolean bit) {
            bits.add(bit);
        }

        void writeUE(int value) {
            int codeNum = value + 1;
            int bitsRequired = 32 - Integer.numberOfLeadingZeros(codeNum);
            for (int i = 0; i < bitsRequired - 1; i++) writeBit(false);
            for (int i = bitsRequired - 1; i >= 0; i--) {
                writeBit(((codeNum >> i) & 1) == 1);
            }
        }

        byte[] toByteArray() {
            while (bits.size() % 8 != 0) bits.add(false);
            byte[] out = new byte[bits.size() / 8];
            for (int i = 0; i < bits.size(); i++) {
                if (bits.get(i)) {
                    out[i / 8] |= (byte) (1 << (7 - (i % 8)));
                }
            }
            return out;
        }
    }
}
