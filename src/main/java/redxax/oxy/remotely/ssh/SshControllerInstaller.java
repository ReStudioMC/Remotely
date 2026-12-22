package redxax.oxy.remotely.ssh;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import redxax.oxy.remotely.host.ApplicationHostRegistry;
import restudio.rebase.config.RebaseConfigStore;
import restudio.rebase.controller.ControllerReleaseCatalog;
import restudio.rebase.controller.ControllerReleaseCatalog.Catalog;
import restudio.rebase.controller.ControllerReleaseCatalog.File;
import restudio.rebase.controller.ControllerReleaseCatalog.Source;
import restudio.rebase.controller.ControllerReleaseCatalog.Version;
import restudio.rebase.controller.ControllerSshProtocol;
import restudio.rebase.controller.ControllerSshProtocol.Identity;
import restudio.rebase.controller.ControllerSshProtocol.Platform;
import restudio.rebase.restudio.ReStudioEnvironment;
import restudio.rebase.update.UpdateChannel;
import restudio.rescreen.config.Config;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static restudio.rebase.controller.ControllerSshProtocol.object;
import static restudio.rebase.controller.ControllerSshProtocol.string;

final class SshControllerInstaller {
    private static final int MAX_BINARY = 128 * 1024 * 1024;
    private static final int MAX_MANIFEST = 4 * 1024 * 1024;
    private static final String ANDROID_HOST = "Android";
    private static final String PLATFORM_PROBE = "/bin/sh -c 'if [ -x /system/bin/getprop ] && [ ! -x /usr/bin/uname ]; then "
            + "printf \"%s\\n\" Android; else /usr/bin/uname -s && /usr/bin/uname -m; fi'";
    private static final String ANDROID_PROBE = "/system/bin/sh -c '[ -x /system/bin/getprop ] && printf \"%s\\n\" Android'";
    private final SshSetup.Session ssh;
    private final SshSetup.Assets assets;
    private final String attempt;
    private final String environment;
    private final Source source;
    private final boolean embeddedFallback;
    private String script;
    private Release release;
    private boolean attachExisting;
    private boolean ready;

    SshControllerInstaller(SshSetup.Session ssh, SshSetup.Assets assets, UUID attempt, String environment,
                           boolean embeddedFallback, ReStudioEnvironment packageEnvironment) {
        this.ssh = ssh;
        this.assets = assets;
        this.attempt = attempt.toString();
        this.environment = environment;
        this.embeddedFallback = embeddedFallback;
        ReStudioEnvironment selected = packageEnvironment == null ? ReStudioEnvironment.valueOf(environment) : packageEnvironment;
        var host = ApplicationHostRegistry.current();
        UpdateChannel configured = host != null ? UpdateChannel.require(host.updateChannel())
                : Config.configManager instanceof RebaseConfigStore config ? UpdateChannel.from(config.getUpdateChannel()) : UpdateChannel.STABLE;
        source = new Source(selected, selected == ReStudioEnvironment.DEVELOPMENT ? UpdateChannel.DEV : configured);
    }

    Async<Installed> install(Consumer<String> status) {
        return prepare()
                .thenCompose(ignored -> action("prepare").thenApply(output -> checked(() -> stage(output))))
                .thenCompose(folder -> {
                    status.accept(release.published() ? "Downloading The Controller Installer On The Host" : "Uploading The Controller Installer");
                    return bootstrap(folder)
                            .thenCompose(ignored -> {
                                status.accept("Checking The Host Controller");
                                return action("discover-setup");
                            })
                            .thenApply(output -> checked(() -> existing(output)))
                            .exceptionallyCompose(failure -> discardAfterInspectionFailure(failure))
                            .thenCompose(existing -> existing ? Async.completed(true) : installPackage(folder, status).thenCompose(ignored -> {
                                status.accept("Starting The Controller");
                                return action("launch-setup");
                            }).thenApply(output -> checked(() -> {
                                ControllerSshProtocol.launched(available(object(output)), release.identity);
                                return false;
                            })));
                })
                .thenApply(existing -> {
                    attachExisting = existing;
                    ready = true;
                    return new Installed(existing);
                });
    }

    Async<Installed> prepare() {
        return ssh.execute(PLATFORM_PROBE, ControllerSshProtocol.PROBE_TIMEOUT_MILLIS, new byte[0])
                .thenCompose(this::platformOutput)
                .thenApply(output -> checked(() -> {
                    if (ANDROID_HOST.equals(output)) throw new IOException("SSH Login Succeeded. Controller Setup Requires A Linux Or macOS Host. Native Android And Termux Are Unsupported");
                    return ControllerSshProtocol.unixPlatform(output);
                }))
                .thenCompose(this::resolve)
                .thenCompose(selected -> {
                    release = selected;
                    return download("controller/install/unix.sh", 0, ControllerSshProtocol.MAX_SCRIPT, "");
                }).thenApply(source -> {
                    script = new String(source, StandardCharsets.UTF_8).replace("\r\n", "\n");
                    return new Installed(false);
                });
    }

    private Async<String> platformOutput(SshSetup.Output result) {
        if (result.exit() == 0) return output(result);
        return ssh.execute(ANDROID_PROBE, ControllerSshProtocol.PROBE_TIMEOUT_MILLIS, new byte[0])
                .handle((probe, failure) -> {
                    if (failure instanceof Async.Cancellation) return Async.<String>failed(failure);
                    if (failure == null && probe.exit() == 0 && ANDROID_HOST.equals(probe.stdout().strip())) return Async.completed(ANDROID_HOST);
                    if (!result.stderr().isBlank()) return output(result);
                    return Async.<String>failed(new IOException("SSH Login Succeeded. The Host Could Not Run The Controller Platform Check (Exit " + result.exit() + ")"));
                }).thenCompose(probe -> probe);
    }

    String releaseBuild() { return release.identity.build(); }

    Async<SshHostSetup.Endpoint> discover() {
        if (ready) {
            Async<SshHostSetup.Endpoint> found = action("discover").thenApply(output -> checked(() -> endpoint(output)));
            return attachExisting ? discardProbe(found) : found;
        }
        return action("existing").thenCompose(output -> {
            String state = checked(() -> string(object(output), "state"));
            if (!"BOOTSTRAP_MISSING".equals(state)) return Async.supply(() -> checked(() -> endpoint(output)));
            return action("prepare").thenApply(result -> checked(() -> stage(result))).thenCompose(folder ->
                    discardProbe(bootstrap(folder)
                            .thenCompose(ignored -> action("discover")).thenApply(result -> checked(() -> endpoint(result)))));
        });
    }

    Async<String> serverStorage() {
        return action("server-storage").thenApply(path -> {
            if (!path.startsWith("/") || !path.endsWith("/remotely/instances") || path.length() > 4096
                    || path.contains("/../") || path.contains("/./") || path.contains("//") || path.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalStateException("The SSH Server Storage Folder Is Invalid");
            }
            return path;
        });
    }

    private Async<SshHostSetup.Endpoint> discardProbe(Async<SshHostSetup.Endpoint> probe) {
        return probe.handle((result, failure) -> action("discard-setup").thenCompose(ignored ->
                failure == null ? Async.completed(result) : Async.<SshHostSetup.Endpoint>failed(failure))).thenCompose(result -> result);
    }

    private static SshHostSetup.Endpoint endpoint(String output) throws IOException {
        JsonObject result = available(object(output));
        if (!"READY".equals(string(result, "state")) || !ControllerSshProtocol.attachable(result)) {
            throw new IOException("The Controller Is Unavailable Over SSH");
        }
        int port = result.get("port").getAsInt();
        String token = string(result, "token");
        String service = string(result, "serviceId");
        String epoch = string(result, "epoch");
        if (port < 1 || port > 65535 || !token.matches("[A-Za-z0-9._-]{16,512}") || service.isBlank() || epoch.isBlank()) {
            throw new IOException("The SSH Controller Identity Is Invalid");
        }
        return new SshHostSetup.Endpoint(port, token, service, epoch);
    }

    Async<SetupProof> setupProof() {
        if (!ready) return Async.failed(new IOException("The Controller Is Not Ready For Direct Access"));
        return action("setup-proof").thenApply(output -> checked(() -> {
            JsonObject result = object(output);
            String device = string(result, "deviceId");
            String key = string(result, "publicKey");
            if (!UUID.fromString(device).toString().equals(device) || !key.matches("[A-Za-z0-9_-]{59}")) {
                throw new IOException("Controller Setup Identity Is Invalid");
            }
            return new SetupProof(device, key);
        }));
    }

    Async<Direct> configureDirect(String ticket, boolean approveDefaultRoot) {
        if (!ready) return Async.failed(new IOException("The Controller Is Not Ready For Direct Access"));
        if (ticket == null || !ticket.matches("[A-Za-z0-9_-]{32,256}")) return Async.failed(new IOException("Controller Enrollment Ticket Is Invalid"));
        String mode = approveDefaultRoot ? "configure-direct-enroll-root" : "configure-direct-enroll";
        Async<String> action = execute(command(mode), ticket.getBytes(StandardCharsets.UTF_8));
        Async<Direct> configured = action.thenApply(output -> checked(() -> {
            JsonObject result = object(output);
            String device = string(result, "deviceId");
            String deviceRevision = string(result, "deviceRevision");
            String endpoint = string(result, "endpoint");
            String endpointRevision = string(result, "endpointRevision");
            URI address = URI.create(endpoint);
            if (!UUID.fromString(device).toString().equals(device) || !positiveRevision(deviceRevision) || !positiveRevision(endpointRevision)
                    || !"wss".equals(address.getScheme()) || address.getHost() == null || address.getRawUserInfo() != null
                    || !"/controller/direct".equals(address.getRawPath()) || address.getRawQuery() != null || address.getRawFragment() != null) {
                throw new IOException("Direct Controller Registration Is Invalid");
            }
            return new Direct(device, deviceRevision, endpoint, endpointRevision);
        }));
        return attachExisting ? configured.handle((result, failure) -> action("discard-setup").handle((ignored, cleanup) -> {
            if (failure != null) throw new IllegalStateException(failure.getMessage(), failure);
            if (cleanup != null) throw new IllegalStateException(cleanup.getMessage(), cleanup);
            return result;
        })).thenCompose(result -> result) : configured;
    }

    private static boolean positiveRevision(String value) {
        return value.matches("[1-9][0-9]{0,18}") && Long.parseLong(value) > 0;
    }

    private static boolean existing(String output) throws IOException {
        JsonObject discovery = available(object(output));
        return switch (string(discovery, "state")) {
            case "READY" -> {
                if (!ControllerSshProtocol.attachable(discovery)) {
                    throw new IOException("The Existing Controller Requires Desktop Setup");
                }
                yield true;
            }
            case "ABSENT", "SETUP_PENDING" -> false;
            default -> throw new IOException("The Existing Controller Needs Host Recovery");
        };
    }

    private Async<Boolean> discardAfterInspectionFailure(Throwable failure) {
        return action("discard-setup").handle((ignored, cleanup) -> {
            throw new IllegalStateException(failure.getMessage(), failure);
        });
    }

    private Async<String> installPackage(String folder, Consumer<String> status) {
        Identity identity = release.identity;
        status.accept(release.published() ? "Preparing The Controller Install On The Host" : "Uploading The Controller");
        return ssh.upload(folder + "/manifest.json", release.manifest)
                .thenCompose(ignored -> action("plan"))
                .thenApply(output -> checked(() -> {
                    if (!ControllerSshProtocol.planned(available(object(output)), identity.manifestSha256())) {
                        throw new IOException("Controller JAR Staging Was Not Confirmed");
                    }
                    return output;
                }))
                .thenCompose(ignored -> {
                    if (release.published()) {
                        status.accept("Downloading The Controller On The Host");
                        return action("install-download").thenApply(output -> checked(() -> {
                            JsonObject response = available(object(output));
                            if ("TRANSFER_REQUIRED".equals(string(response, "state"))) {
                                throw new IOException("The SSH Host Could Not Download The Verified Controller Package");
                            }
                            return output;
                        }));
                    }
                    return upload(release.payload, folder + "/files/controller.jar").thenCompose(uploaded -> {
                        status.accept("Installing The Controller");
                        return action("install-files");
                    });
                })
                .thenApply(output -> checked(() -> {
                    ControllerSshProtocol.installed(available(object(output)), identity);
                    return output;
                }));
    }

    Async<String> update(String client, TaskScheduler scheduler, BooleanSupplier current, Consumer<String> progress) {
        return updateAction("prepare", current).thenApply(output -> checked(() -> stage(output))).thenCompose(folder -> {
            progress.accept("Preparing The Controller Update");
            return bootstrap(folder).thenCompose(ignored -> updateAction("update-status", current)).thenCompose(raw -> {
                JsonObject prior = checked(() -> available(object(raw)));
                String state = checked(() -> string(prior, "state"));
                if ("RUNNING".equals(state)) return startUpdate(client, "", 0, scheduler, current, progress);
                return updateAction("discover", current).thenCompose(output -> {
                    JsonObject original = checked(() -> available(object(output)));
                    SshHostSetup.Endpoint source = checked(() -> endpoint(output));
                    String build = checked(() -> string(original, "build"));
                    if (release.identity.build().equals(build)) {
                        attachExisting = true;
                        return Async.completed(build);
                    }
                    return installPackage(folder, progress).thenCompose(installed -> updateAction("legacy-inspect", current)).thenCompose(inspection -> {
                        UpdateApproval approval = checked(() -> approval(available(object(inspection)), source, build));
                        return startUpdate(client, approval.digest(), approval.expires(), scheduler, current, progress);
                    });
                });
            });
        }).thenApply(build -> {
            if (!current.getAsBoolean()) throw new Async.Cancellation();
            ready = true;
            return build;
        });
    }

    private UpdateApproval approval(JsonObject result, SshHostSetup.Endpoint source, String build) throws IOException {
        if (!"LEGACY".equals(string(result, "state"))) throw new IOException("The Existing SSH Controller Requires Recovery");
        JsonObject observation = result.getAsJsonObject("observation");
        JsonObject modern = observation == null ? null : observation.getAsJsonObject("modern");
        if (modern == null || observation.get("protocol").getAsInt() != 7
                || !"SOURCE_PROTOCOL7".equals(string(observation, "kind")) || !"ACTIVE".equals(string(modern, "state"))
                || !source.serviceId().equals(string(modern, "serviceId")) || !source.epoch().equals(string(modern, "epoch"))
                || !build.equals(string(modern, "buildId")) || !build.equals(string(observation, "buildId"))
                || !source.epoch().equals(string(observation, "epoch"))
                || !string(result, "operationId").equals(string(observation, "operationId"))) {
            throw new IOException("The Original SSH Controller Identity Changed");
        }
        String digest = string(result, "observationSha256");
        long serverTime = result.get("serverTimeMillis").getAsLong();
        if (!digest.matches("[0-9a-f]{64}") || serverTime <= 0 || serverTime > Long.MAX_VALUE - 120_000L) {
            throw new IOException("The SSH Controller Update Approval Is Invalid");
        }
        return new UpdateApproval(digest, serverTime + 120_000L);
    }

    private Async<String> startUpdate(String client, String observation, long expires, TaskScheduler scheduler,
                                      BooleanSupplier current, Consumer<String> progress) {
        if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
        long deadline = System.currentTimeMillis() + Duration.ofMinutes(5).toMillis();
        return execute(command("update-start", observation, expires, client), ControllerSshProtocol.COMMAND_TIMEOUT_MILLIS)
                .thenCompose(output -> checkUpdate(output, null, deadline, scheduler, current, progress));
    }

    private Async<String> checkUpdate(String output, String originalOperation, long deadline, TaskScheduler scheduler,
                                      BooleanSupplier current, Consumer<String> progress) {
        if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
        JsonObject result = checked(() -> available(object(output)));
        String state = checked(() -> string(result, "state"));
        if ("NONE".equals(state)) return Async.failed(new IOException("The SSH Controller Update Could Not Be Started"));
        String operation = checked(() -> string(result, "operationId"));
        String build = checked(() -> string(result, "buildId"));
        if (!UUID.fromString(operation).toString().equals(operation) || originalOperation != null && !originalOperation.equals(operation)
                || !release.identity.build().equals(build)) return Async.failed(new IOException("The SSH Controller Update Identity Changed"));
        if ("READY".equals(state)) return Async.completed(build);
        String detail = checked(() -> string(result, "detail"));
        if (!"RUNNING".equals(state)) return Async.failed(new IOException(detail));
        if (System.currentTimeMillis() >= deadline) return Async.failed(new IOException("The Update Is Still Running On The SSH Host. Retry To Check Progress"));
        progress.accept(detail);
        Async<Void> delay = Async.pending();
        var timer = scheduler.schedule(() -> delay.complete(null), Duration.ofSeconds(1));
        delay.onCancel(timer::cancel);
        return delay.thenCompose(ignored -> updateAction("update-status", current))
                .thenCompose(next -> checkUpdate(next, operation, deadline, scheduler, current, progress));
    }

    private Async<String> updateAction(String mode, BooleanSupplier current) {
        return current.getAsBoolean() ? action(mode) : Async.failed(new Async.Cancellation());
    }

    private record UpdateApproval(String digest, long expires) { }

    private Async<Void> bootstrap(String folder) {
        if (!release.published()) return upload(release.bootstrap, folder + "/installer-" + release.identity.bootstrapSha256());
        return action("fetch-bootstrap").thenApply(output -> checked(() -> {
            JsonObject response = available(object(output));
            if (!release.identity.bootstrapSha256().equals(string(response, "bootstrapSha256"))) {
                throw new IOException("The Controller Bootstrap Download Identity Changed");
            }
            if (!"FETCHED".equals(string(response, "state"))) {
                throw new IOException("The SSH Host Could Not Download The Verified Controller Installer");
            }
            return null;
        }));
    }

    private Async<Release> resolve(Platform platform) {
        if (!"linux".equals(platform.os())) return Async.failed(new IOException("SSH Setup Supports Linux Hosts"));
        if (source.environment() == ReStudioEnvironment.LOCAL) {
            return Async.failed(new IOException("Controller Setup Requires ReStudio Production Or Development"));
        }
        Async<byte[]> listing = download(source.listing().toString(), 0, ControllerReleaseCatalog.CATALOG_LIMIT, "");
        if (embeddedFallback) listing = listing.exceptionallyCompose(failure -> failure instanceof Async.Cancellation
                ? Async.failed(failure) : Async.completed(null));
        return listing.thenCompose(bytes -> bytes == null ? Async.completed(null)
                : resolvePublished(platform, checked(() -> ControllerReleaseCatalog.versions(bytes, source)), 0))
                .thenCompose(published -> {
                    if (published != null) return Async.completed(published);
                    if (embeddedFallback) return resolveEmbedded(platform);
                    return Async.failed(new IOException("No Compatible Published Controller Is Available In " + source.environment().scope()));
                });
    }

    private Async<Release> resolvePublished(Platform platform, List<Version> versions, int index) {
        if (index >= versions.size()) return Async.completed(null);
        Version version = versions.get(index);
        return download(new Asset(source.file(version).toString(), version.digest(), version.bytes())).thenCompose(contents -> {
            Catalog catalog = checked(() -> ControllerReleaseCatalog.catalog(version, source, contents));
            if (!catalog.compatible(ControllerSshProtocol.MINIMUM_PROTOCOL, ControllerSshProtocol.MAXIMUM_PROTOCOL)) {
                return resolvePublished(platform, versions, index + 1);
            }
            ControllerReleaseCatalog.Target target = checked(() -> catalog.target(platform, source.environment()));
            if (target == null) return resolvePublished(platform, versions, index + 1);
            File manifest = target.manifest();
            return download(publishedAsset(manifest)).thenApply(data -> checked(() -> {
                manifest.verify(data);
                JsonObject document = parse(data);
                ControllerSshProtocol.verifyManifestIdentity(document, target.release(), catalog.build(), platform.os(), platform.arch());
                JsonObject payload = document.getAsJsonObject("payload");
                requireJar(payload);
                var bootstrap = publishedAsset(ControllerReleaseCatalog.file(document.getAsJsonObject("bootstrap"), "url", "sha256", "bytes", MAX_BINARY, source.environment()));
                var jar = publishedAsset(ControllerReleaseCatalog.file(payload, "url", "sha256", "bytes", MAX_BINARY, source.environment()));
                if (!catalog.artifact().equals(jar.hash)) throw new IOException("Controller Service Does Not Match Its Published Release");
                return new Release(new Identity(platform.os(), platform.arch(), target.release(), catalog.build(), manifest.digest(),
                        bootstrap.hash, bootstrap.bytes), data, bootstrap, jar, true);
            }));
        });
    }

    private static Asset publishedAsset(File value) {
        return new Asset(value.url().toString(), value.digest(), value.bytes());
    }

    private static void requireJar(JsonObject payload) throws IOException {
        if (!"jar".equals(string(payload, "format")) || payload.getAsJsonArray("files").size() != 1
                || !"controller.jar".equals(string(payload.getAsJsonArray("files").get(0).getAsJsonObject(), "path"))) {
            throw new IOException("The Controller Package Is Unavailable For SSH Setup");
        }
    }

    private Async<Release> resolveEmbedded(Platform platform) {
        return download("restudio/controller/build.properties", 0, 8192, "")
                .thenApply(bytes -> checked(() -> releaseBuild(bytes)))
                .thenCompose(build -> download("restudio/controller/releases.json", 0, 262144, "")
                        .thenApply(data -> checked(() -> findRelease(platform, parse(data), build))))
                .thenCompose(entry -> download(entry.manifest).thenApply(manifest -> checked(() -> {
                    JsonObject value = parse(manifest);
                    ControllerSshProtocol.verifyManifestIdentity(value, entry.release, entry.build, platform.os(), platform.arch());
                    JsonObject bootstrap = value.getAsJsonObject("bootstrap");
                    JsonObject payload = value.getAsJsonObject("payload");
                    requireJar(payload);
                    Asset executable = asset(bootstrap, "url", "sha256", "bytes", MAX_BINARY);
                    Asset jar = asset(payload, "url", "sha256", "bytes", MAX_BINARY);
                    if (!entry.artifactSha256.equals(jar.hash)) throw new IOException("Controller Service Does Not Match This Application");
                    return new Release(new Identity(platform.os(), platform.arch(), entry.release, entry.build, entry.manifest.hash,
                            executable.hash, executable.bytes), manifest, executable, jar, false);
                })));
    }

    private static Entry findRelease(Platform platform, JsonObject catalog, Build build) throws IOException {
        if (catalog.get("schemaVersion").getAsInt() != 1) throw new IOException("The Controller Release Catalog Is Unsupported");
        Entry match = null;
        for (JsonElement candidate : catalog.getAsJsonArray("artifacts")) {
            JsonObject entry = candidate.getAsJsonObject();
            JsonObject target = entry.getAsJsonObject("target");
            if (!platform.os().equals(string(target, "os")) || !platform.arch().equals(string(target, "arch"))) continue;
            if (match != null) throw new IOException("The Controller Release Catalog Is Ambiguous");
            String buildId = string(entry, "buildId");
            if (!buildId.equals(build.id)) throw new IOException("Controller Release Does Not Match This Application");
            match = new Entry(string(entry, "releaseId"), buildId, build.artifactSha256, asset(entry, "manifestUrl", "manifestSha256", "manifestBytes", MAX_MANIFEST));
        }
        if (match == null) throw new IOException("The Controller Package Is Unavailable For This Architecture");
        return match;
    }

    private static Build releaseBuild(byte[] bytes) throws IOException {
        String id = "";
        String artifact = "";
        for (String line : new String(bytes, StandardCharsets.UTF_8).split("\\r?\\n")) {
            if (line.startsWith("buildId=")) id = line.substring("buildId=".length());
            if (line.startsWith("artifactSha256=")) artifact = line.substring("artifactSha256=".length());
        }
        if (!id.matches("[A-Za-z0-9._-]{1,128}") || !artifact.matches("[0-9a-f]{64}")) {
            throw new IOException("Controller Release Identity Is Unavailable");
        }
        return new Build(id, artifact);
    }

    private static Asset asset(JsonObject object, String urlKey, String hashKey, String bytesKey, int limit) throws IOException {
        String location = string(object, urlKey);
        String hash = string(object, hashKey);
        long count = object.getAsJsonPrimitive(bytesKey).getAsBigDecimal().longValueExact();
        if (!location.matches("resource:/restudio/controller/packages/[A-Za-z0-9._/-]+") || location.contains("/../")
                || location.contains("/./") || location.contains("//") || location.endsWith("/..") || location.endsWith("/.")
                || !hash.matches("[0-9a-f]{64}") || count < 1 || count > limit) {
            throw new IOException("The Controller Release Artifact Is Invalid");
        }
        return new Asset(location.substring("resource:/".length()), hash, (int) count);
    }

    private static JsonObject parse(byte[] bytes) {
        return JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private String stage(String output) throws IOException {
        Identity identity = release.identity;
        if (output.startsWith("{")) available(object(output));
        String folder = ControllerSshProtocol.stagingPath(new Platform(identity.os(), identity.arch()), output);
        if (!folder.endsWith("/.restudio/controller-staging/" + attempt) || folder.contains("/../") || folder.contains("/./") || folder.contains("//")) {
            throw new IOException("The Controller Staging Folder Changed");
        }
        return folder;
    }

    private Async<String> action(String mode) {
        return execute(command(mode), ControllerSshProtocol.COMMAND_TIMEOUT_MILLIS);
    }

    private String command(String mode) {
        return command(mode, "", 0, environment);
    }

    private String command(String mode, String observation, long expires, String client) {
        String bootstrap = "fetch-bootstrap".equals(mode) ? release.bootstrap.location : "";
        String delivery = "";
        if ("install-download".equals(mode)) {
            JsonObject published = new JsonObject();
            published.addProperty("environment", source.environment().scope());
            published.add("deltas", new JsonArray());
            delivery = Base64.getUrlEncoder().withoutPadding().encodeToString(published.toString().getBytes(StandardCharsets.UTF_8));
        }
        return ControllerSshProtocol.installer(script, mode, attempt, release.identity, "", "", 0, observation, expires, client,
                false, delivery, bootstrap).command();
    }

    private Async<String> execute(String command, byte[] ticket) {
        return ssh.execute(command, ControllerSshProtocol.COMMAND_TIMEOUT_MILLIS, ticket).thenCompose(SshControllerInstaller::output);
    }

    private Async<String> execute(String command, int timeout) {
        return ssh.execute(command, timeout, new byte[0]).thenCompose(SshControllerInstaller::output);
    }

    private static Async<String> output(SshSetup.Output result) {
        if (result.exit() == 0) return Async.completed(result.stdout().strip());
        String detail = result.stderr().strip();
        if (detail.isBlank()) detail = "The Controller Setup Command Failed On The SSH Host (Exit " + result.exit() + ")";
        String firstLine = detail.split("[\\r\\n]", 2)[0];
        return Async.failed(new IOException(firstLine.substring(0, Math.min(512, firstLine.length()))));
    }

    private Async<Void> upload(Asset asset, String target) {
        return download(asset).thenCompose(content -> ssh.upload(target, content));
    }

    private Async<byte[]> download(Asset asset) {
        byte[] digest = new byte[32];
        for (int index = 0; index < digest.length; index++) {
            digest[index] = (byte) Integer.parseInt(asset.hash.substring(index * 2, index * 2 + 2), 16);
        }
        return download(asset.location, asset.bytes, asset.bytes, "sha256-" + Base64.getEncoder().encodeToString(digest));
    }

    private Async<byte[]> download(String location, int exact, int limit, String integrity) {
        return assets.download(location, exact, limit, integrity);
    }

    private static JsonObject available(JsonObject result) throws IOException {
        if ("UNAVAILABLE".equals(string(result, "state"))) throw new IOException(string(result, "detail"));
        return result;
    }

    private static <T> T checked(Checked<T> body) {
        try {
            return body.get();
        } catch (IOException failure) {
            throw new IllegalStateException(failure.getMessage(), failure);
        }
    }

    @FunctionalInterface
    private interface Checked<T> {
        T get() throws IOException;
    }

    private record Asset(String location, String hash, int bytes) {
    }

    private record Build(String id, String artifactSha256) {
    }

    private record Entry(String release, String build, String artifactSha256, Asset manifest) {
    }

    private record Release(Identity identity, byte[] manifest, Asset bootstrap, Asset payload, boolean published) {
    }

    record Installed(boolean existing) {
    }

    record Direct(String deviceId, String deviceRevision, String endpoint, String endpointRevision) {
    }

    record SetupProof(String deviceId, String publicKey) {
    }
}
