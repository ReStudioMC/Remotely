package redxax.oxy.remotely.session;

public interface TerminalSessionLifecycle {
    void cleanup(TerminalSession session);

    static TerminalSessionLifecycle browser() { return session -> { }; }
}
