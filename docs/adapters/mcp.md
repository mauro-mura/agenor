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
| **SSE** | `McpClientFactory.fromSse(url)` | Remote servers on the legacy HTTP+SSE transport |
| **STDIO** | `McpClientFactory.fromStdio(command, args...)` | Local subprocess (e.g. Docker) |
| Streamable HTTP | — | Not supported |

**A current remote MCP server is not reachable from Agenor.** HTTP+SSE, the only remote transport
`McpClientFactory` offers, was deprecated by the MCP protocol revision 2025-03-26, which replaced
it with Streamable HTTP; servers written since serve Streamable HTTP, and some serve SSE only to
older clients. Pointed at a Streamable HTTP endpoint, `fromSse` waits about 20 seconds and fails
with `Client failed to initialize by explicit API call`, caused by a `TimeoutException`: the
message does not name the transport. STDIO is unaffected.
 
---
 
## Quick start
 
```java
// 1 — connect (performs MCP handshake synchronously)
var mcpClient = McpClientFactory.fromSse("http://localhost:3000/sse");
 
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
| `McpClientFactory` | `agenor-adapters` | Creates adapters for SSE and STDIO transports |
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
blank or `{}` arguments mean no arguments. The message reads like any other result: `LLMMessage`
has no error flag yet, the same limit that applies to a tool result the server marks `isError`.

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

---
 
## MCP Java SDK version

Agenor is compiled against the MCP Java SDK 1.0.0 (`io.modelcontextprotocol.sdk:mcp`). An
application that brings in 2.x for its own reasons builds and starts, but the first tool listing
fails at runtime with `NoSuchMethodError: McpSchema$Tool.inputSchema()`, since 2.x changed that
method's return type. A `callTool` still works, so the failure can look partial. Keep the SDK at
the 1.x line Agenor names until Agenor moves.

---
 
## Custom executor and TTL
 
```java
// Custom executor
ExecutorService executor = Executors.newFixedThreadPool(4);
var client = McpClientFactory.fromSse("http://localhost:3000/sse", executor);
 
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