package redxax.oxy.remotely.config;

import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.settings.SettingsScreen;

import java.util.List;
import java.util.function.Supplier;

public interface SettingsScreenRuntime {
    default void opened() {
    }

    default void displayed(SettingsScreen screen) {
    }

    default void categorySelected(SettingsScreen screen, String category) {
    }

    default List<Setting> javaSettings(Supplier<List<Setting>> settings) {
        return settings.get();
    }

    default void beforeSave() {
    }

    default void afterApply() {
    }

    default void cleanup() {
    }
}
