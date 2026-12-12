package tech.tequity.record.common.network

import com.google.gson.annotations.SerializedName

data class DeviceRegistration(val deviceId: String, val deviceToken: String)
data class PairingCodeResponse(val pairingCode: String, val expiresAt: String)
data class PairingInfo(val pairingId: String, val status: String, val counterpartDeviceId: String?)

// The backend (backend/src/routes/commands.js `toResponse`) serializes the command id as
// `commandId`, not `id`; without this mapping Gson (no field-naming policy is configured in
// ApiClient) silently leaves `id` null. This is the full shape returned by GET and PATCH
// /api/commands/:id - NOT by POST /api/commands, which returns the narrower CommandCreatedDto.
data class CommandDto(
    @SerializedName("commandId") val id: String,
    val type: String,
    val state: String,
    val expiresAt: String,
    val failureReason: String?
)

// POST /api/commands returns only `{ commandId, state, expiresAt }` (no `type`, `failureReason`,
// `pairingId` or timestamps). Kept as its own DTO - like RecordingCreatedDto below - so CommandDto's
// non-null `type` is never silently filled with null by Gson.
data class CommandCreatedDto(
    @SerializedName("commandId") val id: String,
    val state: String,
    val expiresAt: String
)
// GET /api/recordings (and the single-recording shape it's built from) serializes the id as
// `id` - this DTO is valid as-is for that response.
data class RecordingDto(val id: String, val status: String, val durationSeconds: Int?, val stopReason: String?, val createdAt: String)

// POST /api/recordings (backend/src/routes/recordings.js) returns a different, narrower shape
// than RecordingDto: `res.status(201).json({ recordingId: recording.id, status: recording.status })`
// - notably the id key is `recordingId`, not `id`, and there's no durationSeconds/stopReason/
// createdAt. Kept as its own DTO rather than overloading RecordingDto for both shapes.
data class RecordingCreatedDto(@SerializedName("recordingId") val id: String, val status: String)
data class RegisterRequest(val role: String)
data class HeartbeatRequest(val remoteControlEnabled: Boolean)
data class FcmTokenRequest(val fcmToken: String)
data class ClaimPairingRequest(val pairingCode: String)
data class CommandUpdateRequest(val state: String, val failureReason: String? = null)
data class CreateCommandRequest(val type: String)
