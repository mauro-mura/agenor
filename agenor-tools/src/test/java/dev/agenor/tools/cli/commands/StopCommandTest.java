package dev.agenor.tools.cli.commands;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import picocli.CommandLine.ExitCode;

class StopCommandTest {

    private StopCommand command;
    private ByteArrayOutputStream outContent;
    private ByteArrayOutputStream errContent;
    private PrintStream originalOut;
    private PrintStream originalErr;
    private ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        command = spy(new StopCommand());
        command.apiUrl = "http://localhost:8080";
        command.verbose = false;
        setField("agentId", "test-agent");

        originalOut = System.out;
        originalErr = System.err;
        outContent = new ByteArrayOutputStream();
        errContent = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outContent));
        System.setErr(new PrintStream(errContent));
    }

    @AfterEach
    void tearDown() {
        System.setOut(originalOut);
        System.setErr(originalErr);
    }

    @Test
    void shouldStopAgentSuccessfully() throws Exception {
        // Given
        JsonNode response = mapper.readTree("{\"success\":true,\"message\":\"Agent stopped\"}");
        doReturn(response).when(command).apiPost("/api/agents/test-agent/stop");

        // When
        int code = command.call();

        // Then
        assertEquals(ExitCode.OK, code);
        assertTrue(outContent.toString().contains("Agent 'test-agent' stopped successfully"));
    }

    @Test
    void shouldCallTheStopEndpointWithoutParameters() throws Exception {
        // Given
        doReturn(mapper.readTree("{\"success\":true}"))
            .when(command).apiPost("/api/agents/test-agent/stop");

        // When
        command.call();

        // Then
        verify(command).apiPost("/api/agents/test-agent/stop");
    }

    @Test
    void shouldHandleStopFailure() throws Exception {
        // Given
        JsonNode response = mapper.readTree("{\"success\":false,\"message\":\"Agent not running\"}");
        doReturn(response).when(command).apiPost("/api/agents/test-agent/stop");

        // When
        int code = command.call();

        // Then
        assertEquals(ExitCode.SOFTWARE, code);
        String output = errContent.toString();
        assertTrue(output.contains("Failed to stop agent"));
        assertTrue(output.contains("Agent not running"));
    }

    @Test
    void shouldHandleApiException() throws Exception {
        // Given
        doThrow(new RuntimeException("Network error"))
            .when(command).apiPost("/api/agents/test-agent/stop");

        // When
        int code = command.call();

        // Then
        assertEquals(ExitCode.SOFTWARE, code);
        String output = errContent.toString();
        assertTrue(output.contains("Failed to stop agent"));
        assertTrue(output.contains("Network error"));
    }

    @Test
    void shouldPrintStackTraceWhenVerbose() throws Exception {
        // Given
        command.verbose = true;
        doThrow(new RuntimeException("API error"))
            .when(command).apiPost("/api/agents/test-agent/stop");

        // When
        int code = command.call();

        // Then
        assertEquals(ExitCode.SOFTWARE, code);
        assertTrue(errContent.toString().contains("Failed to stop agent"));
    }

    @Test
    void shouldHandleMissingSuccessField() throws Exception {
        // Given
        doReturn(mapper.readTree("{}")).when(command).apiPost("/api/agents/test-agent/stop");

        // When
        int code = command.call();

        // Then
        assertEquals(ExitCode.SOFTWARE, code);
        assertTrue(errContent.toString().contains("Failed to stop agent"));
    }

    @Test
    void shouldHandleMissingMessageFieldOnFailure() throws Exception {
        // Given
        doReturn(mapper.readTree("{\"success\":false}"))
            .when(command).apiPost("/api/agents/test-agent/stop");

        // When
        int code = command.call();

        // Then
        assertEquals(ExitCode.SOFTWARE, code);
        assertTrue(errContent.toString().contains("Unknown error"));
    }

    // helper
    private void setField(String name, Object value) throws Exception {
        var f = StopCommand.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(command, value);
    }
}
