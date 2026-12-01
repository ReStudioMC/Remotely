package redxax.oxy.remotely.agent;

import redxax.oxy.remotely.config.RemotelyConfigStore;
import restudio.rebase.agent.AgentStore;

import java.util.List;
import java.util.Objects;

public record RemotelyAgentStore(RemotelyConfigStore config) implements AgentStore {
    public RemotelyAgentStore {
        Objects.requireNonNull(config, "config");
    }

    @Override public String get(String key, String fallback) { return config.get(key, fallback); }
    @Override public void set(String key, String value) { config.set(key, value); }
    @Override public void save() { config.save(); }
    @Override public void commit(String key, String expected, String replacement) { config.commit(key, expected, replacement); }
    @Override public String document(String key) { return config.document(key); }
    @Override public List<String> documents(String prefix) { return config.documents(prefix); }
    @Override public void commitDocument(String key, String expected, String replacement) { config.commitDocument(key, expected, replacement); }
}
