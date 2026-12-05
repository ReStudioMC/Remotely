package redxax.oxy.remotely.ui.settings.data;

import restudio.rebase.resource.ServerImportSource.SourceSelection;
import restudio.rescreen.platform.Async;

import java.util.List;

public interface ServerSettingsDocumentStore {
    Async<Document> read(String relativePath);

    Async<Void> write(String relativePath, String content);

    default boolean editable(String relativePath) { return true; }

    default Async<List<Entry>> list(String relativePath) {
        return Async.completed(List.of());
    }

    static ServerSettingsDocumentStore forImport(SourceSelection source) {
        return new ServerSettingsDocumentStore() {
            @Override
            public Async<Document> read(String relativePath) {
                return source.readDocument(relativePath).thenApply(content -> content == null
                        ? Document.missing() : new Document(true, content));
            }

            @Override
            public Async<Void> write(String relativePath, String content) {
                return Async.failed(new IllegalStateException("Imported Settings Must Be Included In Creation"));
            }
        };
    }

    record Entry(String name, boolean directory) {
        public Entry {
            name = name == null ? "" : name;
        }
    }

    record Document(boolean exists, String content) {
        public Document {
            content = content == null ? "" : content;
        }

        public static Document missing() {
            return new Document(false, "");
        }
    }
}
