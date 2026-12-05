package redxax.oxy.remotely.collaboration;

import restudio.rebase.backend.CapabilityIds;
import restudio.rebase.backend.FileExplorerProviders;
import restudio.rebase.backend.RemoteFileSystemProvider.DeviceDownloadResult;
import restudio.rebase.backend.RemoteFileTransfer;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.platform.jvm.JvmFileAccess;
import restudio.rebase.util.BrowserDownloadHelper;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.ScreenManager;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

public final class DesktopCollaborationDownloads {
    private DesktopCollaborationDownloads() { }

    public static Async<DeviceDownloadResult> download(CollaborationFileSystem files, List<RemotePath> sources,
                                                        BiConsumer<Long, Long> progress, BooleanSupplier cancelled) {
        var stopped = new AtomicBoolean();
        BooleanSupplier abandoned = () -> stopped.get() || cancelled != null && cancelled.getAsBoolean();
        Runnable current = () -> {
            JvmFileAccess.cancelled(abandoned);
            if (!files.capability(CapabilityIds.DOWNLOAD).available()) throw new SecurityException("Shared File Access Ended");
        };
        var work = JvmFileAccess.work(() -> {
            current.run();
            Path stage = JvmFileAccess.stage();
            try {
                List<Path> staged = new ArrayList<>();
                for (RemotePath source : sources) staged.add(JvmFileAccess.downloadChild(stage, source.fileName()));
                if (staged.stream().distinct().count() != staged.size()) throw new IOException("Selected Files Have The Same Name");
                var copied = JvmAsyncBridge.toFuture(RemoteFileTransfer.transfer(files, sources, FileExplorerProviders.local(),
                        RemotePath.of(stage.toString()), false, progress, current)).join();
                if (copied.failure() != null || copied.copiedCount() != sources.size()) {
                    if (copied.failure() == null) throw new IOException("Download Did Not Copy Every Selected Item");
                    throw new IOException(copied.failure().detail(), copied.failure().cause());
                }
                current.run();
                Path downloads = BrowserDownloadHelper.resolveDownloadsDir().toAbsolutePath().normalize();
                boolean grouped = staged.size() > 1 || Files.exists(downloads.resolve(staged.getFirst().getFileName()), LinkOption.NOFOLLOW_LINKS);
                Path directory = grouped ? downloads.resolve("Remotely Download " + UUID.randomUUID()) : downloads;
                var destination = JvmFileAccess.localDestination(directory, JvmFileAccess.Shape.DIRECTORY);
                try (var selection = JvmFileAccess.localSelection(staged)) {
                    JvmFileAccess.publish(selection, destination, null, JvmFileAccess.guarded(abandoned, current::run)).join();
                }
                return DeviceDownloadResult.saved(directory.toString(), () -> ScreenManager.getInstance().hostActions().openExplorer(directory.toString()));
            } finally {
                JvmFileAccess.cleanupStage(stage);
            }
        });
        return JvmAsyncBridge.fromFuture(work).onCancel(() -> stopped.set(true));
    }
}
