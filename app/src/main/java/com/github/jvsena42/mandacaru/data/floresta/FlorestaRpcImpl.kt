package com.github.jvsena42.mandacaru.data.floresta

import android.util.Log
import com.github.jvsena42.mandacaru.common.runSuspendCatching
import com.github.jvsena42.mandacaru.data.FlorestaRpc
import com.github.jvsena42.mandacaru.data.NodeNotReadyException
import com.github.jvsena42.mandacaru.data.NodeRejectedException
import com.github.jvsena42.mandacaru.data.PreferenceKeys
import com.github.jvsena42.mandacaru.data.PreferencesDataSource
import com.github.jvsena42.mandacaru.domain.floresta.RunningNode
import com.github.jvsena42.mandacaru.domain.model.Constants
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.AddNodeCommand
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.RpcMethods
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.AddNodeResponse
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.GetBlockCountResponse
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.GetBlockHashResponse
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.GetBlockHeaderResponse
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.GetBlockchainInfoResponse
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.GetPeerInfoResponse
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.SendRawTransactionResponse
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.GetTransactionResponse
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.ListDescriptorsResponse
import com.github.jvsena42.mandacaru.domain.model.florestaRPC.response.UptimeResponse
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * What of a request may go to the Android log. A signed transaction is left out: until it is
 * broadcast it is the user's alone, and a broadcast that failed would leave it lying there.
 */
internal fun loggableRpcText(method: String, text: String): String =
    if (method == RpcMethods.SEND_RAW_TRANSACTION.method) "${text.length} characters, not logged" else text

class FlorestaRpcImpl(
    private val gson: Gson,
    private val preferencesDataSource: PreferencesDataSource,
    private val rpcCookieFile: () -> File?,
) : FlorestaRpc {

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    /**
     * For a broadcast, one try only. The client otherwise sends the request again on a fresh
     * connection after a lost one, and a failure to connect then would hide that the first
     * try may already have reached the node. Never redirected: the transaction goes to the
     * node's port or nowhere.
     */
    private val broadcastClient by lazy {
        client.newBuilder()
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private suspend fun getRpcHost(): String {
        val port = preferencesDataSource.getString(
            key = PreferenceKeys.CURRENT_RPC_PORT,
            defaultValue = Constants.RPC_PORT_MAINNET
        )
        return "http://127.0.0.1:$port"
    }

    override fun rescan(): Flow<Result<JSONObject>> =
        executeRpcCall(RpcMethods.RESCAN, params = arrayOf(0))

    override fun loadDescriptor(descriptor: String): Flow<Result<JSONObject>> =
        executeRpcCall(RpcMethods.LOAD_DESCRIPTOR, params = arrayOf(descriptor))

    override fun getPeerInfo(): Flow<Result<GetPeerInfoResponse>> =
        executeRpcCall(RpcMethods.GET_PEER_INFO)

    override fun stop(): Flow<Result<JSONObject>> =
        executeRpcCall(RpcMethods.STOP)

    override fun getTransaction(txId: String): Flow<Result<GetTransactionResponse>> =
        executeRpcCall(RpcMethods.GET_TRANSACTION, params = arrayOf<Any>(txId, VERBOSE))

    override fun listDescriptors(): Flow<Result<ListDescriptorsResponse>> =
        executeRpcCall(RpcMethods.LIST_DESCRIPTORS)

    override fun addNode(node: String, command: AddNodeCommand): Flow<Result<AddNodeResponse>> {
        Log.d(TAG, "addNode: $node (${command.value})")
        return executeRpcCall<AddNodeResponse>(RpcMethods.ADD_NODE, params = arrayOf(node, command.value))
            .map { result ->
                result.fold(
                    onSuccess = { response ->
                        if (response.result?.success == false) {
                            Result.failure(Exception("Failed to add node"))
                        } else {
                            Result.success(response)
                        }
                    },
                    onFailure = { Result.failure(it) }
                )
            }
    }

    override fun getBlockchainInfo(): Flow<Result<GetBlockchainInfoResponse>> =
        executeRpcCall(RpcMethods.GET_BLOCKCHAIN_INFO)

    override fun getUptime(): Flow<Result<UptimeResponse>> =
        executeRpcCall(RpcMethods.UPTIME)

    override fun getBlockHash(height: Int): Flow<Result<GetBlockHashResponse>> =
        executeRpcCall(RpcMethods.GET_BLOCK_HASH, height)

    override fun getBlockHeader(blockHash: String): Flow<Result<GetBlockHeaderResponse>> =
        executeRpcCall(RpcMethods.GET_BLOCK_HEADER, blockHash)

    override fun getBestBlockHash(): Flow<Result<GetBlockHashResponse>> =
        executeRpcCall(RpcMethods.GET_BEST_BLOCK_HASH)

    override fun getBlockCount(): Flow<Result<GetBlockCountResponse>> =
        executeRpcCall(RpcMethods.GET_BLOCK_COUNT)

    override fun sendRawTransaction(txHex: String): Flow<Result<SendRawTransactionResponse>> =
        executeRpcCall(RpcMethods.SEND_RAW_TRANSACTION, txHex)

    override fun sendRawTransactionTo(node: RunningNode, txHex: String): Flow<Result<SendRawTransactionResponse>> =
        executeRpcCall(RpcMethods.SEND_RAW_TRANSACTION, txHex, node = node)

    override fun disconnectNode(address: String): Flow<Result<JSONObject>> =
        executeRpcCall(RpcMethods.DISCONNECT_NODE, address)

    override fun ping(): Flow<Result<JSONObject>> =
        executeRpcCall(RpcMethods.PING)

    /** To [node] when given, else to the port in settings with the running node's cookie. */
    private inline fun <reified T> executeRpcCall(
        method: RpcMethods,
        vararg params: Any,
        node: RunningNode? = null,
    ): Flow<Result<T>> = flow {
        Log.d(TAG, "${method.method}: ${loggableRpcText(method.method, params.joinToString())}")

        val result = withContext(Dispatchers.IO) {
            val endpoint = node?.let { "http://127.0.0.1:${it.rpcPort}" } ?: getRpcHost()
            // Read once: the header sent is the one checked. A cookie that is there but cannot
            // be read stops the request on every route.
            val authorization = runCatching { rpcAuthorization(if (node != null) node.cookieFile else rpcCookieFile()) }
                .getOrElse { return@withContext Result.failure(it) }
            if (node != null && authorization == null) {
                // A request to a named node goes out only with that node's cookie.
                Result.failure(NodeNotReadyException("No usable cookie for the node"))
            } else {
                sendJsonRpcRequest(endpoint, method.method, params.toJsonArray(), authorization)
            }
        }

        val emission = result.fold(
            onSuccess = { json ->
                runSuspendCatching {
                    when (T::class) {
                        JSONObject::class -> json as T
                        else -> gson.fromJson(json.toString(), T::class.java)
                    }
                }.fold(
                    onSuccess = { Result.success(it) },
                    onFailure = { e ->
                        Log.e(TAG, "${method.method} parse error: ${e.message}")
                        Result.failure(Exception("Failed to parse response: ${e.message}"))
                    }
                )
            },
            onFailure = { e ->
                Log.e(TAG, "${method.method} failure: ${e.message}")
                Result.failure(e)
            }
        )
        emit(emission)
    }

    private fun Array<out Any>.toJsonArray() = JSONArray().apply {
        forEach { put(it) }
    }

    private fun sendJsonRpcRequest(
        endpoint: String,
        method: String,
        params: JSONArray,
        authorization: String?,
    ): Result<JSONObject> = runCatching {
        val jsonRpcRequest = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("method", method)
            put("params", params)
            put("id", 1)
        }.toString()

        Log.d(TAG, "Request: ${loggableRpcText(method, jsonRpcRequest)}")

        val requestBody = jsonRpcRequest.toRequestBody("application/json".toMediaTypeOrNull())
        val request = okhttp3.Request.Builder()
            .url(endpoint)
            .post(requestBody)
            .apply { authorization?.let { header("Authorization", it) } }
            .build()

        val caller = if (method == RpcMethods.SEND_RAW_TRANSACTION.method) broadcastClient else client
        caller.newCall(request).execute().use { response ->
            if (response.code == HTTP_UNAUTHORIZED) {
                throw NodeNotReadyException("Node RPC rejected the credentials (is the node still starting?)")
            }
            val body = response.body.string()
            Log.d(TAG, "Response ($method): $body")
            val json = JSONObject(body)

            if (json.has("error")) {
                val error = json.getJSONObject("error")
                val message = error.getString("message")
                val detail = if (error.isNull("data")) null else error.get("data").toString()
                throw NodeRejectedException(if (detail == null) message else "$message: $detail")
            }
            json
        }
    }.onFailure { e ->
        Log.e(TAG, "RPC request error:", e)
    }

    /**
     * The node writes a fresh cookie on every start, so it is read per request. Null when the
     * file is missing or is not "user:password" with both parts.
     * @throws NodeNotReadyException when the file is there but cannot be read.
     */
    private fun rpcAuthorization(cookieFile: File?): String? {
        val file = cookieFile?.takeIf { it.isFile } ?: return null
        val text = try {
            file.readText()
        } catch (e: IOException) {
            throw NodeNotReadyException("Could not read the node's cookie", e)
        }
        val (user, password) = text.trim().split(':', limit = 2)
            .takeIf { it.size == 2 && it.all(String::isNotEmpty) } ?: return null
        return Credentials.basic(user, password)
    }

    private companion object {
        private const val TAG = "FlorestaRpcImpl"
        private const val VERBOSE = 1
        private const val HTTP_UNAUTHORIZED = 401
    }

}
