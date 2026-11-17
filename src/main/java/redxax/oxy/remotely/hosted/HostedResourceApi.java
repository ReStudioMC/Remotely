package redxax.oxy.remotely.hosted;

import redxax.oxy.remotely.RemotelyServerApi;
import restudio.rescreen.platform.Async;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.restudio.api.models.ServerModels;

import java.util.List;
import java.util.Map;

public interface HostedResourceApi extends RemotelyServerApi {
    default CapabilityDescriptor worldInstallation() { return CapabilityDescriptor.supported("world.install"); }
    default Async<List<ServerModels.PteroFileObjectAttributes>> listResourceFilesForUpdate(String serverId, String directory) {
        return listResourceFiles(serverId, directory);
    }
    default Async<List<ServerModels.ResourceFileHash>> resolveResourceFileHashesForUpdate(String serverId, List<String> paths) {
        return resolveResourceFileHashes(serverId, paths);
    }
    Async<String> resourceProfile(String serverId);
    Async<String> getFileContentAllowMissing(String serverId, String path);
    Async<HostedModpackCapabilities> getHostedModpackCapabilities(String serverId, String provider);
    Async<HostedModpackJob> preflightHostedModpack(String serverId, HostedModpackRequest request);
    Async<HostedModpackJob> installHostedModpack(String serverId, HostedModpackRequest request);
    Async<HostedModpackJob> changeHostedModpack(String serverId, HostedModpackRequest request);
    Async<HostedModpackJob> unlockHostedModpack(String serverId, String provider, String idempotencyKey);
    Async<HostedModpackJob> getHostedModpackJob(String jobId);

    record HostedModpackRequest(String provider, String projectId, String versionId, String fileId,
                                String versionNumber, String downloadUrl, String minecraftVersion,
                                String software, String modpackResolutionId, String javaDockerImage,
                                String idempotencyKey) { }
    record HostedModpackAvailability(boolean supported, String reason, String transport) {
        public HostedModpackAvailability {
            reason = reason == null ? "" : reason;
            transport = transport == null ? "" : transport;
        }
    }
    record HostedModpackCapabilities(String serverId, String provider, boolean active,
                                     HostedModpackAvailability preflight, HostedModpackAvailability install,
                                     HostedModpackAvailability change, HostedModpackAvailability unlock) { }
    record HostedModpackJob(String id, String serverId, String operation, String status, int progress,
                            Map<String, Object> result, String error, long createdAt, long completedAt) { }
}
