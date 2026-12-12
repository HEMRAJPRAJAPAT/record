package tech.tequity.record.common.network

import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Multipart
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.Part
import retrofit2.http.Path
import retrofit2.http.Streaming

interface ApiService {
    @POST("/api/devices/register")
    suspend fun registerDevice(@Body body: RegisterRequest): DeviceRegistration

    @POST("/api/devices/heartbeat")
    suspend fun heartbeat(@Body body: HeartbeatRequest): Response<Unit>

    @POST("/api/devices/fcm-token")
    suspend fun updateFcmToken(@Body body: FcmTokenRequest): Response<Unit>

    @POST("/api/pairings/start")
    suspend fun startPairing(): PairingCodeResponse

    @POST("/api/pairings/claim")
    suspend fun claimPairing(@Body body: ClaimPairingRequest): PairingInfo

    @GET("/api/pairings/me")
    suspend fun getMyPairing(): PairingInfo

    @POST("/api/commands")
    suspend fun createCommand(@Body body: CreateCommandRequest): CommandCreatedDto

    @PATCH("/api/commands/{id}")
    suspend fun updateCommand(@Path("id") id: String, @Body body: CommandUpdateRequest): CommandDto

    @GET("/api/commands/{id}")
    suspend fun getCommand(@Path("id") id: String): CommandDto

    @Multipart
    @POST("/api/recordings")
    suspend fun uploadRecording(
        @Part file: MultipartBody.Part,
        @Part("startCommandId") startCommandId: RequestBody,
        @Part("stopCommandId") stopCommandId: RequestBody?,
        @Part("durationSeconds") durationSeconds: RequestBody,
        @Part("stopReason") stopReason: RequestBody
    ): RecordingCreatedDto

    @GET("/api/recordings")
    suspend fun listRecordings(): List<RecordingDto>

    @Streaming
    @GET("/api/recordings/{id}/file")
    suspend fun downloadRecording(@Path("id") id: String): Response<ResponseBody>
}
