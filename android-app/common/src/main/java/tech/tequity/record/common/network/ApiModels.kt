package tech.tequity.record.common.network

data class DeviceRegistration(val deviceId: String, val deviceToken: String)
data class PairingCodeResponse(val pairingCode: String, val expiresAt: String)
data class PairingInfo(val pairingId: String, val status: String, val counterpartDeviceId: String?)
data class CommandDto(val id: String, val type: String, val state: String, val expiresAt: String, val failureReason: String?)
data class RecordingDto(val id: String, val status: String, val durationSeconds: Int?, val stopReason: String?, val createdAt: String)
data class RegisterRequest(val role: String)
data class HeartbeatRequest(val remoteControlEnabled: Boolean)
data class FcmTokenRequest(val fcmToken: String)
data class ClaimPairingRequest(val pairingCode: String)
data class CommandUpdateRequest(val state: String, val failureReason: String? = null)
data class CreateCommandRequest(val type: String)
