package dev.agenor.tools.cli.commands;

import com.fasterxml.jackson.databind.JsonNode;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

/**
 * Stop an agent.
 *
 * <p>Usage: {@code agenor stop <AGENT_ID>}
 */
@Command(
    name = "stop",
    description = "Stop an agent"
)
public class StopCommand extends BaseCommand {

    @Parameters(index = "0", description = "Agent ID to stop")
    private String agentId;

    @Override
    public Integer call() {
        try {
            JsonNode result = apiPost("/api/agents/" + agentId + "/stop");

            boolean success = result.path("success").asBoolean(false);
            if (success) {
                printSuccess("Agent '" + agentId + "' stopped successfully");
                return CommandLine.ExitCode.OK;
            }
            String message = result.path("message").asText("Unknown error");
            printError("Failed to stop agent: " + message);
            return CommandLine.ExitCode.SOFTWARE;
        } catch (Exception e) {
            printError("Failed to stop agent: " + e.getMessage());
            if (isVerbose()) {
                e.printStackTrace();
            }
            return CommandLine.ExitCode.SOFTWARE;
        }
    }
}
