package redxax.oxy.remotely.host.agents;

import com.google.gson.JsonObject;
import restudio.rebase.agent.runtime.AgentSocketSecurity;
import restudio.rebase.agent.catalog.AgentDirectory;
import restudio.rebase.agent.catalog.AgentDirectory.Candidate;
import restudio.rebase.agent.catalog.AgentDirectory.CandidateKey;
import restudio.rebase.agent.catalog.AgentDirectory.HostAvailability;
import restudio.rebase.agent.catalog.AgentDirectory.SourceSnapshot;
import restudio.rebase.agent.catalog.AgentDirectory.Status;
import restudio.rebase.agent.catalog.AgentLaunch;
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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executor;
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

    @Override public Async<SourceSnapshot> refresh() {
        Async<SourceSnapshot> result = Async.pending();
        try {
            executor.execute(() -> {
                if (result.isCancelled()) return;
                try { result.complete(scan(result::isCancelled)); }
                catch (Throwable failure) { result.fail(failure); }
            });
        } catch (RuntimeException failure) { result.fail(failure); }
        return result;
    }

    private SourceSnapshot scan(BooleanSupplier cancelled) throws IOException {
        if (!availability().available()) throw new IOException(availability().reason());
        List<Path> directories = DesktopAgentFiles.searchDirectories();
        Path node = DesktopAgentFiles.nativeRuntime(directories, "node");
        Path npm = DesktopAgentFiles.npmScript(directories);
        Path uv = DesktopAgentFiles.nativeRuntime(directories, "uv");
        Path uvx = DesktopAgentFiles.nativeRuntime(directories, "uvx");
        Map<String, Candidate> candidates = new LinkedHashMap<>();
        Map<Path, String> stamps = new LinkedHashMap<>();
        for (Known known : KNOWN) {
            if (cancelled.getAsBoolean()) throw new IOException("Agent Discovery Was Cancelled");
            Path cli = DesktopAgentFiles.find(directories, known.cli());
            Path adapter = known.adapter().isEmpty() ? null : DesktopAgentFiles.find(directories, known.adapter());
            InstalledPackage installedPackage = known.npm().isEmpty() ? null : packageIdentity(directories, known.npm(), node);
            List<String> command = installedPackage == null ? List.of() : installedPackage.command();
            if (command.isEmpty() && adapter != null) command = executable(adapter, node);
            boolean explicitAdapter = !known.adapter().isEmpty();
            if (cli == null && adapter == null && command.isEmpty()) continue;
            Map<String, String> facts = new LinkedHashMap<>();
            facts.put("Authentication", "Unknown. Connect To Negotiate Agent Authentication");
            facts.put("Integrity", "Launcher Identity Only. Unmanaged Package Contents Are Not Inventoried");
            facts.put("Source", known.link());
            facts.put("Platform", DesktopAgentFiles.platform());
            facts.put("Node", node == null ? "Not Found" : node.toString());
            facts.put("npm", npm == null ? "Not Found" : npm.toString());
            facts.put("uv", uv == null ? "Not Found" : uv.toString());
            facts.put("uvx", uvx == null ? "Not Found" : uvx.toString());
            if (cli != null) facts.put("CLI", cli.toString());
            if (cli != null) facts.put("CLI Stamp", stamp(cli, stamps));
            if (adapter != null) facts.put("ACP Adapter", adapter.toString());
            if (installedPackage != null) {
                facts.put("Package", known.npm());
                facts.put("Package Version", installedPackage.version());
            }
            if (!command.isEmpty()) {
                facts.put("Command Stamp", commandStamp(command, stamps));
                if (command.size() > 1) facts.put("Installed Package", command.get(1));
            }
            Status status = explicitAdapter ? Status.ADAPTER_REQUIRED : Status.CLI_FOUND;
            String detail = explicitAdapter ? "CLI Found. Install Or Select An ACP Adapter" : "CLI Found. Its Version And ACP Support Have Not Been Checked";
            AgentLaunch launch = AgentLaunch.empty();
            if (explicitAdapter && !command.isEmpty()) {
                launch = launch(command, Map.of());
                facts.put("Command Stamp", commandStamp(command, stamps));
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
                    facts.put("Command Stamp", commandStamp(argv, stamps));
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
        discoverRegistry(directories, node, candidates, stamps);
        for (Path storage : managedRoots) discoverManaged(storage, candidates, stamps, cancelled);
        String revision = DesktopAgentFiles.digest(directories + "\n" + DesktopAgentFiles.platform() + "\n" + candidates.values());
        return new SourceSnapshot(ID, revision, List.copyOf(candidates.values()));
    }

    private void discoverRegistry(List<Path> directories, Path node, Map<String, Candidate> result, Map<Path, String> stamps) throws IOException {
        AgentDirectory.Snapshot snapshot = directory.get();
        if (snapshot == null) return;
        int count = 0;
        for (Candidate candidate : snapshot.candidates().values().stream().sorted((left, right) -> left.key().toString().compareTo(right.key().toString())).toList()) {
            if (candidate.key().providerId().equals(ID)) continue;
            for (AgentDirectory.Distribution distribution : candidate.distributions()) {
                if (++count > 256) return;
                if (distribution.kind() == AgentDirectory.DistributionKind.NPX && node != null) {
                    String spec = distribution.executable();
                    int separator = spec.lastIndexOf('@');
                    if (separator <= 0) continue;
                    String packageName = spec.substring(0, separator);
                    String version = spec.substring(separator + 1);
                    if (!packageName.matches("(?:@[a-z0-9_.-]+/)?[a-z0-9_.-]+")) continue;
                    List<String> command = installedPackage(directories, packageName, version, node);
                    if (command.isEmpty()) continue;
                    List<String> argv = new ArrayList<>(command);
                    argv.addAll(distribution.arguments());
                    AgentLaunch launch = launch(argv, distribution.environment());
                    String identity = DesktopAgentFiles.digest(candidate.agentId() + "\n" + argv + "\n" + distribution.environment());
                    Map<String, String> facts = Map.of("Authentication", "Unknown. Connect To Negotiate Agent Authentication", "Command Stamp", commandStamp(argv, stamps),
                            "Installed Package", packageName + "@" + version, "Source", "https://agentclientprotocol.com/registry",
                            "Registry Revision", snapshot.sources().get(candidate.key().providerId()).revision(), "Integrity", "Launcher Identity Only. Unmanaged Package Contents Are Not Inventoried");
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
                facts.put("File Stamp", stamp(found, stamps));
                facts.put("Integrity", "Executable File Identity Only. Package Contents Are Unmanaged");
                facts.put("Registry Revision", snapshot.sources().get(candidate.key().providerId()).revision());
                result.putIfAbsent(id, new Candidate(new CandidateKey(ID, id), candidate.agentId(), candidate.title(), Status.CLI_FOUND,
                        "Installed Command Found. Its Version Has Not Been Verified Against The Registry Distribution", AgentLaunch.empty(), List.of(), facts));
            }
        }
    }

    private void discoverManaged(Path storage, Map<String, Candidate> result, Map<Path, String> stamps, BooleanSupplier cancelled) throws IOException {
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
            String id = "managed-" + DesktopAgentFiles.digest(storage.toString()).substring(0, 12) + "-" + entry.getFileName();
            try {
                DesktopAgentFiles.privateDirectory(storage);
                JsonObject value = DesktopAgentFiles.json(receipt);
                if (!entry.getFileName().toString().equals(value.get("reviewId").getAsString())) throw new IOException("Managed Agent Receipt Belongs To Another Installation");
                List<String> command = DesktopAgentFiles.strings(value.get("argv"));
                String expected = value.get("commandStamp").getAsString();
                String actual = commandStamp(command, stamps);
                String payload = value.has("payloadHash") ? value.get("payloadHash").getAsString() : "";
                DesktopAgentFiles.verifyInventory(entry, value, payload, () -> cancelled.getAsBoolean() || Thread.currentThread().isInterrupted());
                if (!DesktopAgentFiles.digest(value.toString()).equals(DesktopAgentFiles.digest(DesktopAgentFiles.json(receipt).toString()))) throw new IOException("Managed Agent Receipt Changed During Discovery");
                boolean intact = expected.equals(actual);
                Map<String, String> environment = DesktopAgentFiles.environment(value.getAsJsonObject("environment"));
                AgentLaunch launch = launch(command, environment);
                boolean reinstall = DesktopAgentArchive.needsClaudeReinstall(entry, value);
                Status status = intact && !reinstall && ContainedProcess.support().available() ? Status.AVAILABLE : Status.UNAVAILABLE;
                String detail = !intact ? "Managed Agent Files Changed. Review And Install The Distribution Again"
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
                facts.put("Source", "https://agentclientprotocol.com/registry");
                facts.put("Integrity", "Managed Payload, Package Metadata And Selected Runtime Links Verified");
                if (value.has("managedEnvironment") && value.getAsJsonObject("managedEnvironment").size() != 0) facts.put("Managed Runtime Environment", value.get("managedEnvironment").toString());
                result.put(id, new Candidate(new CandidateKey(ID, id), value.get("agentId").getAsString(), value.get("title").getAsString(), status, detail, launch, List.of(), facts));
            } catch (IOException | RuntimeException failure) {
                result.put(id, new Candidate(new CandidateKey(ID, id), "unavailable-" + entry.getFileName(), "Managed Agent", Status.UNAVAILABLE,
                        "This Installation Or Its Receipt Changed. Review Its Original Distribution Before Connecting", AgentLaunch.empty(), List.of(),
                        Map.of("Installation", entry.toString(), "Authentication", "Unknown")));
            }
        }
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

    private static List<String> installedPackage(List<Path> directories, String name, String version, Path node) {
        if (node == null) return List.of();
        for (Path directory : directories) {
            for (Path root : List.of(directory.resolve("node_modules"), directory.resolve("../lib/node_modules").normalize())) {
                try { return executable(DesktopAgentFiles.packageBin(root.resolve(name), name, version), node); }
                catch (IOException | RuntimeException ignored) { }
            }
        }
        return List.of();
    }

    private static InstalledPackage packageIdentity(List<Path> directories, String name, Path node) {
        if (node == null) return null;
        for (Path directory : directories) {
            for (Path root : List.of(directory.resolve("node_modules"), directory.resolve("../lib/node_modules").normalize())) {
                try {
                    DesktopAgentFiles.PackageEntry entry = DesktopAgentFiles.packageEntry(root.resolve(name), name, null);
                    List<String> command = executable(entry.executable(), node);
                    if (!command.isEmpty()) return new InstalledPackage(command, entry.version());
                } catch (IOException | RuntimeException ignored) { }
            }
        }
        return null;
    }

    private static String stamp(Path path, Map<Path, String> stamps) throws IOException {
        String result = stamps.get(path);
        if (result == null) {
            result = DesktopAgentFiles.stamp(path);
            stamps.put(path, result);
        }
        return result;
    }

    private static String commandStamp(List<String> argv, Map<Path, String> stamps) throws IOException {
        List<String> values = new ArrayList<>(argv);
        values.add(stamp(Path.of(argv.getFirst()), stamps));
        if (argv.size() > 1) {
            Path path = Path.of(argv.get(1));
            if (path.isAbsolute() && Files.isRegularFile(path)) values.add(stamp(path, stamps));
        }
        return DesktopAgentFiles.digest(DesktopAgentFiles.sequence(values));
    }
}
