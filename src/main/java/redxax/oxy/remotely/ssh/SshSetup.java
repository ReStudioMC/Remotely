package redxax.oxy.remotely.ssh;

import restudio.rescreen.platform.Async;

import java.util.UUID;
import java.util.function.Consumer;

public interface SshSetup {
    Async<Connection> open(Target target, Credentials credentials, Consumer<String> fingerprint);

    record Target(String address, int port, String user) { }

    record Credentials(byte[] password, byte[] key, byte[] passphrase) { }

    record Connection(UUID attempt, Session session) { }

    record Output(int exit, String stdout, String stderr) { }

    interface Session extends AutoCloseable {
        Async<Void> authenticated();
        boolean confirm(String fingerprint);
        void reject(RuntimeException failure);
        Async<Output> execute(String command, long timeoutMillis, byte[] input);
        Async<Void> upload(String path, byte[] bytes);
        @Override void close();
    }

    interface Assets {
        Async<byte[]> download(String location, int exact, int limit, String integrity);
    }
}
