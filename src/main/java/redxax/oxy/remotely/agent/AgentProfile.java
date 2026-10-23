package redxax.oxy.remotely.agent;

import redxax.oxy.remotely.agent.catalog.AgentDirectory;
import redxax.oxy.remotely.agent.catalog.AgentIntegration;
import redxax.oxy.remotely.agent.catalog.AgentLaunch;

import java.util.List;
import java.util.Objects;

public record AgentProfile(String id, String title, String agentId, AgentToggles toggles, AgentLaunch launch,
                           List<AgentIntegration> integrations, String revision, Access access, String instructions) {
    public enum Access { FULL_ACCESS, ASK }
    public static final String MANUAL_AGENT_ID = "manual";
    public static final int MAX_INSTRUCTIONS = 16384;

    public AgentProfile {
        AgentDirectory.requireId(id, "Profile ID");
        AgentDirectory.requireText(title, "Profile Title", 128);
        AgentDirectory.requireText(agentId, "Agent ID", 512);
        Objects.requireNonNull(toggles, "toggles");
        Objects.requireNonNull(access, "access");
        Objects.requireNonNull(launch, "launch");
        Objects.requireNonNull(instructions, "instructions");
        if (instructions.length() > MAX_INSTRUCTIONS) throw new IllegalArgumentException("Instructions Must Be At Most 16,384 Characters");
        integrations = List.copyOf(integrations);
        if (integrations.size() > 32 || integrations.stream().map(AgentIntegration::id).distinct().count() != integrations.size()) {
            throw new IllegalArgumentException("Profile Integrations Must Have Unique IDs And At Most 32 Entries");
        }
        AgentDirectory.requireText(revision, "Profile Revision", 128);
    }

    public AgentProfile(String id, String title, String agentId, AgentToggles toggles, AgentLaunch launch, List<AgentIntegration> integrations, String revision, Access access) {
        this(id, title, agentId, toggles, launch, integrations, revision, access, "");
    }

    public AgentProfile(String id, String title, String agentId, AgentToggles toggles, AgentLaunch launch, List<AgentIntegration> integrations, String revision) {
        this(id, title, agentId, toggles, launch, integrations, revision, Access.FULL_ACCESS);
    }

    public AgentProfile(String id, String title, String agentId, AgentToggles toggles) {
        this(id, title, agentId, toggles, AgentLaunch.empty(), List.of(), "legacy");
    }

    public AgentProfile withAccess(Access value) {
        return new AgentProfile(id, title, agentId, toggles, launch, integrations, revision, value, instructions);
    }

    public AgentProfile withToggles(AgentToggles value) {
        return new AgentProfile(id, title, agentId, value, launch, integrations, revision, access, instructions);
    }

    public AgentProfile withLaunch(AgentLaunch value) {
        return new AgentProfile(id, title, agentId, toggles, value, integrations, revision, access, instructions);
    }

    public AgentProfile withIntegrations(List<AgentIntegration> value) {
        return new AgentProfile(id, title, agentId, toggles, launch, value, revision, access, instructions);
    }

    public AgentProfile withRevision(String value) {
        return new AgentProfile(id, title, agentId, toggles, launch, integrations, value, access, instructions);
    }

    public AgentProfile withInstructions(String value) {
        return new AgentProfile(id, title, agentId, toggles, launch, integrations, revision, access, value);
    }
}
