package restudio.rebase.util;

public final class NetworkTestCredentials {
    private NetworkTestCredentials() {
    }

    public static AutoCloseable open() {
        return HostCredentialStore.useInMemoryStoreForTests();
    }
}
