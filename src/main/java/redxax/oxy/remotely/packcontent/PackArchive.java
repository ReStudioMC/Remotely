package redxax.oxy.remotely.packcontent;

import redxax.restudio.Remodel.minecraft.MinecraftPack;

import java.io.IOException;
import java.util.Set;

final class PackArchive {
    static final int MAX_BYTES = MinecraftPack.MAX_BYTES;
    private final MinecraftPack pack;

    private PackArchive(MinecraftPack pack) { this.pack = pack; }

    static PackArchive read(byte[] bytes) throws IOException { return new PackArchive(MinecraftPack.read(bytes)); }
    int size() { return pack.size(); }
    boolean contains(String path) { return pack.contains(path); }
    Set<String> paths() { return pack.paths(); }
    byte[] asset(String path) throws IOException { return pack.asset(path); }
}
