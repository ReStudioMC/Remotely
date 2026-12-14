package redxax.oxy.remotely.network;

public enum NetworkBackendForwardingAdapter {
    PAPER,
    FABRIC_PROXY_LITE,
    PROXY_COMPATIBLE_FORGE,
    UNSUPPORTED,
    PICOLIMBO,
    NANOLIMBO,
    LOOHP_LIMBO,
    OTHER_LIMBO;

    public boolean isLimbo() {
        return this == PICOLIMBO || this == NANOLIMBO || this == LOOHP_LIMBO || this == OTHER_LIMBO;
    }
}
