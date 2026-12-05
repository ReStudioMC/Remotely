package redxax.oxy.remotely.ssh;

import restudio.rebase.capability.WorldMapCapabilities;
import restudio.rebase.controller.ControllerCatalogue;
import restudio.rebase.controller.ControllerCodec;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.worldmap.ControllerWorldMapSource;
import restudio.rebase.worldmap.WorldMapCodecs;
import restudio.rebase.worldmap.WorldMapModels.CatalogRequest;
import restudio.rebase.worldmap.WorldMapModels.CatalogResponse;
import restudio.rebase.worldmap.WorldMapModels.SectionRangeRequest;
import restudio.rebase.worldmap.WorldMapModels.SectionRangeResponse;
import restudio.rebase.worldmap.WorldMapModels.SurfaceBatchRequest;
import restudio.rebase.worldmap.WorldMapModels.SurfaceBatchResponse;
import restudio.rescreen.platform.Async;

import java.util.UUID;
import java.util.function.BooleanSupplier;

public final class SshHostWorldMap implements ControllerWorldMapSource.Transport {
    public static final String READ = WorldMapCapabilities.GRANT_READ;
    private static final String CATALOG = "controller." + WorldMapCapabilities.CATALOG_ID;
    private static final String SURFACE = "controller." + WorldMapCapabilities.SURFACE_BATCH_ID;
    private static final String SECTION = "controller." + WorldMapCapabilities.SECTION_RANGE_ID;

    private final SshHostServers.Source source;
    private final BooleanSupplier current;

    public SshHostWorldMap(SshHostServers.Source source, BooleanSupplier current) {
        this.source = source;
        this.current = current;
    }

    public static boolean supported(ControllerCatalogue catalogue) {
        return SshHostServers.operation(catalogue, CATALOG) != null && SshHostServers.operation(catalogue, SURFACE) != null;
    }

    @Override public long bindingEpoch() { return current.getAsBoolean() ? 0 : 1; }

    @Override public Async<CatalogResponse> catalog(CatalogRequest request) {
        return read(CATALOG, request, WorldMapCodecs.catalogRequest(), WorldMapCodecs.catalogResponse());
    }

    @Override public Async<SurfaceBatchResponse> surfaceBatch(SurfaceBatchRequest request) {
        return read(SURFACE, request, WorldMapCodecs.surfaceBatchRequest(), WorldMapCodecs.surfaceBatchResponse());
    }

    @Override public Async<SectionRangeResponse> sectionRange(SectionRangeRequest request) {
        return read(SECTION, request, WorldMapCodecs.sectionRangeRequest(), WorldMapCodecs.sectionRangeResponse());
    }

    private <Q, R> Async<R> read(String operation, Q request, ControllerCodec<Q> input, ControllerCodec<R> output) {
        if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
        return source.catalogue().get().thenCompose(catalogue -> {
            if (!current.getAsBoolean() || !source.binding().equals(catalogue.binding())) return Async.failed(new Async.Cancellation());
            var entry = SshHostServers.operation(catalogue, operation);
            if (entry == null) return Async.failed(new UnsupportedOperationException("Controller World Map Operation Is Unavailable"));
            var id = new ControllerRequest(source.binding().scope().requestNamespace(), UUID.randomUUID().toString());
            return source.invoke().apply(SshHostServers.call(catalogue, entry, operation, id, input.encode(request))).thenApply(result -> {
                if (!current.getAsBoolean()) throw new Async.Cancellation();
                if (result.operation() != null) throw new IllegalStateException("World Map Read Returned An Operation");
                return output.decode(result.value());
            });
        });
    }
}
