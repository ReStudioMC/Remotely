package redxax.oxy.remotely.data.flow;

import redxax.oxy.remotely.flow.registry.NodeDefinition;
import restudio.resync.flow.graph.PropertyFamilyPins;
import restudio.resync.flow.type.TypeExpr;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class PropertyFamilyPinModel {
    private PropertyFamilyPinModel() {
    }

    public static boolean enabled(NodeDefinition definition) {
        return definition != null && PropertyFamilyPins.enabled(definition.getHandlerConfig());
    }

    public static String property(NodeDefinition definition, Map<String, Object> values) {
        Object selected = values == null ? null : values.get("property");
        if (selected instanceof String text) return text;
        return definition.getInputs().stream().filter(pin -> pin.getId().canonicalText().equals("property"))
            .map(NodeDefinition.PinDefinition::getDefaultValue).filter(Objects::nonNull).findFirst().orElse("");
    }

    public static NodeDefinition.PinDefinition output(NodeDefinition definition, String property) {
        NodeDefinition.PinDefinition output = definition.getOutputs().stream().filter(pin -> Objects.equals(property, pin.getVisibleWhen().get("property")))
            .findFirst().orElse(null);
        if (output != null) return output;
        Object properties = definition.getHandlerConfig() != null ? definition.getHandlerConfig().get("propertyPins") : null;
        return properties instanceof Map<?, ?> pins && pins.get(property) instanceof NodeDefinition.PinDefinition pin ? pin : null;
    }

    public static List<String> actions(NodeDefinition definition, String property, List<String> declared) {
        Object supported = definition.getHandlerConfig() != null ? definition.getHandlerConfig().get("propertyActions") : null;
        if (supported instanceof Map<?, ?> properties && properties.get(property) instanceof List<?> actions) {
            return declared.stream().filter(action -> actions.contains(action)
                || action.equals("execute") && actions.contains("do")).toList();
        }
        Map<String, TypeExpr> types = new LinkedHashMap<>();
        for (NodeDefinition.PinDefinition pin : definition.getOutputs()) {
            String selected = pin.getVisibleWhen().get("property");
            if (selected != null && pin.getTypedType() != null) types.put(selected, pin.getTypedType());
        }
        return PropertyFamilyPins.actions(types, property, declared);
    }

    public static NodeDefinition.PinDefinition effective(NodeDefinition definition, NodeDefinition.PinDefinition pin,
                                                           String property, boolean linkedProperty) {
        if (!enabled(definition) || linkedProperty) return pin;
        if (pin.getId().canonicalText().equals("action")) {
            List<String> options = actions(definition, property, pin.getOptions());
            String fallback = options.contains(pin.getDefaultValue()) ? pin.getDefaultValue() : options.isEmpty() ? null : options.getFirst();
            return copy(pin, pin, options, fallback);
        }
        NodeDefinition.PinDefinition output = output(definition, property);
        return PropertyFamilyPins.valuePin(pin.getId().canonicalText()) && pin.getDirection() == NodeDefinition.PinDirection.INPUT && output != null
            ? copy(pin, output, pin.getOptions(), pin.getDefaultValue()) : pin;
    }

    private static NodeDefinition.PinDefinition copy(NodeDefinition.PinDefinition source, NodeDefinition.PinDefinition type,
                                                       List<String> options, String fallback) {
        NodeDefinition.WidgetType widget = source == type ? source.getWidgetType() : switch (type.getTypeRef().getTypeId()) {
            case "boolean" -> NodeDefinition.WidgetType.TOGGLE;
            case "number", "integer", "duration", "instant" -> NodeDefinition.WidgetType.NUMBER;
            case "string" -> NodeDefinition.WidgetType.TEXT;
            case "map", "vector", "vector3" -> NodeDefinition.WidgetType.MULTILINE;
            default -> NodeDefinition.WidgetType.AUTO;
        };
        return new NodeDefinition.PinDefinition(source.getId(), source.getDisplayName(), source.getType(), source.getDirection(),
            type.getDataType(), widget, options,
            source.getOptionsSource(), source.getOptionSourceRef(), fallback, source.getConstraints(), source.getVisibleWhen(),
            source.getDescription(), source.isOptional(), type.getTypeRef(), source.getRepeatable(),
            source == type ? source.getTypedDefault() : null, type.getTypedType());
    }
}
