package redxax.oxy.remotely.ui.settings.controllers;

import restudio.rebase.reproxy.ReProxyModels.AddressSpec;
import restudio.rebase.reproxy.ReProxyModels.Suffix;
import restudio.rescreen.platform.Async;

import java.util.List;

public interface ReProxyAddresses {
    record Choice(String id, String host, String state, boolean blocked, boolean live) {
    }

    Async<Void> refresh();

    List<Choice> choices();

    String current();

    List<Suffix> domains();

    Async<Void> use(String addressId, boolean start);

    Async<Void> create(AddressSpec address, boolean start);

    String message(Throwable failure);

    String kind();

    boolean loaded();

    default void close() {
    }
}
