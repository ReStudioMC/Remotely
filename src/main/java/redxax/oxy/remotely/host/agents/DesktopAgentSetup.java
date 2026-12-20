package redxax.oxy.remotely.host.agents;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import restudio.rebase.agent.runtime.AgentSocketSecurity;
import restudio.rebase.agent.AgentProfile;
import restudio.rebase.agent.AgentCommandFailure;
import restudio.rebase.agent.catalog.AgentDirectory;
import restudio.rebase.agent.catalog.AgentDirectory.Candidate;
import restudio.rebase.agent.catalog.AgentDirectory.Distribution;
import restudio.rebase.agent.catalog.AgentDirectory.HostAvailability;
import restudio.rebase.agent.catalog.AgentDirectory.InstallReview;
import restudio.rebase.agent.catalog.AgentDirectory.InstallProgress;
import restudio.rebase.agent.catalog.AgentDirectory.Operation;
import restudio.rebase.agent.catalog.AgentIntegration;
import restudio.rebase.agent.catalog.AgentLaunch;
import restudio.rebase.process.ContainedProcess;
import restudio.rescreen.platform.Async;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class DesktopAgentSetup implements AgentDirectory.HostOperations {
    private static final Pattern NPM = Pattern.compile("^((?:@[a-z0-9_.-]+/)?[a-z0-9_.-]+)@([0-9]+\\.[0-9]+\\.[0-9]+(?:-[A-Za-z0-9.-]+)?(?:\\+[A-Za-z0-9.-]+)?)$");
    private static final Pattern PYPI = Pattern.compile("^([A-Za-z0-9][A-Za-z0-9_.-]*)(?:==|@)([0-9]+(?:\\.[0-9]+)*(?:(?:a|b|rc)[0-9]+)?(?:\\.post[0-9]+)?(?:\\.dev[0-9]+)?)$");
    private final Executor executor;
    private final Path managedRoot;
    private final Supplier<AgentDirectory.Snapshot> directory;
    private final Consumer<String> invalidateSource;
    private final AtomicBoolean installing = new AtomicBoolean();
    private record Installed(List<String> argv, List<Path> runtimes) {
        private Installed { argv = List.copyOf(argv); runtimes = List.copyOf(runtimes); }
    }

    public DesktopAgentSetup(Executor executor, Path managedRoot, Supplier<AgentDirectory.Snapshot> directory) {
        this(executor, managedRoot, directory, ignored -> { });
    }

    public DesktopAgentSetup(Executor executor, Path managedRoot, Supplier<AgentDirectory.Snapshot> directory, Consumer<String> invalidateSource) {
        this.executor = Objects.requireNonNull(executor, "executor");
        this.managedRoot = AgentSocketSecurity.storageRoot(Objects.requireNonNull(managedRoot, "managedRoot").toAbsolutePath().normalize());
        this.directory = Objects.requireNonNull(directory, "directory");
        this.invalidateSource = Objects.requireNonNull(invalidateSource, "invalidateSource");
    }

    @Override public HostAvailability availability(Operation operation) {
        if (DesktopAgentFiles.platform().contains("unsupported")) return HostAvailability.unavailable("Local Agent Setup Supports Windows, macOS And Linux On x64 Or ARM64");
        if (operation != Operation.DISCOVER && !ContainedProcess.support().available()) return HostAvailability.unavailable(ContainedProcess.support().detail());
        return HostAvailability.ready();
    }

    private static final Pattern SERVER = Pattern.compile("^\\[\\s*mcp_servers\\s*\\.\\s*(?:([a-zA-Z0-9_-]+)|\"([^\"]+)\"|'([^']+)')\\s*]\\s*(?:#.*)?$");
    private static final Pattern DISABLED = Pattern.compile("^enabled\\s*=\\s*false\\s*(?:#.*)?$");

    @Override public Async<List<String>> inheritedServers(AgentProfile profile) {
        if (!profile.agentId().equals("codex-acp")) return Async.completed(List.of());
        Async<List<String>> result = Async.pending();
        try {
            executor.execute(() -> {
                if (result.isCancelled()) return;
                try {
                    String home = System.getenv("CODEX_HOME");
                    Path config = home == null || home.isBlank() ? Path.of(System.getProperty("user.home"), ".codex") : Path.of(home);
                    result.complete(codexServers(config.resolve("config.toml")));
                } catch (IOException | RuntimeException error) {
                    result.fail(new IllegalStateException("Could Not Read Codex MCP Server Names"));
                }
            });
        } catch (RuntimeException failure) { result.fail(failure); }
        return result;
    }

    static List<String> codexServers(Path file) throws IOException {
        int limit = 1024 * 1024;
        byte[] raw;
        try (var input = Files.newInputStream(file)) {
            raw = input.readNBytes(limit + 1);
        } catch (NoSuchFileException missing) { return List.of(); }
        if (raw.length > limit) throw new IOException("Codex Configuration Is Too Large");
        Set<String> names = new HashSet<>();
        String current = null;
        for (String line : new String(raw, StandardCharsets.UTF_8).split("\\R")) {
            String text = line.strip();
            if (text.startsWith("[")) {
                Matcher match = SERVER.matcher(text);
                current = null;
                if (!match.matches()) continue;
                String name = match.group(1) != null ? match.group(1) : match.group(2) != null ? match.group(2) : match.group(3);
                if (AgentIntegration.validServerName(name) && !name.equalsIgnoreCase("ReStudio") && !name.startsWith("integration:")) {
                    current = name;
                    names.add(name);
                }
            } else if (current != null && DISABLED.matcher(text).matches()) names.remove(current);
        }
        return names.stream().sorted().toList();
    }

    public HostAvailability prerequisite(Distribution distribution) {
        if (!availability(Operation.INSTALL).available()) return availability(Operation.INSTALL);
        List<Path> paths = DesktopAgentFiles.searchDirectories();
        return switch (distribution.kind()) {
            case ARCHIVE -> !distribution.platform().equals(DesktopAgentFiles.platform()) ? HostAvailability.unavailable("This Archive Targets " + distribution.platform())
                    : !DesktopAgentArchive.supportedOrigin(distribution.archiveUrl()) ? HostAvailability.unavailable("This Archive Origin Has No Managed Download Adapter. Open The Original Source") : HostAvailability.ready();
            case NPX -> DesktopAgentFiles.nativeRuntime(paths, "node") == null || DesktopAgentFiles.npmScript(paths) == null
                    ? HostAvailability.unavailable("Install Node.js And npm From https://nodejs.org To Set Up This Agent")
                    : !NPM.matcher(distribution.executable()).matches() ? HostAvailability.unavailable("Choose An Exact Published npm Package Version") : HostAvailability.ready();
            case UVX -> DesktopAgentFiles.nativeRuntime(paths, "uv") == null ? HostAvailability.unavailable("Install uv From https://docs.astral.sh/uv/getting-started/installation/ And A Compatible Python Runtime")
                    : distribution.environment().containsKey("PYTHONDONTWRITEBYTECODE") && !distribution.environment().get("PYTHONDONTWRITEBYTECODE").equals("1")
                    ? HostAvailability.unavailable("Managed Python Requires PYTHONDONTWRITEBYTECODE=1. Review The Conflicting Registry Environment Value")
                    : DesktopAgentFiles.nativeRuntime(paths, "python3") == null && DesktopAgentFiles.nativeRuntime(paths, "python") == null ? HostAvailability.unavailable("Install A Compatible Python Runtime And Add It To PATH. Automatic Python Downloads Are Disabled")
                    : !PYPI.matcher(distribution.executable()).matches() ? HostAvailability.unavailable("Choose An Exact Published PyPI Package Version") : HostAvailability.ready();
        };
    }

    @Override public Async<InstallReview> prepare(InstallReview review, BooleanSupplier current) {
        Async<InstallReview> result = Async.pending();
        try {
            executor.execute(() -> {
                try {
                    selected(review);
                    Distribution exact = DesktopAgentPackages.resolve(review.distribution(), () -> current.getAsBoolean() && !result.isCancelled());
                    if (!current.getAsBoolean() || result.isCancelled()) throw new IOException("Agent Setup Changed");
                    selected(review);
                    HostAvailability available = prerequisite(exact);
                    if (!available.available()) throw new IOException(available.reason());
                    result.complete(review.prepared(exact));
                } catch (Throwable failure) { result.fail(failure); }
            });
        } catch (RuntimeException failure) { result.fail(failure); }
        return result;
    }

    @Override public Async<Candidate> installCandidate(InstallReview review, BooleanSupplier current, Consumer<InstallProgress> progress) {
        Objects.requireNonNull(review, "review");
        Objects.requireNonNull(progress, "progress");
        Objects.requireNonNull(current, "current");
        Async<Candidate> result = Async.pending();
        if (!current.getAsBoolean()) return Async.failed(new IllegalStateException("Agent Installation Is No Longer Current"));
        if (!installing.compareAndSet(false, true)) return Async.failed(new IllegalStateException("An Agent Installation Is Already Running"));
        try {
            executor.execute(() -> {
                try {
                    BooleanSupplier cancelled = () -> result.isCancelled() || !current.getAsBoolean();
                    checkCancelled(cancelled);
                    result.complete(installReviewed(review, cancelled, progress));
                } catch (Throwable failure) { result.fail(failure); invalidate(failure); }
                finally { installing.set(false); }
            });
        } catch (RuntimeException failure) {
            installing.set(false);
            result.fail(failure);
        }
        return result;
    }

    public Async<AgentLaunch> resolve(AgentLaunch selected) {
        return resolve(selected, null);
    }

    public Async<AgentLaunch> resolve(AgentProfile captured) {
        Objects.requireNonNull(captured, "captured");
        return resolve(captured.launch(), captured.agentId());
    }

    private Async<AgentLaunch> resolve(AgentLaunch selected, String agentId) {
        Objects.requireNonNull(selected, "selected");
        Async<AgentLaunch> result = Async.pending();
        try {
            executor.execute(() -> {
                if (result.isCancelled()) return;
                try {
                    if (!availability(Operation.CONNECT).available()) throw new AgentCommandFailure(AgentCommandFailure.Reason.UNAVAILABLE);
                    if (!selected.configured() || !Files.isDirectory(Path.of(selected.directory()))) throw new AgentCommandFailure(AgentCommandFailure.Reason.DIRECTORY);
                    if (!DesktopAgentFiles.launcherAvailable(selected.argv())) throw new AgentCommandFailure(AgentCommandFailure.Reason.EXECUTABLE);
                    if ("configured".equals(agentId) || "custom".equals(agentId) || AgentProfile.MANUAL_AGENT_ID.equals(agentId)) {
                        if (selected.executable().toLowerCase().matches(".*\\.(?:cmd|bat|ps1)$")) throw new AgentCommandFailure(AgentCommandFailure.Reason.EXECUTABLE);
                        result.complete(selected);
                        return;
                    }
                    AgentDirectory.Snapshot current = Objects.requireNonNull(directory.get(), "directory snapshot");
                    List<Candidate> matches = current.candidates().values().stream().filter(value -> (agentId == null || value.agentId().equals(agentId)) && value.launch().configured()
                                    && value.launch().executable().equals(selected.executable()) && value.launch().arguments().equals(selected.arguments())
                                    && value.launch().environment().equals(selected.environment()))
                            .toList();
                    if (matches.isEmpty()) throw new AgentCommandFailure(AgentCommandFailure.Reason.MISSING);
                    if (matches.stream().anyMatch(value -> value.status() != AgentDirectory.Status.AVAILABLE)) {
                        throw new AgentCommandFailure(AgentCommandFailure.Reason.CHANGED);
                    }
                    if (current != directory.get()) {
                        AgentDirectory.Snapshot latest = directory.get();
                        if (latest == null || matches.stream().anyMatch(value -> !value.equals(latest.candidates().get(value.key())))) throw new AgentCommandFailure(AgentCommandFailure.Reason.SOURCE);
                    }
                    result.complete(selected);
                } catch (Throwable failure) {
                    result.fail(failure instanceof AgentCommandFailure known ? known : new AgentCommandFailure(AgentCommandFailure.Reason.UNREADABLE, failure));
                }
            });
        } catch (RuntimeException failure) { result.fail(failure); }
        return result;
    }

    static String installationId(InstallReview review) {
        List<String> identityParts = new ArrayList<>(List.of("managed-payload-2", review.candidate().providerId(), review.candidate().id(), review.sourceRevision(), review.distribution().id(),
                review.distribution().kind().name(), review.distribution().platform(), review.distribution().executable(), review.distribution().archiveUrl(), review.distribution().sha256()));
        if (DesktopAgentArchive.bundledClaude(review.distribution())) identityParts.add("bundled-claude-executable");
        identityParts.add(DesktopAgentFiles.sequence(review.distribution().arguments()));
        review.distribution().environment().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(value -> { identityParts.add(value.getKey()); identityParts.add(value.getValue()); });
        return DesktopAgentFiles.digest(DesktopAgentFiles.sequence(identityParts));
    }

    private Candidate installReviewed(InstallReview review, BooleanSupplier cancelled, Consumer<InstallProgress> progress) throws Exception {
        checkCancelled(cancelled);
        progress.accept(InstallProgress.stage("Preparing Agent"));
        Candidate selected = selected(review);
        if (DesktopAgentPackages.unresolved(review.sourceDistribution()) && !review.unreviewedApproved()) throw new IOException("Confirm This Unreviewed Package Before Installing");
        HostAvailability prerequisite = prerequisite(review.distribution());
        if (!prerequisite.available()) throw new IOException(prerequisite.reason());
        checkCancelled(cancelled);
        DesktopAgentFiles.privateDirectory(managedRoot);
        Path installed = managedRoot.resolve("installed");
        Path stages = managedRoot.resolve("staging");
        checkCancelled(cancelled);
        DesktopAgentFiles.privateDirectory(installed);
        checkCancelled(cancelled);
        DesktopAgentFiles.privateDirectory(stages);
        String identity = installationId(review);
        Path destination = installed.resolve(identity);
        Path lock = managedRoot.resolve("install.lock");
        checkCancelled(cancelled);
        try { Files.writeString(lock, identity, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW); }
        catch (IOException failure) { throw new IOException("Another Agent Installation Or Its Recovery Lock Is Present. Finish Or Review That Installation First", failure); }
        Path stage = null;
        boolean published = false;
        boolean unsettled = false;
        try {
            if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                progress.accept(InstallProgress.stage("Verifying Existing Installation"));
                Candidate existing = verifyExisting(destination, cancelled);
                selected(review);
                checkCancelled(cancelled);
                return existing;
            }
            checkCancelled(cancelled);
            stage = stages.resolve("install-" + UUID.randomUUID());
            DesktopAgentFiles.privateDirectory(stage);
            Distribution distribution = review.distribution();
            Installed prepared;
            String archiveHash = "";
            if (distribution.kind() == AgentDirectory.DistributionKind.ARCHIVE) {
                DesktopAgentArchive.Captured archive = DesktopAgentArchive.install(review, stage, cancelled, progress);
                Path content = archive.content();
                archiveHash = archive.sha256();
                selected(review);
                checkCancelled(cancelled);
                Files.move(content, destination, StandardCopyOption.ATOMIC_MOVE);
                published = true;
                List<String> argv = new ArrayList<>();
                argv.add(DesktopAgentFiles.confined(destination, distribution.executable()).toString());
                argv.addAll(distribution.arguments());
                prepared = new Installed(argv, List.of());
            } else {
                checkCancelled(cancelled);
                DesktopAgentFiles.privateDirectory(destination);
                published = true;
                progress.accept(InstallProgress.stage(distribution.kind() == AgentDirectory.DistributionKind.NPX ? "Installing npm Package" : "Installing Python Package"));
                prepared = distribution.kind() == AgentDirectory.DistributionKind.NPX ? installNpm(review, destination, cancelled) : installPython(review, destination, cancelled);
            }
            selected(review);
            checkCancelled(cancelled);
            for (String name : distribution.kind() == AgentDirectory.DistributionKind.ARCHIVE ? List.<String>of() : List.of("installer-home", "installer-cache", "installer-tmp")) {
                checkCancelled(cancelled);
                remove(destination.resolve(name));
            }
            checkCancelled(cancelled);
            if (distribution.kind() != AgentDirectory.DistributionKind.ARCHIVE) {
                Files.deleteIfExists(destination.resolve("empty.npmrc"));
                Files.deleteIfExists(destination.resolve("global.npmrc"));
            }
            for (String name : List.of("agent.json", "agent.pending", DesktopAgentFiles.INVENTORY_FILE)) {
                if (Files.exists(destination.resolve(name), LinkOption.NOFOLLOW_LINKS)) throw new IOException("Agent Payload Uses A Reserved Managed Control Path");
            }
            progress.accept(InstallProgress.stage("Verifying Installed Files"));
            DesktopAgentFiles.Inventory inventory = DesktopAgentFiles.inventory(destination, prepared.runtimes(), cancelled);
            checkCancelled(cancelled);
            DesktopAgentFiles.writeInventory(destination, inventory, cancelled);
            JsonObject receipt = new JsonObject();
            receipt.addProperty("schema", 2);
            receipt.addProperty("reviewId", identity);
            receipt.addProperty("agentId", selected.agentId());
            receipt.addProperty("title", selected.title());
            receipt.addProperty("sourceRevision", review.sourceRevision());
            receipt.addProperty("sourceProvider", review.candidate().providerId());
            receipt.addProperty("sourceCandidate", review.candidate().id());
            receipt.addProperty("distributionId", distribution.id());
            receipt.addProperty("distributionKind", distribution.kind().name());
            receipt.addProperty("distributionExecutable", distribution.executable());
            receipt.addProperty("registryVersion", selected.facts().getOrDefault("Version", ""));
            receipt.addProperty("archiveSha256", archiveHash);
            receipt.addProperty("unreviewedApproved", review.unreviewedApproved());
            receipt.addProperty("commandStamp", DesktopAgentFiles.commandStamp(prepared.argv()));
            receipt.addProperty("payloadHash", inventory.digest());
            JsonArray runtimes = new JsonArray();
            prepared.runtimes().forEach(value -> runtimes.add(value.toString()));
            receipt.add("runtimes", runtimes);
            JsonArray command = new JsonArray();
            prepared.argv().forEach(command::add);
            receipt.add("argv", command);
            JsonObject environment = new JsonObject();
            Map<String, String> launchEnvironment = new LinkedHashMap<>(distribution.environment());
            if (distribution.kind() == AgentDirectory.DistributionKind.UVX) launchEnvironment.put("PYTHONDONTWRITEBYTECODE", "1");
            launchEnvironment.forEach(environment::addProperty);
            receipt.add("environment", environment);
            JsonObject generated = new JsonObject();
            if (distribution.kind() == AgentDirectory.DistributionKind.UVX) generated.addProperty("PYTHONDONTWRITEBYTECODE", "1");
            receipt.add("managedEnvironment", generated);
            DesktopAgentFiles.verifyInventory(destination, receipt, inventory.digest(), cancelled);
            if (!DesktopAgentFiles.commandStamp(prepared.argv()).equals(receipt.get("commandStamp").getAsString())) throw new IOException("Managed Agent Launcher Changed");
            Candidate installedCandidate = DesktopAgentDiscovery.managed(destination, receipt);
            if (installedCandidate.status() != AgentDirectory.Status.AVAILABLE) throw new IOException(installedCandidate.detail());
            Path pending = destination.resolve("agent.pending");
            selected(review);
            byte[] receiptBytes = receipt.toString().getBytes(StandardCharsets.UTF_8);
            if (receiptBytes.length > 262144) throw new IOException("Managed Agent Receipt Exceeds Its Byte Limit");
            checkCancelled(cancelled);
            try (OutputStream output = Files.newOutputStream(pending, StandardOpenOption.CREATE_NEW)) {
                for (int offset = 0; offset < receiptBytes.length; offset += 32768) {
                    checkCancelled(cancelled);
                    output.write(receiptBytes, offset, Math.min(32768, receiptBytes.length - offset));
                }
            }
            selected(review);
            checkCancelled(cancelled);
            progress.accept(InstallProgress.stage("Saving Installation"));
            Files.move(pending, destination.resolve("agent.json"), StandardCopyOption.ATOMIC_MOVE);
            published = false;
            return installedCandidate;
        } catch (UnsettledInstall failure) {
            unsettled = true;
            throw failure;
        } finally {
            if (!unsettled) {
                if (stage != null) remove(stage);
                if (published) remove(destination);
                Files.deleteIfExists(lock);
            }
        }
    }

    private Installed installNpm(InstallReview review, Path destination, BooleanSupplier cancelled) throws Exception {
        Distribution distribution = review.distribution();
        Matcher match = NPM.matcher(distribution.executable());
        if (!match.matches()) throw new IOException("Choose An Exact Published npm Package Version");
        List<Path> paths = DesktopAgentFiles.searchDirectories();
        Path node = Objects.requireNonNull(DesktopAgentFiles.nativeRuntime(paths, "node"), "Node.js Is Required");
        Path npm = Objects.requireNonNull(DesktopAgentFiles.npmScript(paths), "npm Is Required");
        String nodeStamp = DesktopAgentFiles.stamp(node);
        String npmStamp = DesktopAgentFiles.stamp(npm);
        Path config = destination.resolve("empty.npmrc");
        Path globalConfig = destination.resolve("global.npmrc");
        checkCancelled(cancelled);
        Files.writeString(config, "", StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        Files.writeString(globalConfig, "", StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        List<String> command = List.of(node.toString(), npm.toString(), "install", "--prefix", destination.toString(), "--ignore-scripts", "--engine-strict", "--no-audit", "--no-fund", "--save-exact",
                "--registry=https://registry.npmjs.org/", "--userconfig=" + config, "--globalconfig=" + globalConfig, "--cache=" + destination.resolve("installer-cache"),
                "--fetch-retries=1", "--fetch-timeout=60000", "--", distribution.executable());
        selected(review);
        if (!nodeStamp.equals(DesktopAgentFiles.stamp(node)) || !npmStamp.equals(DesktopAgentFiles.stamp(npm))) throw new IOException("Node.js Or npm Changed Before Installation");
        run(command, destination, cancelled);
        audit(destination);
        Path script = DesktopAgentFiles.packageBin(destination.resolve("node_modules").resolve(match.group(1)), match.group(1), match.group(2));
        List<String> argv = new ArrayList<>(List.of(node.toString(), script.toString()));
        argv.addAll(distribution.arguments());
        return new Installed(argv, List.of(node));
    }

    private Installed installPython(InstallReview review, Path destination, BooleanSupplier cancelled) throws Exception {
        Distribution distribution = review.distribution();
        Matcher match = PYPI.matcher(distribution.executable());
        if (!match.matches()) throw new IOException("Choose An Exact Published PyPI Package Version");
        Path uv = Objects.requireNonNull(DesktopAgentFiles.nativeRuntime(DesktopAgentFiles.searchDirectories(), "uv"), "uv Is Required");
        Path runtime = DesktopAgentFiles.nativeRuntime(DesktopAgentFiles.searchDirectories(), "python3");
        if (runtime == null) runtime = DesktopAgentFiles.nativeRuntime(DesktopAgentFiles.searchDirectories(), "python");
        if (runtime == null) throw new IOException("Install A Compatible Python Runtime And Add It To PATH");
        Set<Path> allowedRuntime = Set.of(runtime.toRealPath());
        String runtimeStamp = DesktopAgentFiles.stamp(runtime);
        String uvStamp = DesktopAgentFiles.stamp(uv);
        Path environment = destination.resolve("python");
        selected(review);
        if (!uvStamp.equals(DesktopAgentFiles.stamp(uv))) throw new IOException("uv Changed Before Installation");
        run(List.of(uv.toString(), "venv", "--no-config", "--no-python-downloads", "--python", runtime.toString(), environment.toString()), destination, cancelled, allowedRuntime);
        Path python = environment.resolve(DesktopAgentFiles.windows() ? "Scripts/python.exe" : "bin/python");
        selected(review);
        if (!uvStamp.equals(DesktopAgentFiles.stamp(uv)) || !runtimeStamp.equals(DesktopAgentFiles.stamp(runtime))) throw new IOException("uv Or Python Changed During Installation");
        run(List.of(uv.toString(), "pip", "install", "--no-config", "--no-python-downloads", "--no-build", "--only-binary", ":all:", "--index-url", "https://pypi.org/simple",
                "--python", python.toString(), "--", match.group(1) + "==" + match.group(2)), destination, cancelled, allowedRuntime);
        audit(destination, allowedRuntime);
        String name = pythonCommand(environment, match.group(1));
        Path executable = environment.resolve(DesktopAgentFiles.windows() ? "Scripts/" + name + ".exe" : "bin/" + name);
        if (!Files.isRegularFile(executable)) throw new IOException("Python Agent Console Entry Point Is Missing");
        List<String> argv = new ArrayList<>(DesktopAgentFiles.windows() ? List.of(executable.toString()) : List.of(python.toString(), executable.toString()));
        argv.addAll(distribution.arguments());
        return new Installed(argv, List.of(runtime));
    }

    private static String pythonCommand(Path environment, String packageName) throws IOException {
        Path library = environment.resolve(DesktopAgentFiles.windows() ? "Lib/site-packages" : "lib");
        List<Path> locations = new ArrayList<>();
        if (DesktopAgentFiles.windows()) locations.add(library);
        else {
            try (var entries = Files.newDirectoryStream(library, "python*")) {
                for (Path entry : entries) {
                    if (locations.size() >= 8) throw new IOException("Python Runtime Layout Exceeds Its Limit");
                    locations.add(entry.resolve("site-packages"));
                }
            }
        }
        String normalized = packageName.toLowerCase().replaceAll("[-_.]+", "_");
        for (Path location : locations) {
            int count = 0;
            try (var entries = Files.newDirectoryStream(location, "*.dist-info")) {
                for (Path entry : entries) {
                    if (++count > 1024) throw new IOException("Python Agent Package Count Exceeds Its Limit");
                    if (!entry.getFileName().toString().toLowerCase().replaceAll("[-_.]+", "_").startsWith(normalized + "_")) continue;
                    Path points = entry.resolve("entry_points.txt");
                    if (!Files.isRegularFile(points, LinkOption.NOFOLLOW_LINKS)) continue;
                    boolean console = false;
                    List<String> commands = new ArrayList<>();
                    for (String line : DesktopAgentFiles.text(points, 65536).lines().toList()) {
                        String text = line.trim();
                        if (text.startsWith("[")) console = text.equals("[console_scripts]");
                        else if (console && text.contains("=")) {
                            String command = text.substring(0, text.indexOf('=')).trim();
                            if (!command.matches("[A-Za-z0-9_.-]{1,96}")) throw new IOException("Python Agent Entry Point Is Invalid");
                            commands.add(command);
                        }
                    }
                    if (commands.size() == 1) return commands.getFirst();
                    throw new IOException("Python Agent Publishes Multiple Commands. Select An Exact ACP Executable");
                }
            }
        }
        throw new IOException("Python Agent Does Not Publish A Console Entry Point");
    }

    private static void run(List<String> command, Path directory, BooleanSupplier cancelled) throws Exception {
        run(command, directory, cancelled, Set.of());
    }

    private static void run(List<String> command, Path directory, BooleanSupplier cancelled, Set<Path> allowedRuntime) throws Exception {
        checkCancelled(cancelled);
        Path marker = directory.resolve("installer-ok");
        Files.deleteIfExists(marker);
        Files.deleteIfExists(directory.resolve("installer-output"));
        Path java = Path.of(System.getProperty("java.home"), "bin", DesktopAgentFiles.windows() ? "java.exe" : "java");
        List<String> classpath = new ArrayList<>();
        for (String entry : System.getProperty("restudio.desktop.classpath", System.getProperty("java.class.path", "")).split(File.pathSeparator, -1)) classpath.add(Path.of(entry.isEmpty() ? "." : entry).toAbsolutePath().normalize().toString());
        List<String> argv = new ArrayList<>(List.of(java.toString(), "-cp", String.join(File.pathSeparator, classpath), DesktopAgentInstallMain.class.getName(), directory.toString()));
        argv.addAll(command);
        long deadline = System.nanoTime() + Duration.ofMinutes(5).toNanos();
        ContainedProcess process = ContainedProcess.start(argv, directory, Map.of());
        try {
            while (process.alive()) {
                checkCancelled(cancelled);
                if (System.nanoTime() > deadline) throw new IOException("Agent Package Installation Timed Out");
                audit(directory, allowedRuntime);
                Thread.sleep(200);
            }
        } finally {
            process.close();
            long stopDeadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            boolean interrupted = Thread.interrupted();
            while (process.alive() && System.nanoTime() < stopDeadline) {
                try { Thread.sleep(50); }
                catch (InterruptedException failure) { interrupted = true; }
            }
            if (interrupted) Thread.currentThread().interrupt();
            if (process.alive()) throw new UnsettledInstall();
        }
        Path output = directory.resolve("installer-output");
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
            String detail = Files.isRegularFile(output, LinkOption.NOFOLLOW_LINKS) ? DesktopAgentFiles.text(output, 65536) : "The Installer Returned No Details";
            detail = detail.replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "").strip();
            throw new IOException("Agent Package Setup Failed. " + detail.substring(0, Math.min(1600, detail.length())));
        }
        Files.delete(marker);
        Files.deleteIfExists(output);
    }

    private Candidate selected(InstallReview review) throws IOException {
        AgentDirectory.Snapshot snapshot = directory.get();
        if (snapshot == null) throw new IOException("Agent Directory Is Not Ready");
        AgentDirectory.SourceSnapshot source = snapshot.sources().get(review.candidate().providerId());
        Candidate candidate = snapshot.candidates().get(review.candidate());
        if (source == null || !source.revision().equals(review.sourceRevision()) || candidate == null || !candidate.distributions().contains(review.sourceDistribution())) {
            throw new IOException("Agent Distribution Changed. Review The Exact Source Again");
        }
        return candidate;
    }

    private Candidate verifyExisting(Path root, BooleanSupplier cancelled) throws IOException {
        try {
            checkCancelled(cancelled);
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Managed Agent Installation Directory Is Missing");
            Path manifest = root.resolve("agent.json");
            JsonObject receipt = DesktopAgentFiles.json(manifest);
            Candidate installed = DesktopAgentDiscovery.managed(root, receipt);
            if (installed.status() != AgentDirectory.Status.AVAILABLE) throw new IOException(installed.detail());
            String expected = receipt.get("commandStamp").getAsString();
            if (!DesktopAgentFiles.commandStamp(installed.launch().argv()).equals(expected)) throw new IOException("Managed Agent Launcher Changed");
            DesktopAgentFiles.verifyInventory(root, receipt, receipt.get("payloadHash").getAsString(), cancelled);
            if (!installed.facts().get("Receipt Stamp").equals(DesktopAgentFiles.digest(DesktopAgentFiles.json(manifest).toString()))
                    || !DesktopAgentFiles.commandStamp(installed.launch().argv()).equals(expected)) {
                throw new IOException("Managed Agent Changed During Verification");
            }
            checkCancelled(cancelled);
            return installed;
        } catch (IOException | RuntimeException failure) {
            if (cancelled.getAsBoolean()) throw new IOException("Managed Agent Verification Was Cancelled", failure);
            throw new ManagedChanged("Managed Agent Receipt Or Payload Changed. Review And Reinstall The Agent", failure);
        }
    }

    private void invalidate(Throwable failure) {
        if (!(failure instanceof ManagedChanged)) return;
        try { invalidateSource.accept(DesktopAgentDiscovery.ID); }
        catch (RuntimeException disposed) { }
    }

    private static final class ManagedChanged extends IOException {
        private ManagedChanged(String message, Throwable cause) { super(message, cause); }
    }

    private static void checkCancelled(BooleanSupplier cancelled) throws IOException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new IOException("Agent Installation Was Cancelled");
    }

    private static final class UnsettledInstall extends IOException {
        private UnsettledInstall() { super("Agent Installer Has Not Stopped. Its Files And Recovery Lock Are Retained"); }
    }

    private static void audit(Path root) throws IOException {
        audit(root, Set.of());
    }

    private static void audit(Path root, Set<Path> allowedRuntime) throws IOException {
        long[] bytes = {0};
        int[] entries = {0};
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                if (++entries[0] > 30000) throw new IOException("Agent Package Exceeds Its File Count Limit");
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                if (++entries[0] > 30000 || attributes.size() > DesktopAgentFiles.MAX_FILE || (bytes[0] += attributes.size()) > 2L * 1024 * 1024 * 1024) {
                    throw new IOException("Agent Package Exceeds Its Size Limit At " + root.relativize(file) + " (" + attributes.size() + " Bytes, Total " + bytes[0] + ")");
                }
                if (attributes.isSymbolicLink() && !file.toRealPath().startsWith(root.toRealPath())) {
                    if (!file.getParent().equals(root.resolve("python/bin")) || !file.getFileName().toString().matches("python(?:3(?:\\.[0-9]+)?)?")
                            || !allowedRuntime.contains(file.toRealPath())) throw new IOException("Agent Package Link Escapes Its Directory");
                } else if (!attributes.isRegularFile() && !attributes.isSymbolicLink()) throw new IOException("Agent Package Contains An Unsupported File");
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                if (failure instanceof NoSuchFileException) return FileVisitResult.CONTINUE;
                throw failure;
            }
        });
    }

    private static void remove(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException { Files.delete(file); return FileVisitResult.CONTINUE; }
            @Override public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                if (failure != null) throw failure;
                Files.delete(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
