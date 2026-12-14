package redxax.oxy.remotely.host;

import restudio.rescreen.platform.Async;

public interface LocalFiles {
    Async<byte[]> readImage(String path);
    Async<Boolean> isDirectory(String path);
    Async<Void> reveal(String path);
}
