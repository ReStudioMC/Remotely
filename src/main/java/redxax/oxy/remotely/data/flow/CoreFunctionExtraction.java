package redxax.oxy.remotely.data.flow;

import restudio.resync.flow.catalog.CatalogNodeDescriptor;
import restudio.resync.flow.function.FunctionParameterContract;
import restudio.resync.flow.function.FunctionSignature;
import restudio.resync.flow.function.FunctionSourceDocument;
import restudio.resync.flow.graph.FunctionBoundaryPins;
import restudio.resync.flow.graph.FunctionBinding;
import restudio.resync.flow.graph.FunctionParameter;
import restudio.resync.flow.graph.GraphConnection;
import restudio.resync.flow.graph.GraphDocument;
import restudio.resync.flow.graph.GraphEndpoint;
import restudio.resync.flow.graph.GraphNode;
import restudio.resync.flow.graph.GraphPassthrough;
import restudio.resync.flow.graph.OpaqueData;
import restudio.resync.flow.identity.CapabilityId;
import restudio.resync.flow.identity.ConnectionId;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.FunctionParameterId;
import restudio.resync.flow.identity.NodeId;
import restudio.resync.flow.identity.NodeInstanceId;
import restudio.resync.flow.identity.PinId;
import restudio.resync.flow.type.TypeExpr;
import restudio.resync.flow.type.TypeReference;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Collectors;

public final class CoreFunctionExtraction {
    private static final TypeExpr EXECUTION = TypeExpr.named(TypeReference.of("builtin", "execution"));
    private final GraphDocument source;
    private final Set<NodeInstanceId> selected;
    private final List<GraphNode> chosen;
    private final List<GraphConnection> internal;
    private final Map<GraphConnection, FunctionParameterContract> inputs;
    private final Map<GraphConnection, FunctionParameterContract> outputs;
    private final GraphConnection entry;
    private final List<GraphConnection> exits;
    private final List<GraphEndpoint> terminalOutputs;
    private final String fingerprint;

    public CoreFunctionExtraction(GraphDocument source, Set<NodeInstanceId> selected,
                           BiFunction<GraphEndpoint, Boolean, TypeExpr> types,
                           Function<GraphNode, List<GraphEndpoint>> flowOutputs) {
        this.source = source;
        this.selected = Set.copyOf(selected);
        chosen = source.nodes().stream().filter(node -> selected.contains(node.instanceId())).toList();
        List<GraphConnection> touching = source.connections().stream().filter(this::touchesSelection).toList();
        internal = touching.stream().filter(connection -> selected.contains(connection.source().nodeId())
            && selected.contains(connection.target().nodeId())).toList();
        List<GraphConnection> into = touching.stream().filter(connection -> !selected.contains(connection.source().nodeId())).toList();
        List<GraphConnection> out = touching.stream().filter(connection -> !selected.contains(connection.target().nodeId())).toList();
        List<GraphConnection> entries = into.stream().filter(connection -> EXECUTION.equals(types.apply(connection.target(), true))).toList();
        if (entries.size() != 1) throw new IllegalArgumentException("Select Nodes With One Incoming Execution Wire");
        entry = entries.getFirst();
        exits = out.stream().filter(connection -> EXECUTION.equals(types.apply(connection.source(), false))).toList();
        if (exits.stream().map(GraphConnection::source).distinct().count() > 1) {
            throw new IllegalArgumentException("Select Nodes With One Outgoing Execution Path");
        }
        Set<GraphEndpoint> routed = internal.stream().map(GraphConnection::source).collect(Collectors.toSet());
        terminalOutputs = exits.isEmpty() ? chosen.stream().flatMap(node -> flowOutputs.apply(node).stream())
            .filter(endpoint -> !routed.contains(endpoint)).toList() : List.of(exits.getFirst().source());
        if (terminalOutputs.isEmpty()) throw new IllegalArgumentException("The Selected Nodes Need An Execution Output");
        inputs = parameters(into.stream().filter(connection -> connection != entry).toList(), types, true);
        outputs = parameters(out.stream().filter(connection -> !exits.contains(connection)).toList(), types, false);
        fingerprint = fingerprint(source);
    }

    public GraphDocument source() { return source; }

    public boolean matches(GraphDocument current) {
        return current == source || current != null && source.resource().equals(current.resource())
            && fingerprint.equals(fingerprint(current));
    }

    private String fingerprint(GraphDocument graph) {
        List<GraphConnection> connections = graph.connections().stream().filter(this::touchesSelection).toList();
        Set<NodeInstanceId> affected = new HashSet<>(selected);
        for (GraphConnection connection : connections) {
            affected.add(connection.source().nodeId());
            affected.add(connection.target().nodeId());
        }
        List<GraphNode> nodes = graph.nodes().stream().filter(node -> affected.contains(node.instanceId())).toList();
        return new GraphDocument(graph.schemaVersion(), graph.resource(), source.revision(), source.catalogBinding(),
            Set.of(), nodes, connections, passthroughs(graph, nodes, connections), graph.variables(),
            graph.functions().stream().map(binding -> new FunctionBinding(binding.function(), 0,
                binding.inputs(), binding.outputs(), binding.unknown().contains("catalogRevision")
                    ? binding.unknown().with("catalogRevision", 0L) : binding.unknown())).toList(),
            OpaqueData.empty()).checksum().canonicalText();
    }

    public void initialize(CoreGraphEditorSession session, Boundary start, Boundary end,
                           Set<ContractRef<CapabilityId>> capabilities) {
        FunctionSourceDocument template = session.functionSourceDocument();
        GraphDocument graph = template.graph();
        GraphNode startNode = boundary(graph, start);
        GraphNode endNode = boundary(graph, end);
        List<GraphNode> nodes = new ArrayList<>(graph.nodes());
        nodes.addAll(chosen);
        List<GraphConnection> connections = new ArrayList<>(internal);
        connections.add(new GraphConnection(entry.connectionId(),
            new GraphEndpoint(startNode.instanceId(), start.flowPin()), entry.target(), entry.unknown()));
        GraphEndpoint functionExit = new GraphEndpoint(endNode.instanceId(), end.flowPin());
        if (exits.isEmpty()) {
            for (GraphEndpoint output : terminalOutputs) {
                connections.add(new GraphConnection(ConnectionId.interactive(), output, functionExit));
            }
        } else {
            GraphConnection exit = exits.getFirst();
            connections.add(new GraphConnection(exit.connectionId(), exit.source(), functionExit, exit.unknown()));
        }
        inputs.forEach((wire, parameter) -> connections.add(new GraphConnection(wire.connectionId(),
            new GraphEndpoint(startNode.instanceId(), boundaryPin(parameter, false)), wire.target(), wire.unknown())));
        outputs.entrySet().stream().collect(Collectors.toMap(Map.Entry::getValue, Map.Entry::getKey,
                (first, second) -> first, LinkedHashMap::new)).forEach((parameter, wire) -> connections.add(new GraphConnection(
                    wire.connectionId(), wire.source(), new GraphEndpoint(endNode.instanceId(), boundaryPin(parameter, true)), wire.unknown())));
        Set<ContractRef<CapabilityId>> required = new LinkedHashSet<>(graph.requiredCapabilities());
        required.addAll(capabilities);
        FunctionSignature signature = template.signature();
        FunctionSignature extracted = new FunctionSignature(signature.function(), signature.revision(),
            List.copyOf(inputs.values()), outputs.values().stream().distinct().toList(), signature.unknown());
        session.replaceFunctionSource(new FunctionSourceDocument(extracted, new GraphDocument(graph.schemaVersion(),
            graph.resource(), graph.revision(), graph.catalogBinding(), required, nodes, connections,
            passthroughs(source, nodes, connections), graph.variables(), source.functions(), graph.unknown()), template.unknown()));
        double minX = chosen.stream().mapToDouble(GraphNode::x).min().orElseThrow();
        double maxX = chosen.stream().mapToDouble(GraphNode::x).max().orElseThrow();
        double minY = chosen.stream().mapToDouble(GraphNode::y).min().orElseThrow();
        session.setNodePosition(startNode.instanceId(), minX - 220, minY);
        session.setNodePosition(endNode.instanceId(), maxX + 220, minY);
    }

    public GraphDocument replace(GraphDocument current, GraphNode call, Set<ContractRef<CapabilityId>> callCapabilities,
                                 FunctionSourceDocument created) {
        List<GraphNode> nodes = new ArrayList<>(current.nodes().stream().filter(node -> !selected.contains(node.instanceId())).toList());
        nodes.add(call);
        List<GraphConnection> connections = new ArrayList<>();
        for (GraphConnection wire : current.connections()) {
            if (!touchesSelection(wire)) connections.add(wire);
            else if (wire.equals(entry)) connections.add(new GraphConnection(wire.connectionId(), wire.source(),
                new GraphEndpoint(call.instanceId(), PinId.of("flow")), wire.unknown()));
            else if (exits.contains(wire)) connections.add(new GraphConnection(wire.connectionId(),
                new GraphEndpoint(call.instanceId(), PinId.of("output_flow")), wire.target(), wire.unknown()));
            else if (inputs.containsKey(wire)) connections.add(new GraphConnection(wire.connectionId(), wire.source(),
                new GraphEndpoint(call.instanceId(), boundaryPin(inputs.get(wire), true)), wire.unknown()));
            else if (outputs.containsKey(wire)) connections.add(new GraphConnection(wire.connectionId(),
                new GraphEndpoint(call.instanceId(), boundaryPin(outputs.get(wire), false)), wire.target(), wire.unknown()));
        }
        Set<ContractRef<CapabilityId>> required = new LinkedHashSet<>(current.requiredCapabilities());
        required.addAll(callCapabilities);
        FunctionSignature signature = created.signature();
        List<FunctionBinding> functions = new ArrayList<>(current.functions());
        functions.removeIf(binding -> binding.function().equals(created.graph().resource()));
        functions.add(new FunctionBinding(created.graph().resource(), signature.revision().value(),
            signature.inputs().stream().map(CoreFunctionExtraction::bindingParameter).toList(),
            signature.outputs().stream().map(CoreFunctionExtraction::bindingParameter).toList()));
        return new GraphDocument(current.schemaVersion(), current.resource(), current.revision(), current.catalogBinding(),
            required, nodes, connections, passthroughs(current, nodes, connections), current.variables(), functions, current.unknown());
    }

    public double x() { return chosen.stream().mapToDouble(GraphNode::x).average().orElseThrow(); }

    public double y() { return chosen.stream().mapToDouble(GraphNode::y).average().orElseThrow(); }

    public List<FunctionParameterContract> parameters(boolean input) {
        return (input ? inputs : outputs).values().stream().distinct().toList();
    }

    private boolean touchesSelection(GraphConnection wire) {
        return selected.contains(wire.source().nodeId()) || selected.contains(wire.target().nodeId());
    }

    public record Boundary(ContractRef<NodeId> nodeIdentity, PinId flowPin) {}

    private static GraphNode boundary(GraphDocument graph, Boundary intent) {
        return graph.nodes().stream().filter(node -> node.definition().equals(intent.nodeIdentity())).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Function Boundary Is Unavailable"));
    }

    private static PinId boundaryPin(FunctionParameterContract parameter, boolean input) {
        return FunctionBoundaryPins.parameterPin(parameter.id(), input ? CatalogNodeDescriptor.Direction.INPUT
            : CatalogNodeDescriptor.Direction.OUTPUT);
    }

    private static FunctionParameter bindingParameter(FunctionParameterContract parameter) {
        return new FunctionParameter(parameter.id(), parameter.unknown().get("name") instanceof String name && !name.isBlank()
            ? name : parameter.id().canonicalText(), parameter.type(), "", parameter.defaultValue());
    }

    private static Map<GraphConnection, FunctionParameterContract> parameters(List<GraphConnection> wires,
            BiFunction<GraphEndpoint, Boolean, TypeExpr> types, boolean input) {
        Map<GraphConnection, FunctionParameterContract> parameters = new LinkedHashMap<>();
        Map<GraphEndpoint, FunctionParameterContract> bySource = new LinkedHashMap<>();
        Set<String> names = new HashSet<>();
        for (GraphConnection wire : wires) {
            GraphEndpoint endpoint = wire.source();
            FunctionParameterContract parameter = input ? null : bySource.get(endpoint);
            if (parameter == null) {
                TypeExpr type = types.apply(endpoint, false);
                if (type == null || type.equals(EXECUTION)) throw new IllegalArgumentException("A Boundary Pin Type Is Unavailable");
                String base = (input ? wire.target() : endpoint).pinId().canonicalText().replaceAll("[^a-zA-Z0-9_]", "_");
                String name = base;
                for (int index = 2; !names.add(name); index++) name = base + "_" + index;
                parameter = new FunctionParameterContract(FunctionParameterId.interactive(), type, true, null, Map.of("name", name));
                bySource.put(endpoint, parameter);
            }
            parameters.put(wire, parameter);
        }
        return parameters;
    }

    private static List<GraphPassthrough> passthroughs(GraphDocument graph, List<GraphNode> nodes, List<GraphConnection> wires) {
        Set<NodeInstanceId> nodeIds = nodes.stream().map(GraphNode::instanceId).collect(Collectors.toSet());
        Set<ConnectionId> wireIds = wires.stream().map(GraphConnection::connectionId).collect(Collectors.toSet());
        return graph.passthroughs().stream().filter(value -> nodeIds.contains(value.nodeId()))
            .map(value -> new GraphPassthrough(value.nodeId(), value.inputPin(), value.connectionIds().stream()
                .filter(wireIds::contains).toList(), value.unknown())).toList();
    }

}
