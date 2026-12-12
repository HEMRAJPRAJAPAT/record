package tech.tequity.record.controller.commands

import kotlinx.coroutines.CancellationException
import retrofit2.HttpException
import tech.tequity.record.common.network.ApiService
import tech.tequity.record.common.network.CommandCreatedDto
import tech.tequity.record.common.network.CreateCommandRequest

private const val TYPE_START_RECORDING = "START_RECORDING"
private const val TYPE_STOP_RECORDING = "STOP_RECORDING"
private const val HTTP_FORBIDDEN = 403

/**
 * Sends START/STOP commands to the backend (`POST /api/commands`, see
 * `backend/src/routes/commands.js`) on the controller's behalf.
 *
 * A successful call returns the freshly created command in `PENDING` state. Any non-2xx response
 * - notably 403 when the controller has no active pairing - is mapped to a [Result.failure] with
 * a message describing what went wrong, rather than propagating the raw [HttpException].
 */
class CommandSender(private val api: ApiService) {

    suspend fun sendStart(): Result<CommandCreatedDto> = send(TYPE_START_RECORDING)

    suspend fun sendStop(): Result<CommandCreatedDto> = send(TYPE_STOP_RECORDING)

    private suspend fun send(type: String): Result<CommandCreatedDto> = try {
        Result.success(api.createCommand(CreateCommandRequest(type)))
    } catch (e: CancellationException) {
        throw e
    } catch (e: HttpException) {
        Result.failure(Exception(messageForHttpError(type, e), e))
    } catch (e: Exception) {
        Result.failure(Exception("Failed to send $type command: ${e.message}", e))
    }

    private fun messageForHttpError(type: String, e: HttpException): String = when (e.code()) {
        HTTP_FORBIDDEN -> "No active pairing; pair with a recorder before sending commands"
        else -> "Failed to send $type command (HTTP ${e.code()})"
    }
}
