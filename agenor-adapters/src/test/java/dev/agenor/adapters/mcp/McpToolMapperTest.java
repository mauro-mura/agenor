package dev.agenor.adapters.mcp;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.agenor.core.mcp.McpTool;
import dev.agenor.core.mcp.McpToolResult;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class McpToolMapperTest {

    // --- McpSchema.Tool → McpTool ---

    @Test
    void from_sdkTool_mapsNameAndDescription() {
        McpSchema.Tool sdkTool = mock(McpSchema.Tool.class);
        when(sdkTool.name()).thenReturn("read_file");
        when(sdkTool.description()).thenReturn("Reads a file from disk");
        when(sdkTool.inputSchema()).thenReturn(null);

        McpTool result = McpToolMapper.from(sdkTool);

        assertThat(result.name()).isEqualTo("read_file");
        assertThat(result.description()).isEqualTo("Reads a file from disk");
    }

    @Test
    void from_sdkTool_nullInputSchema_producesEmptyObjectNode() {
        McpSchema.Tool sdkTool = mock(McpSchema.Tool.class);
        when(sdkTool.name()).thenReturn("ping");
        when(sdkTool.description()).thenReturn("Ping");
        when(sdkTool.inputSchema()).thenReturn(null);

        McpTool result = McpToolMapper.from(sdkTool);

        assertThat(result.inputSchema()).isNotNull();
        assertThat(result.inputSchema().isObject()).isTrue();
        assertThat(result.inputSchema().isEmpty()).isTrue();
    }

    @Test
    void from_sdkTool_withInputSchema_producesJsonNode() {
        Map<String, Object> schema = Map.of("type", "object");

        McpSchema.Tool sdkTool = mock(McpSchema.Tool.class);
        when(sdkTool.name()).thenReturn("write_file");
        when(sdkTool.description()).thenReturn("Writes a file");
        when(sdkTool.inputSchema()).thenReturn(schema);

        McpTool result = McpToolMapper.from(sdkTool);

        assertThat(result.inputSchema()).isNotNull();
        assertThat(result.inputSchema().get("type").asText()).isEqualTo("object");
    }

    // --- McpSchema.CallToolResult → McpToolResult ---

    @Test
    void from_sdkResult_isErrorFalse_mapsToSuccess() {
        McpSchema.TextContent textBlock = mock(McpSchema.TextContent.class);
        when(textBlock.text()).thenReturn("file contents");

        McpSchema.CallToolResult sdkResult = mock(McpSchema.CallToolResult.class);
        when(sdkResult.isError()).thenReturn(false);
        when(sdkResult.content()).thenReturn(List.of(textBlock));

        McpToolResult result = McpToolMapper.from("a-tool", sdkResult);

        assertThat(result.isError()).isFalse();
        assertThat(result.content()).isEqualTo("file contents");
    }

    @Test
    void from_sdkResult_isErrorTrue_mapsToError() {
        McpSchema.TextContent textBlock = mock(McpSchema.TextContent.class);
        when(textBlock.text()).thenReturn("permission denied");

        McpSchema.CallToolResult sdkResult = mock(McpSchema.CallToolResult.class);
        when(sdkResult.isError()).thenReturn(true);
        when(sdkResult.content()).thenReturn(List.of(textBlock));

        McpToolResult result = McpToolMapper.from("a-tool", sdkResult);

        assertThat(result.isError()).isTrue();
        assertThat(result.content()).isEqualTo("permission denied");
    }

    @Test
    void from_sdkResult_multipleTextBlocks_concatenatedWithNewline() {
        McpSchema.TextContent block1 = mock(McpSchema.TextContent.class);
        when(block1.text()).thenReturn("line one");
        McpSchema.TextContent block2 = mock(McpSchema.TextContent.class);
        when(block2.text()).thenReturn("line two");

        McpSchema.CallToolResult sdkResult = mock(McpSchema.CallToolResult.class);
        when(sdkResult.isError()).thenReturn(false);
        when(sdkResult.content()).thenReturn(List.of(block1, block2));

        McpToolResult result = McpToolMapper.from("a-tool", sdkResult);

        assertThat(result.content()).isEqualTo("line one\nline two");
    }

    @Test
    void from_sdkResult_emptyContentList_producesEmptyString() {
        McpSchema.CallToolResult sdkResult = mock(McpSchema.CallToolResult.class);
        when(sdkResult.isError()).thenReturn(false);
        when(sdkResult.content()).thenReturn(List.of());

        McpToolResult result = McpToolMapper.from("a-tool", sdkResult);

        assertThat(result.content()).isEmpty();
        assertThat(result.isError()).isFalse();
    }

    @Test
    void from_sdkResult_nullContentList_producesEmptyString() {
        McpSchema.CallToolResult sdkResult = mock(McpSchema.CallToolResult.class);
        when(sdkResult.isError()).thenReturn(false);
        when(sdkResult.content()).thenReturn(null);

        McpToolResult result = McpToolMapper.from("a-tool", sdkResult);

        assertThat(result.content()).isEmpty();
    }

    @Test
    void from_sdkResult_nullIsError_treatedAsFalse() {
        McpSchema.CallToolResult sdkResult = mock(McpSchema.CallToolResult.class);
        when(sdkResult.isError()).thenReturn(null);
        when(sdkResult.content()).thenReturn(List.of());

        McpToolResult result = McpToolMapper.from("a-tool", sdkResult);

        assertThat(result.isError()).isFalse();
    }

    // --- content that is not text ---

    @Test
    void from_sdkResult_contentThatIsNotText_isDescribedInItsPlaceWithOneWarn() {
        var appender = new ListAppender<ILoggingEvent>();
        var logger = (Logger) LoggerFactory.getLogger(McpToolMapper.class);
        appender.start();
        logger.addAppender(appender);
        McpToolResult result;
        try {
            result = McpToolMapper.from("a-tool", resultOf(
                    new McpSchema.TextContent("before"),
                    new McpSchema.ImageContent(null, "aW1hZ2U=", "image/png"),
                    new McpSchema.AudioContent(null, "YXVkaW8=", "audio/wav"),
                    new McpSchema.ResourceLink("report", null, "file:///report.pdf", null, null, null, null, null),
                    new McpSchema.EmbeddedResource(null, new McpSchema.BlobResourceContents(
                            "file:///data.bin", "application/octet-stream", "ZGF0YQ==")),
                    new McpSchema.TextContent("after")));
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(result.content()).isEqualTo("""
                before
                [image left out: image/png]
                [audio left out: audio/wav]
                [resource link, not followed: report: file:///report.pdf]
                [binary resource left out: file:///data.bin: application/octet-stream]
                after""");
        assertThat(result.isError()).isFalse();
        assertThat(appender.list).filteredOn(e -> e.getLevel() == Level.WARN).singleElement()
                .satisfies(e -> assertThat(e.getFormattedMessage())
                        .contains("a-tool", "image/png", "file:///report.pdf")
                        .doesNotContain("aW1hZ2U="));
    }

    @Test
    void from_sdkResult_embeddedTextResource_deliversItsText() {
        McpToolResult result = McpToolMapper.from("a-tool", resultOf(new McpSchema.EmbeddedResource(null,
                new McpSchema.TextResourceContents("file:///notes.txt", "text/plain", "the notes"))));

        assertThat(result.content()).isEqualTo("the notes");
    }

    // --- structured content ---

    @Test
    void from_sdkResult_onlyStructuredContent_isDeliveredAsJson() {
        McpToolResult result = McpToolMapper.from("a-tool", McpSchema.CallToolResult.builder()
                .structuredContent(Map.of("temperature", 21)).isError(false).build());

        assertThat(result.content()).isEqualTo("{\"temperature\":21}");
        assertThat(result.isError()).isFalse();
    }

    @Test
    void from_sdkResult_blankTextAndStructuredContent_isDeliveredAsJson() {
        McpToolResult result = McpToolMapper.from("a-tool", McpSchema.CallToolResult.builder()
                .content(List.of(new McpSchema.TextContent(" ")))
                .structuredContent(Map.of("temperature", 21)).isError(true).build());

        assertThat(result.content()).isEqualTo("{\"temperature\":21}");
        assertThat(result.isError()).isTrue();
    }

    /** The text is normally a copy of the structured content: the model reads it once. */
    @Test
    void from_sdkResult_textAndStructuredContent_keepsTheText() {
        McpToolResult result = McpToolMapper.from("a-tool", McpSchema.CallToolResult.builder()
                .content(List.of(new McpSchema.TextContent("21 degrees")))
                .structuredContent(Map.of("temperature", 21)).isError(false).build());

        assertThat(result.content()).isEqualTo("21 degrees");
    }

    private static McpSchema.CallToolResult resultOf(McpSchema.Content... contents) {
        return McpSchema.CallToolResult.builder().content(List.of(contents)).isError(false).build();
    }
}
