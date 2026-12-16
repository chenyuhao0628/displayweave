#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"

temporary="$(mktemp -d "${TMPDIR:-/tmp}/displayweave-swift-tests.XXXXXX")"
trap 'rm -rf "$temporary"' EXIT
cache="$temporary/module-cache"
mkdir -p "$cache"

tests_run=0

run_test() {
  local name="$1"
  shift
  swiftc -module-cache-path "$cache" "$@" -o "$temporary/$name"
  "$temporary/$name"
  tests_run=$((tests_run + 1))
}

settings=(
  Mac/DesktopResolution.swift
  Mac/FrameSizePolicy.swift
  Mac/RefreshRatePolicy.swift
  Mac/StreamEncodingPolicy.swift
  Mac/StreamSettings.swift
)
security=(
  Shared/AppleTransportIdentity.swift Shared/AppleTLS.swift
  Shared/SecurePairingProtocol.swift Shared/SecurePairingState.swift
  Shared/AppleSecurityStore.swift Shared/AppleSecureAdmission.swift Shared/AppleTransportSecurity.swift
)
udp_media=(
  Shared/UDPMediaProtocol.swift Shared/UDPMediaFEC.swift
  Shared/UDPMediaEngine.swift Shared/UDPDelayGradientBWE.swift
  Shared/UDPMediaTransport.swift
)

run_test ReceiverVideoFlowSelfTest \
  Shared/ReceiverVideoFlowPolicy.swift MacTests/ReceiverVideoFlowSelfTest.swift

run_test AdaptiveBitrateControllerSelfTest \
  "${settings[@]}" Mac/AdaptiveBitrateController.swift \
  MacTests/AdaptiveBitrateControllerSelfTest.swift
run_test AndroidAdbSelfTest \
  Mac/AndroidAdb.swift MacTests/AndroidAdbSelfTest.swift
run_test AndroidAdbForwardSelfTest \
  Mac/AndroidAdb.swift Mac/AndroidAdbForward.swift \
  MacTests/AndroidAdbForwardSelfTest.swift
run_test ApplicationIdentityPolicySelfTest \
  Mac/ApplicationIdentityPolicy.swift \
  MacTests/ApplicationIdentityPolicySelfTest.swift
run_test BenchmarkIntegrationPolicySelfTest \
  Mac/BenchmarkSample.swift Mac/BenchmarkIntegrationPolicy.swift \
  MacTests/BenchmarkIntegrationPolicySelfTest.swift
run_test BenchmarkSampleSelfTest \
  Mac/BenchmarkSample.swift MacTests/BenchmarkSampleSelfTest.swift
run_test ProcessCPUSamplerSelfTest \
  Mac/ProcessCPUSampler.swift MacTests/ProcessCPUSamplerSelfTest.swift
run_test BenchmarkRecorderSelfTest \
  Mac/BenchmarkSample.swift Mac/BenchmarkRecorder.swift \
  MacTests/BenchmarkRecorderSelfTest.swift
run_test BinaryFrameHeaderV2SelfTest \
  "${settings[@]}" Mac/BinaryFrameHeaderV2.swift \
  MacTests/BinaryFrameHeaderV2SelfTest.swift
run_test UDPMediaProtocolSelfTest \
  Shared/UDPMediaProtocol.swift MacTests/UDPMediaProtocolSelfTest.swift
run_test UDPMediaFECSelfTest \
  Shared/UDPMediaProtocol.swift Shared/UDPMediaFEC.swift MacTests/UDPMediaFECSelfTest.swift
run_test UDPMediaEngineSelfTest \
  Shared/UDPMediaProtocol.swift Shared/UDPMediaFEC.swift Shared/UDPMediaEngine.swift \
  MacTests/UDPMediaEngineSelfTest.swift
run_test UDPDelayGradientBWESelfTest \
  Shared/UDPMediaProtocol.swift Shared/UDPMediaFEC.swift Shared/UDPDelayGradientBWE.swift \
  MacTests/UDPDelayGradientBWESelfTest.swift
run_test UDPMediaTransportSelfTest \
  "${udp_media[@]}" MacTests/UDPMediaTransportSelfTest.swift
run_test UDPMediaAdmissionSelfTest \
  "${udp_media[@]}" MacTests/UDPMediaAdmissionSelfTest.swift
run_test DeviceCapabilitiesSelfTest \
  Mac/FrameSizePolicy.swift Mac/DeviceCapabilities.swift Mac/Receiver/ReceiverWireProtocol.swift \
  MacTests/DeviceCapabilitiesSelfTest.swift
run_test HelloReconfigurationPolicySelfTest \
  Mac/FrameSizePolicy.swift Mac/DeviceCapabilities.swift Mac/Receiver/ReceiverWireProtocol.swift \
  Mac/HelloReconfigurationPolicy.swift \
  MacTests/HelloReconfigurationPolicySelfTest.swift
run_test KeyframePolicySelfTest \
  "${settings[@]}" Mac/KeyframePolicy.swift MacTests/KeyframePolicySelfTest.swift
run_test EncoderSessionFactorySelfTest \
  "${settings[@]}" Mac/EncoderSessionFactory.swift Mac/SessionLifetime.swift \
  MacTests/EncoderSessionFactorySelfTest.swift
run_test EncoderWorkQueueSelfTest \
  Mac/EncoderWorkQueue.swift MacTests/EncoderWorkQueueSelfTest.swift
run_test EncoderLoadControllerSelfTest \
  "${settings[@]}" Mac/EncoderLoadController.swift MacTests/EncoderLoadControllerSelfTest.swift
run_test CaptureRecoverySelfTest \
  Mac/CaptureRecovery.swift Mac/CaptureSourceCheck.swift MacTests/CaptureRecoverySelfTest.swift
run_test CaptureFramePolicySelfTest \
  Mac/CaptureFramePolicy.swift MacTests/CaptureFramePolicySelfTest.swift
run_test DisplayRecoverySelfTest \
  Mac/OriginRestore.swift Mac/DisplayArrangement.swift Mac/DisplayUnitCoordinator.swift MacTests/DisplayRecoverySelfTest.swift
run_test LogPoliciesSelfTest \
  Mac/LogPolicies.swift MacTests/LogPoliciesSelfTest.swift
run_test KeyframeRequestPolicySelfTest \
  Mac/FrameDropPolicy.swift MacTests/KeyframeRequestPolicySelfTest.swift
run_test MacSenderTestPatternContractSelfTest \
  -parse-as-library MacTests/MacSenderTestPatternContractSelfTest.swift
run_test MetalRenderPassOrderingSelfTest \
  -parse-as-library MacTests/MetalRenderPassOrderingSelfTest.swift
run_test ReceiverSceneLifecyclePolicySelfTest \
  iOS/ReceiverSceneLifecyclePolicy.swift \
  MacTests/ReceiverSceneLifecyclePolicySelfTest.swift
run_test RefreshRatePolicySelfTest \
  Mac/RefreshRatePolicy.swift MacTests/RefreshRatePolicySelfTest.swift
run_test SendQueuePolicySelfTest \
  "${settings[@]}" Mac/GenerationWorkCounter.swift Mac/SendQueuePolicy.swift \
  Mac/FrameDropPolicy.swift MacTests/SendQueuePolicySelfTest.swift
run_test CursorLatencySelfTest \
  Mac/LatestValueRelay.swift Mac/CursorEcho.swift Shared/ReceiverFrameDecoder.swift \
  MacTests/CursorLatencySelfTest.swift
run_test CursorWireSelfTest \
  Mac/LatestValueRelay.swift Mac/CursorEcho.swift Shared/ReceiverFrameDecoder.swift \
  MacTests/CursorWireSelfTest.swift
run_test StreamEncodingPolicySelfTest \
  "${settings[@]}" MacTests/StreamEncodingPolicySelfTest.swift
run_test StreamSettingsSelfTest \
  "${settings[@]}" MacTests/StreamSettingsSelfTest.swift
run_test DesktopResolutionSelfTest \
  "${settings[@]}" Mac/DeviceCapabilities.swift Mac/Receiver/ReceiverWireProtocol.swift \
  Mac/MacReceiverPolicy.swift MacTests/DesktopResolutionSelfTest.swift
run_test DesktopMatchMonitorSelfTest \
  Mac/DesktopMatchMonitor.swift MacTests/DesktopMatchMonitorSelfTest.swift
run_test DesktopMatchDisplaysSelfTest \
  Mac/DesktopResolution.swift Mac/DisplayArrangement.swift Mac/DesktopMatchDisplays.swift \
  MacTests/DesktopMatchDisplaysSelfTest.swift
run_test AppleVideoPolicySelfTest \
  "${settings[@]}" Mac/DeviceCapabilities.swift Mac/Receiver/ReceiverWireProtocol.swift \
  Shared/ReceiverVideoBitstream.swift Shared/AppleVideoPolicy.swift \
  Mac/MacReceiverPolicy.swift MacTests/AppleVideoPolicySelfTest.swift
run_test TestPatternLifecycleSelfTest \
  -DDEBUG \
  Shared/BoundedLogWriter.swift Mac/Log.swift Mac/TestPatternWindow.swift \
  MacTests/TestPatternLifecycleSelfTest.swift
run_test TransportSelectionPolicySelfTest \
  "${settings[@]}" Mac/TransportSelectionPolicy.swift \
  MacTests/TransportSelectionPolicySelfTest.swift
run_test UpdateConfigurationSelfTest \
  Mac/UpdateFeedPolicy.swift MacTests/UpdateConfigurationSelfTest.swift
run_test UpdateReleasePolicySelfTest \
  -parse-as-library MacTests/UpdateReleasePolicySelfTest.swift


run_test MacReceiverPolicySelfTest \
  "${settings[@]}" Mac/DeviceCapabilities.swift Mac/MacReceiverPolicy.swift \
  Mac/Receiver/ReceiverWireProtocol.swift Shared/ReceiverFrameDecoder.swift \
  MacTests/MacReceiverPolicySelfTest.swift

run_test MacReceiverNetworkSelfTest \
  "${security[@]}" "${udp_media[@]}" \
  Mac/EncoderHardwareCapabilities.swift Mac/Receiver/ReceiverWireProtocol.swift Shared/ReceiverFrameDecoder.swift \
  Shared/ReceiverCursorImage.swift Shared/ReceiverVideoBitstream.swift Shared/AppleVideoPolicy.swift Shared/DesktopInputProtocol.swift Shared/InputSendBudget.swift Mac/LatestValueRelay.swift Shared/ReceiverVideoFlowPolicy.swift Mac/Receiver/MacVideoRenderer.swift Mac/Receiver/StreamReceiver.swift MacTests/ReceiverTestSupport.swift MacTests/MacReceiverNetworkSelfTest.swift

run_test MacReceiverBackpressureSelfTest \
  "${security[@]}" "${udp_media[@]}" \
  Mac/EncoderHardwareCapabilities.swift Mac/Receiver/ReceiverWireProtocol.swift Shared/ReceiverFrameDecoder.swift \
  Shared/ReceiverCursorImage.swift Shared/ReceiverVideoBitstream.swift Shared/AppleVideoPolicy.swift Shared/DesktopInputProtocol.swift Shared/InputSendBudget.swift Mac/LatestValueRelay.swift Shared/ReceiverVideoFlowPolicy.swift Mac/Receiver/MacVideoRenderer.swift Mac/Receiver/StreamReceiver.swift MacTests/ReceiverTestSupport.swift MacTests/MacReceiverBackpressureSelfTest.swift

run_test MacReceiverFirstVideoSelfTest \
  "${security[@]}" "${udp_media[@]}" \
  Mac/EncoderHardwareCapabilities.swift Mac/Receiver/ReceiverWireProtocol.swift Shared/ReceiverFrameDecoder.swift \
  Shared/ReceiverCursorImage.swift Shared/ReceiverVideoBitstream.swift Shared/AppleVideoPolicy.swift Shared/DesktopInputProtocol.swift Shared/InputSendBudget.swift Mac/LatestValueRelay.swift Shared/ReceiverVideoFlowPolicy.swift Mac/Receiver/MacVideoRenderer.swift Mac/Receiver/StreamReceiver.swift MacTests/ReceiverTestSupport.swift MacTests/MacReceiverFirstVideoSelfTest.swift

run_test MacRoleControllerSelfTest \
  Mac/MacRoleController.swift MacTests/MacRoleControllerSelfTest.swift

run_test UsbmuxCancellationSelfTest \
  Shared/BoundedLogWriter.swift Mac/Usbmux.swift Mac/Log.swift MacTests/UsbmuxCancellationSelfTest.swift

run_test SessionLifetimeSelfTest \
  Mac/SessionLifetime.swift MacTests/SessionLifetimeSelfTest.swift
run_test ConnectionDiagnosticsSelfTest \
  Mac/ConnectionDiagnostics.swift MacTests/ConnectionDiagnosticsSelfTest.swift
run_test ConnectionRecoveryFaultSelfTest \
  "${settings[@]}" Mac/TransportSelectionPolicy.swift Mac/ReceiverControlLivenessPolicy.swift \
  MacTests/ConnectionRecoveryFaultSelfTest.swift

run_test BoundedLogWriterSelfTest \
  Shared/BoundedLogWriter.swift MacTests/BoundedLogWriterSelfTest.swift

run_test TouchPressPolicySelfTest \
  iOS/TouchPressPolicy.swift MacTests/TouchPressPolicySelfTest.swift

run_test InputValidationPolicySelfTest \
  Mac/InputValidationPolicy.swift MacTests/InputValidationPolicySelfTest.swift

run_test PermissionMonitorSelfTest \
  Mac/PermissionMonitor.swift MacTests/PermissionMonitorSelfTest.swift

run_test ReceiverCursorImageSelfTest \
  Shared/ReceiverCursorImage.swift MacTests/ReceiverCursorImageSelfTest.swift

run_test ReceiverVideoBitstreamSelfTest \
  Mac/EncoderHardwareCapabilities.swift Shared/ReceiverVideoBitstream.swift Shared/AppleVideoPolicy.swift MacTests/ReceiverTestSupport.swift \
  MacTests/ReceiverVideoBitstreamSelfTest.swift

run_test DirectCableSelfTest \
  Mac/DirectCable.swift MacTests/DirectCableSelfTest.swift
run_test MacLANHandoverSelfTest \
  Mac/MacLANHandoverPolicy.swift MacTests/MacLANHandoverSelfTest.swift
run_test TransportIdentitySelfTest \
  Shared/AppleTransportIdentity.swift Shared/AppleTLS.swift MacTests/TransportIdentitySelfTest.swift
run_test SecurePairingSelfTest \
  Shared/AppleTransportIdentity.swift Shared/SecurePairingProtocol.swift Shared/SecurePairingState.swift \
  Shared/AppleSecurityStore.swift MacTests/SecurePairingSelfTest.swift
run_test SecureTLSNetworkSelfTest \
  Shared/AppleTransportIdentity.swift Shared/AppleTLS.swift MacTests/SecureTLSNetworkSelfTest.swift
run_test SecureAdmissionSelfTest \
  Shared/AppleTransportIdentity.swift Shared/AppleTLS.swift Shared/SecurePairingProtocol.swift \
  Shared/SecurePairingState.swift Shared/AppleSecureAdmission.swift MacTests/SecureAdmissionSelfTest.swift
run_test UsbmuxTLSRelaySelfTest \
  Shared/AppleTransportIdentity.swift Mac/UsbmuxTLSRelay.swift MacTests/UsbmuxTLSRelaySelfTest.swift
run_test USBAccessorySelfTest \
  "${settings[@]}" "${security[@]}" Shared/BoundedLogWriter.swift Mac/Log.swift \
  Mac/AndroidUSBFunction.swift Mac/USBAccessory.swift Mac/UsbmuxTLSRelay.swift \
  Mac/TransportSelectionPolicy.swift MacTests/USBAccessorySelfTest.swift
run_test SecureTransportPlanSelfTest \
  "${security[@]}" MacTests/SecureTransportPlanSelfTest.swift
run_test MacSecureReceiverSelfTest \
  "${security[@]}" "${udp_media[@]}" \
  Mac/EncoderHardwareCapabilities.swift Mac/Receiver/ReceiverWireProtocol.swift Shared/ReceiverFrameDecoder.swift \
  Shared/ReceiverCursorImage.swift Shared/ReceiverVideoBitstream.swift Shared/AppleVideoPolicy.swift \
  Shared/DesktopInputProtocol.swift Shared/InputSendBudget.swift Mac/LatestValueRelay.swift Shared/ReceiverVideoFlowPolicy.swift Mac/Receiver/MacVideoRenderer.swift Mac/Receiver/StreamReceiver.swift Shared/PencilProtocol.swift Shared/PencilActions.swift MacTests/ReceiverTestSupport.swift MacTests/MacSecureReceiverSelfTest.swift

run_test PencilProtocolSelfTest \
  Shared/PencilProtocol.swift MacTests/PencilProtocolSelfTest.swift
run_test InputSendBudgetSelfTest \
  Shared/InputSendBudget.swift MacTests/InputSendBudgetSelfTest.swift
run_test PencilInputInjectorSelfTest \
  Shared/PencilProtocol.swift Shared/PencilActions.swift Shared/BoundedLogWriter.swift Mac/Log.swift \
  Mac/InputValidationPolicy.swift Mac/InputInjector.swift MacTests/PencilInputInjectorSelfTest.swift

run_test DesktopInputProtocolSelfTest \
  Shared/DesktopInputProtocol.swift MacTests/DesktopInputProtocolSelfTest.swift
run_test DesktopInputSenderSelfTest \
  Shared/DesktopInputProtocol.swift Mac/DesktopInputInjector.swift Mac/DesktopInputSender.swift MacTests/DesktopInputSenderSelfTest.swift

run_test PencilAdvancedSelfTest \
  Shared/PencilProtocol.swift Shared/PencilActions.swift Shared/BoundedLogWriter.swift Mac/Log.swift \
  Mac/InputValidationPolicy.swift Mac/InputInjector.swift Mac/PencilActionSender.swift MacTests/PencilAdvancedSelfTest.swift

run_test WireContractSelfTest \
  "${settings[@]}" Shared/UDPMediaProtocol.swift Mac/BinaryFrameHeaderV2.swift Shared/ReceiverFrameDecoder.swift Shared/SenderHealthTelemetry.swift \
  Shared/DesktopInputProtocol.swift Shared/PencilProtocol.swift Shared/PencilActions.swift MacTests/WireContractSelfTest.swift

run_test MacCoreUpgradeSelfTest \
  "${settings[@]}" Shared/UDPMediaProtocol.swift \
  Mac/LatestValueRelay.swift Mac/CursorEcho.swift Shared/ReceiverFrameDecoder.swift \
  Mac/NetworkDiagnosticsPolicy.swift Mac/AudioCapturePacketizer.swift \
  Mac/Receiver/MacVideoRenderer.swift Mac/Receiver/MacAudioPlayer.swift \
  MacTests/MacCoreUpgradeSelfTest.swift

run_test AudioVisualFidelitySelfTest \
  -import-objc-header Mac/OpenSidecarMac-Bridging-Header.h \
  "${settings[@]}" "${security[@]}" "${udp_media[@]}" \
  Shared/BoundedLogWriter.swift Mac/Log.swift Mac/OriginRestore.swift Mac/DisplayArrangement.swift \
  Mac/DisplayUnitCoordinator.swift Mac/DisplayTopology.swift Mac/VirtualDisplay.swift \
  Mac/CaptureFramePolicy.swift Mac/AudioCapturePacketizer.swift \
  Mac/EncoderHardwareCapabilities.swift Mac/Receiver/ReceiverWireProtocol.swift Shared/ReceiverFrameDecoder.swift \
  Shared/ReceiverCursorImage.swift Shared/ReceiverVideoBitstream.swift Shared/AppleVideoPolicy.swift \
  Shared/DesktopInputProtocol.swift Shared/InputSendBudget.swift Mac/LatestValueRelay.swift \
  Shared/ReceiverVideoFlowPolicy.swift Mac/Receiver/MacVideoRenderer.swift Mac/Receiver/MacAudioPlayer.swift \
  Mac/Receiver/StreamReceiver.swift iOS/IOSAudioPlayer.swift MacTests/ReceiverTestSupport.swift \
  MacTests/AudioVisualFidelitySelfTest.swift

python3 tools/test-capture-configuration.py
python3 tools/test-encoder-load-integration.py
python3 tools/test-ios-video-admission.py
python3 tools/test-ios-media-lifecycle.py
python3 tools/test-mac-media-lifecycle.py
python3 tools/test-desktop-match-update.py
python3 tools/test-collect-mac-display-evidence.py
python3 tools/test-sender-recovery.py

echo "Swift standalone self-tests PASS ($tests_run suites + capture/load/admission/desktop-update/collector/media-lifecycle/sender-recovery fixtures)"
