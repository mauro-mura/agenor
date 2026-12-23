package dev.agenor.adapters.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agenor.core.mcp.McpTool;
import dev.agenor.core.mcp.McpToolResult;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * Stateless mapper between MCP SDK types and Agenor core records.
 */
final class McpToolMapper {

    private static final Logger log = LoggerFactory.getLogger(McpToolMapper.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private McpToolMapper() {}

    static McpTool from(McpSchema.Tool sdkTool) {
        JsonNode schema = toJsonNode(sdkTool.inputSchema());
        return new McpTool(sdkTool.name(), sdkTool.description(), schema);
    }

    /**
     * {@link McpToolResult} carries text only. Text reaches it as it is, the text of an embedded
     * resource included; anything else becomes one line that says what it was, and a WARN.
     * Structured content is normally repeated as text, so it is read only when the rest is blank.
     */
    static McpToolResult from(String toolName, McpSchema.CallToolResult sdkResult) {
        String content = toText(toolName, sdkResult.content());
        if (content.isBlank() && sdkResult.structuredContent() != null) {
            content = OBJECT_MAPPER.valueToTree(sdkResult.structuredContent()).toString();
        }
        boolean isError = Boolean.TRUE.equals(sdkResult.isError());
        return new McpToolResult(content, isError);
    }

    // -------------------------------------------------------------------------

    private static JsonNode toJsonNode(Object inputSchema) {
        if (inputSchema == null) {
            return OBJECT_MAPPER.createObjectNode();
        }
        try {
            if (inputSchema instanceof JsonNode node) {
                return node;
            }
            // SDK may return a Map or a raw string — normalize via Jackson
            return OBJECT_MAPPER.valueToTree(inputSchema);
        } catch (Exception e) {
            return OBJECT_MAPPER.createObjectNode();
        }
    }

    private static String toText(String toolName, List<McpSchema.Content> contents) {
        if (contents == null || contents.isEmpty()) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        List<String> notText = new ArrayList<>();
        for (McpSchema.Content content : contents) {
            if (content instanceof McpSchema.TextContent text) {
                lines.add(text.text());
            } else if (content instanceof McpSchema.EmbeddedResource embedded
                    && embedded.resource() instanceof McpSchema.TextResourceContents text) {
                lines.add(text.text());
            } else {
                String line = describe(content);
                lines.add(line);
                notText.add(line);
            }
        }
        if (!notText.isEmpty()) {
            log.warn("MCP tool '{}' returned content that is not text; the result only describes it: {}",
                    toolName, String.join(" ", notText));
        }
        return String.join("\n", lines);
    }

    private static String describe(McpSchema.Content content) {
        if (content instanceof McpSchema.ImageContent image) {
            return "[image left out" + detail(image.mimeType()) + "]";
        }
        if (content instanceof McpSchema.AudioContent audio) {
            return "[audio left out" + detail(audio.mimeType()) + "]";
        }
        if (content instanceof McpSchema.ResourceLink link) {
            return "[resource link, not followed" + detail(link.name()) + detail(link.uri()) + "]";
        }
        if (content instanceof McpSchema.EmbeddedResource embedded && embedded.resource() != null) {
            return "[binary resource left out" + detail(embedded.resource().uri())
                    + detail(embedded.resource().mimeType()) + "]";
        }
        return "[content left out: " + content.getClass().getSimpleName() + "]";
    }

    private static String detail(String value) {
        return value == null || value.isBlank() ? "" : ": " + value;
    }
}
