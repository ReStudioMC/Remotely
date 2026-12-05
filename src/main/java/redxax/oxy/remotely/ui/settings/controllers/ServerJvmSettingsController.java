package redxax.oxy.remotely.ui.settings.controllers;

import redxax.oxy.remotely.util.BrowserSafeState;
import redxax.oxy.remotely.ui.settings.controllers.ServerJvmSettingsProvider.RuntimeOption;
import restudio.rebase.java.JvmProcessorCount;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.widgets.DoubleSliderWidget;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.util.Notification;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ServerJvmSettingsController {
    private ServerJvmSettingsProvider provider;
    private static final int MIN_RAM_MB = 512;
    private static final int CPU_SLIDER_MAX = 32;
    private Map<String, String> remoteVariables;
    private Setting setting;
    private TextInputWidget jarFileInput;
    private TextInputWidget maxRamInput;
    private TextInputWidget jvmArgsInput;
    private DoubleSliderWidget processorSlider;
    private DropDownWidget<RuntimeOption> runtimeDropdown;
    private final Runnable localRuntimesChanged = this::refreshLocalRuntimes;
    private boolean observingLocalRuntimes;
    private boolean runtimeLoading;
    private long projection;

    public void refreshProjection() {
        projection++;
        if (processorSlider != null && !processorSlider.hasCollaborationState()) refreshProcessorCount();
        refreshJvmArgs();
        if (runtimeDropdown != null) {
            ServerJvmSettingsProvider current = provider();
            setRuntimeOptions(current.remote() ? remoteRuntimes() : current.runtimes(), current.remote());
        }
        runtimeLoading = false;
        if (setting != null && (setting.hasFocusedInput() || setting.hasPendingChanges() || processorSlider != null && processorSlider.hasCollaborationState())) return;
        setting = null;
        jarFileInput = null;
        maxRamInput = null;
        jvmArgsInput = null;
        processorSlider = null;
        runtimeDropdown = null;
    }

    private void refreshJvmArgs() {
        if (jvmArgsInput != null) {
            String before = jvmArgsInput.getText();
            String after = parseAdditionalArgs(getJvmArgs());
            if (!before.equals(after)) {
                TextInputWidget.CollaborationState previous = (TextInputWidget.CollaborationState) jvmArgsInput.captureCollaborationState();
                int prefix = 0;
                while (prefix < Math.min(before.length(), after.length()) && before.charAt(prefix) == after.charAt(prefix)) prefix++;
                int suffix = 0;
                while (suffix < Math.min(before.length(), after.length()) - prefix
                        && before.charAt(before.length() - suffix - 1) == after.charAt(after.length() - suffix - 1)) suffix++;
                int anchor = previous.cursor() == previous.selectionStart() ? previous.selectionEnd() : previous.selectionStart();
                jvmArgsInput.setText(after);
                jvmArgsInput.setEditableSelection(remapSelection(anchor, prefix, before.length() - suffix, after.length() - suffix),
                        remapSelection(previous.cursor(), prefix, before.length() - suffix, after.length() - suffix));
            }
        }
    }

    private static int remapSelection(int offset, int start, int beforeEnd, int afterEnd) {
        if (offset <= start) return offset;
        if (offset >= beforeEnd) return offset + afterEnd - beforeEnd;
        return start + Math.min(offset - start, afterEnd - start);
    }

    public ServerJvmSettingsController(Object instance) {
        if (instance instanceof ServerJvmSettingsProvider settingsProvider) provider = settingsProvider;
    }

    public ServerJvmSettingsController(ServerJvmSettingsProvider provider) {
        this.provider = provider;
    }

    private ServerJvmSettingsProvider provider() {
        if (provider == null) throw new IllegalStateException("Java Settings Provider Is Unavailable");
        return provider;
    }

    public void bindToRemoteVariables(Map<String, String> vars) {
        this.remoteVariables = vars;
    }

    public List<Setting> getSettings() {
        if (setting != null) {
            admitRemoteRows();
            return remoteVariables != null && setting.getRows().isEmpty() ? List.of() : List.of(setting);
        }
        Setting.Builder builder = new Setting.Builder("Java Configuration");

        if (remoteVariables == null) {
            ServerJvmSettingsProvider provider = provider();
            boolean isRemote = provider.remote();
            int maxSystemRamMb = provider.maximumMemoryMb();
            String currentJvmArgs = getJvmArgs();
            String currentJavaPath = parseJavaPath(currentJvmArgs);
            String remoteJavaPath = parseRemoteJavaPath(currentJvmArgs);

            if (isRemote) {
                List<RuntimeOption> runtimes = new ArrayList<>();
                RuntimeOption defaultRuntime = new RuntimeOption("Auto-install compatible Java", null, 0);
                runtimes.add(defaultRuntime);
                List<RuntimeOption> remoteRuntimes = remoteRuntimes();
                runtimes.addAll(remoteRuntimes);
                RuntimeOption selectedRuntime = runtimes.stream()
                        .filter(r -> Objects.equals(r.path(), remoteJavaPath))
                        .findFirst()
                        .orElse(null);
                if (selectedRuntime == null && remoteJavaPath != null) {
                    selectedRuntime = new RuntimeOption("Configured Java", remoteJavaPath, 0);
                    runtimes.add(selectedRuntime);
                }
                if (selectedRuntime == null) selectedRuntime = defaultRuntime;
                runtimeDropdown = new DropDownWidget.Builder<>(runtimes)
                        .displayFunction(RuntimeOption::name)
                        .selectedItem(selectedRuntime)
                        .onSelectionChanged(runtime -> {
                            updateJvmArgs(null, parseRam(getJvmArgs()), parseAdditionalArgs(getJvmArgs()), runtime.path());
                            checkCompatibility(runtime);
                        })
                        .size(300, 20)
                        .build();
                builder.addRow("Remote Java Runtime", runtimeDropdown);
                if (remoteRuntimes.isEmpty()) refreshRemoteRuntimes();

                TextInputWidget remoteJavaInput = new TextInputWidget.Builder()
                        .text(remoteJavaPath != null ? remoteJavaPath : "")
                        .placeholder("Remote Java Path (e.g., /usr/lib/jvm/java-21-openjdk/bin/java)")
                        .onChange(text -> updateJvmArgs(null, parseRam(getJvmArgs()), parseAdditionalArgs(getJvmArgs()), text))
                        .size(500, 20)
                        .build();
                var manualPath = provider.manualRuntimePath();
                remoteJavaInput.setActive(manualPath.available());
                remoteJavaInput.setHint(manualPath.reason());
                builder.addRow(new PopupWidget.PopupRow.Builder("Manual Remote Java Path", remoteJavaInput)
                        .description(manualPath.reason()).build());
            } else {
                if (!observingLocalRuntimes) {
                    observingLocalRuntimes = true;
                    provider.observeLocalRuntimes(localRuntimesChanged);
                }
                List<RuntimeOption> runtimes = new ArrayList<>();
                RuntimeOption defaultRuntime = new RuntimeOption("Auto-detect (Default)", null, 0);
                runtimes.add(defaultRuntime);
                runtimes.addAll(provider.runtimes());

                RuntimeOption selectedRuntime = runtimes.stream()
                        .filter(r -> Objects.equals(r.path(), currentJavaPath))
                        .findFirst()
                        .orElse(null);
                if (selectedRuntime == null && currentJavaPath != null) {
                    selectedRuntime = new RuntimeOption("Configured Java", currentJavaPath, 0);
                    runtimes.add(selectedRuntime);
                }
                if (selectedRuntime == null) selectedRuntime = defaultRuntime;

                runtimeDropdown = new DropDownWidget.Builder<>(runtimes)
                        .displayFunction(RuntimeOption::name)
                        .selectedItem(selectedRuntime)
                        .onSelectionChanged(runtime -> {
                            updateJvmArgs(runtime.path(), parseRam(getJvmArgs()), parseAdditionalArgs(getJvmArgs()), null);
                            checkCompatibility(runtime);
                        })
                        .size(300, 20)
                        .build();
                builder.addRow("Java Runtime", runtimeDropdown);
            }

            int currentRamMb = parseRam(currentJvmArgs);
            String additionalArgs = parseAdditionalArgs(currentJvmArgs);

            BrowserSafeState.ReferenceValue<DoubleSliderWidget> ramSliderRef = new BrowserSafeState.ReferenceValue<>();
            BrowserSafeState.ReferenceValue<TextInputWidget> ramInputRef = new BrowserSafeState.ReferenceValue<>();

            double sliderValue = Math.max(0, (double) (currentRamMb - MIN_RAM_MB) / (maxSystemRamMb - MIN_RAM_MB));

            DoubleSliderWidget ramSlider = new DoubleSliderWidget.Builder()
                    .value(sliderValue)
                    .onChange(() -> {
                        int newRam = MIN_RAM_MB + (int) (ramSliderRef.get().getValue() * (maxSystemRamMb - MIN_RAM_MB));
                        newRam = (newRam / 256) * 256;
                        ramInputRef.get().setText(String.valueOf(newRam));
                        updateJvmArgs(isRemote ? null : parseJavaPath(getJvmArgs()), newRam, parseAdditionalArgs(getJvmArgs()), isRemote ? parseRemoteJavaPath(getJvmArgs()) : null);
                    })
                    .size(230, 20)
                    .build();
            ramSliderRef.set(ramSlider);

            TextInputWidget ramInput = new TextInputWidget.Builder()
                    .text(String.valueOf(currentRamMb))
                    .size(60, 20)
                    .onChange(text -> {
                        try {
                            int newRam = Integer.parseInt(text);
                            if (newRam >= MIN_RAM_MB && newRam <= maxSystemRamMb) {
                                ramSliderRef.get().setValue((double) (newRam - MIN_RAM_MB) / (maxSystemRamMb - MIN_RAM_MB));
                                updateJvmArgs(isRemote ? null : parseJavaPath(getJvmArgs()), newRam, parseAdditionalArgs(getJvmArgs()), isRemote ? parseRemoteJavaPath(getJvmArgs()) : null);
                            }
                        } catch (NumberFormatException ignored) {}
                    })
                    .build();
            ramInputRef.set(ramInput);

            builder.addRow("Memory (MB)", ramSlider, ramInput);

            processorSlider = new DoubleSliderWidget.Builder()
                    .fineStep(1.0 / CPU_SLIDER_MAX)
                    .onChange(() -> updateProcessorCount((int) Math.round(processorSlider.getValue() * CPU_SLIDER_MAX)))
                    .onTextCommit(this::enterProcessorCount)
                    .hint("Drag From Automatic To " + CPU_SLIDER_MAX + ". Double Click To Enter An Exact Count")
                    .size(230, 20)
                    .build();
            refreshProcessorCount();
            builder.addRow(new PopupWidget.PopupRow.Builder("CPU Count", processorSlider)
                    .description("Sets How Many CPUs Java Assumes When Sizing Worker Pools")
                    .build());

            jvmArgsInput = new TextInputWidget.Builder()
                    .text(additionalArgs)
                    .onChange(text -> {
                        updateJvmArgs(isRemote ? null : parseJavaPath(getJvmArgs()), parseRam(getJvmArgs()), text, isRemote ? parseRemoteJavaPath(getJvmArgs()) : null);
                        refreshProcessorCount();
                    })
                    .build();
            builder.addRow("Additional JVM Arguments", jvmArgsInput);
        }

        setting = builder.build();
        admitRemoteRows();
        return remoteVariables != null && setting.getRows().isEmpty() ? List.of() : List.of(setting);
    }

    private void updateProcessorCount(int count) {
        showProcessorCount(count);
        String current = getJvmArgs();
        String updated = JvmProcessorCount.withValue(current, count);
        if ((current == null && updated.isEmpty()) || Objects.equals(current, updated)) return;
        setJvmArgs(updated);
        refreshJvmArgs();
    }

    private void refreshProcessorCount() {
        if (processorSlider != null) showProcessorCount(JvmProcessorCount.value(getJvmArgs()));
    }

    private void showProcessorCount(int count) {
        processorSlider.label = count == 0 ? "Automatic" : Integer.toString(count);
        processorSlider.setValue(Math.min(count, CPU_SLIDER_MAX) / (double) CPU_SLIDER_MAX);
    }

    private void enterProcessorCount(String text) {
        try {
            int count = text.isEmpty() || "Automatic".equals(text) ? 0 : Integer.parseInt(text);
            if (count >= 0) updateProcessorCount(count);
        } catch (NumberFormatException invalid) { }
    }

    private void admitRemoteRows() {
        if (remoteVariables == null || setting == null) return;
        if (jarFileInput == null && remoteVariables.containsKey("SERVER_JARFILE")) {
            jarFileInput = new TextInputWidget.Builder()
                    .text(remoteVariables.get("SERVER_JARFILE"))
                    .onChange(t -> remoteVariables.put("SERVER_JARFILE", t))
                    .size(500, 20)
                    .build();
            setting.addRow(new PopupWidget.PopupRow.Builder("Server Jar File", jarFileInput).build());
        }
        if (maxRamInput == null && remoteVariables.containsKey("MAXIMUM_RAM")) {
            maxRamInput = new TextInputWidget.Builder()
                    .text(remoteVariables.get("MAXIMUM_RAM"))
                    .onChange(t -> remoteVariables.put("MAXIMUM_RAM", t))
                    .size(60, 20)
                    .build();
            setting.addRow(new PopupWidget.PopupRow.Builder("Max RAM (%)", maxRamInput).build());
        }
    }

    private List<RuntimeOption> remoteRuntimes() {
        try {
            return provider().remoteRuntimes();
        } catch (IllegalStateException unavailable) {
            return List.of();
        }
    }

    private void refreshLocalRuntimes() {
        List<RuntimeOption> runtimes;
        try { runtimes = provider().runtimes(); }
        catch (IllegalStateException unavailable) { return; }
        ScreenManager.getInstance().execute(() -> {
            if (runtimeDropdown != null && !provider().remote()) setRuntimeOptions(runtimes, false);
        });
    }

    private void setRuntimeOptions(List<RuntimeOption> available, boolean remote) {
        RuntimeOption fallback = new RuntimeOption(remote ? "Auto-install compatible Java" : "Auto-detect (Default)", null, 0);
        List<RuntimeOption> runtimes = new ArrayList<>();
        runtimes.add(fallback);
        runtimes.addAll(available);
        String path = remote ? parseRemoteJavaPath(getJvmArgs()) : parseJavaPath(getJvmArgs());
        RuntimeOption selected = runtimes.stream().filter(runtime -> Objects.equals(runtime.path(), path)).findFirst().orElse(null);
        if (selected == null && path != null) {
            selected = new RuntimeOption("Configured Java", path, 0);
            runtimes.add(selected);
        }
        runtimeDropdown.setItems(runtimes, selected == null ? fallback : selected);
    }

    private void refreshRemoteRuntimes() {
        if (runtimeLoading) return;
        runtimeLoading = true;
        long expected = projection;
        ServerJvmSettingsProvider current = provider();
        Async.supply(current::refreshRemoteRuntimes).thenCompose(load -> load).thenApply(ignored -> current.remoteRuntimes())
                .whenComplete((available, failure) -> ScreenManager.getInstance().execute(() -> {
                    if (expected != projection) return;
                    runtimeLoading = false;
                    if (runtimeDropdown == null) return;
                    runtimeDropdown.setHint(failure == null ? "" : "Remote Java Runtimes Could Not Load");
                    if (failure != null) return;
                    setRuntimeOptions(available, true);
                }));
    }

    private String getJvmArgs() {
        return provider().jvmArgs();
    }

    private void setJvmArgs(String args) {
        provider().jvmArgs(args);
    }

    private void updateJvmArgs(String localJavaPath, int ramMb, String additionalArgs, String remoteJavaPath) {
        StringBuilder sb = new StringBuilder();
        boolean isRemote = provider().remote();

        if (isRemote && remoteJavaPath != null && !remoteJavaPath.isEmpty() && !remoteJavaPath.equals("java")) {
            sb.append("-Drebase.remote.java.path=\"").append(remoteJavaPath).append("\" ");
        } else if (!isRemote && localJavaPath != null && !localJavaPath.isEmpty()) {
            sb.append("-Drebase.java.path=\"").append(localJavaPath).append("\" ");
        }

        sb.append("-Xmx").append(ramMb).append("M ");
        sb.append("-Xms").append(ramMb).append("M ");
        sb.append(additionalArgs);
        setJvmArgs(sb.toString().trim());
    }

    private String parseJavaPath(String jvmArgs) {
        return parseArg(jvmArgs, "-Drebase\\.java\\.path=(?:\"([^\"]+)\"|([^\\s]+))", null);
    }

    private String parseRemoteJavaPath(String jvmArgs) {
        return parseArg(jvmArgs, "-Drebase\\.remote\\.java\\.path=(?:\"([^\"]+)\"|([^\\s]+))", null);
    }

    private int parseRam(String jvmArgs) {
        if (jvmArgs == null) return 4096;
        Pattern pattern = Pattern.compile("-Xmx(\\d+)([gGmMkK]?)");
        Matcher matcher = pattern.matcher(jvmArgs);
        int lastRam = 4096;
        while (matcher.find()) {
            try {
                int value = Integer.parseInt(matcher.group(1));
                String unit = matcher.group(2).toLowerCase();
                lastRam = switch (unit) {
                    case "g" -> value * 1024;
                    case "k" -> value / 1024;
                    default -> value;
                };
            } catch (NumberFormatException ignored) {
            }
        }
        return lastRam;
    }

    private String parseAdditionalArgs(String jvmArgs) {
        if (jvmArgs == null) return "";
        String temp = jvmArgs.replaceAll("-Drebase\\.java\\.path=(?:\"[^\"]+\"|[^\\s]+)", "");
        temp = temp.replaceAll("-Drebase\\.remote\\.java\\.path=(?:\"[^\"]+\"|[^\\s]+)", "");
        temp = temp.replaceAll("-Xmx\\d+[gGmMkK]?", "");
        temp = temp.replaceAll("-Xms\\d+[gGmMkK]?", "");
        return temp.trim().replaceAll("\\s+", " ");
    }

    private String parseArg(String text, String regex, String defaultValue) {
        if (text == null) return defaultValue;
        Pattern pattern = Pattern.compile(regex);
        Matcher matcher = pattern.matcher(text);
        if (matcher.find()) {
            for (int i = 1; i <= matcher.groupCount(); i++) {
                if (matcher.group(i) != null) {
                    return matcher.group(i);
                }
            }
        }
        return defaultValue;
    }

    private void checkCompatibility(RuntimeOption runtime) {
        if (runtime == null || runtime.majorVersion() == 0) return;

        String mcVersionStr = provider().version();
        if (mcVersionStr == null || mcVersionStr.isEmpty()) return;

        int minVersion = provider().minimumJavaVersion(mcVersionStr);
        int maxVersion = provider().maximumJavaVersion(mcVersionStr);
        int javaVersion = runtime.majorVersion();

        String warning = null;
        if (javaVersion < minVersion) {
            warning = "requires Java " + minVersion + "+";
        } else if (maxVersion > 0 && javaVersion > maxVersion) {
            warning = "supports up to Java " + maxVersion;
        }

        if (warning != null) {
            new Notification("Compatibility Warning",
                    String.format("Version %s %s. Selected Java %d.", mcVersionStr, warning, javaVersion),
                    Notification.Type.WARN);
        }
    }

}
