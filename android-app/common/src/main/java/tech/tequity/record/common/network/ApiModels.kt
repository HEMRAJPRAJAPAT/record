package tech.tequity.record.common.network

import com.google.gson.annotations.SerializedName

data class DeviceRegistration(val deviceId: String, val deviceToken: String)
data class PairingCodeResponse(val pairingCode: String, val expiresAt: String)
data class PairingInfo(val pairingId: String, val status: String, val counterpartDeviceId: String?)

// The backend (backend/src/routes/commands.js) serializes the command id as `commandId` in both
// the POST /api/commands and GET /api/commands/:id responses, not `id`; without this mapping
// Gson (no field-naming policy is configured in ApiClient) silently leaves `id` null.
data class CommandDto(
    @SerializedName("commandId") val id: String,
    val type: String,
    val state: String,
    val expiresAt: String,
    val failureReason: String?
)
data class RecordingDto(val id: String, val status: String, val durationSeconds: Int?, val stopReason: String?, val createdAt: String)
data class RegisterRequest(val role: String)
data class HeartbeatRequest(val remoteControlEnabled: Boolean)
data class FcmTokenRequest(val fcmToken: String)
data class ClaimPairingRequest(val pairingCode: String)
data class CommandUpdateRequest(val state: String, val failureReason: String? = null)
data class CreateCommandRequest(val type: String)
