package repertoire.mcp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

data class McpTool(
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
    val handler: suspend (JsonObject) -> JsonElement,
)

data class McpResource(
    val uri: String,
    val name: String,
    val description: String,
    val mimeType: String = "application/json",
    val reader: suspend () -> String,
)

data class McpPromptArgument(
    val name: String,
    val description: String,
    val required: Boolean = false,
)

data class McpPrompt(
    val name: String,
    val description: String,
    val arguments: List<McpPromptArgument>,
    val renderer: suspend (Map<String, String>) -> JsonObject,
)

/**
 * Lightweight MCP (Model Context Protocol) JSON-RPC 2.0 stdio transport supporting protocol
 * versions 2024-11-05 and 2025-03-26 with tools, resources, and prompts.
 */
class McpTransport(
    private val serverName: String,
    private val serverVersion: String,
    private val instructions: String,
    private val onShutdown: () -> Unit = {},
) {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
        encodeDefaults = true
    }

    private val tools = linkedMapOf<String, McpTool>()
    private val resources = linkedMapOf<String, McpResource>()
    private val prompts = linkedMapOf<String, McpPrompt>()
    private val inFlight = ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    fun registerTool(tool: McpTool) {
        tools[tool.name] = tool
    }

    fun registerResource(resource: McpResource) {
        resources[resource.uri] = resource
    }

    fun registerPrompt(prompt: McpPrompt) {
        prompts[prompt.name] = prompt
    }

    fun toolNames(): List<String> = tools.keys.toList()

    /**
     * Runs the JSON-RPC 2.0 stdio loop until EOF on [input], writing one JSON object per line to
     * [output]. Returns when EOF is reached and in-flight requests are shut down.
     */
    fun runStdio(input: InputStream, output: OutputStream) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val reader = BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8))
        val writer = PrintWriter(OutputStreamWriter(output, StandardCharsets.UTF_8), false)
        val writeLock = Any()

        fun writeLine(payload: JsonObject) {
            val encoded = json.encodeToString(JsonObject.serializer(), payload)
            synchronized(writeLock) {
                writer.println(encoded)
                writer.flush()
            }
        }

        try {
            while (true) {
                val raw = reader.readLine() ?: break
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) continue

                val request = try {
                    json.parseToJsonElement(trimmed).jsonObject
                } catch (e: Exception) {
                    writeLine(errorResponse(JsonNull, -32700, "Parse error: ${e.message ?: "invalid JSON"}"))
                    continue
                }

                val id = request["id"]
                val method = request["method"]?.jsonPrimitive?.contentOrNull
                if (method.isNullOrBlank()) {
                    if (id != null) writeLine(errorResponse(id, -32600, "Invalid Request: missing method"))
                    continue
                }

                val params = request["params"] as? JsonObject ?: buildJsonObject {}
                if (id == null) {
                    handleNotification(method, params)
                    continue
                }

                val idKey = id.toString()
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val response = try {
                            val result = dispatch(method, params)
                            successResponse(id, result)
                        } catch (e: RpcMethodNotFoundException) {
                            errorResponse(id, -32601, e.message ?: "Method not found: $method")
                        } catch (e: RpcInvalidParamsException) {
                            errorResponse(id, -32602, e.message ?: "Invalid params")
                        } catch (e: Throwable) {
                            errorResponse(id, -32603, e.message ?: e::class.simpleName ?: "Internal error")
                        }
                        writeLine(response)
                    } finally {
                        inFlight.remove(idKey)
                    }
                }
                inFlight[idKey] = job
                job.start()
            }
            // Wait for any in-flight responses to finish writing before shutting down on EOF.
            while (true) {
                val remaining = inFlight.values.toList()
                if (remaining.isEmpty()) break
                runBlocking {
                    for (j in remaining) {
                        runCatching { j.join() }
                    }
                }
            }
        } finally {
            scope.cancel()
            runCatching { onShutdown() }
        }
    }

    /** Direct single-request helper for synchronous unit tests. */
    suspend fun handleRequestForTest(request: JsonObject): JsonObject? {
        val id = request["id"]
        val method = request["method"]?.jsonPrimitive?.contentOrNull
            ?: return errorResponse(id ?: JsonNull, -32600, "Invalid Request: missing method")
        val params = request["params"] as? JsonObject ?: buildJsonObject {}
        if (id == null) {
            handleNotification(method, params)
            return null
        }
        return try {
            successResponse(id, dispatch(method, params))
        } catch (e: RpcMethodNotFoundException) {
            errorResponse(id, -32601, e.message ?: "Method not found: $method")
        } catch (e: RpcInvalidParamsException) {
            errorResponse(id, -32602, e.message ?: "Invalid params")
        } catch (e: Throwable) {
            errorResponse(id, -32603, e.message ?: e::class.simpleName ?: "Internal error")
        }
    }

    private fun handleNotification(method: String, params: JsonObject) {
        when (method) {
            "notifications/initialized" -> Unit
            "notifications/cancelled" -> {
                val reqId = params["requestId"]?.toString() ?: return
                inFlight.remove(reqId)?.cancel()
            }
        }
    }

    private suspend fun dispatch(method: String, params: JsonObject): JsonElement = when (method) {
        "initialize" -> handleInitialize(params)
        "ping" -> buildJsonObject {}
        "tools/list" -> handleToolsList()
        "tools/call" -> handleToolsCall(params)
        "resources/list" -> handleResourcesList()
        "resources/read" -> handleResourcesRead(params)
        "prompts/list" -> handlePromptsList()
        "prompts/get" -> handlePromptsGet(params)
        else -> throw RpcMethodNotFoundException("Method not found: $method")
    }

    private fun handleInitialize(params: JsonObject): JsonObject {
        val requested = params["protocolVersion"]?.jsonPrimitive?.contentOrNull
        val protocolVersion = when (requested) {
            "2024-11-05", "2025-03-26" -> requested
            else -> "2025-03-26"
        }
        return buildJsonObject {
            put("protocolVersion", protocolVersion)
            put(
                "capabilities",
                buildJsonObject {
                    put("tools", buildJsonObject { put("listChanged", false) })
                    put("resources", buildJsonObject { put("subscribe", false); put("listChanged", false) })
                    put("prompts", buildJsonObject { put("listChanged", false) })
                },
            )
            put(
                "serverInfo",
                buildJsonObject {
                    put("name", serverName)
                    put("version", serverVersion)
                },
            )
            put("instructions", instructions)
        }
    }

    private fun handleToolsList(): JsonObject = buildJsonObject {
        put(
            "tools",
            buildJsonArray {
                for (tool in tools.values) {
                    add(
                        buildJsonObject {
                            put("name", tool.name)
                            put("description", tool.description)
                            put("inputSchema", tool.inputSchema)
                        },
                    )
                }
            },
        )
    }

    private suspend fun handleToolsCall(params: JsonObject): JsonObject {
        val name = params["name"]?.jsonPrimitive?.contentOrNull
            ?: throw RpcInvalidParamsException("Missing tool name")
        val tool = tools[name] ?: throw RpcInvalidParamsException("Unknown tool: $name")
        val args = params["arguments"] as? JsonObject ?: buildJsonObject {}
        return try {
            val payload = tool.handler(args)
            val text = when (payload) {
                is JsonPrimitive -> if (payload.isString) payload.content else payload.toString()
                else -> json.encodeToString(JsonElement.serializer(), payload)
            }
            buildJsonObject {
                put(
                    "content",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("type", "text")
                                put("text", text)
                            },
                        )
                    },
                )
                put("isError", false)
            }
        } catch (e: Throwable) {
            val message = e.message ?: e::class.simpleName ?: "Tool execution failed"
            buildJsonObject {
                put(
                    "content",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("type", "text")
                                put("text", json.encodeToString(JsonObject.serializer(), buildJsonObject { put("error", message) }))
                            },
                        )
                    },
                )
                put("isError", true)
            }
        }
    }

    private fun handleResourcesList(): JsonObject = buildJsonObject {
        put(
            "resources",
            buildJsonArray {
                for (r in resources.values) {
                    add(
                        buildJsonObject {
                            put("uri", r.uri)
                            put("name", r.name)
                            put("description", r.description)
                            put("mimeType", r.mimeType)
                        },
                    )
                }
            },
        )
    }

    private suspend fun handleResourcesRead(params: JsonObject): JsonObject {
        val uri = params["uri"]?.jsonPrimitive?.contentOrNull
            ?: throw RpcInvalidParamsException("Missing resource uri")
        val resource = resources[uri] ?: throw RpcInvalidParamsException("Unknown resource: $uri")
        val contents = resource.reader()
        return buildJsonObject {
            put(
                "contents",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("uri", resource.uri)
                            put("mimeType", resource.mimeType)
                            put("text", contents)
                        },
                    )
                },
            )
        }
    }

    private fun handlePromptsList(): JsonObject = buildJsonObject {
        put(
            "prompts",
            buildJsonArray {
                for (p in prompts.values) {
                    add(
                        buildJsonObject {
                            put("name", p.name)
                            put("description", p.description)
                            put(
                                "arguments",
                                buildJsonArray {
                                    for (arg in p.arguments) {
                                        add(
                                            buildJsonObject {
                                                put("name", arg.name)
                                                put("description", arg.description)
                                                put("required", arg.required)
                                            },
                                        )
                                    }
                                },
                            )
                        },
                    )
                }
            },
        )
    }

    private suspend fun handlePromptsGet(params: JsonObject): JsonObject {
        val name = params["name"]?.jsonPrimitive?.contentOrNull
            ?: throw RpcInvalidParamsException("Missing prompt name")
        val prompt = prompts[name] ?: throw RpcInvalidParamsException("Unknown prompt: $name")
        val rawArgs = params["arguments"] as? JsonObject ?: buildJsonObject {}
        val argMap = rawArgs.mapValues { (_, v) -> (v as? JsonPrimitive)?.contentOrNull ?: v.toString() }
        return prompt.renderer(argMap)
    }

    private fun successResponse(id: JsonElement, result: JsonElement): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("result", result)
    }

    private fun errorResponse(id: JsonElement, code: Int, message: String): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put(
            "error",
            buildJsonObject {
                put("code", code)
                put("message", message)
            },
        )
    }

    private class RpcMethodNotFoundException(message: String) : RuntimeException(message)
    private class RpcInvalidParamsException(message: String) : RuntimeException(message)
}

internal fun schemaObject(
    required: List<String> = emptyList(),
    properties: Map<String, JsonObject>,
): JsonObject = buildJsonObject {
    put("type", "object")
    put("properties", JsonObject(properties))
    if (required.isNotEmpty()) {
        put("required", JsonArray(required.map(::JsonPrimitive)))
    }
}

internal fun propString(description: String, enumValues: List<String>? = null): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
    if (enumValues != null) put("enum", JsonArray(enumValues.map(::JsonPrimitive)))
}

internal fun propInt(description: String): JsonObject = buildJsonObject {
    put("type", "integer")
    put("description", description)
}

internal fun propNumber(description: String): JsonObject = buildJsonObject {
    put("type", "number")
    put("description", description)
}

internal fun propBool(description: String): JsonObject = buildJsonObject {
    put("type", "boolean")
    put("description", description)
}

internal fun propArray(description: String, itemType: String): JsonObject = buildJsonObject {
    put("type", "array")
    put("description", description)
    put("items", buildJsonObject { put("type", itemType) })
}

internal fun propObjectArray(description: String, itemSchema: JsonObject): JsonObject = buildJsonObject {
    put("type", "array")
    put("description", description)
    put("items", itemSchema)
}
