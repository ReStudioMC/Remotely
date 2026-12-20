package redxax.oxy.remotely.flow.ui;

import redxax.oxy.remotely.util.BrowserSafeState;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.CoreGraphEditorSession;
import redxax.oxy.remotely.data.flow.CoreGraphUiProjection;
import redxax.oxy.remotely.data.flow.CoreGraphAuthoringAdapter;
import redxax.oxy.remotely.data.flow.CustomContentCoreEditor;
import redxax.oxy.remotely.data.flow.DesignerSaveNotifications;
import redxax.oxy.remotely.data.flow.ReSyncCatalogPublicationProjection;
import redxax.oxy.remotely.data.flow.ReSyncGenericDescriptorProjection;
import redxax.oxy.remotely.data.flow.ReSyncResourceRevisionReconciler;
import redxax.oxy.remotely.data.flow.ReSyncResourceType;
import redxax.oxy.remotely.data.flow.OptionCatalogCache;
import redxax.oxy.remotely.data.flow.OptionCatalogItem;
import redxax.oxy.remotely.data.flow.OptionCatalogLoader;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.flow.data.CustomAbilityBinding;
import redxax.oxy.remotely.flow.data.CustomContentDefinition;
import redxax.oxy.remotely.flow.data.CustomContentGraphAdapter;
import redxax.oxy.remotely.flow.data.FlowConnection;
import redxax.oxy.remotely.flow.data.FlowGraph;
import redxax.oxy.remotely.flow.data.FlowNode;
import redxax.oxy.remotely.flow.ui.studio.ReSyncStudioPanelState;
import redxax.oxy.remotely.flow.ui.studio.StudioPanel;
import redxax.oxy.remotely.flow.ui.studio.StudioSelectorView;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;
import restudio.rebase.ui.widgets.editor.CodeEditorWidget;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.platform.input.ReTextInputEvent;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.rescreen.PanelContent;
import restudio.rescreen.ui.rescreen.PanelSection;
import restudio.rescreen.ui.rescreen.SidePanel;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.ContextMenuWidget;
import restudio.rescreen.ui.widgets.DoubleSliderWidget;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.ItemSelectorWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.RowWidget;
import restudio.rescreen.ui.widgets.TitledRowWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.ui.widgets.ToggleWidget;
import restudio.rescreen.util.Notification;
import restudio.resync.flow.workspace.WorkspacePatch;
import restudio.resync.flow.cache.CatalogAuthoringPublication;
import restudio.resync.flow.cache.CatalogCachePublication;
import restudio.resync.flow.cache.CatalogCacheState;
import restudio.resync.flow.graph.GraphDocument;
import restudio.resync.flow.graph.GraphNode;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.NodeInstanceId;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.identity.ServerResourceLocator;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import java.util.function.Function;
import java.util.function.Supplier;

public class ContentDesignerScreen extends GraphEditorScreen implements StudioSelectorView {
    private static final Gson COLLABORATION_GSON = new Gson();
    private static final double DEFAULT_CHANCE = 100.0;
    private String contentId;
    private final FlowManager flowManager;
    private CoreGraphEditorSession contentCoreSession;
    private CustomContentDefinition contentCoreAuthority;
    private FlowManager.CustomContentAuthority contentAuthorityToken;
    private CatalogAuthoringPublication contentCorePublication;
    private CatalogAuthoringPublication contentObservedPublication;
    private long contentObservedGeneration = -1L;
    private ReSyncResourceRevisionReconciler.Stamp contentObservedStamp;
    private boolean contentCorePreparationPending;
    private boolean contentCoreClosed;
    private long contentCoreGeneration;
    private String contentCoreIssue = "Editor Loading";
    private ContentSave pendingContentSave;
    private final Queue<Runnable> contentCoreCompletions = BrowserSafeState.queue();
    private final boolean quickEditMode;
    private final String quickEditSessionId;
    private final List<CustomAbilityBinding> quickEditOriginalAbilities;
    private final Map<String, Object> quickEditOriginalComponents;
    private final ReSyncStudioPanelState panelState = new ReSyncStudioPanelState();
    private volatile ContentPanelSnapshot contentPanelSnapshot;
    private volatile AttributeProjection contentAttributeProjection;
    private StudioPanel contentStudioPanel;
    private SidePanel contentPanel;
    private String selectedBranch = "";
    private String eventRowsType = "";
    private final Map<String, EventRow> eventRows = new LinkedHashMap<>();
    private TitledRowWidget handRow;
    private TitledRowWidget targetRow;
    private final Map<String, ToggleWidget> componentToggles = new HashMap<>();
    private AnimatedButton componentAction;
    private Map<String, Consumer<Object>> contentCollaborationBindings = new LinkedHashMap<>();
    private Map<String, Widget> contentBindingWidgets = new LinkedHashMap<>();
    private boolean syncingContentPanel;
    private Map<String, DropDownWidget<String>> contentDropdowns = new LinkedHashMap<>();
    private long contentPanelRequestVersion;
    private long contentPanelGraphVersion;
    private long contentPanelSnapshotGraphVersion = -1L;
    private volatile long contentPanelCatalogVersion;
    private long contentPanelValidationVersion;
    private String contentPanelKey = "";
    private boolean contentPanelRefreshPending;
    private boolean contentPanelPreparationPending;
    private final Set<String> editedAttributeComponents = new LinkedHashSet<>();
    private PanelSection componentErrors;
    private List<Map<String, Object>> attributeValidationErrors = List.of();
    private static final String ATTRIBUTE_SCHEMA_SOURCE = "server:minecraft:item_attribute_schema";
    private static final OptionCatalogLoader.Profile CONTENT_CATALOGS = OptionCatalogLoader.profile(
        "server:minecraft:material", "server:minecraft:world", "server:custom_content:provider",
        "server:minecraft:block");
    private static final Set<String> CONTENT_PANEL_CATALOG_SOURCES = Set.of(
        "server:minecraft:attribute", "server:minecraft:material", "server:minecraft:world",
        "server:custom_content:asset", "server:custom_content:provider");
    private static final Set<String> STUDIO_ROOT_INPUTS = Set.of(
        "content_id",
        "name",
        "material",
        "provider",
        "external_id",
        "custom_model_data",
        "components",
        "lore",
        "tags",
        "enabled",
        "priority",
        "cooldown_scope",
        "cooldown_ticks",
        "permission",
        "cancel_event",
        "consume_event",
        "require_sneaking",
        "require_on_ground",
        "hand_filter",
        "target_filter",
        "allowed_worlds",
        "denied_worlds",
        "chance_percent",
        "max_activations_per_tick",
        CustomContentGraphAdapter.FLOW_BRANCHES_KEY
    );

    private record ContentPanelSnapshot(CustomContentDefinition definition, String type, String key,
                                        long generation, long mutationVersion, long requestVersion, long catalogVersion,
                                        long validationVersion, long graphVersion, List<String> branches, Map<String, Integer> actionCounts,
                                        List<String> providers, AttributeProjection attributeProjection) {
    }

    private record ContentSave(GraphDocument document, DesignerSaveNotifications.SaveTicket ticket, boolean acknowledged) {
    }

    private record ContentPreparation(long generation, long cacheGeneration, CoreGraphEditorSession previous,
                                      GraphDocument previousGraph, FlowManager.CustomContentAuthority authority,
                                      ReSyncResourceRevisionReconciler.Stamp stamp,
                                      CustomContentDefinition definition, CatalogAuthoringPublication publication,
                                      CoreGraphEditorSession session, ContentSave submitted, String issue) {
    }

    private record AttributeProjection(String material, String schemaSource, Map<String, Object> components) {
        private AttributeProjection {
            components = freezeProjectionMap(components);
        }

        private AttributeProjection withComponents(Map<String, Object> nextComponents) {
            return new AttributeProjection(material, schemaSource, nextComponents);
        }
    }

    private static Map<String, Object> freezeProjectionMap(Map<String, Object> values) {
        if (values == null || values.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            if (entry.getKey() != null) {
                copy.put(entry.getKey(), freezeProjectionValue(entry.getValue()));
            }
        }
        return Collections.unmodifiableMap(copy);
    }

    private static Object freezeProjectionValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null) {
                    copy.put(entry.getKey().toString(), freezeProjectionValue(entry.getValue()));
                }
            }
            return Collections.unmodifiableMap(copy);
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(freezeProjectionValue(item));
            }
            return Collections.unmodifiableList(copy);
        }
        return value;
    }

    public ContentDesignerScreen(String serverId, ClientServerView server, String flowId, Screen parent) {
        this(serverId, loadGraph(serverId, flowId), flowId, parent, false, "");
    }

    public ContentDesignerScreen(String serverId, FlowGraph graph, Screen parent) {
        this(serverId, graph, graph != null ? graph.getId() : "", parent, false, "");
    }

    private ContentDesignerScreen(String serverId, FlowGraph graph, String flowId, Screen parent, boolean quickEditMode, String quickEditSessionId) {
        this(serverId, graph, flowId, parent, quickEditMode, quickEditSessionId, List.of(), Map.of());
    }

    private ContentDesignerScreen(String serverId, FlowGraph graph, String flowId, Screen parent, boolean quickEditMode, String quickEditSessionId, List<CustomAbilityBinding> quickEditOriginalAbilities, Map<String, Object> quickEditOriginalComponents) {
        super(graph, serverId, parent);
        this.contentId = initialContentId(graph, flowId);
        this.quickEditMode = quickEditMode;
        identifyGraphViewport(ReSyncResourceType.CUSTOM_CONTENT.typeId(), this.contentId);
        this.quickEditSessionId = quickEditSessionId != null ? quickEditSessionId : "";
        this.quickEditOriginalAbilities = quickEditOriginalAbilities != null ? new ArrayList<>(quickEditOriginalAbilities) : List.of();
        this.quickEditOriginalComponents = quickEditOriginalComponents != null ? new LinkedHashMap<>(quickEditOriginalComponents) : Map.of();
        FlowManager manager = RemotelyClient.INSTANCE != null ? RemotelyClient.INSTANCE.getFlowManager() : null;
        this.flowManager = manager != null ? manager : FlowManager.getInstance();
        setCoreGraphSaveHandler(this::saveContentCore);
    }

    @Override
    protected boolean ownsCoreGraphSession(CoreGraphEditorSession session) {
        return !contentCoreClosed && session != null && session == contentCoreSession;
    }

    @Override
    protected boolean ownsCoreNodeFields(GraphNode node, ReSyncGenericDescriptorProjection.Projection descriptor) {
        ReSyncFlowClient client = typedCatalogClient();
        ReSyncCatalogPublicationProjection.Snapshot catalog = client != null ? client.catalogPublicationProjection().active().orElse(null) : null;
        CatalogCachePublication.Entry entry = node != null && catalog != null ? catalog.entries().get(node.definition()) : null;
        return node != null && descriptor != null && ownsCoreGraphSession(contentCoreSession)
            && entry != null && !entry.tombstone() && !entry.opaque() && entry.state() == CatalogCacheState.ACTIVE
            && "restudio.resync".equals(node.definition().owner().canonicalText())
            && CustomContentGraphAdapter.typeFromNode(node.definition().id().canonicalText()) != null
            && descriptor.definitionKey().equals(node.definition())
            && (descriptor.status() == ReSyncGenericDescriptorProjection.Status.ACTIVE
                || descriptor.status() == ReSyncGenericDescriptorProjection.Status.READ_ONLY)
            && descriptor.fields().stream().allMatch(field -> field.editable() || ownedContentField(descriptor, field));
    }

    private static boolean ownedContentField(ReSyncGenericDescriptorProjection.Projection descriptor,
                                              ReSyncGenericDescriptorProjection.Field field) {
        if (!field.id().startsWith("pin:") || field.typeExpression().isBlank()) return false;
        String id = field.id().substring("pin:".length());
        return STUDIO_ROOT_INPUTS.contains(id) && descriptor.pin(id, true).isPresent()
            && Set.of("The descriptor does not declare a supported editor capability.",
                "The editor capability is not supported by this client.",
                "The declared input widget is not supported by this client.").contains(field.reason());
    }

    private void prepareContentCoreSession(boolean force) {
        if (contentCoreClosed || contentCorePreparationPending || flowManager == null || contentId == null || contentId.isBlank()) {
            return;
        }
        ReSyncFlowClient client = typedCatalogClient();
        CatalogAuthoringPublication publication = client != null ? client.activeCatalogAuthoringPublication().orElse(null) : null;
        ReSyncCatalogPublicationProjection.Snapshot catalog = client != null ? client.catalogPublicationProjection().active().orElse(null) : null;
        if (publication == null || catalog == null) {
            if (client != null && (client.catalogAuthority() == ReSyncFlowClient.CatalogAuthority.TYPED_RECONCILIATION
                || client.catalogAuthority() == ReSyncFlowClient.CatalogAuthority.UNAVAILABLE)) {
                contentCoreIssue = "Catalog Is Still Loading";
            }
            return;
        }
        long cacheGeneration = quickEditMode ? 0L : flowManager.getCustomContentRevision(serverId, contentId);
        ReSyncResourceRevisionReconciler.Stamp stamp = quickEditMode ? null : flowManager.customContentStamp(serverId, contentId);
        if (!force && contentObservedGeneration == cacheGeneration && contentObservedPublication == publication
            && Objects.equals(stamp, contentObservedStamp)) {
            return;
        }
        if (contentCoreSession != null && hasPendingCoreMutation(contentCoreSession)) {
            return;
        }
        long generation = ++contentCoreGeneration;
        CoreGraphEditorSession previous = contentCoreSession;
        GraphDocument previousGraph = previous != null ? previous.graphDocument() : null;
        GraphDocument previousBaseline = previous != null ? previous.baselineGraphDocument() : null;
        CustomContentDefinition quickDefinition = quickEditMode ? contentCoreAuthority : null;
        ContentSave submitted = pendingContentSave;
        contentCorePreparationPending = true;
        if (quickEditMode && quickDefinition == null) {
            boolean accepted = submitFrozenWorkspaceGraph(frozen -> {
                buildContentCorePreparation(generation, cacheGeneration, previous, previousGraph, previousBaseline,
                    publication, catalog, submitted, CustomContentGraphAdapter.toDefinition(frozen));
                return true;
            }, completed -> {
                if (!completed && generation == contentCoreGeneration) contentCorePreparationPending = false;
            });
            if (!accepted) contentCorePreparationPending = false;
            return;
        }
        if (!submitLifecycleTask(() -> buildContentCorePreparation(generation, cacheGeneration, previous, previousGraph,
            previousBaseline, publication, catalog, submitted, quickDefinition))) {
            contentCorePreparationPending = false;
        }
    }

    private void buildContentCorePreparation(long generation, long cacheGeneration, CoreGraphEditorSession previous,
                                             GraphDocument previousGraph, GraphDocument previousBaseline,
                                             CatalogAuthoringPublication publication, ReSyncCatalogPublicationProjection.Snapshot catalog,
                                             ContentSave submitted, CustomContentDefinition quickDefinition) {
        FlowManager.CustomContentAuthority authority = null;
        ReSyncResourceRevisionReconciler.Stamp observedStamp = quickEditMode ? null : flowManager.customContentStamp(serverId, contentId);
        CustomContentDefinition definition = quickDefinition;
        CoreGraphEditorSession prepared = null;
        String issue = "";
        try {
            authority = quickEditMode ? null : flowManager.customContentAuthority(serverId, contentId);
            if (!quickEditMode && authority == null) {
                ReSyncResourceRevisionReconciler.Stamp stamp = flowManager.customContentStamp(serverId, contentId);
                throw new IllegalStateException(stamp != null && stamp.deleted() ? "Content Was Deleted" : "Content Is Still Loading");
            }
            definition = quickEditMode ? quickDefinition : authority.materialize();
            ServerResourceLocator resource = new ServerResourceLocator(catalog.publication().key().serverId(),
                ContractRef.of(OwnerId.of("restudio.resync"), ResourceTypeId.of(ReSyncResourceType.CUSTOM_CONTENT.typeId())), contentId);
            prepared = CustomContentCoreEditor.prepare(definition, resource, authority != null ? authority.result().revision() : 0L,
                publication, catalog.entries().values());
            if (previousGraph != null) {
                GraphDocument saved = submitted != null && authority != null
                    && acknowledgedContentSave(submitted, authority)
                    ? submitted.document() : null;
                CustomContentCoreEditor.rebase(prepared, previousBaseline, previousGraph, saved);
            }
        } catch (RuntimeException exception) {
            issue = exception.getMessage() == null ? "Content Editor Unavailable" : exception.getMessage();
        }
        ContentPreparation result = new ContentPreparation(generation, cacheGeneration, previous, previousGraph, authority,
            authority != null ? ReSyncResourceRevisionReconciler.Stamp.from(authority.result()) : observedStamp,
            definition, publication, prepared, submitted, issue);
        contentCoreCompletions.add(() -> applyContentCorePreparation(result));
    }

    private void applyContentCorePreparation(ContentPreparation result) {
        if (contentCoreClosed || result.generation() != contentCoreGeneration) {
            return;
        }
        contentCorePreparationPending = false;
        ReSyncFlowClient client = typedCatalogClient();
        if (client == null || client.activeCatalogAuthoringPublication().orElse(null) != result.publication()
            || result.submitted() != pendingContentSave
            || result.previous() != contentCoreSession
            || result.previous() != null && (result.previousGraph() != result.previous().graphDocument()
                || hasPendingCoreMutation(result.previous()))
            || result.authority() != null && !flowManager.isCurrentCustomContentAuthority(result.authority())) {
            return;
        }
        contentObservedGeneration = result.cacheGeneration();
        contentObservedPublication = result.publication();
        contentObservedStamp = result.stamp();
        if (!result.issue().isBlank()) {
            contentCoreIssue = result.issue();
            return;
        }
        boolean sameAuthority = contentCoreSession != null && contentCorePublication == result.publication()
            && (quickEditMode || contentAuthorityToken != null && result.authority() != null
                && contentAuthorityToken.result().revision() == result.authority().result().revision()
                && Objects.equals(contentAuthorityToken.result().payloadHash(), result.authority().result().payloadHash()));
        contentCoreIssue = "";
        contentCoreAuthority = result.definition();
        contentAuthorityToken = result.authority();
        contentCorePublication = result.publication();
        boolean saved = pendingContentSave != null && result.authority() != null
            && acknowledgedContentSave(pendingContentSave, result.authority());
        if (saved) pendingContentSave = null;
        if (!sameAuthority) {
            contentCoreSession = result.session();
            setCoreGraphEditorSession(contentCoreSession);
            contentPanelKey = "";
            contentPanelRefreshPending = true;
        }
        if (saved) validateSavedGraph(contentCoreSession);
    }

    private static boolean acknowledgedContentSave(ContentSave save, FlowManager.CustomContentAuthority authority) {
        return Objects.equals(save.ticket().mutationId(), authority.result().mutationId())
            || save.acknowledged() && authority.result().revision() > save.document().revision();
    }

    @Override
    protected Supplier<Map<String, Object>> graphValidationPayload(CoreGraphUiProjection.EditorSnapshot snapshot,
                                                                    ReSyncFlowClient client, long baseline, UUID mutation) {
        CoreGraphEditorSession session = snapshot.owner();
        FlowManager.CustomContentAuthority authority = contentAuthorityToken;
        CatalogAuthoringPublication publication = contentCorePublication;
        ReSyncCatalogPublicationProjection.Snapshot catalog = client.catalogPublicationProjection().active().orElse(null);
        if (!ownsCoreGraphSession(session) || quickEditMode || authority == null || authority.source() != client
            || authority.result().revision() != baseline || publication == null || catalog == null || !contentCoreIssue.isBlank()) return null;
        CustomContentDefinition acknowledged = contentCoreAuthority;
        boolean dirty = session.dirty();
        return () -> {
            CustomContentDefinition draft = null;
            if (dirty) {
                CoreGraphEditorSession frozen = new CoreGraphEditorSession(snapshot.document(), session.activeAuthoringChecksum(),
                    session.authoringCapabilities(), session.editCapabilities());
                draft = CustomContentCoreEditor.materialize(frozen, acknowledged, publication, catalog.entries().values());
            }
            if (!flowManager.isCurrentCustomContentAuthority(authority) || client.activeCatalogAuthoringPublication().orElse(null) != publication
                || client.catalogPublicationProjection().active().orElse(null) != catalog) {
                throw new IllegalStateException("Content Changed Before Validation");
            }
            return authority.authoringPayload(draft);
        };
    }

    private boolean saveContentCore(CoreGraphEditorSession session, DesignerSaveNotifications.SaveTicket ticket) {
        ReSyncFlowClient client = typedCatalogClient();
        CatalogAuthoringPublication publication = client != null ? client.activeCatalogAuthoringPublication().orElse(null) : null;
        ReSyncCatalogPublicationProjection.Snapshot catalog = client != null ? client.catalogPublicationProjection().active().orElse(null) : null;
        if (!ownsCoreGraphSession(session) || quickEditMode || contentAuthorityToken == null || !contentCoreIssue.isBlank()
            || pendingContentSave != null || publication == null || catalog == null || publication != contentCorePublication) {
            return false;
        }
        GraphDocument document = session.graphDocument();
        CustomContentDefinition definition = contentCoreAuthority;
        FlowManager.CustomContentAuthority expected = contentAuthorityToken;
        ContentSave save = new ContentSave(document, ticket, false);
        pendingContentSave = save;
        ticket.whenFinished((saved, current) -> contentCoreCompletions.add(() -> {
            if (!contentCoreClosed) {
                if (pendingContentSave == save) {
                    pendingContentSave = saved ? new ContentSave(document, ticket, true) : null;
                }
                contentObservedGeneration = -1L;
                prepareContentCoreSession(true);
            }
        }));
        boolean accepted = submitLifecycleTask(() -> {
            try {
                CoreGraphEditorSession frozen = new CoreGraphEditorSession(document, session.activeAuthoringChecksum(),
                    session.authoringCapabilities(), session.editCapabilities());
                CustomContentDefinition content = CustomContentCoreEditor.materialize(frozen, definition, publication, catalog.entries().values());
                if (client.activeCatalogAuthoringPublication().orElse(null) != publication
                    || client.catalogPublicationProjection().active().orElse(null) != catalog) {
                    DesignerSaveNotifications.failExact(ticket, "Content Catalog Changed Before Save");
                    return;
                }
                if (!flowManager.saveCustomContent(serverId, content, ticket, expected)) {
                    DesignerSaveNotifications.failExact(ticket, "Content Save Rejected");
                }
            } catch (RuntimeException | Error exception) {
                ReLog.logger(LogTypes.FLOW).source(LogSource.server(serverId, serverId))
                    .component(ContentDesignerScreen.class).operation("Content Save").error(String.valueOf(exception));
                DesignerSaveNotifications.failExact(ticket, "Content Could Not Save. Reopen The Editor And Try Again", exception);
            }
        });
        if (!accepted) {
            if (pendingContentSave == save) pendingContentSave = null;
            DesignerSaveNotifications.failExact(ticket, "Content Save Busy");
        }
        return accepted;
    }

    private boolean submitContentGraph(Function<FlowGraph, Boolean> action, Consumer<Boolean> completion) {
        return submitContentGraph(action, completion, true);
    }

    private boolean submitContentGraph(Function<FlowGraph, Boolean> action, Consumer<Boolean> completion, boolean requireCurrent) {
        CoreGraphEditorSession session = contentCoreSession;
        if (session == null) {
            return submitFrozenWorkspaceGraph(action, completion);
        }
        if (hasPendingCoreMutation(session)) {
            return false;
        }
        CoreGraphUiProjection.EditorSnapshot snapshot = CoreGraphUiProjection.EditorSnapshot.capture(session);
        long generation = contentCoreGeneration;
        return submitLifecycleTask(() -> {
            boolean applied;
            try {
                CoreGraphUiProjection.ProjectionResult projection = new CoreGraphUiProjection().projectEditorSnapshot(snapshot);
                applied = projection.complete() && Boolean.TRUE.equals(action.apply(projection.graph()));
            } catch (RuntimeException | Error exception) {
                applied = false;
            }
            boolean result = applied;
            contentCoreCompletions.add(() -> {
                if (!contentCoreClosed && (!requireCurrent || generation == contentCoreGeneration)) {
                    completion.accept(result && (!requireCurrent || snapshot.currentFor(contentCoreSession)));
                }
            });
        });
    }

    @Override
    protected void synchronizeCoreWorkspaceMutation() {
        CoreGraphEditorSession session = contentCoreSession;
        FlowNode root = CustomContentGraphAdapter.findStartNode(graph);
        String rootId = contentRootNodeId(graph);
        ReSyncFlowClient client = typedCatalogClient();
        ReSyncCatalogPublicationProjection.Snapshot catalog = client != null ? client.catalogPublicationProjection().active().orElse(null) : null;
        if (session == null || root == null || rootId == null || catalog == null) {
            return;
        }
        String type = root.getType();
        Map<String, Object> inputs = freezeProjectionMap(root.getInputValues());
        Map<String, Object> properties = freezeProjectionMap(graph.getContentProperties());
        submitCoreWorkspaceMutation("Content Settings", candidate -> {
            CoreGraphUiProjection.ProjectionResult projected = new CoreGraphUiProjection().projectEditorSession(candidate);
            if (!projected.complete()) return false;
            FlowGraph current = projected.graph();
            FlowNode currentRoot = current.getNodes().get(rootId);
            if (currentRoot == null) return false;
            currentRoot.setInputValues(new LinkedHashMap<>(inputs));
            current.setContentProperties(new LinkedHashMap<>(properties));
            if (!Objects.equals(CustomContentGraphAdapter.typeFromNode(currentRoot.getType()), CustomContentGraphAdapter.typeFromNode(type))) {
                currentRoot.setType(type.contains(":") ? type : "restudio.resync:" + type);
                CoreGraphAuthoringAdapter.Context context = CoreGraphAuthoringAdapter.Context.strict(ReSyncResourceType.CUSTOM_CONTENT,
                    candidate.resource(), candidate.catalogBinding(), candidate.graphDocument().schemaVersion(), catalog.entries().values(),
                    candidate.revision());
                GraphNode replacement = new CoreGraphAuthoringAdapter().createNode(NodeInstanceId.parseCanonicalText(rootId), currentRoot, context);
                List<GraphNode> nodes = candidate.graphDocument().nodes().stream()
                    .map(node -> node.instanceId().canonicalText().equals(rootId) ? replacement : node).toList();
                candidate.setNodes(nodes);
                currentRoot.setVersion(replacement.definitionVersion());
            }
            CoreGraphAuthoringAdapter.Result converted = CustomContentCoreEditor.convert(current, candidate, catalog.entries().values());
            if (!converted.lossless()) return false;
            candidate.replaceGraph(converted.graphDocument());
            return true;
        });
    }

    @Override
    protected void onCoreGraphProjectionPublished(FlowGraph previous, FlowGraph current) {
        contentPanelGraphVersion++;
        contentPanelRefreshPending = true;
    }

    private static String initialContentId(FlowGraph graph, String flowId) {
        String id = "";
        if (graph != null) {
            Object value = CustomContentGraphAdapter.getContentProperty(graph, "content_id", "");
            id = value != null ? String.valueOf(value).trim() : "";
        }
        if (id.isBlank()) {
            id = contentIdFromFlowId(graph != null ? graph.getId() : "");
        }
        if (id.isBlank()) {
            id = contentIdFromFlowId(flowId);
        }
        return id;
    }

    private static String contentIdFromFlowId(String flowId) {
        if (flowId == null || !flowId.startsWith("content.")) {
            return "";
        }
        int separator = flowId.indexOf('.', "content.".length());
        return separator >= 0 && separator + 1 < flowId.length() ? flowId.substring(separator + 1) : "";
    }

    public static ContentDesignerScreen quickEdit(String serverId, String sessionId, CustomContentDefinition definition, Screen parent) {
        return new ContentDesignerScreen(serverId, quickEditGraph(sessionId, definition), quickEditFlowId(sessionId, definition), parent, true, sessionId, definition != null ? definition.getAbilities() : List.of(), definition != null ? definition.getComponents() : Map.of());
    }

    private static FlowGraph loadGraph(String serverId, String flowId) {
        FlowManager manager = RemotelyClient.INSTANCE != null ? RemotelyClient.INSTANCE.getFlowManager() : null;
        if (manager == null) {
            manager = FlowManager.getInstance();
        }
        if (manager == null || serverId == null || flowId == null) {
            return new FlowGraph();
        }
        CustomContentDefinition exact = manager.getCustomContent(serverId, flowId);
        if (exact != null && exact.getGraph() != null) {
            return exact.getGraph();
        }
        CustomContentDefinition content = manager.getCustomContentForServer(serverId).values().stream()
            .filter(candidate -> candidate != null && flowId.equals(candidate.getFlowId()) && candidate.getGraph() != null)
            .filter(candidate -> candidate.getId() == null || !flowId.equalsIgnoreCase(candidate.getId()))
            .findFirst()
            .orElse(null);
        if (content != null) {
            return content.getGraph();
        }
        FlowGraph fallback = new FlowGraph();
        fallback.setId(flowId);
        return fallback;
    }

    private static FlowGraph quickEditGraph(String sessionId, CustomContentDefinition definition) {
        String id = definition != null && definition.getId() != null && !definition.getId().isBlank() ? definition.getId() : "quickedit";
        String name = definition != null && definition.getDisplayName() != null ? definition.getDisplayName() : "";
        String type = normalizedQuickEditType(definition != null ? definition.getType() : "");
        String provider = definition != null && definition.getProvider() != null && !definition.getProvider().isBlank() ? definition.getProvider() : "vanilla";
        FlowGraph graph = CustomContentGraphAdapter.createContentGraph(id, type, name);
        if (definition != null && definition.getGraph() != null && definition.getGraph().getContentProperties() != null) {
            graph.getContentProperties().putAll(definition.getGraph().getContentProperties());
        }
        graph.setId(quickEditFlowId(sessionId, definition));
        CustomContentGraphAdapter.setContentProperty(graph, "name", name);
        CustomContentGraphAdapter.setContentProperty(graph, "provider", provider);
        CustomContentGraphAdapter.setContentProperty(graph, "external_id", definition != null && definition.getExternalId() != null ? definition.getExternalId() : "");
        CustomContentGraphAdapter.setContentProperty(graph, "material", definition != null && definition.getMaterial() != null ? definition.getMaterial() : quickEditDefaultMaterial(type));
        CustomContentGraphAdapter.setContentProperty(graph, "custom_model_data", definition != null && definition.getCustomModelData() != null ? definition.getCustomModelData() : "");
        CustomContentGraphAdapter.setContentProperty(graph, "components", definition != null && definition.getComponents() != null ? new LinkedHashMap<>(definition.getComponents()) : new LinkedHashMap<>());
        CustomContentGraphAdapter.setContentProperty(graph, "lore", definition != null && definition.getLore() != null ? String.join("\n", definition.getLore()) : "");
        CustomContentGraphAdapter.setContentProperty(graph, "tags", definition != null && definition.getTags() != null ? String.join("\n", definition.getTags()) : "");
        if ("armor".equals(type)) {
            CustomContentGraphAdapter.setContentConfiguration(graph, "armor_slot", definition != null && definition.getArmorSlot() != null ? definition.getArmorSlot() : "chest");
        }
        return graph;
    }

    private static String normalizedQuickEditType(String type) {
        String normalized = type != null ? type.toLowerCase(Locale.ROOT) : "";
        return switch (normalized) {
            case "block", "armor", "projectile" -> normalized;
            default -> "item";
        };
    }

    private static String quickEditDefaultMaterial(String type) {
        return switch (type) {
            case "block" -> "STONE";
            case "armor" -> "IRON_CHESTPLATE";
            case "projectile" -> "ARROW";
            default -> "STICK";
        };
    }

    private static String quickEditFlowId(String sessionId, CustomContentDefinition definition) {
        if (definition != null && definition.getFlowId() != null && !definition.getFlowId().isBlank()) {
            return definition.getFlowId();
        }
        return "quickedit." + (sessionId != null && !sessionId.isBlank() ? sessionId : "item");
    }

    private AttributeProjection createAttributeProjection(CustomContentDefinition definition) {
        String material = projectionMaterial(definition.getMaterial());
        String source = attributeSchemaSource(material);
        return new AttributeProjection(material, source, definition.getComponents());
    }

    private AttributeProjection currentAttributeProjection() {
        return contentPanelSnapshot != null ? contentAttributeProjection : null;
    }

    private void updateAttributeProjectionProperty(String key, Object value) {
        AttributeProjection current = contentAttributeProjection;
        if (current == null) return;
        if ("components".equals(key)) {
            contentAttributeProjection = current.withComponents(projectionComponents(value));
        } else if ("material".equals(key)) {
            String material = projectionMaterial(value != null ? value.toString() : "");
            if (!material.equals(current.material())) {
                String source = attributeSchemaSource(material);
                contentAttributeProjection = new AttributeProjection(material, source, current.components());
                requestCatalog(source);
                contentPanelRefreshPending = true;
            }
        }
    }

    private void updateAttributeProjectionWorkspace(Set<String> inputKeys, Set<String> propertyKeys, FlowNode root) {
        if (root.getInputValues() != null) {
            for (String key : inputKeys) updateAttributeProjectionProperty(key, root.getInputValues().get(key));
        }
        if (graph.getContentProperties() != null) {
            for (String key : propertyKeys) updateAttributeProjectionProperty(key, graph.getContentProperties().get(key));
        }
    }

    private Map<String, Object> projectionComponents(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, Object> components = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null) {
                components.put(entry.getKey().toString(), entry.getValue());
            }
        }
        return components;
    }

    private String projectionMaterial(String value) {
        String material = value != null ? value.trim() : "";
        if (material.startsWith("minecraft:")) {
            material = material.substring("minecraft:".length());
        }
        return material.isBlank() ? "STICK" : material.toUpperCase(Locale.ROOT);
    }

    public FlowGraph getContentGraph() {
        return graph;
    }

    @Override
    public String getDesktopAppId() {
        return "content-designer";
    }

    @Override
    public String getDesktopAppTitle() {
        return quickEditMode ? "Quick Edit" : "Content Designer";
    }

    @Override
    public String getDesktopAppIconPath() {
        return "content.png";
    }

    @Override
    public void init() {
        if (widgetCache.size() != graph.getNodes().size()) {
            refreshNodeRegistry();
        }
        super.init();
        if (!CustomContentGraphAdapter.isContentGraph(graph)) {
            close();
            return;
        }
        selectedBranch = firstBranch();
        preloadContentCatalogs();
        preloadAttributeSchema();
        buildContentPanel();
        refreshContentPanel();
    }

    @Override
    protected FlowNodeWidget createNodeWidget(String nodeId, FlowNode node) {
        FlowNodeWidget widget = super.createNodeWidget(nodeId, node);
        if (node != null && nodeId.equals(contentRootNodeId(graph))) {
            widget.configureHiddenInputs(STUDIO_ROOT_INPUTS);
            widget.configureSelectedCoreBranches(CustomContentGraphAdapter.getEnabledTriggerBranches(graph));
        }
        return widget;
    }

    @Override
    public void refreshNodeRegistry() {
        super.refreshNodeRegistry();
    }

    @Override
    protected boolean graphProjectionReady() {
        return (quickEditMode || contentCoreSession != null) && super.graphProjectionReady();
    }

    @Override
    protected void addCustomHeaderButtons() {
    }

    @Override
    protected void createHeaderButtons() {
        super.createHeaderButtons();
    }

    @Override
    public List<AnimatedWidget> getStudioHeaderButtons() {
        return super.getStudioHeaderButtons();
    }

    @Override
    protected boolean shouldCreatePaletteSidePanel() {
        return true;
    }

    @Override
    protected void onOptionCatalogRefreshed() {
        onOptionCatalogRefreshed(null);
    }

    @Override
    protected String workspaceCatalogFence() {
        return super.workspaceCatalogFence() + "|content=" + contentPanelCatalogVersion;
    }

    @Override
    protected void onOptionCatalogRefreshed(String sourceId) {
        super.onOptionCatalogRefreshed(sourceId);
        if (sourceId != null && !contentPanelCatalogSource(sourceId)) {
            return;
        }
        contentPanelCatalogVersion++;
        refreshContentPanel();
        prepareContentCoreSession(false);
    }

    private boolean contentPanelCatalogSource(String sourceId) {
        String source = attributeCatalogSource(sourceId);
        return CONTENT_PANEL_CATALOG_SOURCES.contains(source) || ATTRIBUTE_SCHEMA_SOURCE.equals(source);
    }

    @Override
    protected void prepareOwnerPaint(IDrawContext context, int mouseX, int mouseY, float delta) {
        for (int index = 0; index < 4; index++) {
            Runnable completion = contentCoreCompletions.poll();
            if (completion == null) break;
            completion.run();
        }
        prepareContentCoreSession(false);
        super.prepareOwnerPaint(context, mouseX, mouseY, delta);
        refreshPendingContentPanel();
        prepareStudioPanel(contentStudioPanel, context, mouseX, mouseY, delta);
    }

    @Override
    protected boolean cachesScenePaint() { return false; }

    @Override
    protected void paintScene(IDrawContext context, float delta) {
        super.paintScene(context, delta);
        paintStudioPanel(contentStudioPanel, context, mouseX, mouseY, delta);
    }

    @Override
    protected void paintHints(IDrawContext context) {
        super.paintHints(context);
        renderStudioPanelHints(contentStudioPanel, context);
    }

    @Override
    public void updatePositions() {
        super.updatePositions();
        if (contentStudioPanel != null) {
            contentStudioPanel.layout();
        }
    }

    @Override
    public boolean mouseClicked(ReMouseEvent event) {
        if (routeStudioContextMenuMouseClicked(event) || handleActiveStudioSelectorMouseClicked(event)) {
            return true;
        }
        if (event.button() == ReMouseButton.RIGHT && !isDesignerPanelMouseOver(event.x(), event.y())) {
            return super.mouseClicked(event);
        }
        if (dispatchSidePanelMouseClicked(event, contentPanel)) {
            return true;
        }
        return super.mouseClicked(event);
    }

    private boolean isDesignerPanelMouseOver(double mouseX, double mouseY) {
        return contentPanel != null && contentPanel.isMouseOver(mouseX, mouseY);
    }

    @Override
    public boolean mouseReleased(ReMouseEvent event) {
        if (isConnectionDragging()) {
            return super.mouseReleased(event);
        }
        if (routeStudioContextMenuMouseReleased(event) || handleActiveStudioSelectorMouseReleased(event)) {
            return true;
        }
        if (dispatchSidePanelMouseReleased(event, contentPanel)) {
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean mouseDragged(ReMouseEvent event) {
        if (isConnectionDragging()) {
            return super.mouseDragged(event);
        }
        if (routeStudioContextMenuMouseDragged(event) || handleActiveStudioSelectorMouseDragged(event)) {
            return true;
        }
        if (dispatchSidePanelMouseDragged(event, contentPanel)) {
            return true;
        }
        return super.mouseDragged(event);
    }

    @Override
    public boolean mouseScrolled(ReScrollEvent event) {
        if (isConnectionDragging()) {
            return super.mouseScrolled(event);
        }
        if (handleActiveStudioSelectorMouseScrolled(event)) {
            return true;
        }
        if (dispatchSidePanelMouseScrolled(event, contentPanel)) {
            return true;
        }
        return super.mouseScrolled(event);
    }

    @Override
    public boolean keyPressed(ReKeyEvent event) {
        ContextMenuWidget menu = getContextMenu();
        if (menu != null && menu.isOpen()) return Widget.dispatchKeyPressed(menu, event);
        if (handleActiveStudioSelectorKeyPressed(event)) {
            return true;
        }
        if (handleFocusedTextInputKeyPressed(event)) {
            return true;
        }
        if (dispatchSidePanelKeyPressed(event, contentPanel)) {
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public boolean textInput(ReTextInputEvent event) {
        if (handleActiveStudioSelectorTextInput(event)) {
            return true;
        }
        if (handleFocusedTextInputCharTyped(event)) {
            return true;
        }
        if (dispatchSidePanelTextInput(event, contentPanel)) {
            return true;
        }
        return super.textInput(event);
    }

    private boolean handleFocusedTextInputKeyPressed(ReKeyEvent event) {
        Widget focused = getFocusedWidget();
        return focused instanceof TextInputWidget && focused.keyPressed(event.retarget(focused));
    }

    private boolean handleFocusedTextInputCharTyped(ReTextInputEvent event) {
        Widget focused = getFocusedWidget();
        return focused instanceof TextInputWidget && focused.textInput(event.retarget(focused));
    }

    @Override
    protected void onSave() {
        if (contentCoreSession == null || !contentCoreIssue.isBlank()) {
            prepareContentCoreSession(true);
            new Notification.Builder().message(getDesktopAppTitle() + " Unavailable").description(contentCoreIssue.isBlank() ? "The Editor Is Loading. Try Again Shortly" : contentCoreIssue)
                .type(Notification.Type.ERROR).key("content.editor.unavailable").build();
            return;
        }
        if (quickEditMode) {
            applyQuickEdit();
            return;
        }
        if (pendingContentSave != null) {
            new Notification("Content Designer", "Save In Progress", Notification.Type.INFO);
            return;
        }
        super.onSave();
    }

    @Override
    protected SaveTicketIdentity saveTicketIdentity(ReSyncResourceType materializationType, FlowGraph target,
                                                    String notificationName) {
        String name = notificationName != null && !notificationName.isBlank() ? notificationName : contentId;
        return new SaveTicketIdentity(ReSyncResourceType.CUSTOM_CONTENT, contentId, name);
    }

    private void applyQuickEdit() {
        if (quickEditSessionId.isBlank()) {
            new Notification("Quick Edit Failed", "The Changes Could Not Be Applied. Reopen Quick Edit And Try Again", Notification.Type.ERROR);
            return;
        }
        Set<String> editedComponents = Set.copyOf(editedAttributeComponents);
        boolean submitted = submitContentGraph(frozenGraph -> {
            CustomContentDefinition definition = CustomContentGraphAdapter.toDefinition(frozenGraph);
            if (definition == null) {
                return false;
            }
            if ((definition.getAbilities() == null || definition.getAbilities().isEmpty()) && !quickEditOriginalAbilities.isEmpty()) {
                definition.setAbilities(new ArrayList<>(quickEditOriginalAbilities));
            }
            definition.setComponents(persistedQuickEditComponents(definition.getComponents(), editedComponents));
            definition.setGraph(null);
            flowManager.applyQuickEdit(serverId, quickEditSessionId, definition);
            return true;
        }, applied -> new Notification(applied ? "Quick Edit" : "Quick Edit Failed", applied ? "Applying" : "Apply Failed",
            applied ? Notification.Type.INFO : Notification.Type.ERROR), false);
        if (!submitted) {
            new Notification("Quick Edit Failed", "The Changes Could Not Be Applied. Reopen Quick Edit And Try Again", Notification.Type.ERROR);
        }
    }

    private Map<String, Object> persistedQuickEditComponents(Map<String, Object> components, Set<String> editedComponents) {
        Map<String, Object> normalized = normalizeAttributeComponents(components);
        Map<String, Object> persisted = new LinkedHashMap<>();
        for (String id : editedComponents) {
            if (normalized.containsKey(id)) {
                persisted.put(id, copyAttributeValue(normalized.get(id)));
            } else if (quickEditOriginalComponents.containsKey(id)) {
                persisted.put(id, null);
            }
        }
        return persisted;
    }

    @Override
    public void close() {
        contentCoreClosed = true;
        contentCoreGeneration++;
        contentCoreCompletions.clear();
        contentPanelRequestVersion++;
        contentPanelRefreshPending = false;
        contentPanelPreparationPending = false;
        closeStudioSelector();
        closeItemComponentEditor();
        contentPanelSnapshot = null;
        contentAttributeProjection = null;
        super.close();
    }

    @Override
    public void removed() {
        contentCoreClosed = true;
        contentCoreGeneration++;
        contentCoreCompletions.clear();
        contentPanelRequestVersion++;
        contentPanelRefreshPending = false;
        contentPanelPreparationPending = false;
        closeStudioSelector();
        dismissStudioWorkspace();
        contentPanelSnapshot = null;
        contentAttributeProjection = null;
        super.removed();
    }

    private void buildContentPanel() {
        if (contentStudioPanel != null) return;
        rightPanelSlot();
        contentStudioPanel = rightStudioPanel("contentPanel")
            .collapsible("Content Inspector")
            .show();
        contentPanel = contentStudioPanel.sidePanel();
        contentStudioPanel.padding(panelState.padding());
        contentStudioPanel.loading("Loading Content");
        updateContentTitle(textProperty("name"));
    }

    private void updateContentTitle(String name) {
        if (contentStudioPanel != null) {
            titleStudioInspector(contentStudioPanel, name == null || name.isBlank() ? "Content Inspector" : name, getDesktopAppIconPath());
        }
    }

    public static void handleAttributeValidationErrorsForServer(String serverId, List<Map<String, Object>> errors) {
        for (GraphEditorScreen screen : OPEN_SCREENS) {
            if (screen instanceof ContentDesignerScreen contentScreen && serverId != null && serverId.equals(contentScreen.getServerId())) {
                contentScreen.attributeValidationErrors = errors != null ? List.copyOf(errors) : List.of();
                contentScreen.contentPanelValidationVersion++;
                contentScreen.updateComponentErrors();
                contentScreen.refreshContentPanel();
            }
        }
    }

    private void refreshContentPanel() {
        if (contentPanel == null) {
            return;
        }
        if (contentPanelPreparationPending) {
            contentPanelRefreshPending = true;
            return;
        }
        contentPanelRefreshPending = false;
        long generation = workspaceSnapshotGeneration();
        long mutationVersion = workspaceMutationVersion();
        long catalogVersion = contentPanelCatalogVersion;
        long validationVersion = contentPanelValidationVersion;
        long graphVersion = contentPanelGraphVersion;
        if (contentCoreSession == null) {
            ContentPanelSnapshot current = contentPanelSnapshot;
            if (current != null && contentPanelSnapshotGraphVersion == graphVersion
                && current.generation() == generation && current.mutationVersion() == mutationVersion
                && current.catalogVersion() == catalogVersion && current.validationVersion() == validationVersion) {
                return;
            }
        }
        contentPanelPreparationPending = true;
        long requestVersion = ++contentPanelRequestVersion;
        if (contentCoreSession == null) {
            try {
                ContentPanelSnapshot snapshot = createContentPanelSnapshot(graph, generation, mutationVersion, requestVersion,
                    catalogVersion, validationVersion, graphVersion);
                if (snapshot != null) {
                    applyContentPanel(snapshot);
                }
            } finally {
                contentPanelPreparationPending = false;
            }
            return;
        }
        BrowserSafeState.ReferenceValue<ContentPanelSnapshot> prepared = new BrowserSafeState.ReferenceValue<>();
        boolean submitted = submitContentGraph(frozenGraph -> {
            ContentPanelSnapshot snapshot = createContentPanelSnapshot(frozenGraph, generation, mutationVersion, requestVersion,
                catalogVersion, validationVersion, graphVersion);
            prepared.set(snapshot);
            return snapshot != null;
        }, applied -> {
            ContentPanelSnapshot snapshot = prepared.get();
            if (!applied || !OPEN_SCREENS.contains(this) || snapshot == null
                || snapshot.generation() != workspaceSnapshotGeneration()
                || snapshot.requestVersion() != contentPanelRequestVersion
                || snapshot.catalogVersion() != contentPanelCatalogVersion
                || snapshot.validationVersion() != contentPanelValidationVersion
                || snapshot.graphVersion() != contentPanelGraphVersion
                || snapshot.mutationVersion() != workspaceMutationVersion()) {
                contentPanelPreparationPending = false;
                contentPanelRefreshPending = true;
                return;
            }
            try {
                applyContentPanel(snapshot);
            } finally {
                contentPanelPreparationPending = false;
            }
        }, false);
        if (!submitted) {
            contentPanelPreparationPending = false;
            contentPanelRefreshPending = true;
        }
    }

    private ContentPanelSnapshot createContentPanelSnapshot(FlowGraph source, long generation, long mutationVersion,
                                                            long requestVersion, long catalogVersion, long validationVersion,
                                                            long graphVersion) {
        CustomContentDefinition definition = CustomContentGraphAdapter.toDefinition(source);
        String type = CustomContentGraphAdapter.contentType(source);
        if (definition == null || type == null) {
            return null;
        }
        List<String> branches = List.copyOf(CustomContentGraphAdapter.getEnabledTriggerBranches(source));
        Map<String, Integer> actionCounts = branchActionCounts(source);
        String key = panelKey(type, definition.getProvider());
        return new ContentPanelSnapshot(definition, type, key, generation, mutationVersion, requestVersion,
            catalogVersion, validationVersion, graphVersion, branches, actionCounts, providerOptions(),
            createAttributeProjection(definition));
    }

    private static String panelKey(String type, String provider) {
        return type + "\n" + "vanilla".equalsIgnoreCase(provider);
    }

    private void applyContentPanel(ContentPanelSnapshot snapshot) {
        contentAttributeProjection = snapshot.attributeProjection();
        contentPanelSnapshot = snapshot;
        contentPanelSnapshotGraphVersion = snapshot.graphVersion();
        updateContentTitle(snapshot.definition().getDisplayName());
        if (snapshot.key().equals(contentPanelKey)) {
            syncContentPanelValues(snapshot);
            requestContentPanelCatalog();
            return;
        }
        CustomContentDefinition definition = snapshot.definition();
        String type = snapshot.type();
        contentCollaborationBindings = new LinkedHashMap<>();
        contentBindingWidgets = new LinkedHashMap<>();
        contentDropdowns = new LinkedHashMap<>();
        componentToggles.clear();
        int rowWidth = contentRowWidth();
        List<PanelContent.Item> items = new ArrayList<>();
        items.add(entry(dropdownRow("Type", List.of("item", "armor", "block", "projectile"), type, rowWidth, this::setContentType)));
        if ("armor".equals(type)) {
            String armorSlot = definition.getArmorSlot() == null || definition.getArmorSlot().isBlank() ? "chest" : definition.getArmorSlot();
            items.add(entry(dropdownRow("Armor Slot", List.of("head", "chest", "legs", "feet"), armorSlot, rowWidth,
                value -> setContentConfiguration("armor_slot", value))));
        }
        items.add(assetsCategory(snapshot, rowWidth));
        if ("projectile".equals(type)) items.add(projectileCategory(rowWidth));
        items.add(textCategory(definition, rowWidth));
        items.add(behaviorCategory(definition, rowWidth));
        componentErrors = new PanelSection("Component Errors", true);
        componentErrors.setVisible(false);
        items.add(componentErrors);
        items.add(eventsCategory(type, rowWidth));
        items.add(rulesCategory(rowWidth));
        contentStudioPanel.setContent(items);
        contentPanelKey = snapshot.key();
        syncEventRows(snapshot);
        syncComponentControls();
        updateComponentErrors();
        requestContentPanelCatalog();
    }

    private void requestContentPanelCatalog() {
        if (contentAttributeProjection != null) {
            requestCatalog(contentAttributeProjection.schemaSource());
        }
    }

    private static PanelContent.Entry entry(AnimatedWidget widget) {
        ReSyncStudioPanelState.disableEntrance(widget);
        return new PanelContent.Entry(widget);
    }

    private PanelContent.Category projectileCategory(int rowWidth) {
        return new PanelContent.Category("Projectile Behavior", List.of(
            entry(dropdownRow("Projectile", List.of("ARROW", "SPECTRAL_ARROW", "TRIDENT", "SNOWBALL", "EGG", "ENDER_PEARL", "FIREBALL",
                "SMALL_FIREBALL", "DRAGON_FIREBALL", "WITHER_SKULL", "SHULKER_BULLET", "LLAMA_SPIT", "WIND_CHARGE", "BREEZE_WIND_CHARGE"),
                projectileConfigurationText("entity_type", "ARROW"), rowWidth, value -> setProjectileConfiguration("entity_type", value))),
            entry(dropdownRow("Launch Source", List.of("Automatic", "Bow Ammo", "Item Use", "Both"),
                projectileConfigurationText("launch_source", "Automatic"), rowWidth, value -> setProjectileConfiguration("launch_source", value))),
            entry(textRow("Speed", projectileConfigurationText("speed", "2.4"), rowWidth, value -> setProjectileConfiguration("speed", value))),
            entry(textRow("Damage", projectileConfigurationText("damage", "0"), rowWidth, value -> setProjectileConfiguration("damage", value))),
            entry(dropdownRow("Gravity", List.of("Enabled", "Disabled"),
                projectileConfigurationFlag("gravity", true) ? "Enabled" : "Disabled", rowWidth, value -> setProjectileConfiguration("gravity", "Enabled".equals(value)))),
            entry(dropdownRow("Glowing", List.of("Disabled", "Enabled"),
                projectileConfigurationFlag("glowing", false) ? "Enabled" : "Disabled", rowWidth, value -> setProjectileConfiguration("glowing", "Enabled".equals(value)))),
            entry(dropdownRow("Consume Item", List.of("Enabled", "Disabled"),
                projectileConfigurationFlag("consume_item", true) ? "Enabled" : "Disabled", rowWidth, value -> setProjectileConfiguration("consume_item", "Enabled".equals(value)))),
            entry(dropdownRow("Pickup", List.of("Allowed", "Disallowed", "Creative Only"),
                projectileConfigurationText("pickup", "Allowed"), rowWidth, value -> setProjectileConfiguration("pickup", value))),
            entry(textRow("Fire Sound", projectileConfigurationText("fire_sound", ""), rowWidth, value -> setProjectileConfiguration("fire_sound", value))),
            entry(textRow("Hit Sound", projectileConfigurationText("hit_sound", ""), rowWidth, value -> setProjectileConfiguration("hit_sound", value))),
            entry(textRow("Sound Volume", projectileConfigurationText("sound_volume", "1"), rowWidth, value -> setProjectileConfiguration("sound_volume", value))),
            entry(textRow("Sound Pitch", projectileConfigurationText("sound_pitch", "1"), rowWidth, value -> setProjectileConfiguration("sound_pitch", value))),
            entry(dropdownRow("Remove On Hit", List.of("Disabled", "Enabled"),
                projectileConfigurationFlag("remove_on_hit", false) ? "Enabled" : "Disabled", rowWidth, value -> setProjectileConfiguration("remove_on_hit", "Enabled".equals(value))))
        ));
    }

    private PanelContent.Category assetsCategory(ContentPanelSnapshot snapshot, int rowWidth) {
        CustomContentDefinition definition = snapshot.definition();
        List<PanelContent.Entry> entries = new ArrayList<>();
        entries.add(entry(dropdownRow("Provider", snapshot.providers(), definition.getProvider(), rowWidth, value -> {
            setProperty("provider", value);
            refreshNodeRegistry();
            refreshContentPanel();
        })));
        if ("vanilla".equalsIgnoreCase(definition.getProvider())) {
            entries.add(entry(materialRow(definition.getMaterial(), rowWidth, value -> setProperty("material", value.toUpperCase(Locale.ROOT)))));
        } else {
            entries.add(entry(externalAssetRow(definition.getExternalId(), rowWidth)));
        }
        entries.add(entry(textRow("Model", definition.getCustomModelData() == null ? "" : String.valueOf(definition.getCustomModelData()), rowWidth,
            value -> setProperty("custom_model_data", value))));
        return new PanelContent.Category("Asset", entries, true);
    }

    private PanelContent.Category textCategory(CustomContentDefinition definition, int rowWidth) {
        return new PanelContent.Category("Display Text", List.of(
            entry(textRow("Item Name", definition.getDisplayName(), rowWidth, value -> setProperty("name", value))),
            entry(loreRow(definition, rowWidth)),
            entry(textRow("Tags", String.join(", ", definition.getTags() != null ? definition.getTags() : List.of()), rowWidth,
                value -> setProperty("tags", value)))
        ));
    }

    private PanelContent.Category behaviorCategory(CustomContentDefinition definition, int rowWidth) {
        Map<String, Object> components = definition.getComponents() != null ? definition.getComponents() : Map.of();
        componentAction = panelAction("Edit Item Components", rowWidth, this::openItemComponents);
        return new PanelContent.Category("Item Behavior", List.of(
            entry(componentToggleRow("Consumable", "Makes This Item Edible",
                components.containsKey("minecraft:consumable") || components.containsKey("minecraft:food"), rowWidth, this::setConsumableEnabled)),
            entry(componentToggleRow("Glint", "Shows An Enchantment Glint",
                Boolean.TRUE.equals(components.get("minecraft:enchantment_glint_override")), rowWidth, this::setGlintEnabled)),
            entry(componentAction)
        ));
    }

    private AnimatedButton panelAction(String label, int width, Runnable action) {
        return new AnimatedButton.Builder().label(label).size(width, 20).centered(false).entranceAnimation(false).onClick(action).build();
    }

    private PanelContent.Category rulesCategory(int rowWidth) {
        handRow = dropdownRow("Hand", List.of("any", "main hand", "offhand"), textProperty("hand_filter"), rowWidth,
            value -> setProperty("hand_filter", value));
        targetRow = dropdownRow("Target", List.of("any", "player", "living entity", "hostile", "passive"), textProperty("target_filter"), rowWidth,
            value -> setProperty("target_filter", value));
        return new PanelContent.Category("Trigger Rules", List.of(
            entry(chanceRow(rowWidth)),
            entry(textRow("Cooldown", textProperty("cooldown_ticks"), rowWidth, value -> setProperty("cooldown_ticks", parseInt(value)))),
            entry(textRow("Permission", textProperty("permission"), rowWidth, value -> setProperty("permission", value))),
            entry(worldsRow(rowWidth)),
            entry(handRow),
            entry(targetRow),
            entry(eventFlag("Cancel Event", "cancel_event", "Stops The Original Event", rowWidth)),
            entry(eventFlag("Consume Event", "consume_event", "Prevents Other Abilities From Handling The Event", rowWidth))
        ));
    }

    private TitledRowWidget chanceRow(int width) {
        DoubleSliderWidget slider = new DoubleSliderWidget.Builder().size(width, 18)
            .standardDrag(true).fineStep(0.001).entranceAnimation(false).build();
        AnimatedButton reset = panelAction("Reset", 36, null);
        reset.setHint("Reset To 100%");
        Consumer<Object> sync = value -> {
            double chance = chanceValue(value, DEFAULT_CHANCE);
            slider.setValue(Math.clamp(chance / 100.0, 0.0, 1.0));
            slider.setLabel(BigDecimal.valueOf(chance).stripTrailingZeros().toPlainString() + "%");
            reset.setActive(chance != DEFAULT_CHANCE);
        };
        DoubleConsumer change = chance -> {
            sync.accept(chance);
            Object stored = CustomContentGraphAdapter.getContentProperty(graph, "chance_percent", null);
            if (!syncingContentPanel && chance != chanceValue(stored, stored == null ? DEFAULT_CHANCE : Double.NaN)) {
                setProperty("chance_percent", chance);
            }
        };
        slider.onChange = () -> sync.accept(Math.round(slider.getValue() * 1000.0) / 10.0);
        slider.setDragFinishedHandler(committed -> {
            if (committed) change.accept(Math.round(slider.getValue() * 1000.0) / 10.0);
            else sync.accept(CustomContentGraphAdapter.getContentProperty(graph, "chance_percent", null));
        });
        slider.setTextCommitHandler(value -> {
            String text = value.endsWith("%") ? value.substring(0, value.length() - 1).trim() : value;
            double chance = chanceValue(text, Double.NaN);
            if (Double.isFinite(chance)) change.accept(Math.clamp(chance, 0.0, 100.0));
        });
        reset.setAction(() -> change.accept(DEFAULT_CHANCE));
        registerContentBinding("chance_percent", slider, value -> {
            if (!slider.hasCollaborationState()) sync.accept(value);
        });
        sync.accept(CustomContentGraphAdapter.getContentProperty(graph, "chance_percent", null));
        RowWidget controls = new RowWidget.Builder().size(width, 20).padding(3).addWidget(slider, reset).build();
        controls.setFixedWidth(reset, () -> 36);
        TitledRowWidget row = PanelContent.row("Chance", contentPanelDescription("Chance"), width, 36, controls);
        ReSyncStudioPanelState.identify(row, "content-field:chance_percent");
        return row;
    }

    private static double chanceValue(Object value, double fallback) {
        if (value == null) return fallback;
        try {
            double chance = value instanceof Number number ? number.doubleValue() : Double.parseDouble(value.toString().trim());
            return Double.isFinite(chance) ? chance : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private TitledRowWidget worldsRow(int width) {
        TextInputWidget worlds = new TextInputWidget.Builder().text(textProperty("allowed_worlds"))
            .placeholder("Any World").size(width, 18).entranceAnimation(false)
            .onChange(value -> {
                if (!syncingContentPanel) setProperty("allowed_worlds", value);
            }).build();
        registerContentBinding("allowed_worlds", worlds, value -> worlds.setText(value == null ? "" : value.toString()));
        AnimatedButton choose = panelAction("Choose", 44, () -> chooseWorlds(worlds));
        choose.setHint("Choose A World");
        RowWidget controls = new RowWidget.Builder().size(width, 20).padding(3).addWidget(worlds, choose).build();
        controls.setFixedWidth(choose, () -> 44);
        TitledRowWidget row = PanelContent.row("Worlds", contentPanelDescription("Worlds"), width, 36, controls);
        ReSyncStudioPanelState.identify(row, "content-field:allowed_worlds");
        return row;
    }

    private PanelContent.Category eventsCategory(String type, int width) {
        if (!eventRowsType.equals(type)) {
            eventRowsType = type;
            eventRows.clear();
            for (CustomContentGraphAdapter.TriggerDescriptor trigger : CustomContentGraphAdapter.triggersForType(type)) {
                eventRows.put(trigger.pin(), new EventRow(trigger.pin(), width));
            }
        }
        List<PanelContent.Entry> entries = eventRows.values().stream().map(ContentDesignerScreen::entry).toList();
        return new PanelContent.Category("Events", entries);
    }

    private final class EventRow extends MountableButtonWidget {
        private final String pin;
        private final ToggleWidget enabledToggle;

        EventRow(String pin, int width) {
            super(eventTitle(pin), "", "", List.of(), null);
            entrySurface = true;
            this.pin = pin;
            enabledToggle = new ToggleWidget.Builder().size(34, 18).entranceAnimation(false)
                .onChange(enabled -> setBranchEnabled(pin, enabled)).build();
            addMountedWidget(enabledToggle);
            setOnClick(this::openBranch);
            setSize(width, 28);
            ReSyncStudioPanelState.identify(this, "content:event:" + pin);
        }

        void sync(boolean enabled, int actions) {
            enabledToggle.setValue(enabled);
            enabledToggle.setHint(enabled ? "Disable Event" : "Enable Event");
            setDescription(actions == 1 ? "1 Action" : actions + " Actions");
        }

        private void openBranch() {
            selectedBranch = pin;
            updateEventSelection();
            focusContentBranch(pin);
        }

        @Override
        public boolean keyPressed(ReKeyEvent event) {
            if (isActive() && isVisible() && isFocused() && !event.repeat()) {
                ReKey key = event.key();
                if (getFocusedDescendant() == enabledToggle && (key == ReKey.SPACE || key == ReKey.ENTER || key == ReKey.KP_ENTER)) {
                    enabledToggle.toggle();
                    return event.finish(true);
                }
                if (key == ReKey.ENTER || key == ReKey.KP_ENTER) {
                    openBranch();
                    return event.finish(true);
                }
            }
            return super.keyPressed(event);
        }
    }

    private void syncEventRows(ContentPanelSnapshot snapshot) {
        if (!eventRows.containsKey(selectedBranch)) {
            selectedBranch = snapshot.branches().stream().filter(eventRows::containsKey).findFirst()
                .orElseGet(() -> eventRows.isEmpty() ? "" : eventRows.keySet().iterator().next());
        }
        for (Map.Entry<String, EventRow> entry : eventRows.entrySet()) {
            String pin = entry.getKey();
            entry.getValue().sync(snapshot.branches().contains(pin), snapshot.actionCounts().getOrDefault(pin, 0));
        }
        updateEventSelection();
    }

    private void updateEventSelection() {
        for (Map.Entry<String, EventRow> entry : eventRows.entrySet()) {
            entry.getValue().setSelected(entry.getKey().equals(selectedBranch));
        }
        handRow.setVisible(showsHandFilter(eventRowsType, selectedBranch));
        targetRow.setVisible(showsTargetFilter(selectedBranch));
    }

    private void refreshPendingContentPanel() {
        if (contentPanelRefreshPending && !contentPanelPreparationPending) {
            contentPanelRefreshPending = false;
            refreshContentPanel();
        }
    }

    private void syncContentPanelValues(ContentPanelSnapshot snapshot) {
        CustomContentDefinition definition = snapshot.definition();
        DropDownWidget<String> provider = contentDropdowns.get("provider");
        Widget focused = getFocusedDescendant();
        if (provider != null && provider != focused) {
            List<String> options = normalizedOptions(snapshot.providers(), definition.getProvider());
            String selected = resolveSelectedOption(options, definition.getProvider());
            if (!provider.getItems().equals(options) || !Objects.equals(provider.getSelectedItem(), selected)) {
                syncingContentPanel = true;
                try {
                    provider.setItems(options, selected);
                } finally {
                    syncingContentPanel = false;
                }
            }
        }
        for (Map.Entry<String, Consumer<Object>> entry : contentCollaborationBindings.entrySet()) {
            if (contentBindingWidgets.get(entry.getKey()) != focused) {
                entry.getValue().accept(contentCollaborationValue(entry.getKey()));
            }
        }
        syncComponentControls();
        syncEventRows(snapshot);
    }

    private void syncComponentControls() {
        if (componentAction == null) return;
        AttributeProjection projection = currentAttributeProjection();
        Map<String, Object> components = projection != null ? projection.components() : Map.of();
        componentToggles.get("Consumable").setValue(components.containsKey("minecraft:consumable") || components.containsKey("minecraft:food"));
        componentToggles.get("Glint").setValue(Boolean.TRUE.equals(components.get("minecraft:enchantment_glint_override")));
        int count = components.size();
        componentAction.setHint(count == 1 ? "1 Component" : count + " Components");
    }

    private void updateComponentErrors() {
        if (componentErrors == null) return;
        componentErrors.setVisible(!attributeValidationErrors.isEmpty());
        List<PanelContent.Entry> errors = new ArrayList<>();
        int count = Math.min(4, attributeValidationErrors.size());
        for (int index = 0; index < count; index++) {
            Map<String, Object> error = attributeValidationErrors.get(index);
            AnimatedButton row = panelState.hint(String.valueOf(error.getOrDefault("component", "Component Error")), contentRowWidth());
            row.setHint(String.valueOf(error.getOrDefault("message", "Invalid Component")));
            errors.add(entry(row));
        }
        if (attributeValidationErrors.size() > count) {
            errors.add(entry(panelState.hint((attributeValidationErrors.size() - count) + " More Component Errors", contentRowWidth())));
        }
        componentErrors.setEntries(errors);
    }

    private String projectileConfigurationText(String key, String fallback) {
        Object value = CustomContentGraphAdapter.getContentConfiguration(graph, "projectile." + key, fallback);
        return value != null ? value.toString() : fallback;
    }

    private boolean projectileConfigurationFlag(String key, boolean fallback) {
        Object value = CustomContentGraphAdapter.getContentConfiguration(graph, "projectile." + key, fallback);
        return value instanceof Boolean flag ? flag : value != null ? Boolean.parseBoolean(value.toString()) : fallback;
    }

    private void setProjectileConfiguration(String key, Object value) {
        if (deferFrozenWorkspaceMutation(() -> setProjectileConfiguration(key, value))) {
            return;
        }
        CustomContentGraphAdapter.setContentConfiguration(graph, "projectile." + key, value);
        markWorkspaceMutation();
    }

    private void setContentType(String value) {
        if (deferFrozenWorkspaceMutation(() -> setContentType(value))) {
            return;
        }
        FlowNode start = CustomContentGraphAdapter.findStartNode(graph);
        if (start == null) {
            return;
        }
        start.setType(CustomContentGraphAdapter.nodeType(value));
        List<String> branches = new ArrayList<>(CustomContentGraphAdapter.getEnabledTriggerBranches(graph));
        branches.removeIf(branch -> CustomContentGraphAdapter.triggerForPin(value, branch) == null);
        if (branches.isEmpty()) {
            branches.add(CustomContentGraphAdapter.defaultBranch(value));
        }
        CustomContentGraphAdapter.setEnabledTriggerBranches(graph, branches);
        String startId = findNodeId(start);
        if (startId != null && graph.getConnections() != null) {
            graph.getConnections().removeIf(connection -> startId.equals(connection.getSourceNodeId())
                && CustomContentGraphAdapter.triggerForPin(value, connection.getSourcePin()) == null);
        }
        if ("armor".equals(value)) {
            CustomContentGraphAdapter.setContentConfiguration(graph, "armor_slot", "chest");
        } else {
            CustomContentGraphAdapter.removeContentConfiguration(graph, "armor_slot");
        }
        String material = defaultMaterial(value);
        CustomContentGraphAdapter.setContentProperty(graph, "material", material);
        updateAttributeProjectionProperty("material", material);
        synchronizeContentIdentity();
        markWorkspaceMutation();
        selectedBranch = firstBranch();
        refreshNodeRegistry();
        refreshContentPanel();
    }

    private void setContentConfiguration(String key, Object value) {
        if (deferFrozenWorkspaceMutation(() -> setContentConfiguration(key, value))) {
            return;
        }
        CustomContentGraphAdapter.setContentConfiguration(graph, key, value);
        markWorkspaceMutation();
    }

    private void registerContentBinding(String key, Widget widget, Consumer<Object> binding) {
        contentCollaborationBindings.put(key, value -> {
            syncingContentPanel = true;
            try {
                binding.accept(value);
            } finally {
                syncingContentPanel = false;
            }
        });
        contentBindingWidgets.put(key, widget);
    }

    private int contentRowWidth() {
        return contentStudioPanel != null ? contentStudioPanel.rowWidth() : panelState.rowWidth();
    }

    private void chooseWorlds(TextInputWidget worlds) {
        String selected = worlds.getText();
        showCatalogSearchSelector(normalizedOptions(worldOptions(), selected), selected, value -> {
            if (!isRealOption(value)) return;
            List<String> existing = splitCsv(worlds.getText());
            if (!existing.contains(value)) existing.add(value);
            worlds.setText(String.join(", ", existing));
            worlds.runOnChange();
        }, worlds.getX(), worlds.getY() + worlds.getHeight(), "server:minecraft:world", Map.of());
    }

    private TitledRowWidget eventFlag(String title, String key, String description, int width) {
        ToggleWidget toggle = new ToggleWidget.Builder().toggled(boolProperty(key)).size(32, 18).entranceAnimation(false)
            .onChange(value -> {
                if (!syncingContentPanel) setProperty(key, value);
            }).build();
        registerContentBinding(key, toggle, next -> toggle.setValue(next instanceof Boolean value ? value : Boolean.parseBoolean(String.valueOf(next))));
        TitledRowWidget row = PanelContent.row(title, description, width, 36, toggle);
        ReSyncStudioPanelState.identify(row, "content-field:" + key);
        return row;
    }

    private TitledRowWidget loreRow(CustomContentDefinition definition, int rowWidth) {
        CodeEditorWidget lore = new CodeEditorWidget(0, 0, Math.max(180, rowWidth - 18), 78);
        ReSyncStudioPanelState.disableEntrance(lore);
        lore.setShowLineNumbers(false);
        lore.setShowSearchNavigation(false);
        lore.setDimNonMatchingLines(false);
        lore.setShowCursorLineHighlight(false);
        lore.setShowSearchMatchHighlight(false);
        lore.setWordWrap(true);
        lore.setText(String.join("\n", definition.getLore() != null ? definition.getLore() : List.of()));
        lore.onChange = text -> {
            if (!syncingContentPanel) {
                setProperty("lore", text);
            }
        };
        registerContentBinding("lore", lore, next -> lore.setText(next == null ? "" : String.valueOf(next)));
        TitledRowWidget loreRow = PanelContent.row("Lore", contentPanelDescription("Lore"), rowWidth, 94, lore);
        ReSyncStudioPanelState.identify(loreRow, "content-field:lore");
        return loreRow;
    }

    private TitledRowWidget componentToggleRow(String title, String description, boolean enabled, int width, Consumer<Boolean> onChange) {
        ToggleWidget toggle = new ToggleWidget.Builder().toggled(enabled).size(32, 18).entranceAnimation(false)
            .onChange(edited -> {
                if (!syncingContentPanel) onChange.accept(edited);
            }).build();
        componentToggles.put(title, toggle);
        TitledRowWidget row = PanelContent.row(title, description, width, 36, toggle);
        ReSyncStudioPanelState.identify(row, "content-component:" + title);
        return row;
    }

    private void setConsumableEnabled(boolean enabled) {
        if (deferFrozenWorkspaceMutation(() -> setConsumableEnabled(enabled))) return;
        Map<String, Object> components = currentComponents();
        if (enabled) {
            Object consumable = defaultComponentValue("minecraft:consumable");
            if (consumable == null) {
                notifyComponentsLoading();
                return;
            }
            components.putIfAbsent("minecraft:consumable", consumable);
            Object food = defaultComponentValue("minecraft:food");
            if (food != null) {
                components.putIfAbsent("minecraft:food", food);
            }
        } else {
            components.remove("minecraft:food");
            components.remove("minecraft:consumable");
        }
        setComponentsAndRefresh(components);
    }

    private void setGlintEnabled(boolean enabled) {
        if (deferFrozenWorkspaceMutation(() -> setGlintEnabled(enabled))) return;
        Map<String, Object> components = currentComponents();
        if (enabled) {
            components.put("minecraft:enchantment_glint_override", true);
        } else {
            components.remove("minecraft:enchantment_glint_override");
        }
        setComponentsAndRefresh(components);
    }

    private Map<String, Object> currentComponents() {
        AttributeProjection projection = currentAttributeProjection();
        return projection != null ? copyAttributeComponents(projection.components()) : new LinkedHashMap<>();
    }

    private void setComponentsAndRefresh(Map<String, Object> components) {
        Map<String, Object> normalized = normalizeAttributeComponents(components);
        if (quickEditMode) {
            Map<String, Object> previous = currentComponents();
            Set<String> ids = new LinkedHashSet<>(previous.keySet());
            ids.addAll(normalized.keySet());
            for (String id : ids) {
                if (!Objects.equals(previous.get(id), normalized.get(id))
                    || previous.containsKey(id) != normalized.containsKey(id)) editedAttributeComponents.add(id);
            }
        }
        setProperty("components", normalized);
        attributeValidationErrors = List.of();
        updateComponentErrors();
        syncComponentControls();
        refreshContentPanel();
    }

    private Object defaultComponentValue(String id) {
        AttributeProjection projection = currentAttributeProjection();
        String source = projection != null ? projection.schemaSource() : ATTRIBUTE_SCHEMA_SOURCE;
        Map<String, Object> context = attributeCatalogContext(source);
        ReSyncFlowClient client = flowManager != null ? flowManager.existingFlowClient(serverId) : null;
        String contextKey = client != null ? client.optionCatalogContextKey(context) : "";
        OptionCatalogItem item = OptionCatalogCache.getInstance().lookup(serverId, ATTRIBUTE_SCHEMA_SOURCE, contextKey).get(id);
        if (item != null) {
            Object value = defaultComponentValueFromItem(item);
            if (!isEmptyAttributeObject(value)) {
                return value;
            }
        }
        requestCatalog(source);
        return switch (id) {
            case "minecraft:food" -> Map.of("nutrition", 1, "saturation", 0.1);
            case "minecraft:consumable" -> Map.of("consume_seconds", 1.6, "animation", "eat",
                "sound", "minecraft:entity.generic.eat", "has_consume_particles", true);
            default -> null;
        };
    }

    private boolean isEmptyAttributeObject(Object value) {
        return value instanceof Map<?, ?> map && map.isEmpty();
    }

    private TitledRowWidget textRow(String label, String value, int width, Consumer<String> onChange) {
        TextInputWidget input = new TextInputWidget.Builder()
            .text(value == null ? "" : value)
            .placeholder(label)
            .forcePlaceholder(false)
            .size(174, 18)
            .onChange(edited -> {
                if (!syncingContentPanel) {
                    onChange.accept(edited);
                }
            })
            .build();
        String collaborationKey = contentCollaborationKey(label);
        if (collaborationKey != null) {
            registerContentBinding(collaborationKey, input, next -> input.setText(next == null ? "" : String.valueOf(next)));
        }
        ReSyncStudioPanelState.disableEntrance(input);
        TitledRowWidget row = PanelContent.row(label, contentPanelDescription(label), width, 36, input);
        ReSyncStudioPanelState.identify(row, "content-field:" + collaborationKey(label));
        ReSyncStudioPanelState.disableEntrance(row);
        return row;
    }

    private TitledRowWidget dropdownRow(String label, List<String> choices, String selected, int width, Consumer<String> onChange) {
        List<String> options = normalizedOptions(choices, selected);
        DropDownWidget<String> dropdown = new DropDownWidget.Builder<>(options)
            .selectedItem(resolveSelectedOption(options, selected))
            .onSelectionChanged(value -> {
                if (!syncingContentPanel && isRealOption(value)) {
                    onChange.accept(value);
                }
            })
            .size(174, 18)
            .maxVisibleItems(10)
            .entranceAnimation(false)
            .build();
        String collaborationKey = contentCollaborationKey(label);
        if (collaborationKey != null) {
            registerContentBinding(collaborationKey, dropdown, next -> dropdown.setSelectedItem(contentCollaborationDropdownValue(collaborationKey, next)));
            contentDropdowns.put(collaborationKey, dropdown);
        }
        TitledRowWidget row = PanelContent.row(label, contentPanelDescription(label), width, 36, dropdown);
        ReSyncStudioPanelState.identify(row, "content-field:" + collaborationKey(label));
        ReSyncStudioPanelState.disableEntrance(row);
        return row;
    }

    private TitledRowWidget externalAssetRow(String selected, int width) {
        AnimatedButton button = new AnimatedButton.Builder()
            .label(selected == null || selected.isBlank() ? "Select Asset" : selected)
            .size(width, 18)
            .entranceAnimation(false)
            .build();
        registerContentBinding("external_id", button, next -> button.setMessage(next == null || String.valueOf(next).isBlank() ? "Select Asset" : String.valueOf(next)));
        button.setAction(() -> {
            String provider = textProperty("provider");
            String currentSelected = textProperty("external_id");
            showCatalogSearchSelector(normalizedOptions(providerAssetOptions(provider), currentSelected), currentSelected, value -> {
                if (isRealOption(value)) {
                    button.setMessage(value);
                    setProperty("external_id", value);
                }
            }, button.getX(), button.getY() + button.getHeight(), "server:custom_content:asset", customContentCatalogContext(provider));
        });
        TitledRowWidget row = PanelContent.row("External ID", contentPanelDescription("External ID"), width, 36, button);
        ReSyncStudioPanelState.identify(row, "content-field:external_id");
        return row;
    }

    private TitledRowWidget materialRow(String selected, int width, Consumer<String> onChange) {
        ItemIconPreview.Projection initial = ItemIconPreview.project(serverId, selected);
        IconButton button = new IconButton.Builder()
            .label(selected == null || selected.isBlank() ? "Select Material" : initial.label())
            .minecraftItem(selected == null || selected.isBlank() ? null : initial.toRenderItem())
            .richText(true)
            .size(Math.max(18, width - 8), 18)
            .entranceAnimation(false)
            .build();
        registerContentBinding("material", button, next -> updateMaterialButton(button, next == null ? "" : String.valueOf(next)));
        button.setOnClick(() -> showCatalogSearchSelector(normalizedOptions(materialOptions(), textProperty("material")),
            textProperty("material"), value -> {
                if (isRealOption(value)) {
                    updateMaterialButton(button, value);
                    onChange.accept(value);
                }
            }, button.getX(), button.getY() + button.getHeight(), "server:minecraft:material", Map.of()));
        TitledRowWidget row = PanelContent.row("Material", contentPanelDescription("Material"), width, 36, button);
        ReSyncStudioPanelState.identify(row, "content-field:material");
        ReSyncStudioPanelState.disableEntrance(row);
        return row;
    }

    private void updateMaterialButton(IconButton button, String value) {
        ItemIconPreview.Projection projection = ItemIconPreview.project(serverId, value);
        button.setMessage(value.isBlank() ? "Select Material" : projection.label());
        button.setMinecraftItem(value.isBlank() ? null : projection.toRenderItem());
    }

    private String contentPanelDescription(String label) {
        return switch (label) {
            case "ID" -> "Stable content id.\nUsed by recipes, flows, GUIs, and generated resource data.\nChanging it can break existing references.";
            case "Model" -> "Custom model data integer.\nResource packs use this value to pick an alternate item model.\nLeave empty for the base material model.";
            case "Item Name" -> "Name Players See On The Item";
            case "Lore" -> "Item tooltip lines.\nOne line per entry.\nPlace gameplay requirements or stats near the top.";
            case "Tags" -> "Comma-separated content tags.\nUsed for grouping, filtering, and flow-side lookup.";
            case "Permission" -> "Permission node required by this trigger or interaction.\nLeave empty when no permission check is needed.";
            case "Cooldown" -> "Repeat delay in ticks.\n20 ticks = 1 second.\nApplies before this action can run again.";
            case "Chance" -> "Success chance as a percent.\n100 always runs.\n0 never runs.";
            case "Worlds" -> "World allow-list.\nEmpty means every world.\nSelect worlds to restrict where the rule applies.";
            case "Hand" -> "Required interaction hand.\nMain hand and offhand can both fire events, so set this when duplicate triggers matter.";
            case "Target" -> "Required target category.\nLimits the trigger to players, living entities, hostile mobs, passive mobs, or similar target groups.";
            case "Provider" -> "Content asset provider.\nVanilla resolves Minecraft materials.\nOther providers resolve external or pack-backed ids.";
            case "Material" -> "Base Minecraft material id.\nControls the default item icon and fallback appearance.";
            case "External ID" -> "Provider-specific asset id.\nOnly used when the selected provider resolves non-vanilla content.";
            case "Projectile" -> "Entity created when this content is launched.\nArrow keeps normal bow behavior.\nOther projectile types can be launched by using the item.";
            case "Launch Source" -> "Automatic supports bow ammunition and item use.\nBow Ammo only reacts to bows and crossbows.\nItem Use launches when the item is used.";
            case "Speed" -> "Initial projectile speed.\nHigher values travel faster.\n2.4 is a strong arrow-like launch.";
            case "Damage" -> "Direct hit damage for arrow-style projectiles.\n0 keeps the projectile's normal damage.";
            case "Gravity" -> "Controls whether the projectile falls while moving.";
            case "Glowing" -> "Makes the projectile visible through blocks.";
            case "Consume Item" -> "Removes one item after an item-use launch.\nBow ammunition continues to follow normal bow consumption.";
            case "Pickup" -> "Controls who can collect arrow-style projectiles after they land.";
            case "Fire Sound" -> "Sound played at the projectile when it launches.\nLeave empty to add no extra sound.";
            case "Hit Sound" -> "Sound played where the projectile lands or hits an entity.\nLeave empty to add no extra sound.";
            case "Sound Volume" -> "Volume used by both optional projectile sounds.";
            case "Sound Pitch" -> "Pitch used by both optional projectile sounds.\nValid values are 0.5 through 2.";
            case "Remove On Hit" -> "Removes the projectile immediately after its hit event runs.";
            default -> "";
        };
    }

    private void openItemComponents() {
        AttributeProjection projection = currentAttributeProjection();
        if (projection == null) return;
        closeStudioSelector();
        requestCatalog(projection.schemaSource());
        Map<String, Object> draft = normalizeAttributeComponents(projection.components());
        openItemComponentEditor(new ItemComponentEditorPanel.Model("Item Components", projection.material(), null,
            draft, false, snapshot -> {
                Map<String, Object> previous = new LinkedHashMap<>(draft);
                Map<String, Object> next = snapshot.components();
                draft.clear();
                draft.putAll(next);
                applyComponentEdits(previous, next);
            }, null, null));
    }

    private void applyComponentEdits(Map<String, Object> previous, Map<String, Object> next) {
        if (deferFrozenWorkspaceMutation(() -> applyComponentEdits(previous, next))) return;
        Map<String, Object> components = normalizeAttributeComponents(currentComponents());
        Set<String> ids = new LinkedHashSet<>(previous.keySet());
        ids.addAll(next.keySet());
        for (String id : ids) {
            if (Objects.equals(previous.get(id), next.get(id)) && previous.containsKey(id) == next.containsKey(id)) continue;
            if (next.containsKey(id)) components.put(id, next.get(id));
            else components.remove(id);
        }
        setComponentsAndRefresh(components);
    }

    private void notifyComponentsLoading() {
        new Notification("Components", "Syncing Schema", Notification.Type.INFO);
    }

    private int parseColorValue(int fallback, String text) {
        if (text == null || text.isBlank()) {
            return fallback;
        }
        String value = text.trim();
        try {
            if (value.startsWith("#")) {
                return Math.clamp(Integer.parseInt(value.substring(1), 16), 0, 0xFFFFFF);
            }
            if (value.startsWith("0x") || value.startsWith("0X")) {
                return Math.clamp(Integer.parseInt(value.substring(2), 16), 0, 0xFFFFFF);
            }
            return Math.clamp(Integer.parseInt(value), 0, 0xFFFFFF);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private String normalizeMinecraftKey(String value) {
        String key = value != null ? value.trim().toLowerCase(Locale.ROOT) : "";
        return key.contains(":") ? key : "minecraft:" + key;
    }

    private int parsePositiveInt(Object value, int fallback) {
        if (value instanceof Number number) {
            return Math.max(1, number.intValue());
        }
        if (value != null) {
            try {
                return Math.max(1, Integer.parseInt(value.toString().trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        return fallback;
    }

    private Map<String, Object> schemaMap(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null) {
                result.put(entry.getKey().toString(), entry.getValue());
            }
        }
        return result;
    }

    private Map<String, Object> schemaFields(Map<String, Object> schema) {
        return schemaMap(schema != null ? schema.get("fields") : null);
    }

    private String schemaKind(Map<String, Object> schema, Object value) {
        Object kind = schema != null ? schema.get("kind") : null;
        if (kind != null && !kind.toString().isBlank() && !"raw".equals(kind.toString())) {
            return kind.toString();
        }
        if (value instanceof Boolean) {
            return "boolean";
        }
        if (value instanceof Number) {
            return "number";
        }
        if (value instanceof List<?>) {
            return "array";
        }
        if (value instanceof Map<?, ?>) {
            return "object";
        }
        return "string";
    }

    private Map<String, Object> objectValue(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null) {
                result.put(entry.getKey().toString(), entry.getValue());
            }
        }
        return result;
    }

    private Object defaultValueForSchema(Map<String, Object> schema) {
        return switch (schemaKind(schema, null)) {
            case "boolean" -> false;
            case "number" -> 0;
            case "array" -> new ArrayList<>();
            case "object" -> defaultObjectForSchema(schema);
            default -> "";
        };
    }

    private Map<String, Object> defaultObjectForSchema(Map<String, Object> schema) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : schemaFields(schema).entrySet()) {
            result.put(entry.getKey(), defaultValueForSchema(schemaMap(entry.getValue())));
        }
        return result;
    }

    private Map<String, Object> normalizeAttributeComponents(Map<String, Object> components) {
        Map<String, Object> normalized = new LinkedHashMap<>();
        if (components == null) {
            return normalized;
        }
        boolean hideTooltip = false;
        boolean fireResistant = false;
        for (Map.Entry<String, Object> entry : components.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            if ("minecraft:hide_tooltip".equals(entry.getKey())) {
                hideTooltip = !Boolean.FALSE.equals(entry.getValue());
                continue;
            }
            if ("minecraft:hide_additional_tooltip".equals(entry.getKey())) {
                continue;
            }
            if ("minecraft:fire_resistant".equals(entry.getKey())) {
                fireResistant = !Boolean.FALSE.equals(entry.getValue());
                continue;
            }
            Object value = normalizeAttributeComponentValue(entry.getKey(), entry.getValue());
            if (value != null) {
                normalized.put(entry.getKey(), copyAttributeValue(value));
            }
        }
        if (hideTooltip) {
            Map<String, Object> tooltip = objectValue(normalized.get("minecraft:tooltip_display"));
            tooltip.put("hide_tooltip", true);
            normalized.put("minecraft:tooltip_display", tooltip);
        }
        if (fireResistant && !normalized.containsKey("minecraft:damage_resistant")) {
            normalized.put("minecraft:damage_resistant", Map.of("types", "#minecraft:is_fire"));
        }
        return normalized;
    }

    private Object normalizeAttributeComponentValue(String id, Object value) {
        if (value == null) {
            return null;
        }
        if ("minecraft:attribute_modifiers".equals(id) && value instanceof Map<?, ?> map && map.containsKey("modifiers")) {
            return copyAttributeValue(map.get("modifiers"));
        }
        if (("minecraft:can_break".equals(id) || "minecraft:can_place_on".equals(id)) && value instanceof Map<?, ?> map && map.containsKey("predicates")) {
            return copyAttributeValue(map.get("predicates"));
        }
        if ("minecraft:trim".equals(id) && value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null && !"show_in_tooltip".equals(entry.getKey().toString())) {
                    copy.put(entry.getKey().toString(), copyAttributeValue(entry.getValue()));
                }
            }
            return copy;
        }
        if ("minecraft:dyed_color".equals(id) && value instanceof Map<?, ?> map) {
            Object rgb = map.get("rgb");
            if (rgb instanceof Number number) {
                return Math.clamp(number.intValue(), 0, 0xFFFFFF);
            }
            if (rgb != null) {
                return parseColorValue(0xFFFFFF, rgb.toString());
            }
        }
        if ("minecraft:jukebox_playable".equals(id) && value instanceof Map<?, ?> map && map.get("song") != null) {
            return normalizeMinecraftKey(map.get("song").toString());
        }
        if ("minecraft:blocks_attacks".equals(id) && value instanceof Map<?, ?> map) {
            Map<String, Object> copy = objectValue(map);
            if (copy.containsKey("disable_sound") && !copy.containsKey("disabled_sound")) {
                copy.put("disabled_sound", copy.remove("disable_sound"));
            } else {
                copy.remove("disable_sound");
            }
            return copy;
        }
        if (("minecraft:enchantments".equals(id) || "minecraft:stored_enchantments".equals(id)) && value instanceof Map<?, ?> map && map.containsKey("levels")) {
            return copyAttributeValue(map.get("levels"));
        }
        if ("minecraft:enchantable".equals(id) && !(value instanceof Map<?, ?>)) {
            return Map.of("value", parsePositiveInt(value, 10));
        }
        if (("minecraft:unbreakable".equals(id) || "minecraft:glider".equals(id) || "minecraft:intangible_projectile".equals(id)) && value instanceof Boolean bool) {
            return bool ? Map.of() : null;
        }
        return copyAttributeValue(value);
    }

    private Map<String, Object> copyAttributeComponents(Map<String, Object> components) {
        Map<String, Object> copy = new LinkedHashMap<>();
        if (components == null) {
            return copy;
        }
        for (Map.Entry<String, Object> entry : components.entrySet()) {
            if (entry.getKey() != null) {
                copy.put(entry.getKey(), copyAttributeValue(entry.getValue()));
            }
        }
        return copy;
    }

    private Object copyAttributeValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null) {
                    copy.put(entry.getKey().toString(), copyAttributeValue(entry.getValue()));
                }
            }
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>();
            for (Object item : list) {
                copy.add(copyAttributeValue(item));
            }
            return copy;
        }
        return value;
    }

    private Object defaultComponentValueFromItem(OptionCatalogItem item) {
        if (item == null) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> metadata = item.getMetadata() != null ? item.getMetadata() : Map.of();
        Object defaultValue = metadata.get("defaultValue");
        if (defaultValue != null) {
            return defaultValue;
        }
        Object exampleValue = metadata.get("exampleValue");
        if (exampleValue != null) {
            return exampleValue;
        }
        return defaultValueForSchema(schemaMap(metadata.get("schema")));
    }

    private String attributeSchemaSource(String material) {
        String normalized = material != null && !material.isBlank() ? material.toLowerCase(Locale.ROOT) : "";
        return normalized.isBlank() ? ATTRIBUTE_SCHEMA_SOURCE : ATTRIBUTE_SCHEMA_SOURCE + ":" + normalized;
    }

    private String attributeCatalogSource(String source) {
        return source != null && source.startsWith(ATTRIBUTE_SCHEMA_SOURCE + ":") ? ATTRIBUTE_SCHEMA_SOURCE : source;
    }

    private Map<String, Object> attributeCatalogContext(String source) {
        if (source == null || !source.startsWith(ATTRIBUTE_SCHEMA_SOURCE + ":")) {
            return Map.of();
        }
        String material = source.substring((ATTRIBUTE_SCHEMA_SOURCE + ":").length());
        return material.isBlank() ? Map.of() : Map.of("material", material.toUpperCase(Locale.ROOT));
    }

    private void preloadAttributeSchema() {
        requestCatalog(ATTRIBUTE_SCHEMA_SOURCE);
        AttributeProjection projection = currentAttributeProjection();
        if (projection != null) {
            requestCatalog(projection.schemaSource());
        }
    }

    private List<String> normalizedOptions(List<String> choices, String selected) {
        List<String> options = new ArrayList<>();
        if (choices != null) {
            for (String choice : choices) {
                if (choice != null && !choice.isBlank() && !options.contains(choice)) {
                    options.add(choice);
                }
            }
        }
        if (options.isEmpty()) {
            options.add("No Options");
        }
        if (selected != null && !selected.isBlank() && !"Loading".equals(selected) && !options.contains(selected)) {
            options.addFirst(selected);
        }
        return options;
    }

    private String resolveSelectedOption(List<String> options, String selected) {
        if (selected != null && options.contains(selected)) {
            return selected;
        }
        if (selected != null) {
            String normalized = selected.toUpperCase(Locale.ROOT);
            if (options.contains(normalized)) {
                return normalized;
            }
        }
        return options.isEmpty() ? null : options.getFirst();
    }

    private boolean isRealOption(String value) {
        return value != null && !"Loading".equals(value) && !"No Options".equals(value);
    }

    private List<String> splitCsv(String value) {
        List<String> result = new ArrayList<>();
        if (value == null || value.isBlank()) {
            return result;
        }
        for (String part : value.split("[,\\r\\n]+")) {
            String trimmed = part.trim();
            if (!trimmed.isBlank()) {
                result.add(trimmed);
            }
        }
        return result;
    }

    private void showCatalogSearchSelector(List<String> options, String selected, Consumer<String> onSelected, int x, int y,
        String source, Map<String, Object> context) {
        closeNodeItemSelector();
        ScreenManager manager = ScreenManager.getInstance();
        int currentMouseX = manager.getMouseX();
        int currentMouseY = manager.getMouseY();
        var position = pointFrom(manager.getPopupOverlay(), currentMouseX, currentMouseY);
        int selectorX = currentMouseX > 0 ? position.x() : x;
        int selectorY = currentMouseY > 0 ? position.y() : y;
        ItemSelectorWidget selector = new ItemSelectorWidget.Builder(this)
            .size(220, 240)
            .dismissOnSelect(true)
            .emptyMessage("No Options")
            .asyncItems(OptionCatalogSelector.refreshAction(serverId, source, context),
                () -> OptionCatalogSelector.snapshot(serverId, source, context, () -> options, () -> selected, onSelected, "No Options"))
            .build();
        showStudioSelector(selector, OptionCatalogSelector.label(serverId, source, context, selected), selectorX, selectorY);
    }

    private void requestCatalog(String source) {
        requestCatalog(attributeCatalogSource(source), attributeCatalogContext(source));
    }

    private void requestCatalog(String source, Map<String, Object> context) {
        OptionCatalogLoader.preload(serverId, source, context);
    }

    private void preloadContentCatalogs() {
        CONTENT_CATALOGS.preload(serverId);
    }

    private void setBranchEnabled(String branch, boolean enabled) {
        if (deferFrozenWorkspaceMutation(() -> setBranchEnabled(branch, enabled))) {
            return;
        }
        String type = CustomContentGraphAdapter.contentType(graph);
        if (type == null || CustomContentGraphAdapter.triggerForPin(type, branch) == null) return;
        List<String> branches = enabled
            ? new ArrayList<>(CustomContentGraphAdapter.getEnabledTriggerBranches(graph))
            : new ArrayList<>(storedBranches());
        if (enabled && !branches.contains(branch)) {
            branches.add(branch);
        } else if (!enabled) {
            branches.remove(branch);
            detachBranch(branch);
        }
        CustomContentGraphAdapter.setEnabledTriggerBranches(graph, branches);
        markWorkspaceMutation();
        refreshNodeRegistry();
        EventRow changed = eventRows.get(branch);
        if (changed != null && !enabled) changed.sync(false, 0);
        refreshContentPanel();
    }

    private void synchronizeContentIdentity() {
        if (contentCoreSession != null) {
            contentId = contentCoreSession.resource().id();
            graph.setId(contentId);
            CustomContentGraphAdapter.setContentProperty(graph, "content_id", contentId);
            return;
        }
        Object value = CustomContentGraphAdapter.getContentProperty(graph, "content_id", contentId != null ? contentId : "");
        String id = value != null ? String.valueOf(value).trim() : "";
        String type = CustomContentGraphAdapter.contentType(graph);
        contentId = id;
        if (type != null && !id.isBlank()) {
            graph.setId(CustomContentGraphAdapter.contentFlowId(type, id));
        }
    }

    private void setProperty(String key, Object value) {
        if (deferFrozenWorkspaceMutation(() -> setProperty(key, value))) {
            return;
        }
        CustomContentGraphAdapter.setContentProperty(graph, key, value);
        if ("content_id".equals(key)) {
            synchronizeContentIdentity();
        }
        if ("name".equals(key)) updateContentTitle(value != null ? value.toString() : "");
        updateAttributeProjectionProperty(key, value);
        markWorkspaceMutation();
    }

    @Override
    protected boolean applyWorkspaceDocumentChanges(JsonObject document, List<WorkspacePatch<JsonElement>> patches) {
        if (document == null || patches == null || patches.isEmpty()) {
            return false;
        }
        String rootNodeId = contentRootNodeId(graph);
        if (rootNodeId == null || patches.stream().anyMatch(patch -> !isContentWorkspacePatch(patch.path(), rootNodeId))) {
            return false;
        }
        FlowNode currentRoot = CustomContentGraphAdapter.findStartNode(graph);
        JsonObject nodes = object(document, "nodes");
        JsonObject incomingRoot = nodes != null ? object(nodes, rootNodeId) : null;
        if (currentRoot == null || incomingRoot == null) {
            return false;
        }
        String rootPath = "/nodes/" + escapeWorkspacePath(rootNodeId);
        String inputPath = rootPath + "/inputValues/";
        Set<String> changedInputs = new LinkedHashSet<>();
        Set<String> changedProperties = new LinkedHashSet<>();
        for (WorkspacePatch<JsonElement> patch : patches) {
            if (patch.path().startsWith(inputPath)) {
                changedInputs.add(rootWorkspaceKey(patch.path().substring(inputPath.length())));
            } else if (patch.path().startsWith("/contentProperties/")) {
                changedProperties.add(rootWorkspaceKey(patch.path().substring("/contentProperties/".length())));
            }
        }
        boolean typeChanged = patches.stream().anyMatch(patch -> patch.path().equals(rootPath + "/type"));
        boolean inputsChanged = !changedInputs.isEmpty() || typeChanged;
        if (inputsChanged) {
            JsonObject incomingInputs = object(incomingRoot, "inputValues");
            if (currentRoot.getInputValues() == null) {
                currentRoot.setInputValues(new LinkedHashMap<>());
            }
            applyValues(currentRoot.getInputValues(), incomingInputs, changedInputs);
            currentRoot.setType(text(incomingRoot.get("type")));
            if (typeChanged || changedInputs.contains("content_id")) {
                synchronizeContentIdentity();
            }
            if (typeChanged || changedInputs.stream().anyMatch(key -> !STUDIO_ROOT_INPUTS.contains(key))) {
                refreshInputWidgets(rootNodeId);
            }
        }
        if (!changedProperties.isEmpty()) {
            applyValues(graph.getContentProperties(), object(document, "contentProperties"), changedProperties);
        }
        updateAttributeProjectionWorkspace(changedInputs, changedProperties, currentRoot);
        graph.setResourceRevision(number(document.get("resourceRevision")));
        graph.setResourceHash(text(document.get("resourceHash")));
        graph.setResourceMutationId(text(document.get("resourceMutationId")));
        return true;
    }

    private static JsonObject object(JsonObject parent, String key) {
        JsonElement value = parent != null ? parent.get(key) : null;
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
    }

    private static void applyValues(Map<String, Object> target, JsonObject source, Set<String> keys) {
        if (target == null || keys == null) {
            return;
        }
        for (String key : keys) {
            JsonElement value = source != null ? source.get(key) : null;
            if (value == null || value.isJsonNull()) {
                target.remove(key);
            } else {
                target.put(key, COLLABORATION_GSON.fromJson(value, Object.class));
            }
        }
    }

    private static String text(JsonElement value) {
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }

    private static long number(JsonElement value) {
        return value != null && value.isJsonPrimitive() ? value.getAsLong() : 0L;
    }

    @Override
    protected void onWorkspaceGraphApplied(JsonObject document, List<WorkspacePatch<JsonElement>> patches) {
        contentPanelGraphVersion++;
        String rootNodeId = contentRootNodeId(graph);
        Set<String> changedKeys = contentChangedKeys(patches, rootNodeId);
        if (patches == null || patches.isEmpty()) {
            changedKeys = Set.of("__type");
        }
        if (changedKeys.contains("name")) updateContentTitle(textProperty("name"));
        boolean structural = changedKeys.stream().anyMatch(ContentDesignerScreen::isStructuralContentKey);
        if (structural) {
            float scroll = contentStudioPanel != null ? contentStudioPanel.scrollOffset() : 0.0f;
            refreshContentPanel();
            if (contentStudioPanel != null) {
                contentStudioPanel.scrollTo(scroll);
            }
        } else {
            for (String key : changedKeys) {
                Consumer<Object> binding = contentCollaborationBindings.get(key);
                if (binding != null) {
                    binding.accept(contentCollaborationValue(key));
                }
            }
            syncComponentControls();
            if (patches != null && patches.stream().anyMatch(patch -> patch.path().startsWith("/connections"))) refreshContentPanel();
        }
    }

    private static Set<String> contentChangedKeys(List<WorkspacePatch<JsonElement>> patches, String rootNodeId) {
        if (patches == null || rootNodeId == null) {
            return Set.of();
        }
        Set<String> changedKeys = new LinkedHashSet<>();
        String prefix = "/nodes/" + escapeWorkspacePath(rootNodeId) + "/inputValues/";
        for (WorkspacePatch<JsonElement> patch : patches) {
            if (patch.path().startsWith(prefix)) {
                changedKeys.add(rootWorkspaceKey(patch.path().substring(prefix.length())));
            } else if (patch.path().startsWith("/contentProperties/")) {
                changedKeys.add(rootWorkspaceKey(patch.path().substring("/contentProperties/".length())));
            } else if (patch.path().equals("/nodes/" + escapeWorkspacePath(rootNodeId) + "/type")) {
                changedKeys.add("__type");
            }
        }
        return changedKeys;
    }

    private boolean isContentWorkspacePatch(String path, String rootNodeId) {
        String root = "/nodes/" + escapeWorkspacePath(rootNodeId);
        return path.startsWith(root + "/inputValues/") || path.equals(root + "/type") || path.startsWith("/contentProperties/")
            || Set.of("/resourceRevision", "/resourceHash", "/resourceMutationId").contains(path);
    }

    private Object contentCollaborationValue(String key) {
        if ("__type".equals(key)) {
            return CustomContentGraphAdapter.contentType(graph);
        }
        if (key.startsWith("projectile.") || "armor_slot".equals(key)) {
            return CustomContentGraphAdapter.getContentConfiguration(graph, key, "");
        }
        Object value = CustomContentGraphAdapter.getContentProperty(graph, key, "");
        if (value instanceof List<?> list && ("lore".equals(key) || "tags".equals(key) || "allowed_worlds".equals(key))) {
            return String.join("lore".equals(key) ? "\n" : ", ", list.stream().map(String::valueOf).toList());
        }
        return value;
    }

    private static boolean isStructuralContentKey(String key) {
        return Set.of("__type", "provider", "components", CustomContentGraphAdapter.FLOW_BRANCHES_KEY).contains(key);
    }

    private static String contentRootNodeId(FlowGraph source) {
        FlowNode root = CustomContentGraphAdapter.findStartNode(source);
        if (root == null) {
            return null;
        }
        return source.getNodes().entrySet().stream().filter(entry -> entry.getValue() == root).map(Map.Entry::getKey).findFirst().orElse(null);
    }

    private static String escapeWorkspacePath(String value) {
        return value.replace("~", "~0").replace("/", "~1");
    }

    private static String unescapeWorkspacePath(String value) {
        return value.replace("~1", "/").replace("~0", "~");
    }

    private static String rootWorkspaceKey(String value) {
        int separator = value.indexOf('/');
        return unescapeWorkspacePath(separator >= 0 ? value.substring(0, separator) : value);
    }

    private static String contentCollaborationKey(String label) {
        return switch (label) {
            case "Type" -> "__type";
            case "Armor Slot" -> "armor_slot";
            case "Provider" -> "provider";
            case "Material" -> "material";
            case "External ID" -> "external_id";
            case "Model" -> "custom_model_data";
            case "Item Name" -> "name";
            case "Permission" -> "permission";
            case "Cooldown" -> "cooldown_ticks";
            case "Hand" -> "hand_filter";
            case "Target" -> "target_filter";
            case "Tags" -> "tags";
            case "Projectile" -> "projectile.entity_type";
            case "Launch Source" -> "projectile.launch_source";
            case "Speed" -> "projectile.speed";
            case "Damage" -> "projectile.damage";
            case "Gravity" -> "projectile.gravity";
            case "Glowing" -> "projectile.glowing";
            case "Consume Item" -> "projectile.consume_item";
            case "Pickup" -> "projectile.pickup";
            case "Fire Sound" -> "projectile.fire_sound";
            case "Hit Sound" -> "projectile.hit_sound";
            case "Sound Volume" -> "projectile.sound_volume";
            case "Sound Pitch" -> "projectile.sound_pitch";
            case "Remove On Hit" -> "projectile.remove_on_hit";
            default -> null;
        };
    }

    private static String contentCollaborationDropdownValue(String key, Object value) {
        if (Set.of("projectile.gravity", "projectile.glowing", "projectile.consume_item", "projectile.remove_on_hit").contains(key)) {
            boolean enabled = value instanceof Boolean flag ? flag : Boolean.parseBoolean(String.valueOf(value));
            return enabled ? "Enabled" : "Disabled";
        }
        return value == null ? "" : String.valueOf(value);
    }

    private static String collaborationKey(String label) {
        String key = contentCollaborationKey(label);
        return key != null ? key : label.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
    }

    private String textProperty(String key) {
        Object value = CustomContentGraphAdapter.getContentProperty(graph, key, "");
        return value == null ? "" : String.valueOf(value);
    }

    private boolean boolProperty(String key) {
        Object value = CustomContentGraphAdapter.getContentProperty(graph, key, false);
        return value instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(value));
    }

    private String firstBranch() {
        List<String> branches = CustomContentGraphAdapter.getEnabledTriggerBranches(graph);
        return branches.isEmpty() ? "use" : branches.getFirst();
    }

    private static Map<String, Integer> branchActionCounts(FlowGraph source) {
        String start = contentRootNodeId(source);
        if (start == null || source.getConnections() == null) return Map.of();
        Map<String, String> roots = new LinkedHashMap<>();
        Map<String, String> downstream = new HashMap<>();
        for (FlowConnection connection : source.getConnections()) {
            if (connection.getSourcePin() == null || connection.getTargetNodeId() == null) continue;
            if (start.equals(connection.getSourceNodeId())) {
                roots.putIfAbsent(connection.getSourcePin(), connection.getTargetNodeId());
            } else if ("flow".equals(connection.getSourcePin())) {
                downstream.putIfAbsent(connection.getSourceNodeId(), connection.getTargetNodeId());
            }
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : roots.entrySet()) {
            int count = 0;
            Set<String> visited = new LinkedHashSet<>();
            for (String id = entry.getValue(); id != null && !id.equals(start) && visited.add(id); id = downstream.get(id)) {
                count++;
            }
            counts.put(entry.getKey(), count);
        }
        return Map.copyOf(counts);
    }

    private String findNodeId(FlowNode node) {
        for (Map.Entry<String, FlowNode> entry : graph.getNodes().entrySet()) {
            if (entry.getValue() == node) {
                return entry.getKey();
            }
        }
        return null;
    }

    private List<String> storedBranches() {
        Object value = CustomContentGraphAdapter.getContentProperty(graph, CustomContentGraphAdapter.FLOW_BRANCHES_KEY, List.of());
        List<String> branches = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    branches.add(item.toString());
                }
            }
        }
        return branches;
    }

    private void detachBranch(String branch) {
        FlowNode start = CustomContentGraphAdapter.findStartNode(graph);
        String startId = start != null ? findNodeId(start) : null;
        if (startId == null || graph.getConnections() == null) {
            return;
        }
        graph.getConnections().removeIf(connection -> startId.equals(connection.getSourceNodeId()) && branch.equals(connection.getSourcePin()));
    }

    private List<String> materialOptions() {
        return catalogOptions("server:minecraft:material");
    }

    private List<String> worldOptions() {
        return catalogOptions("server:minecraft:world");
    }

    private List<String> catalogOptions(String source) {
        boolean missing = !OptionCatalogCache.getInstance().hasCatalog(serverId, source);
        requestCatalog(source);
        List<String> values = OptionCatalogCache.getInstance().getValues(serverId, source);
        if (!values.isEmpty()) {
            return values;
        }
        return missing ? List.of("Loading") : List.of();
    }

    private List<String> providerOptions() {
        return catalogOptions("server:custom_content:provider").stream().distinct().sorted(String.CASE_INSENSITIVE_ORDER).toList();
    }

    private List<String> providerAssetOptions(String provider) {
        return catalogOptions("server:custom_content:asset", customContentCatalogContext(provider));
    }

    private Map<String, Object> customContentCatalogContext(String provider) {
        return customContentCatalogContext(provider, CustomContentGraphAdapter.contentType(graph));
    }

    private Map<String, Object> customContentCatalogContext(String provider, String contentType) {
        return Map.of(
            "provider", provider != null ? provider : "",
            "content_type", contentType != null ? contentType : ""
        );
    }

    private List<String> catalogOptions(String source, Map<String, Object> context) {
        ReSyncFlowClient client = flowManager != null ? flowManager.existingFlowClient(serverId) : null;
        String contextKey = client != null ? client.optionCatalogContextKey(context) : "";
        boolean missing = !OptionCatalogCache.getInstance().hasCatalog(serverId, source, contextKey);
        requestCatalog(source, context);
        List<String> values = OptionCatalogCache.getInstance().getValues(serverId, source, contextKey);
        if (!values.isEmpty()) {
            return values;
        }
        return missing ? List.of("Loading") : List.of();
    }

    private static String eventTitle(String pin) {
        String[] parts = pin.replace('_', ' ').split(" ");
        StringBuilder builder = new StringBuilder();
        for (String part : parts) {
            if (part.isBlank()) {
                continue;
            }
            if (!builder.isEmpty()) {
                builder.append(' ');
            }
            builder.append(part.substring(0, 1).toUpperCase(Locale.ROOT)).append(part.substring(1));
        }
        return builder.toString();
    }

    private boolean showsHandFilter(String type, String branch) {
        return !"armor".equals(type) && List.of("use", "left_click", "right_click", "hit_entity", "damage_entity", "break_block", "place", "break", "interact", "step_on").contains(branch);
    }

    private boolean showsTargetFilter(String branch) {
        return List.of("hit_entity", "damage_entity", "drop", "pickup", "damaged", "nearby_player", "tick").contains(branch);
    }

    private String defaultMaterial(String type) {
        return switch (type) {
            case "block" -> "STONE";
            case "armor" -> "IRON_CHESTPLATE";
            case "projectile" -> "ARROW";
            default -> "STICK";
        };
    }

    private int parseInt(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Exception ignored) {
            return 0;
        }
    }
}
