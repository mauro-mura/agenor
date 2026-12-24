# MCP Adapter
 
Integrates [Model Context Protocol](https://modelcontextprotocol.io) servers into Agenor agents.
MCP tools are exposed as `FunctionDefinition`s to any `LLMProvider`, enabling a full tool-call
round-trip without writing provider-specific code.
 
---
 
## Maven dependency
 
```xml
<dependency>
    <groupId>dev.agenor</groupId>
    <artifactId>agenor-adapters</artifactId>
    <version>0.43.0</version>
</dependency>
```
 
---
 
## Supported transports
 
| Transport | Factory method | Notes |
|-----------|----------------|-------|
| **Streamable HTTP** | `McpClientFactory.fromStreamableHttp(url)` | Remote servers |
| **STDIO** | `McpClientFactory.fromStdio(command, args...)` | Local subprocess (e.g. Docker) |
| HTTP+SSE | `McpClientFactory.fromSse(url)` | Legacy remote transport; deprecated, for removal in 0.46.0 |

`fromStreamableHttp` takes the full URL of the endpoint, path and query included. The client speaks
the MCP protocol up to revision 2025-11-25; revision 2026-07-28 needs a different client, whose API
the SDK does not yet call stable.

What to expect when a remote server fails:

- **It is not there, or the path is wrong**: connecting fails at once, with `ConnectException` or
  the HTTP status in the cause.
- **It dies during a call**: that call waits for the whole request timeout, 30 seconds.
- **It restarts**: the next call fails, because the server no longer knows the session, and the one
  after it opens a new session and succeeds. Retry once.
- **A response is larger than 16 MiB**: the SDK refuses it.

HTTP+SSE was deprecated by the MCP protocol revision 2025-03-26. `fromSse` ignores the path of its
URL and always connects to `/sse`. Pointed at a Streamable HTTP server, it waits about 20 seconds
and fails with `Client failed to initialize by explicit API call`, without naming the transport.
 
---
 
## Quick start
 
```java
// 1 — connect (performs MCP handshake synchronously)
var mcpClient = McpClientFactory.fromStreamableHttp("http://localhost:3001/mcp");
 
// 2 — cache layer (default TTL: 60s)
var registry = new McpToolRegistry(mcpClient);
 
// 3 — adapter: McpTool → FunctionDefinition / FunctionCall → LLMMessage
var adapter = new McpFunctionAdapter(registry);
 
// 4 — the functions to offer the model
List<FunctionDefinition> functions = adapter.buildFunctionDefinitions().get();
 
// 5 — ask, run the tools the model calls, ask again with the results, until it answers
var loop = new ToolLoop(provider, functions, adapter::execute);
var turn = loop.run(LLMRequest.builder()
        .maxTokens(512)
        .userMessage("List /tmp")
        .build()).get();
System.out.println(turn.response().content());
 
mcpClient.close();
```

`ToolLoop` is in `agenor-runtime-llm`; its limits and what it does when a tool fails are in the
[LLM Integration Guide](../llm-integration.md#let-toolloop-run-the-calls). Filter `functions` to
offer fewer tools: the loop also refuses a call to a tool that is not in the list, which
`adapter.execute` on its own would run.
 
---
 
## Docker-based STDIO (no local Node.js required)
 
Run a filesystem MCP server in Docker without installing Node.js locally:
 
```java
var mcpClient = McpClientFactory.fromStdio(
    "docker", "run", "--rm", "-i",
    "-v", "/tmp:/tmp",
    "node:22-alpine",
    "npx", "-y", "@modelcontextprotocol/server-filesystem", "/tmp"
);
```
 
---
 
## Component overview
 
| Class | Module | Responsibility |
|-------|--------|---------------|
| `McpTool` | `agenor-core` | Record: `name`, `description`, `inputSchema` |
| `McpToolResult` | `agenor-core` | Record: `content`, `isError` |
| `McpClient` | `agenor-core` | Interface: `listTools()`, `callTool()`, `close()` |
| `AgenorMcpClientAdapter` | `agenor-adapters` | Wraps `McpSyncClient` via `supplyAsync()` |
| `McpClientFactory` | `agenor-adapters` | Connects over Streamable HTTP or STDIO and creates the adapter |
| `McpToolRegistry` | `agenor-adapters` | Thread-safe cache (TTL 60s, `invalidate()`) |
| `McpFunctionAdapter` | `agenor-adapters` | `McpTool` → `FunctionDefinition`; `FunctionCall` → `LLMMessage` |
 
---
 
## Which tools reach the LLM

A tool reaches the model when its name is 1 to 64 letters, digits, underscores or hyphens: the
rule every supported provider accepts (OpenAI's is the strictest; Anthropic allows 128
characters, Ollama documents none). Hyphenated names such as `get-sum` pass. MCP allows names
that no provider does, with dots, spaces, or more than 64 characters. `buildFunctionDefinitions()`
leaves those tools out, and one WARN per list names each and why. The other tools still reach
the model. The same happens to a tool whose input schema is not a JSON object.

When the model calls a tool with arguments that are not one JSON object (an unclosed `{`,
`count=1`, `[1]`), `execute(call)` does not call the tool. It returns a `FUNCTION` message saying
the arguments were malformed and repeating them, so the model can retry, and logs a WARN. Missing,
blank or `{}` arguments mean no arguments.

That message has `LLMMessage.isError()` set, and so does the result of a call the server marks
`isError`, such as reading a file that is not there. The flag is for the code that runs the calls,
for example to leave a failed read out of the sources of an answer. The model reads the text either
way, and only Anthropic's API is sent the flag too. A server can also report a failure in the text
alone: `read_multiple_files` of `server-filesystem` 2.0.0 does when every file is missing, and
then `isError()` is `false`.

---

## What a tool result carries

`McpToolResult` carries text, and so does the message the model reads. The text of an embedded
resource counts as text. Anything else is replaced, in its place, by one line that says what it was,
and one WARN per call names the tool:

| The tool returns | The model reads |
|------------------|-----------------|
| an image | `[image left out: image/png]` |
| audio | `[audio left out: audio/wav]` |
| a link to a resource | `[resource link, not followed: report: file:///report.pdf]` |
| a binary resource | `[binary resource left out: file:///data.bin: application/octet-stream]` |

A tool can also return `structuredContent`, a JSON value that servers normally repeat as text. When
the rest of the result is empty, the model reads that JSON; otherwise it reads the rest, and the
structured copy is ignored.

---
 
## MCP Java SDK version

Agenor is compiled against the MCP Java SDK 2.2.1 (`io.modelcontextprotocol.sdk:mcp`) and needs the
2.x line. An application that pins 1.x for its own reasons has to move with it: 2.0 changed the
return type of `McpSchema.Tool.inputSchema()`, which Agenor calls to list the tools. The SDK's
[migration guide](https://github.com/modelcontextprotocol/java-sdk/blob/v2.2.1/MIGRATION-2.0.md)
covers code that uses the SDK directly. With Lettuce on the classpath too, see the
[note on `reactor-core`](redis.md#dependency-convergence-note).

---
 
## Custom executor and TTL
 
```java
// Custom executor
ExecutorService executor = Executors.newFixedThreadPool(4);
var client = McpClientFactory.fromStreamableHttp("http://localhost:3001/mcp", executor, AgenorTelemetry.noop());
 
// Custom TTL
var registry = new McpToolRegistry(client, Duration.ofSeconds(30));
 
// Manual invalidation (wire to ToolListChanged SDK notification)
registry.invalidate();
```
 
---
 
## Running the example
 
Requires Docker:
 
```bash
# Tool listing + direct call
mvn exec:java -pl agenor-examples \
    -Dexec.mainClass=dev.agenor.examples.mcp.McpExample
 
# With LLM round-trip
export ANTHROPIC_API_KEY=sk-ant-...
mvn exec:java -pl agenor-examples \
    -Dexec.mainClass=dev.agenor.examples.mcp.McpExample
 
# Custom root directory
mvn exec:java -pl agenor-examples \
    -Dexec.mainClass=dev.agenor.examples.mcp.McpExample \
    -Dmcp.root=/path/to/dir
```
 
---
 
## See also
 
- `ADR-013` — architectural decision: official SDK vs custom HTTP+SSE
- `McpFunctionAdapterTest` — unit tests for the full round-trip with mock client
- `McpToolRegistryTest` — cache TTL and invalidation tests