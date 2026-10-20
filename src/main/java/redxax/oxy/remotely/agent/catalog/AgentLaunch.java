package redxax.oxy.remotely.agent.catalog;

import com.google.gson.JsonArray;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public record AgentLaunch(String executable, List<String> arguments, String directory, boolean allowDraft, Map<String, String> environment) {
    public AgentLaunch {
        executable = Objects.requireNonNull(executable, "executable").trim();
        directory = Objects.requireNonNull(directory, "directory").trim();
        arguments = List.copyOf(arguments);
        environment = AgentDirectory.environment(environment);
        if (arguments.size() > 64 || arguments.stream().anyMatch(value -> value.indexOf('\0') >= 0 || value.length() > 4096)
                || argumentsJson(arguments).length() > 16384) throw new IllegalArgumentException("Agent Arguments Exceed Their Limits");
        if (!executable.isEmpty() && !absolute(executable) || !directory.isEmpty() && !absolute(directory)) {
            throw new IllegalArgumentException("Executable And Working Directory Must Use Absolute Paths");
        }
        if (executable.length() > 4096 || directory.length() > 4096 || executable.indexOf('\0') >= 0 || directory.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Agent Path Is Invalid");
        }
    }

    public AgentLaunch(String executable, List<String> arguments, String directory, boolean allowDraft) {
        this(executable, arguments, directory, allowDraft, Map.of());
    }

    public static AgentLaunch empty() { return new AgentLaunch("", List.of(), "", false); }

    public boolean configured() { return !executable.isBlank() && !directory.isBlank(); }

    public static String argumentsJson(List<String> arguments) {
        JsonArray result = new JsonArray();
        arguments.forEach(result::add);
        return result.toString();
    }

    public List<String> argv() {
        if (!configured()) throw new IllegalStateException("Choose An ACP Agent And Working Directory");
        List<String> result = new ArrayList<>();
        result.add(executable);
        result.addAll(arguments);
        return List.copyOf(result);
    }

    private static boolean absolute(String value) {
        return value.startsWith("/") || value.startsWith("\\\\") || value.matches("^[A-Za-z]:[/\\\\].*");
    }
}
