package redxax.oxy.remotely.servercontroller;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import restudio.rebase.collaboration.CollaborationAccess.Grant;
import restudio.rebase.controller.ControllerBinding;
import restudio.rescreen.platform.Async;

import java.util.List;
import java.util.function.Consumer;

public interface PlayerControllerSession extends AutoCloseable {
    List<String> RESOURCE_READ = List.of("controller.workspace", "content.catalog", "content.inventory", "content.icon", "content.groups");
    List<String> RESOURCE_INSTALL = List.of("content.install", "controller.receipt");

    Grant grant();
    ControllerBinding binding();
    boolean active();
    boolean available(String action);
    Async<JsonObject> invoke(String action, String path, JsonObject arguments);
    Async<JsonElement> invokeController(String operation, JsonElement input);
    AutoCloseable observeConsole(Consumer<String> output, Consumer<Throwable> failure);
    @Override void close();
}
