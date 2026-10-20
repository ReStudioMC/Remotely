package redxax.oxy.remotely.config;

import redxax.oxy.remotely.agent.AgentService;
import restudio.rescreen.ui.settings.SettingsScreen;

public interface SettingsScreenRuntime {
    default boolean assistantVisible() {
        return true;
    }

    default AgentService agents() {
        return null;
    }

    default void opened() {
    }

    default void displayed(SettingsScreen screen) {
    }

    default void beforeSave() {
    }

    default void afterApply() {
    }

    default void cleanup() {
    }
}
