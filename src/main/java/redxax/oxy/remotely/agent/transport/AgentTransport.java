package redxax.oxy.remotely.agent.transport;

import com.google.gson.JsonObject;
import restudio.rescreen.platform.Async;
import redxax.oxy.remotely.agent.AgentPrompt;
import restudio.rebase.agent.AuthorityFence;

import java.util.Objects;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

public interface AgentTransport extends AutoCloseable {
    int ACP_VERSION = 1;
    String MCP_VERSION = "2026-07-28";
    String LEGACY_MCP_VERSION = "2025-11-25";

    enum Mode { ACP_DRAFT, STDIO_RELAY, UNAVAILABLE }

    record Negotiation(int acpVersion, String mcpVersion, Mode mode, String detail) {
        public Negotiation {
            Objects.requireNonNull(mcpVersion, "mcpVersion");
            Objects.requireNonNull(mode, "mode");
            detail = detail == null ? "" : detail;
        }
    }

    enum Continuity { NEW, RESUMED, LOADED, SAVED_CONTEXT }

    record Conversation(String sessionId, String scope) {
        public Conversation {
            if (sessionId == null || sessionId.isBlank() || sessionId.length() > 256 || sessionId.chars().anyMatch(Character::isISOControl)
                    || scope == null || scope.isBlank() || scope.length() > 256 || scope.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("Saved Agent Conversation Is Invalid");
            }
        }
    }

    record Ready(String sessionId, Negotiation negotiation, Conversation conversation, Continuity continuity) {
        public Ready(String sessionId, Negotiation negotiation) { this(sessionId, negotiation, null, Continuity.NEW); }
        public Ready {
            if (sessionId == null || sessionId.isBlank()) throw new IllegalArgumentException("Agent Session Is Required");
            Objects.requireNonNull(negotiation, "negotiation");
            Objects.requireNonNull(continuity, "continuity");
        }
    }

    final class ConversationFailure extends RuntimeException {
        public ConversationFailure(Throwable cause) { super("Saved Provider Conversation Was Rejected", cause); }
    }

    interface Authority {
        AuthorityFence.Stamp dispatchAuthority();
        default boolean fullAccess() { return false; }
    }

    record Admission(AuthorityFence.Stamp authority, BooleanSupplier identity, Supplier<AuthorityFence.Stamp> renewal) {
        public Admission(AuthorityFence.Stamp authority, BooleanSupplier identity) {
            this(authority, identity, null);
        }

        public Admission {
            Objects.requireNonNull(authority, "authority");
            Objects.requireNonNull(identity, "identity");
        }

        @Override public AuthorityFence.Stamp authority() {
            if (renewal == null) return authority;
            AuthorityFence.Stamp next = renewal.get();
            if (next == null || next.fence() != authority.fence() || next.epoch() != authority.epoch()
                    || next.deadlineNanos() - authority.deadlineNanos() < 0) throw new Stale();
            return next;
        }

        public boolean current() {
            AuthorityFence.Stamp selected;
            try { selected = authority(); }
            catch (RuntimeException unavailable) { return false; }
            return selected.current() && identity.getAsBoolean() && selected.current();
        }

        public void admit() {
            if (!current()) throw new Stale();
        }
    }

    final class Stale extends IllegalStateException {
        public Stale() { super("Agent Action Authority Or Admission Changed"); }
    }

    record PromptAdmission(Admission dispatch, Admission response) {
        public PromptAdmission {
            Objects.requireNonNull(dispatch, "dispatch");
            Objects.requireNonNull(response, "response");
        }
    }

    interface Duplex extends AutoCloseable {
        void start(Consumer<String> receive, Consumer<Throwable> closed);
        Async<Void> send(String message);
        default Async<Void> send(String message, Admission admission) {
            return Async.failed(new IllegalStateException("This Transport Cannot Fence Queued Agent Writes"));
        }
        default Async<Void> send(JsonObject message, Admission admission) {
            try { return send(AgentMcpEndpoint.clientFrame(message), admission); }
            catch (RuntimeException failure) { return Async.failed(failure); }
        }
        default Async<Void> send(AgentMcpEndpoint.ClientFrame message, Admission admission) { return send(message.text(), admission); }
        @Override void close();
    }

    interface Relay extends AutoCloseable {
        default void admissions(Supplier<Admission> source) {
            throw new IllegalStateException("This Relay Cannot Fence Queued MCP Replies");
        }
        default void admissions(Supplier<Admission> execution, Supplier<Admission> connection) { admissions(execution); }
        JsonObject declaration();
        void onClosed(Consumer<Throwable> listener);
        @Override void close();
    }

    record TerminalAuth(String methodId, List<String> arguments, Map<String, String> environment) {
        public TerminalAuth {
            arguments = List.copyOf(arguments);
            environment = Map.copyOf(environment);
            if (arguments.size() > 64 || environment.size() > 64) throw new IllegalArgumentException("Terminal Authentication Exceeds Its Limits");
        }
    }

    interface Login extends AutoCloseable {
        String id();
        AutoCloseable listen(Consumer<String> output);
        Async<Void> write(String text);
        Async<Void> resize(int columns, int rows);
        Async<Integer> completion();
        @Override void close();
    }

    interface Host {
        default boolean terminalAuthentication() { return false; }
        default Async<Login> login(TerminalAuth method, BooleanSupplier current) { return Async.failed(new IllegalStateException("Interactive Agent Sign In Is Unavailable On This Host")); }
        default Async<Login> login(TerminalAuth method, Admission admission) {
            return Async.failed(new IllegalStateException("This Host Cannot Fence Agent Login Admission"));
        }
        Async<Duplex> open();
        default Async<Duplex> open(Admission admission) {
            return Async.failed(new IllegalStateException("This Host Cannot Fence Deferred Agent Start"));
        }
        Async<Relay> relay(AgentMcpEndpoint endpoint);
    }

    AgentControls.View NO_CONTROLS = AgentControls.View.unavailable("Session Controls Are Unavailable For This Transport");

    default boolean available() { return controls().connected(); }
    default Login login() { return null; }
    default AgentControls.View controls() { return NO_CONTROLS; }
    default Async<Void> authenticate(String methodId) { return unsupported("Agent Authentication Is Unavailable"); }
    default Async<Void> setModel(String modelId) { return unsupported("The Agent Has Not Advertised A Model Selector"); }
    default Async<Void> setMode(String modeId) { return unsupported("The Agent Has Not Advertised Session Modes"); }
    default Async<Void> setConfig(String configId, String value) { return unsupported("The Agent Has Not Advertised This Configuration Option"); }
    default Async<Void> setBooleanConfig(String configId, boolean value) { return unsupported("The Agent Has Not Advertised This Boolean Option"); }
    default Async<Void> answerPermission(String requestId, String optionId) { return unsupported("The Permission Request Is No Longer Pending"); }

    private static Async<Void> unsupported(String detail) { return Async.failed(new IllegalStateException(detail)); }

    default void invalidateControls() { }
    default Async<Void> authenticate(long revision, String id) { return controls().revision() == revision ? authenticate(id) : staleControls(); }
    default Async<Void> setModel(long revision, String id) { return controls().revision() == revision ? setModel(id) : staleControls(); }
    default Async<Void> setMode(long revision, String id) { return controls().revision() == revision ? setMode(id) : staleControls(); }
    default Async<Void> setConfig(long revision, String id, String value) { return controls().revision() == revision ? setConfig(id, value) : staleControls(); }
    default Async<Void> setBooleanConfig(long revision, String id, boolean value) { return controls().revision() == revision ? setBooleanConfig(id, value) : staleControls(); }
    default Async<Void> answerPermission(long revision, String id, String option) { return controls().revision() == revision ? answerPermission(id, option) : staleControls(); }
    private static Async<Void> staleControls() { return unsupported("Agent Controls Changed. Review The Current State"); }

    record PromptCapabilities(boolean image, boolean embeddedContext) {}

    default PromptCapabilities promptCapabilities() { return new PromptCapabilities(false, false); }
    default void validatePrompt(AgentPrompt prompt) {
        Objects.requireNonNull(prompt, "prompt");
        if (prompt.isBlank()) throw new IllegalArgumentException("Enter A Message Or Attach A File");
        PromptCapabilities capabilities = promptCapabilities();
        for (AgentPrompt.Attachment file : prompt.attachments()) {
            if (file.image() && !capabilities.image()) throw new IllegalStateException("This Agent Does Not Accept Images. Remove The Image Or Choose Another Agent");
            if (!file.image() && !capabilities.embeddedContext()) throw new IllegalStateException("This Agent Does Not Accept File Contents. Remove The File Or Choose Another Agent");
        }
    }

    default Async<JsonObject> prompt(AgentPrompt prompt) {
        try { validatePrompt(prompt); }
        catch (RuntimeException failure) { return Async.failed(failure); }
        if (!prompt.attachments().isEmpty()) return Async.failed(new IllegalStateException("This Transport Cannot Send Attachments"));
        return prompt(prompt.text());
    }

    default Async<JsonObject> prompt(AgentPrompt prompt, Admission admission) {
        try { validatePrompt(prompt); }
        catch (RuntimeException failure) { return Async.failed(failure); }
        if (!prompt.attachments().isEmpty()) return Async.failed(new IllegalStateException("This Transport Cannot Send Attachments"));
        return prompt(prompt.text(), admission);
    }

    Async<Ready> connect();
    default Async<Ready> connect(Conversation previous) { return connect(); }
    Async<JsonObject> prompt(String text);
    default Async<JsonObject> prompt(String text, Admission admission) {
        return Async.failed(new IllegalStateException("This Transport Cannot Fence Deferred Prompt Admission"));
    }
    default Async<JsonObject> prompt(AgentPrompt prompt, Admission admission, Runnable dispatched) {
        return prompt(prompt, admission).thenApply(result -> { dispatched.run(); return result; });
    }
    default Async<JsonObject> prompt(AgentPrompt prompt, PromptAdmission admission, Runnable dispatched) {
        return Async.failed(new IllegalStateException("This Transport Cannot Separate Prompt Dispatch And Response Authority"));
    }
    void cancel();
    @Override void close();
}
