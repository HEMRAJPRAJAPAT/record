package tech.tequity.record.recorder.testutil

import java.util.Collections
import kotlinx.coroutines.CompletableDeferred
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.ResponseBody
import retrofit2.Response
import tech.tequity.record.common.network.ApiService
import tech.tequity.record.common.network.ClaimPairingRequest
import tech.tequity.record.common.network.CommandCreatedDto
import tech.tequity.record.common.network.CommandDto
import tech.tequity.record.common.network.CommandUpdateRequest
import tech.tequity.record.common.network.CreateCommandRequest
import tech.tequity.record.common.network.DeviceRegistration
import tech.tequity.record.common.network.FcmTokenRequest
import tech.tequity.record.common.network.HeartbeatRequest
import tech.tequity.record.common.network.PairingCodeResponse
import tech.tequity.record.common.network.PairingInfo
import tech.tequity.record.common.network.RecordingCreatedDto
import tech.tequity.record.common.network.RecordingDto
import tech.tequity.record.common.network.RegisterRequest

/**
 * Fake [ApiService] that records every `updateCommand` / `updateFcmToken` call (thread-safe, as
 * commands run on real dispatchers in some tests). [updateCommandGate], if set, makes every
 * `updateCommand` suspend until it is completed — used to hold a command mid-flight.
 * [updateCommandError], if set, is thrown from every `updateCommand`.
 */
class RecordingFakeApi : ApiService {
    data class Update(val commandId: String, val state: String, val failureReason: String?)

    val updates: MutableList<Update> = Collections.synchronizedList(mutableListOf())
    val fcmTokens: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Volatile var updateCommandGate: CompletableDeferred<Unit>? = null
    @Volatile var updateCommandError: Exception? = null

    fun statesFor(commandId: String): List<String> =
        synchronized(updates) { updates.filter { it.commandId == commandId }.map { it.state } }

    fun lastFor(commandId: String): Update? =
        synchronized(updates) { updates.lastOrNull { it.commandId == commandId } }

    override suspend fun updateCommand(id: String, body: CommandUpdateRequest): CommandDto {
        updateCommandGate?.await()
        updateCommandError?.let { throw it }
        updates.add(Update(id, body.state, body.failureReason))
        return CommandDto(id, "UNKNOWN", body.state, "2026-12-11T00:00:00Z", body.failureReason)
    }

    override suspend fun updateFcmToken(body: FcmTokenRequest): Response<Unit> {
        fcmTokens.add(body.fcmToken)
        return Response.success(Unit)
    }

    override suspend fun registerDevice(body: RegisterRequest): DeviceRegistration = unused()
    override suspend fun heartbeat(body: HeartbeatRequest): Response<Unit> = unused()
    override suspend fun startPairing(): PairingCodeResponse = unused()
    override suspend fun claimPairing(body: ClaimPairingRequest): PairingInfo = unused()
    override suspend fun getMyPairing(): PairingInfo = unused()
    override suspend fun createCommand(body: CreateCommandRequest): CommandCreatedDto = unused()
    override suspend fun getCommand(id: String): CommandDto = unused()
    override suspend fun uploadRecording(
        file: MultipartBody.Part,
        startCommandId: RequestBody,
        stopCommandId: RequestBody?,
        durationSeconds: RequestBody,
        stopReason: RequestBody
    ): RecordingCreatedDto = unused()
    override suspend fun listRecordings(): List<RecordingDto> = unused()
    override suspend fun downloadRecording(id: String): Response<ResponseBody> = unused()

    private fun unused(): Nothing = throw UnsupportedOperationException("not used in this test")
}
