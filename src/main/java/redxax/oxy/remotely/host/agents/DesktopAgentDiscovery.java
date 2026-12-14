package redxax.oxy.remotely.host.agents;

import com.google.gson.JsonObject;
import restudio.rebase.agent.runtime.AgentSocketSecurity;
import restudio.rebase.agent.catalog.AgentDirectory;
import restudio.rebase.agent.catalog.AgentDirectory.Candidate;
import restudio.rebase.agent.catalog.AgentDirectory.CandidateKey;
import restudio.rebase.agent.catalog.AgentDirectory.Distribution;
import restudio.rebase.agent.catalog.AgentDirectory.DistributionKind;
import restudio.rebase.agent.catalog.AgentDirectory.HostAvailability;
import restudio.rebase.agent.catalog.AgentDirectory.InstallReview;
import restudio.rebase.agent.catalog.AgentDirectory.SourceSnapshot;
import restudio.rebase.agent.catalog.AgentDirectory.Status;
import restudio.rebase.agent.catalog.AgentLaunch;
import restudio.rebase.agent.catalog.registry.AcpRegistry;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.process.ContainedProcess;
import restudio.rescreen.platform.Async;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.function.BooleanSupplier;

public final class DesktopAgentDiscovery implements AgentDirectory.Provider {
    public static final String ID = "desktop-installed";

    private record Known(String id, String title, String cli, String adapter, String npm, String link) { }
    private record LaunchContract(String version, List<String> arguments) { }
    private record InstalledPackage(List<String> command, String version) { }

    private static final Map<String, LaunchContract> LAUNCHES = Map.of(
            "gemini", new LaunchContract("0.64.0", List.of("--acp")),
            "opencode", new LaunchContract("1.19.0", List.of("acp")),
            "github-copilot-cli", new LaunchContract("1.0.98", List.of("--acp")),
            "qwen-code", new LaunchContract("0.25.1", List.of("--acp", "--experimental-skills")));

    private static final List<Known> KNOWN = List.of(
            new Known("codex-acp", "Codex", "codex", "codex-acp", "@agentclientprotocol/codex-acp", "https://github.com/agentclientprotocol/codex-acp"),
            new Known("claude-acp", "Claude Code", "claude", "claude-agent-acp", "@agentclientprotocol/claude-agent-acp", "https://github.com/agentclientprotocol/claude-agent-acp"),
            new Known("gemini", "Gemini CLI", "gemini", "", "@google/gemini-cli", "https://geminicli.com"),
            new Known("opencode", "OpenCode", "opencode", "", "opencode-ai", "https://opencode.ai/docs/acp/"),
            new Known("github-copilot-cli", "Copilot", "copilot", "", "@github/copilot", "https://github.com/github/copilot-cli"),
            new Known("goose", "Goose", "goose", "", "", "https://block.github.io/goose/"),
            new Known("mistral-vibe", "Mistral Vibe", "vibe", "vibe-acp", "", "https://github.com/mistralai/mistral-vibe"),
            new Known("qwen-code", "Qwen Code", "qwen", "", "@qwen-code/qwen-code", "https://github.com/QwenLM/qwen-code"),
            new Known("cursor", "Cursor", "cursor-agent", "", "", "https://cursor.com/docs/cli/acp"));

    private final Executor executor;
    private final Path managedRoot;
    private final List<Path> managedRoots;
    private final Supplier<AgentDirectory.Snapshot> directory;

    public DesktopAgentDiscovery(Executor executor, Path managedRoot) { this(executor, managedRoot, () -> null); }

    public DesktopAgentDiscovery(Executor executor, Path managedRoot, Supplier<AgentDirectory.Snapshot> directory) {
        this.executor = Objects.requireNonNull(executor, "executor");
        Path legacyRoot = Objects.requireNonNull(managedRoot, "managedRoot").toAbsolutePath().normalize();
        this.managedRoot = AgentSocketSecurity.storageRoot(legacyRoot);
        managedRoots = this.managedRoot.equals(legacyRoot) ? List.of(this.managedRoot) : List.of(this.managedRoot, legacyRoot);
        this.directory = Objects.requireNonNull(directory, "directory");
    }

    @Override public String id() { return ID; }

    public static String platform() { return DesktopAgentFiles.platform(); }

    @Override public HostAvailability availability() {
        return DesktopAgentFiles.platform().contains("unsupported") ? HostAvailability.unavailable("Installed Agent Discovery Supports Windows, macOS And Linux On x64 Or ARM64") : HostAvailability.ready();
    }

    @Override public Async<SourceSnapshot> refresh() { return refreshDependent(null); }

    @Override public Async<SourceSnapshot> refreshDependent(SourceSnapshot current) {
        CompletableFuture<SourceSnapshot> result = new CompletableFuture<>();
        result.orTimeout(30, TimeUnit.SECONDS);
        try {
            executor.execute(() -> {
                if (result.isDone()) return;
                try { result.complete(scan(current, result::isDone)); }
                catch (Throwable failure) { result.completeExceptionally(failure); }
            });
        } catch (RuntimeException failure) { result.completeExceptionally(failure); }
        return JvmAsyncBridge.fromFuture(result);
    }

    private SourceSnapshot scan(SourceSnapshot current, BooleanSupplier cancelled) throws IOException {
        if (!availability().available()) throw new IOException(availability().reason());
        List<Path> directories = DesktopAgentFiles.searchDirectories().stream().filter(Files::isDirectory).toList();
        Path node = DesktopAgentFiles.nativeRuntime(directories, "node");
        List<Path> packages = node == null ? List.of() : packageRoots(directories);
        Map<String, Candidate> candidates = new LinkedHashMap<>();
        if (current == null) {
            discoverKnown(directories, packages, node, candidates, cancelled);
            for (Path storage : managedRoots) discoverManaged(storage, candidates, cancelled);
        } else {
            for (Candidate candidate : current.candidates()) {
                if (!candidate.facts().containsKey("Registry Revision")) candidates.put(candidate.key().id(), candidate);
            }
        }
        discoverRegistry(directories, packages, node, candidates, cancelled);
        String revision = DesktopAgentFiles.digest(directories + "\n" + DesktopAgentFiles.platform() + "\n" + candidates.values());
        return new SourceSnapshot(ID, revision, List.copyOf(candidates.values()));
    }

    private void discoverKnown(List<Path> directories, List<Path> packages, Path node, Map<String, Candidate> candidates,
                               BooleanSupplier cancelled) throws IOException {
        Path npm = DesktopAgentFiles.npmScript(directories);
        Path uv = DesktopAgentFiles.nativeRuntime(directories, "uv");
        Path uvx = DesktopAgentFiles.nativeRuntime(directories, "uvx");
        for (Known known : KNOWN) {
            if (cancelled.getAsBoolean()) throw new IOException("Agent Discovery Was Cancelled");
            Path cli = DesktopAgentFiles.find(directories, known.cli());
            Path adapter = known.adapter().isEmpty() ? null : DesktopAgentFiles.find(directories, known.adapter());
            InstalledPackage installedPackage = known.npm().isEmpty() ? null : packageIdentity(packages, known.npm(), null, node);
            List<String> command = installedPackage == null ? List.of() : installedPackage.command();
            if (command.isEmpty() && adapter != null) command = executable(adapter, node);
            boolean explicitAdapter = !known.adapter().isEmpty();
            if (cli == null && adapter == null && command.isEmpty()) continue;
            Map<String, String> facts = new LinkedHashMap<>();
            facts.put("Authentication", "Unknown. Connect To Negotiate Agent Authentication");
            facts.put("Integrity", "Unmanaged Agent. Launcher Checked On Connect");
            facts.put("Source", known.link());
            facts.put("Platform", DesktopAgentFiles.platform());
            facts.put("Node", node == null ? "Not Found" : node.toString());
            facts.put("npm", npm == null ? "Not Found" : npm.toString());
            facts.put("uv", uv == null ? "Not Found" : uv.toString());
            facts.put("uvx", uvx == null ? "Not Found" : uvx.toString());
            if (cli != null) facts.put("CLI", cli.toString());
            if (adapter != null) facts.put("ACP Adapter", adapter.toString());
            if (installedPackage != null) {
                facts.put("Package", known.npm());
                facts.put("Package Version", installedPackage.version());
            }
            if (command.size() > 1) facts.put("Installed Package", command.get(1));
            Status status = explicitAdapter ? Status.ADAPTER_REQUIRED : Status.CLI_FOUND;
            String detail = explicitAdapter ? "CLI Found. Install Or Select An ACP Adapter" : "CLI Found. Its Version And ACP Support Have Not Been Checked";
            AgentLaunch launch = AgentLaunch.empty();
            if (explicitAdapter && !command.isEmpty()) {
                launch = launch(command, Map.of());
                facts.put("Command Stamp", commandIdentity(command));
                if (ContainedProcess.support().available()) {
                    status = Status.AVAILABLE;
                    detail = "ACP Adapter Found. Authentication And Protocol Compatibility Are Checked On Connect";
                } else {
                    status = Status.UNAVAILABLE;
                    detail = ContainedProcess.support().detail();
                }
            } else if (adapter != null && node == null) {
                status = Status.RUNTIME_MISSING;
                detail = "ACP Adapter Found. Install Node.js To Run Its JavaScript Entry Point";
            } else if (!explicitAdapter) {
                LaunchContract contract = LAUNCHES.get(known.id());
                if (installedPackage != null && contract != null && contract.version().equals(installedPackage.version())) {
                    List<String> argv = new ArrayList<>(installedPackage.command());
                    argv.addAll(contract.arguments());
                    launch = launch(argv, Map.of());
                    facts.put("Command Stamp", commandIdentity(argv));
                    facts.put("ACP Launch Source", known.id().equals("opencode") ? "https://opencode.ai/docs/acp/" : "https://cdn.agentclientprotocol.com/registry/v1/latest/registry.json");
                    status = ContainedProcess.support().available() ? Status.AVAILABLE : Status.UNAVAILABLE;
                    detail = ContainedProcess.support().available() ? "Installed Package Has A Reviewed ACP Launch. Authentication And Protocol Support Are Negotiated On Connect" : ContainedProcess.support().detail();
                } else if (installedPackage != null) {
                    detail = "Installed Package Version " + installedPackage.version() + " Has No Reviewed ACP Launch Here. Refresh The Registry Or Configure Its Exact ACP Command";
                } else {
                    detail = "Native CLI Found Without Readable Supported-Version Metadata. Configure Its Exact ACP Command Or Review Registry Setup";
                }
            }
            String identity = DesktopAgentFiles.digest(known.id() + "\n" + (cli == null ? "" : cli) + "\n" + command);
            Candidate candidate = new Candidate(new CandidateKey(ID, identity), known.id(), known.title(), status, detail, launch, List.of(), facts);
            candidates.put(identity, candidate);
        }
    }

    private void discoverRegistry(List<Path> directories, List<Path> packages, Path node, Map<String, Candidate> result,
                                  BooleanSupplier cancelled) throws IOException {
        AgentDirectory.Snapshot snapshot = directory.get();
        if (snapshot == null) return;
        int count = 0;
        for (Candidate candidate : snapshot.candidates().values().stream().sorted((left, right) -> left.key().toString().compareTo(right.key().toString())).toList()) {
            if (candidate.key().providerId().equals(ID)) continue;
            for (AgentDirectory.Distribution distribution : candidate.distributions()) {
                if (cancelled.getAsBoolean()) throw new IOException("Agent Discovery Was Cancelled");
                if (++count > 256) return;
                if (distribution.kind() == AgentDirectory.DistributionKind.NPX && node != null) {
                    String spec = distribution.executable();
                    int separator = spec.lastIndexOf('@');
                    if (separator <= 0) continue;
                    String packageName = spec.substring(0, separator);
                    String version = spec.substring(separator + 1);
                    if (!packageName.matches("(?:@[a-z0-9_.-]+/)?[a-z0-9_.-]+")) continue;
                    InstalledPackage installed = packageIdentity(packages, packageName, version, node);
                    if (installed == null) continue;
                    List<String> argv = new ArrayList<>(installed.command());
                    argv.addAll(distribution.arguments());
                    AgentLaunch launch = launch(argv, distribution.environment());
                    String identity = DesktopAgentFiles.digest(candidate.agentId() + "\n" + argv + "\n" + distribution.environment());
                    Map<String, String> facts = Map.of("Authentication", "Unknown. Connect To Negotiate Agent Authentication", "Command Stamp", commandIdentity(argv),
                            "Installed Package", packageName + "@" + version, "Source", "https://agentclientprotocol.com/registry",
                            "Registry Revision", snapshot.sources().get(candidate.key().providerId()).revision(), "Integrity", "Unmanaged Agent. Launcher Checked On Connect");
                    result.put(identity, new Candidate(new CandidateKey(ID, identity), candidate.agentId(), candidate.title(),
                            ContainedProcess.support().available() ? Status.AVAILABLE : Status.UNAVAILABLE,
                            ContainedProcess.support().available() ? "Installed Package Matches The Registry Version. Authentication And ACP Negotiation Run On Connect" : ContainedProcess.support().detail(),
                            launch, List.of(), facts));
                    continue;
                }
                if (distribution.kind() != AgentDirectory.DistributionKind.ARCHIVE || !distribution.platform().equals(DesktopAgentFiles.platform())) continue;
                Path relative;
                try { relative = Path.of(distribution.executable()); }
                catch (RuntimeException failure) { continue; }
                String name = relative.getFileName().toString().replaceFirst("(?i)\\.exe$", "");
                Path found = DesktopAgentFiles.find(directories, name);
                if (found == null) continue;
                String id = DesktopAgentFiles.digest(candidate.agentId() + "\n" + found);
                Map<String, String> facts = new LinkedHashMap<>();
                facts.put("CLI", found.toString());
                facts.put("Authentication", "Unknown. Connect To Negotiate Agent Authentication");
                facts.put("Source", "https://agentclientprotocol.com/registry");
                facts.put("Integrity", "Unmanaged Agent. Launcher Checked On Connect");
                facts.put("Registry Revision", snapshot.sources().get(candidate.key().providerId()).revision());
                result.putIfAbsent(id, new Candidate(new CandidateKey(ID, id), candidate.agentId(), candidate.title(), Status.CLI_FOUND,
                        "Installed Command Found. Its Version Has Not Been Verified Against The Registry Distribution", AgentLaunch.empty(), List.of(), facts));
            }
        }
    }

    private void discoverManaged(Path storage, Map<String, Candidate> result, BooleanSupplier cancelled) throws IOException {
        Path installations = storage.resolve("installed");
        if (!Files.exists(installations, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isSymbolicLink(storage) || Files.isSymbolicLink(installations)) throw new IOException("Managed Agent Directory Contains A Symbolic Link");
        int count = 0;
        List<Path> found = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(installations)) {
            for (Path entry : entries) {
                if (++count > 256) throw new IOException("Managed Agent Installation Limit Reached");
                found.add(entry);
            }
        }
        found.sort(Path::compareTo);
        for (Path entry : found) {
            if (cancelled.getAsBoolean()) throw new IOException("Agent Discovery Was Cancelled");
            if (!entry.getFileName().toString().matches("[0-9a-f]{64}") || !Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) continue;
            Path receipt = entry.resolve("agent.json");
            if (!Files.isRegularFile(receipt, LinkOption.NOFOLLOW_LINKS)) continue;
            String id = managedId(entry);
            try {
                JsonObject value = DesktopAgentFiles.json(receipt);
                result.put(id, managed(entry, value));
            } catch (IOException | RuntimeException failure) {
                result.put(id, new Candidate(new CandidateKey(ID, id), "unavailable-" + entry.getFileName(), "Managed Agent", Status.UNAVAILABLE,
                        "This Installation Or Its Receipt Changed. Review Its Original Distribution Before Connecting", AgentLaunch.empty(), List.of(),
                        Map.of("Installation", entry.toString(), "Authentication", "Unknown")));
            }
        }
    }

    private static String managedId(Path entry) {
        return "managed-" + DesktopAgentFiles.digest(entry.getParent().getParent().toString()).substring(0, 12) + "-" + entry.getFileName();
    }

    static Candidate managed(Path entry, JsonObject value) throws IOException {
        if (value.get("schema").getAsInt() != 2 || !entry.getFileName().toString().equals(value.get("reviewId").getAsString())) {
            throw new IOException("Managed Agent Receipt Belongs To Another Installation");
        }
        String id = managedId(entry);
        List<String> command = DesktopAgentFiles.strings(value.get("argv"));
        String expected = value.get("commandStamp").getAsString();
        String payload = value.get("payloadHash").getAsString();
        if (!expected.matches("[0-9a-f]{64}") || !payload.matches("[0-9a-f]{64}")) throw new IOException("Managed Agent Receipt Is Invalid");
        boolean available = DesktopAgentFiles.launcherAvailable(command);
        Map<String, String> environment = DesktopAgentFiles.environment(value.getAsJsonObject("environment"));
        AgentLaunch launch = launch(command, environment);
        boolean reinstall = DesktopAgentArchive.needsClaudeReinstall(entry, value);
        Status status = available && !reinstall && ContainedProcess.support().available() ? Status.AVAILABLE : Status.UNAVAILABLE;
        String detail = !available ? "Agent Launcher Is Missing. Reinstall The Agent"
                : reinstall ? DesktopAgentArchive.CLAUDE_REINSTALL
                : !ContainedProcess.support().available() ? ContainedProcess.support().detail() : "Agent Installed. Authentication Is Checked On Connect";
        Map<String, String> facts = new LinkedHashMap<>();
        facts.put("Authentication", "Unknown. Connect To Negotiate Agent Authentication");
        facts.put("Command Stamp", expected);
        facts.put("Payload Hash", payload);
        facts.put("Receipt Stamp", DesktopAgentFiles.digest(value.toString()));
        facts.put("Installation", entry.toString());
        for (Map.Entry<String, String> field : Map.of("Version", "registryVersion", "Distribution ID", "distributionId", "Distribution Kind", "distributionKind",
                "Distribution Executable", "distributionExecutable", "Archive SHA-256", "archiveSha256", "Install Source", "sourceProvider", "Install Entry", "sourceCandidate").entrySet()) {
            if (value.has(field.getValue()) && !value.get(field.getValue()).getAsString().isBlank()) facts.put(field.getKey(), value.get(field.getValue()).getAsString());
        }
        facts.put("Source Revision", value.get("sourceRevision").getAsString());
        if (available && "npx".equals(facts.get("Distribution ID")) && !value.has("sourceProvider")) {
            identifyNpm(entry, value.get("agentId").getAsString(), command, environment, facts);
        }
        facts.put("Source", "https://agentclientprotocol.com/registry");
        facts.put("Integrity", "Files Verified During Installation And Updates");
        if (value.has("managedEnvironment") && value.getAsJsonObject("managedEnvironment").size() != 0) facts.put("Managed Runtime Environment", value.get("managedEnvironment").toString());
        return new Candidate(new CandidateKey(ID, id), value.get("agentId").getAsString(), value.get("title").getAsString(), status, detail, launch, List.of(), facts);
    }

    private static void identifyNpm(Path entry, String agent, List<String> command, Map<String, String> environment, Map<String, String> facts) {
        if (command.size() < 2) return;
        try {
            Path modules = entry.resolve("node_modules");
            Path script = Path.of(command.get(1)).normalize();
            if (!script.startsWith(modules)) return;
            Path relative = modules.relativize(script);
            int depth = relative.getName(0).toString().startsWith("@") ? 2 : 1;
            if (relative.getNameCount() <= depth) return;
            String name = relative.subpath(0, depth).toString().replace('\\', '/');
            Path root = DesktopAgentFiles.confined(modules, name);
            DesktopAgentFiles.PackageEntry installed = DesktopAgentFiles.packageEntry(root, name, null);
            if (!installed.executable().equals(script)) return;
            Distribution distribution = new Distribution("npx", DistributionKind.NPX, "any", name + "@" + installed.version(),
                    command.subList(2, command.size()), "", "", environment);
            InstallReview review = new InstallReview(new CandidateKey(AcpRegistry.ID, agent), facts.get("Source Revision"), distribution);
            if (!entry.getFileName().toString().equals(DesktopAgentSetup.installationId(review))) return;
            facts.put("Version", installed.version());
            facts.put("Distribution Kind", distribution.kind().name());
            facts.put("Distribution Executable", distribution.executable());
            facts.put("Install Source", review.candidate().providerId());
            facts.put("Install Entry", review.candidate().id());
        } catch (IOException | RuntimeException ignored) { }
    }

    private static AgentLaunch launch(List<String> argv, Map<String, String> environment) {
        return new AgentLaunch(argv.getFirst(), argv.subList(1, argv.size()), Path.of(System.getProperty("user.home")).toAbsolutePath().normalize().toString(), false, environment);
    }

    private static List<String> executable(Path path, Path node) throws IOException {
        String name = path.getFileName().toString();
        if (name.endsWith(".cmd")) return List.of();
        Path target = path.toRealPath();
        String header;
        try (InputStream input = Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS)) { header = new String(input.readNBytes(256), StandardCharsets.UTF_8); }
        if (name.endsWith(".js") || name.endsWith(".mjs") || name.endsWith(".cjs") || target.toString().matches(".*\\.[cm]?js$") || header.startsWith("#!") && header.lines().findFirst().orElse("").matches(".*(?:/|\\s)node(?:\\s.*)?")) {
            return node == null ? List.of() : List.of(node.toString(), target.toString());
        }
        if (header.startsWith("#!")) return List.of();
        return List.of(path.toString());
    }

    private static List<Path> packageRoots(List<Path> directories) {
        LinkedHashSet<Path> roots = new LinkedHashSet<>();
        for (Path directory : directories) {
            roots.add(directory.resolve("node_modules"));
            roots.add(directory.resolve("../lib/node_modules").normalize());
        }
        return roots.stream().filter(Files::isDirectory).toList();
    }

    private static InstalledPackage packageIdentity(List<Path> packages, String name, String version, Path node) {
        for (Path root : packages) {
            try {
                DesktopAgentFiles.PackageEntry entry = DesktopAgentFiles.packageEntry(root.resolve(name), name, version);
                List<String> command = executable(entry.executable(), node);
                if (!command.isEmpty()) return new InstalledPackage(command, entry.version());
            } catch (IOException | RuntimeException ignored) { }
        }
        return null;
    }

    private static String commandIdentity(List<String> argv) {
        return DesktopAgentFiles.digest(DesktopAgentFiles.sequence(argv));
    }
}
