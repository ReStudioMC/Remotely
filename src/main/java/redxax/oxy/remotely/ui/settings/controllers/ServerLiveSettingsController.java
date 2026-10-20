package redxax.oxy.remotely.ui.settings.controllers;

import redxax.oxy.remotely.ui.settings.controllers.ServerLiveSettingsProvider.LiveSettingValue;
import redxax.oxy.remotely.ui.settings.controllers.ServerLiveSettingsProvider.Choice;
import redxax.oxy.remotely.ui.settings.controllers.ServerLiveSettingsProvider.Kind;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.ToggleWidget;
import restudio.rescreen.util.Notification;

import java.util.Comparator;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;

public class ServerLiveSettingsController {
    private final ServerLiveSettingsProvider provider;
    private AnimatedButton statusBadge;
    private Setting liveSettingsContainer;
    private final Map<String, PopupWidget.PopupRow> settingRows = new LinkedHashMap<>();
    private final Map<String, LiveSettingValue> settingValues = new LinkedHashMap<>();
    private final Map<String, String> shownValues = new LinkedHashMap<>();
    private PopupWidget.PopupRow statusRow;
    private boolean loading;
    private boolean refreshPending;
    private ServerLiveSettingsProvider.Lease shownLease = ServerLiveSettingsProvider.Lease.NONE;
    private ServerLiveSettingsProvider.Subscription stateSubscription = ServerLiveSettingsProvider.Subscription.NONE;
    private ServerLiveSettingsProvider.Subscription statusSubscription = ServerLiveSettingsProvider.Subscription.NONE;
    private boolean subscribed;
    private volatile boolean cleaned;

    public ServerLiveSettingsController(Object instance) {
        this(instance instanceof ServerLiveSettingsProvider settingsProvider
                ? settingsProvider
                : new UnavailableServerLiveSettingsProvider("Live Server Settings Are Unavailable"));
    }

    public ServerLiveSettingsController(ServerLiveSettingsProvider provider) {
        this.provider = provider;
    }

    public synchronized void cleanup() {
        if (cleaned) return;
        cleaned = true;
        stateSubscription.close();
        statusSubscription.close();
    }

    private void onStatusChange(String text) {
        if (cleaned) return;
        setStatus(text);
        if (provider.connected() && liveSettingsContainer != null) {
            loadSettings();
        }
    }

    private void updateStatus() {
        if (cleaned) return;
        setStatus(provider.status());
        if (provider.connected()) {
            if (settingRows.isEmpty()) {
                loadSettings();
            }
        }
    }

    public List<Setting> getSettings() {
        if (liveSettingsContainer != null) return List.of(liveSettingsContainer);
        Setting.Builder builder = new Setting.Builder("Live Server Settings");
        statusBadge = new AnimatedButton.Builder().label("...").active(false).build();
        builder.addRow("", statusBadge);
        this.liveSettingsContainer = builder.build();
        statusRow = liveSettingsContainer.getRows().getFirst();

        subscribe();

        if (!provider.connected()) {
            setStatus(provider.status());
            provider.connect();
        } else {
            updateStatus();
        }

        return List.of(liveSettingsContainer);
    }

    private void refreshSettings() {
        if (loading) refreshPending = true;
        else loadSettings();
    }

    private void loadSettings() {
        if (!provider.connected() || loading) {
            setStatus(provider.status());
            return;
        }
        ServerLiveSettingsProvider.Lease lease = provider.lease();
        if (!lease.current()) { setStatus("Live Settings Are Not Ready"); return; }
        loading = true;
        provider.liveSettings(lease)
                .thenAccept(settings -> ScreenManager.getInstance().execute(() -> {
                    if (cleaned) return;
                    loading = false;
                    if (refreshPending) { refreshPending = false; loadSettings(); return; }
                    if (!lease.current()) { loadSettings(); return; }
                    if (!shownLease.current()) { settingRows.clear(); settingValues.clear(); shownValues.clear(); }
                    shownLease = lease;
                    buildSettingsUI(settings);
                })
        ).exceptionally(e -> {
            ScreenManager.getInstance().execute(() -> {
                if (cleaned) return;
                loading = false;
                if (refreshPending) { refreshPending = false; loadSettings(); return; }
                if (!lease.current()) { loadSettings(); return; }
                setStatus("Failed To Load Settings: " + (e.getCause() != null ? e.getCause().getMessage() : e.getMessage()));
            });
            return null;
        });
    }

    private void buildSettingsUI(List<LiveSettingValue> settings) {
        if (settings == null || settings.isEmpty()) {
            settingRows.clear();
            settingValues.clear();
            shownValues.clear();
            liveSettingsContainer.setRows(List.of(statusRow));
            setStatus("No Live Settings Available");
            return;
        }
        setStatus(settings.size() + " Settings Loaded");

        settings = new ArrayList<>(settings);
        settings.sort(Comparator.comparing(LiveSettingValue::name));

        Map<String, PopupWidget.PopupRow> next = new LinkedHashMap<>();
        Map<String, LiveSettingValue> nextValues = new LinkedHashMap<>();
        Map<String, String> nextShown = new LinkedHashMap<>();
        for (LiveSettingValue setting : settings) {
            String key = setting.id();
            nextValues.put(key, setting);
            nextShown.put(key, setting.value());
            PopupWidget.PopupRow existing = settingRows.get(key);
            LiveSettingValue prior = settingValues.get(key);
            if (existing != null && (prior == null || !prior.schema().equals(setting.schema()))) existing = null;
            if (existing != null) {
                MountableButtonWidget widget = (MountableButtonWidget) existing.getWidgets().getFirst();
                widget.setName(setting.name());
                widget.setDescription(setting.description());
                if (!widget.mountedWidgets.isEmpty()) {
                    if (widget.mountedWidgets.getFirst() instanceof ToggleWidget toggle) {
                        if (toggle.getValue() == Boolean.parseBoolean(shownValues.getOrDefault(key, setting.value()))) {
                            toggle.setValue(Boolean.parseBoolean(setting.value()));
                        }
                    } else if (widget.mountedWidgets.getFirst() instanceof DropDownWidget<?> dropdown) {
                        if (dropdown.getSelectedItem() instanceof Choice choice && choice.value().equals(shownValues.getOrDefault(key, setting.value()))) {
                            updateChoice(dropdown, setting, setting.value());
                        }
                    } else if (widget.mountedWidgets.getFirst() instanceof TextInputWidget text && !text.isFocused()
                            && text.getText().equals(shownValues.getOrDefault(key, setting.value()))) {
                        text.setText(setting.value());
                    }
                }
                next.put(key, existing);
                continue;
            }
            MountableButtonWidget.Builder rowBuilder = new MountableButtonWidget.Builder(setting.name())
                    .description(setting.description());

            if (setting.schema().kind() == Kind.BOOLEAN) {
                ToggleWidget toggle = new ToggleWidget.Builder().toggled(Boolean.parseBoolean(setting.value())).build();
                toggle.onChange = () -> setSetting(settingValues.get(key), String.valueOf(toggle.getValue()));
                rowBuilder.addWidget(toggle);
            } else if (setting.schema().kind() == Kind.CHOICE) {
                List<Choice> choices = choices(setting, setting.value());
                Choice selected = choices.stream().filter(choice -> choice.value().equals(setting.value())).findFirst().orElse(null);
                DropDownWidget<Choice> dropdown = new DropDownWidget.Builder<>(choices).size(200, 14).animateElevation(false).displayFunction(Choice::name).selectedItem(selected)
                        .onSelectionChanged(choice -> { if (choice != null) setSetting(settingValues.get(key), choice.value()); }).build();
                rowBuilder.addWidget(dropdown);
            } else {
                TextInputWidget text = new TextInputWidget.Builder().text(setting.value()).build();
                text.onEnter = () -> setSetting(settingValues.get(key), text.getText());
                rowBuilder.addWidget(text);
            }
            next.put(key, new PopupWidget.PopupRow.Builder("", rowBuilder.build()).build());
        }
        List<PopupWidget.PopupRow> rows = new ArrayList<>();
        rows.add(statusRow);
        rows.addAll(next.values());
        if (!liveSettingsContainer.getRows().equals(rows)) liveSettingsContainer.setRows(rows);
        settingRows.clear();
        settingRows.putAll(next);
        settingValues.clear();
        settingValues.putAll(nextValues);
        shownValues.clear();
        shownValues.putAll(nextShown);
    }

    private void setSetting(LiveSettingValue setting, String value) {
        if (setting == null) return;
        String error = setting.schema().error(value);
        if (error != null) {
            restoreSetting(setting.id());
            new Notification("Invalid Value", error, Notification.Type.ERROR);
            return;
        }
        ServerLiveSettingsProvider.Lease lease = shownLease;
        if (!provider.connected() || !lease.current()) { restoreSetting(setting.id()); loadSettings(); return; }
        provider.setLiveSetting(setting, value, lease).whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (cleaned) return;
            if (!lease.current()) {
                if (shownLease == lease) { restoreSetting(setting.id()); refreshSettings(); }
                new Notification("Error", "Connection Changed Before The Setting Was Confirmed", Notification.Type.ERROR);
                return;
            }
            if (failure != null) {
                if (shownLease == lease) restoreSetting(setting.id());
                setStatus("Failed To Set " + setting.name());
                new Notification("Error", "Failed To Set " + setting.name() + ": " + failure.getMessage(), Notification.Type.ERROR);
            } else if (shownLease == lease) shownValues.put(setting.id(), value);
            refreshSettings();
        }));
    }

    private void restoreSetting(String key) {
        PopupWidget.PopupRow row = settingRows.get(key);
        String value = shownValues.get(key);
        if (row == null || value == null) return;
        MountableButtonWidget widget = (MountableButtonWidget) row.getWidgets().getFirst();
        if (widget.mountedWidgets.isEmpty()) return;
        if (widget.mountedWidgets.getFirst() instanceof ToggleWidget toggle) toggle.setValue(Boolean.parseBoolean(value));
        else if (widget.mountedWidgets.getFirst() instanceof DropDownWidget<?> dropdown) updateChoice(dropdown, settingValues.get(key), value);
        else if (widget.mountedWidgets.getFirst() instanceof TextInputWidget text) text.setText(value);
    }

    private static List<Choice> choices(LiveSettingValue setting, String value) {
        List<Choice> choices = new ArrayList<>(setting.schema().choices());
        if (choices.stream().noneMatch(choice -> choice.value().equals(value))) choices.addFirst(new Choice(ServerLiveSettingsProvider.label(value), value));
        return choices;
    }

    @SuppressWarnings("unchecked")
    private static void updateChoice(DropDownWidget<?> widget, LiveSettingValue setting, String value) {
        if (setting == null) return;
        List<Choice> choices = choices(setting, value);
        Choice selected = choices.stream().filter(choice -> choice.value().equals(value)).findFirst().orElse(null);
        ((DropDownWidget<Choice>) widget).setItems(choices, selected);
    }

    private void setStatus(String text) {
        if (statusBadge != null) {
            statusBadge.setMessage(text);
        }
    }

    private synchronized void subscribe() {
        if (subscribed || cleaned) return;
        subscribed = true;
        stateSubscription = provider.listenState(() -> {
            if (statusBadge != null) ScreenManager.getInstance().execute(this::updateStatus);
        });
        statusSubscription = provider.listenStatus(text -> ScreenManager.getInstance().execute(() -> onStatusChange(text)));
    }
}
