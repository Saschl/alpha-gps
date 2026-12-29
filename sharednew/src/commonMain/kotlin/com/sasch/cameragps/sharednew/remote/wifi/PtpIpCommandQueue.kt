package com.sasch.cameragps.sharednew.remote.wifi

import com.diamondedge.logging.logging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.milliseconds

/** One instance belongs to one TCP command connection. The transport performs socket I/O off Main. */
internal interface PtpIpCommandTransport {
    suspend fun send(packet: PtpIpPacket)
    suspend fun receive(): PtpIpPacket
}

internal sealed interface PtpIpTransactionResult {
    data class Response(val response: PtpIpOperationResponse, val data: ByteArray? = null) : PtpIpTransactionResult
    /** The camera may have acted; in particular, never automatically retry a capture. */
    data object Uncertain : PtpIpTransactionResult
    data class Failure(val reason: String) : PtpIpTransactionResult
    data object Closed : PtpIpTransactionResult
}

/** Serial command lane with bounded waiting and per-connection transaction IDs. */
internal class PtpIpCommandQueue(
    private val transport: PtpIpCommandTransport,
    scope: CoroutineScope,
    private val timeoutMs: Long = 15_000,
) {
    init {
        require(timeoutMs > 0)
    }

    private class Pending(val code: Int, val parameters: List<Long>, val dataIn: Boolean,
                          val dataOut: ByteArray?, val timeoutMs: Long, val maxDataBytes: Int,
                          val mandatory: Boolean
    ) {
        val result = CompletableDeferred<PtpIpTransactionResult>()
    }

    private val log = logging()
    private val requests = Channel<Pending>(64)
    private var nextTransactionId = 1
    private var active: Pending? = null
    private val worker: Job = scope.launch {
        try {
            for (pending in requests) {
                if (pending.result.isCancelled && !pending.mandatory) continue
                active = pending
                val result = try {
                    withTimeout(pending.timeoutMs.milliseconds) {
                        require(nextTransactionId > 0) { "PTP/IP transaction IDs exhausted; reopen the connection" }
                        val transactionId = nextTransactionId++
                        val dataIn = if (pending.dataIn) PtpIpDataIn(
                            transactionId,
                            pending.maxDataBytes
                        ) else null
                        transport.send(PtpIpOperations.request(pending.code, transactionId, pending.parameters,
                            dataOut = pending.dataOut != null))
                        pending.dataOut?.let { bytes ->
                            transport.send(PtpIpOperations.startData(transactionId, bytes.size))
                            transport.send(PtpIpOperations.endData(transactionId, bytes))
                        }
                        while (true) {
                            val packet = transport.receive()
                            if (packet.type in listOf(PtpIpPacketType.START_DATA, PtpIpPacketType.DATA, PtpIpPacketType.END_DATA)) {
                                val dataId = packet.dataTransactionId()
                                if (dataId < transactionId) continue
                                require(dataId == transactionId) { "Future transaction data" }
                                require(dataIn != null) { "Unexpected data transfer" }
                                dataIn.consume(packet)
                                continue
                            }
                            require(packet.type == PtpIpPacketType.OPERATION_RESPONSE) { "Unexpected command packet" }
                            val response = PtpIpOperations.response(packet)
                            if (response.transactionId < transactionId) continue // late response to timed-out request
                            require(response.transactionId == transactionId) { "Future transaction response" }
                            return@withTimeout PtpIpTransactionResult.Response(response, dataIn?.completedData())
                        }
                        @Suppress("UNREACHABLE_CODE")
                        PtpIpTransactionResult.Uncertain
                    }
                } catch (_: TimeoutCancellationException) {
                    log.w { "Wi-Fi PTP command 0x${pending.code.toString(16)} timed out after ${pending.timeoutMs}ms" }
                    PtpIpTransactionResult.Uncertain
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    log.w { "Wi-Fi PTP command 0x${pending.code.toString(16)} failed (${failure::class.simpleName})" }
                    // Native socket exception text can contain network names or addresses.
                    PtpIpTransactionResult.Failure("PTP/IP transaction failed")
                }
                pending.result.complete(result)
                active = null
            }
        } finally {
            requests.close()
            active?.result?.complete(PtpIpTransactionResult.Closed)
            active = null
            while (true) {
                val pending = requests.tryReceive().getOrNull() ?: break
                pending.result.complete(PtpIpTransactionResult.Closed)
            }
        }
    }

    suspend fun executeNoData(code: Int, parameters: List<Long> = emptyList()): PtpIpTransactionResult {
        return execute(code, parameters, dataIn = false, dataOut = null)
    }

    suspend fun executeDataIn(
        code: Int, parameters: List<Long> = emptyList(),
        operationTimeoutMs: Long = timeoutMs,
        maxDataBytes: Int = 8 * 1024 * 1024
    ): PtpIpTransactionResult =
        execute(
            code,
            parameters,
            dataIn = true,
            dataOut = null,
            operationTimeoutMs = operationTimeoutMs,
            maxDataBytes = maxDataBytes
        )

    /** Mandatory releases/disables wait for worker emission and are not skipped after cancellation. */
    suspend fun executeDataOut(code: Int, parameters: List<Long>, data: ByteArray,
                               operationTimeoutMs: Long = timeoutMs,
                               mandatory: Boolean = false
    ): PtpIpTransactionResult {
        require(data.size <= PtpIpPacketCodec.MAX_PACKET_BYTES - 12)
        return execute(code, parameters, dataIn = false, dataOut = data.copyOf(),
            operationTimeoutMs = operationTimeoutMs, mandatory = mandatory
        )
    }

    private suspend fun execute(code: Int, parameters: List<Long>, dataIn: Boolean,
                                dataOut: ByteArray?, operationTimeoutMs: Long = timeoutMs,
                                maxDataBytes: Int = 8 * 1024 * 1024,
                                mandatory: Boolean = false
    ): PtpIpTransactionResult {
        require(operationTimeoutMs > 0)
        require(maxDataBytes in 0..8 * 1024 * 1024)
        val pending = Pending(
            code, parameters.toList(), dataIn, dataOut, operationTimeoutMs, maxDataBytes, mandatory
        )
        return try {
            if (mandatory) {
                // Safety cleanup must reach the wire even if its caller is cancelled or a response
                // is slow. The worker's own timeout still bounds the wait after emission.
                withContext(NonCancellable) { requests.send(pending) }
                pending.result.await()
            } else {
                // Ordinary caller deadlines include queue waiting. The worker keeps its own deadline
                // for a command already on the wire; cancelling this waiter never retries it.
                withTimeout(operationTimeoutMs.milliseconds) {
                    // Scrolling can temporarily fill the queue with thumbnail reads.
                    if (dataIn) requests.send(pending)
                    else if (!requests.trySend(pending).isSuccess) {
                        return@withTimeout PtpIpTransactionResult.Closed
                    }
                    pending.result.await()
                }
            }
        } catch (_: TimeoutCancellationException) {
            if (!mandatory) pending.result.cancel()
            // An outer caller deadline must remain cancellation, not become a command result.
            currentCoroutineContext().ensureActive()
            PtpIpTransactionResult.Uncertain
        } catch (_: ClosedSendChannelException) {
            PtpIpTransactionResult.Closed
        } catch (cancelled: CancellationException) {
            if (!mandatory) pending.result.cancel()
            throw cancelled
        }
    }

    fun close() {
        requests.close()
        active?.result?.complete(PtpIpTransactionResult.Closed)
        while (true) {
            val pending = requests.tryReceive().getOrNull() ?: break
            pending.result.complete(PtpIpTransactionResult.Closed)
        }
        worker.cancel()
    }
}

internal fun PtpIpTransactionResult.diagnosticSummary(): String = when (this) {
    is PtpIpTransactionResult.Response -> "response=0x${response.code.toString(16)} dataBytes=${data?.size ?: 0}"
    is PtpIpTransactionResult.Failure -> "failed=$reason"
    PtpIpTransactionResult.Uncertain -> "timed out or uncertain"
    PtpIpTransactionResult.Closed -> "connection closed"
}
