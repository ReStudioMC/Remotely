package redxax.oxy.remotely.agent;

import java.util.Objects;

public final class AgentCommandFailure extends RuntimeException {
    public enum Reason {
        DISCOVERY("Installed Agents Could Not Be Loaded. Refresh Agents And Retry"),
        DIRECTORY("Choose An Existing Agent Working Directory"),
        EXECUTABLE("Choose An Absolute Native ACP Executable Or A Native Runtime With An Explicit Script Path"),
        MISSING("The Saved Agent Command Was Not Found. Refresh Installed Agents And Review Its Connection Settings"),
        CHANGED("The Selected Agent Command Changed Or Is Unavailable. Refresh And Review It Again"),
        FILES("The Selected Agent Files Changed Before Connection. Refresh Agents And Retry"),
        SOURCE("The Selected Agent Changed During Connection. Retry With The Current Settings"),
        MANAGED("The Managed Agent Receipt Or Payload Changed. Refresh And Review Its Installation"),
        UNAVAILABLE("Local Agent Connections Are Unavailable On This Host"),
        UNREADABLE("The Agent Command Could Not Be Read. Check Its Files And Permissions, Then Retry");

        private final String detail;

        Reason(String detail) { this.detail = detail; }
        public String detail() { return detail; }
    }

    private final Reason reason;

    public AgentCommandFailure(Reason reason) { this(reason, null); }

    public AgentCommandFailure(Reason reason, Throwable cause) {
        super(Objects.requireNonNull(reason, "reason").detail(), cause);
        this.reason = reason;
    }

    public Reason reason() { return reason; }
}
