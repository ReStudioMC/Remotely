package redxax.oxy.remotely.agent.transport;

import redxax.oxy.remotely.agent.AgentUpdate;

import java.util.List;
import java.util.Objects;
import java.util.Map;

public final class AgentControls {
    private AgentControls() { }

    public enum Authentication { UNKNOWN, REQUIRED, IN_PROGRESS, CONFIRMED }

    public record Identity(String name, String title, String version) { }

    public record AuthMethod(String id, String name, String description, String type, boolean available, String detail,
                             List<String> arguments, Map<String, String> environment) {
        public AuthMethod { arguments = List.copyOf(arguments); environment = Map.copyOf(environment); }
    }

    public record Choice(String id, String name, String description, String group) { }

    public record Selector(String current, List<Choice> options, boolean available, String detail) {
        public Selector { options = List.copyOf(options); }
        public static Selector unavailable(String detail) { return new Selector("", List.of(), false, detail); }
    }

    public record Config(String id, String name, String description, String category, String type, String currentValue,
                         boolean currentBoolean, List<Choice> options, boolean available, String detail) {
        public Config { options = List.copyOf(options); }
    }

    public record Command(String name, String description, String inputHint) { }

    public record Option(String id, String name, String kind) { }

    public record Permission(String id, String toolCallId, String title, List<Option> options, String detail,
                             AgentUpdate.Payload toolCall, Identity agent, String sessionId, boolean complete, String reason) {
        public Permission { options = List.copyOf(options); reason = Objects.requireNonNull(reason, "reason"); }
    }

    public record View(long revision, Identity identity, Authentication authentication, List<AuthMethod> authMethods,
                       Selector models, Selector modes, List<Config> configs, List<Command> commands,
                       List<Permission> permissions, boolean connected, String detail) {
        public View {
            Objects.requireNonNull(identity, "identity");
            Objects.requireNonNull(authentication, "authentication");
            authMethods = List.copyOf(authMethods);
            configs = List.copyOf(configs);
            commands = List.copyOf(commands);
            permissions = List.copyOf(permissions);
        }

        public static View unavailable(String detail) {
            return new View(0, new Identity("", "", ""), Authentication.UNKNOWN, List.of(),
                    Selector.unavailable("The Agent Has Not Advertised A Model Selector"),
                    Selector.unavailable("The Agent Has Not Advertised Session Modes"), List.of(), List.of(), List.of(), false, detail);
        }
    }
}
