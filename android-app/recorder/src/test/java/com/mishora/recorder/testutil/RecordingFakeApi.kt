package com.mishora.recorder.testutil

import java.util.Collections
import kotlinx.coroutines.CompletableDeferred
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.ResponseBody
import retrofit2.Response
import com.mishora.common.network.ApiService
import com.mishora.common.network.ClaimPairingRequest
import com.mishora.common.network.CommandCreatedDto
import com.mishora.common.network.CommandDto
import com.mishora.common.network.CommandUpdateRequest
import com.mishora.common.network.CreateCommandRequest
import com.mishora.common.network.DeviceRegistration
import com.mishora.common.network.FcmTokenRequest
import com.mishora.common.network.HeartbeatRequest
import com.mishora.common.network.PairingCodeResponse
import com.mishora.common.network.PairingInfo
import com.mishora.common.network.RecordingCreatedDto
import com.mishora.common.network.RecordingDto
import com.mishora.common.network.RegisterRequest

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
