package redxax.oxy.remotely.network;

public final class NetworkDissolvePending extends IllegalStateException {
    NetworkDissolvePending(Throwable cause) {
        super("Server Cleanup Is Pending. Reopen Remotely To Retry.", cause);
    }
}
