package dev.agenor.tools.cli;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import picocli.CommandLine;

class AgenorCLITest {

    private ByteArrayOutputStream outContent;
    private ByteArrayOutputStream errContent;
    private PrintStream originalOut;
    private PrintStream originalErr;

    @BeforeEach
    void setUp() {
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
    @DisplayName("run() prints usage to stdout")
    void shouldPrintUsageOnRun() {
        new AgenorCLI().run();
        String output = outContent.toString();
        assertFalse(output.isEmpty());
        assertTrue(output.contains("agenor"), "Expected usage to contain command name 'agenor'");
    }

    @Test
    @DisplayName("execute with no args prints usage and exits 0")
    void shouldExitZeroWithNoArgs() {
        int code = new CommandLine(new AgenorCLI())
                .setCaseInsensitiveEnumValuesAllowed(true)
                .execute();
        assertEquals(0, code);
        assertFalse(outContent.toString().isEmpty());
    }

    @Test
    @DisplayName("execute --help exits 0 and prints help")
    void shouldExitZeroWithHelp() {
        int code = new CommandLine(new AgenorCLI())
                .setCaseInsensitiveEnumValuesAllowed(true)
                .execute("--help");
        assertEquals(0, code);
        assertTrue(outContent.toString().contains("agenor"));
    }

    @Test
    @DisplayName("execute --version exits 0")
    void shouldExitZeroWithVersion() {
        int code = new CommandLine(new AgenorCLI())
                .setCaseInsensitiveEnumValuesAllowed(true)
                .execute("--version");
        assertEquals(0, code);
        // Run from target/classes there is no manifest: the CLI says so instead of printing
        // a version written into the source, which once stood at 0.4.0 for 37 releases
        assertEquals("agenor (version unknown: not loaded from a jar)",
                outContent.toString().strip());
    }

    @Test
    @DisplayName("execute unknown subcommand exits non-zero")
    void shouldExitNonZeroWithUnknownSubcommand() {
        int code = new CommandLine(new AgenorCLI())
                .setCaseInsensitiveEnumValuesAllowed(true)
                .execute("nonexistentcmd");
        assertNotEquals(0, code);
    }

    // Port 1 refuses the connection, so these do not depend on what runs on 8080
    private static final String NO_SERVER = "--url=http://127.0.0.1:1";

    @Test
    @DisplayName("list exits 1 when the console cannot be reached")
    void shouldExitOneWhenListFails() {
        int code = new CommandLine(new AgenorCLI())
                .setCaseInsensitiveEnumValuesAllowed(true)
                .execute("list", NO_SERVER);
        assertEquals(1, code);
        assertTrue(errContent.toString().contains("Failed to list agents"));
    }

    @Test
    @DisplayName("status exits 1 when the console cannot be reached")
    void shouldExitOneWhenStatusFails() {
        int code = new CommandLine(new AgenorCLI())
                .setCaseInsensitiveEnumValuesAllowed(true)
                .execute("status", NO_SERVER);
        assertEquals(1, code);
    }

    @Test
    @DisplayName("health exits 1 when the console cannot be reached")
    void shouldExitOneWhenHealthFails() {
        int code = new CommandLine(new AgenorCLI())
                .setCaseInsensitiveEnumValuesAllowed(true)
                .execute("health", NO_SERVER);
        assertEquals(1, code);
    }

    @Test
    @DisplayName("config is not a command: nothing in the framework reads a config file")
    void shouldRejectConfigSubcommand() {
        int code = new CommandLine(new AgenorCLI())
                .setCaseInsensitiveEnumValuesAllowed(true)
                .execute("config");
        assertEquals(2, code);
    }

    @Test
    @DisplayName("stop rejects --force: the console has no forced stop")
    void shouldRejectForceOnStop() {
        int code = new CommandLine(new AgenorCLI())
                .setCaseInsensitiveEnumValuesAllowed(true)
                .execute("stop", "agent-1", "--force");
        assertEquals(2, code);
    }

    @Test
    @DisplayName("execute start requires agentId parameter")
    void shouldRequireAgentIdForStart() {
        int code = new CommandLine(new AgenorCLI())
                .setCaseInsensitiveEnumValuesAllowed(true)
                .execute("start");
        // Missing required parameter -> picocli exits 2
        assertEquals(2, code);
    }

    @Test
    @DisplayName("execute stop requires agentId parameter")
    void shouldRequireAgentIdForStop() {
        int code = new CommandLine(new AgenorCLI())
                .setCaseInsensitiveEnumValuesAllowed(true)
                .execute("stop");
        assertEquals(2, code);
    }
}
