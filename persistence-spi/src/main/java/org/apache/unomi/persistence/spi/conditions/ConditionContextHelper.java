/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.unomi.persistence.spi.conditions;

import org.apache.commons.lang3.StringUtils;
import org.apache.unomi.api.Parameter;
import org.apache.unomi.api.conditions.Condition;
import org.apache.unomi.api.conditions.ConditionType;
import org.apache.unomi.api.services.ValueTypeValidator;
import org.apache.unomi.scripting.ScriptExecutor;
import org.apache.unomi.tracing.api.RequestTracer;
import org.apache.unomi.tracing.api.TracerService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Resolves parameter references and script expressions in condition parameter values.
 */
public class ConditionContextHelper {
    private static final Logger LOGGER = LoggerFactory.getLogger(ConditionContextHelper.class);

    /**
     * Prefix for parameter references in condition values.
     * Format: "parameter::key" where key is a key in the context map.
     */
    public static final String PARAMETER_REFERENCE_PREFIX = "parameter::";

    /**
     * Prefix for script expressions in condition values.
     * Format: "script::..." where ... is a script to be evaluated.
     */
    public static final String SCRIPT_EXPRESSION_PREFIX = "script::";

    /**
     * Maximum depth for resolving parameter reference chains.
     * Prevents infinite recursion and stack overflow.
     */
    private static final int MAX_RESOLUTION_DEPTH = 50;

    /**
     * Sentinel object to mark resolution errors (cycles or max depth exceeded).
     * This allows us to distinguish between missing parameters (null) and errors.
     */
    private static final Object RESOLUTION_ERROR = new Object();

    /**
     * Returned by {@link #getContextualCondition} when the condition cannot be resolved at all,
     * because a parameter reference forms a cycle, exceeds {@link #MAX_RESOLUTION_DEPTH}, or a
     * script expression could not run.
     * <p>
     * This is a different answer from {@code null}, which says the condition carries a parameter
     * reference the context does not supply. A caller drops a {@code null} condition, because an
     * unset parameter states no constraint. A caller must not drop this one: nothing is known
     * about what it would have constrained, so the caller refuses the match instead.
     */
    public static final Condition UNRESOLVABLE = new Condition();

    /**
     * Expected-type names that {@link #isTypeCompatible(String, String)} can actually reason
     * about. A mismatch against one of these is a genuine, actionable signal. Anything else is
     * a custom/registry-only type (e.g. "comparisonOperator") whose real check lives in a
     * {@link org.apache.unomi.api.services.ValueTypeValidator} that may simply not be
     * registered in this context (plain unit tests with no OSGi container) — in that case we
     * have no basis to call it a mismatch, so it must not be logged at the same severity as a
     * confirmed one.
     */
    private static final Set<String> KNOWN_PRIMITIVE_TYPES = new HashSet<>(Arrays.asList(
        "string", "integer", "long", "float", "double", "boolean", "date"));

    private static final Map<Character, String> FOLD_MAPPING = new HashMap<>();

    static {
        try {
            loadMappingFile();
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static void loadMappingFile() throws IOException {
        InputStream is = ConditionContextHelper.class.getClassLoader().getResourceAsStream("mapping-FoldToASCII.txt");
        if (is == null) {
            throw new IOException("Classpath resource 'mapping-FoldToASCII.txt' not found on classpath");
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {

            String line;
            while ((line = reader.readLine()) != null) {
                if (line.trim().isEmpty() || line.startsWith("#")) {
                    continue;
                }

                if (line.contains("=>")) {
                    String[] parts = line.split("=>");
                    if (parts.length == 2) {
                        String unicodeStr = parts[0].trim();
                        String asciiStr = parts[1].trim();

                        if (unicodeStr.startsWith("\"\\u") && unicodeStr.endsWith("\"")) {
                            String hexCode = unicodeStr.substring(3, unicodeStr.length() - 1);
                            try {
                                char unicodeChar = (char) Integer.parseInt(hexCode, 16);

                                if (asciiStr.startsWith("\"") && asciiStr.endsWith("\"")) {
                                    String asciiValue = asciiStr.substring(1, asciiStr.length() - 1);
                                    FOLD_MAPPING.put(unicodeChar, asciiValue);
                                }
                            } catch (NumberFormatException e) {
                                LOGGER.warn("Format de code Unicode invalide: {}", hexCode);
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Resolves parameter references and script expressions without type validation.
     *
     * @param condition the condition to resolve
     * @param context context map for parameter resolution
     * @param scriptExecutor executor for script expressions
     * @return the resolved condition, or {@code null} on failure
     */
    public static Condition getContextualCondition(Condition condition, Map<String, Object> context, ScriptExecutor scriptExecutor) {
        return getContextualCondition(condition, context, scriptExecutor, false, null, null);
    }

    /**
     * Resolves parameter references and script expressions in a condition,
     * with optional resolved-parameter type validation.
     *
     * @param condition the condition to resolve
     * @param context context map for parameter resolution
     * @param scriptExecutor executor for script expressions
     * @param validateParameterTypes when {@code true}, warn on resolved values that do not match the
     *                               condition type parameter definitions
     *
     * @return resolved condition with all parameter references resolved
     */
    public static Condition getContextualCondition(
        Condition condition,
        Map<String, Object> context,
        ScriptExecutor scriptExecutor,
        boolean validateParameterTypes) {
        return getContextualCondition(condition, context, scriptExecutor, validateParameterTypes, null, null);
    }

    /**
     * Resolves parameter references and script expressions in a condition,
     * with optional type validation and execution tracing.
     *
     * @param condition the condition to resolve
     * @param context context map for parameter resolution
     * @param scriptExecutor executor for script expressions
     * @param validateParameterTypes when {@code true}, warn on resolved parameter type mismatches
     * @param tracerService optional tracer service for validation warnings
     * @return resolved condition with all parameter references resolved
     */
    public static Condition getContextualCondition(
        Condition condition,
        Map<String, Object> context,
        ScriptExecutor scriptExecutor,
        boolean validateParameterTypes,
        TracerService tracerService) {
        return getContextualCondition(condition, context, scriptExecutor, validateParameterTypes, tracerService, null);
    }

    /**
     * Resolves parameter references and script expressions in a condition,
     * with optional type validation, execution tracing, and value-type validators.
     *
     * @param condition the condition to resolve
     * @param context context map for parameter resolution
     * @param scriptExecutor executor for script expressions
     * @param validateParameterTypes when {@code true}, warn on resolved parameter type mismatches
     * @param tracerService optional tracer service for validation warnings
     * @param valueTypeValidators optional validators keyed by {@link ValueTypeValidator#getValueTypeId()} (lowercase);
     *                            when {@code null}, uses {@link ValueTypeValidatorRegistry#getValidators()}
     *
     * @return resolved condition with all parameter references resolved
     */
    public static Condition getContextualCondition(
        Condition condition,
        Map<String, Object> context,
        ScriptExecutor scriptExecutor,
        boolean validateParameterTypes,
        TracerService tracerService,
        Map<String, ValueTypeValidator> valueTypeValidators) {

        Map<String, ValueTypeValidator> effectiveValidators = resolveValidators(valueTypeValidators);

        boolean needsResolution = hasContextualParameter(condition.getParameterValues());
        if (!needsResolution && !validateParameterTypes) {
            return condition;
        }

        // Ensure context is not null and merge condition's non-reference parameters into it
        // This allows parameter references to resolve from the condition's own parameters
        if (context == null) {
            context = new HashMap<>();
        }
        // Merge condition's parameters into context (for parameter reference resolution)
        // Only merge non-reference/script values to avoid overwriting resolved values
        for (Map.Entry<String, Object> entry : condition.getParameterValues().entrySet()) {
            Object value = entry.getValue();
            if (!isParameterReference(value) && !(value instanceof String && ((String) value).startsWith(SCRIPT_EXPRESSION_PREFIX))) {
                if (!context.containsKey(entry.getKey())) {
                    context.put(entry.getKey(), value);
                }
            }
        }

        Map<String, Parameter> parameterDefs = null;
        if (validateParameterTypes) {
            ConditionType conditionType = condition.getConditionType();
            if (conditionType != null && conditionType.getParameters() != null) {
                parameterDefs = new HashMap<>();
                for (Parameter param : conditionType.getParameters()) {
                    parameterDefs.put(param.getId(), param);
                }
            }
        }

        Object rawValues = parseParameterWithValidation(
            context, condition.getParameterValues(), scriptExecutor,
            parameterDefs, tracerService, condition.getConditionTypeId(), effectiveValidators);

        if (rawValues == RESOLUTION_ERROR) {
            return UNRESOLVABLE;
        }
        if (rawValues == null) {
            return null;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> values = (Map<String, Object>) rawValues;
        Condition n = new Condition(condition.getConditionType());
        n.setParameterValues(values);

        return n;
    }

    @SuppressWarnings("unchecked")
    private static Object parseParameter(Map<String, Object> context, Object value, ScriptExecutor scriptExecutor) {
        return parseParameterWithValidation(context, value, scriptExecutor, null, null, null, resolveValidators(null));
    }

    private static Map<String, ValueTypeValidator> resolveValidators(Map<String, ValueTypeValidator> valueTypeValidators) {
        return valueTypeValidators != null ? valueTypeValidators : ValueTypeValidatorRegistry.getValidators();
    }

    @SuppressWarnings("unchecked")
    private static Object parseParameterWithValidation(
        Map<String, Object> context,
        Object value,
        ScriptExecutor scriptExecutor,
        Map<String, Parameter> parameterDefs,
        TracerService tracerService,
        String conditionTypeId,
        Map<String, ValueTypeValidator> valueTypeValidators) {

        return parseParameterWithValidationRecursive(
            context, value, scriptExecutor, parameterDefs,
            tracerService, conditionTypeId, valueTypeValidators, new HashSet<>(), 0);
    }

    /**
     * Recursively resolves parameter references and script expressions,
     * handling chains of references and detecting cycles.
     *
     * @param context context map for parameter resolution
     * @param value the value to resolve
     * @param scriptExecutor executor for script expressions
     * @param parameterDefs optional parameter definitions for validation
     * @param tracerService optional tracer service for warnings
     * @param conditionTypeId condition type ID for context
     * @param resolutionChain set of parameter keys/scripts already being resolved (for cycle detection)
     * @param depth current resolution depth
     * @return resolved value, or null if cycle detected or max depth exceeded
     */
    @SuppressWarnings("unchecked")
    private static Object parseParameterWithValidationRecursive(
        Map<String, Object> context,
        Object value,
        ScriptExecutor scriptExecutor,
        Map<String, Parameter> parameterDefs,
        TracerService tracerService,
        String conditionTypeId,
        Map<String, ValueTypeValidator> valueTypeValidators,
        Set<String> resolutionChain,
        int depth) {

        // Check maximum depth to prevent stack overflow
        if (depth >= MAX_RESOLUTION_DEPTH) {
            String message = String.format(
                "Maximum resolution depth (%d) exceeded when resolving parameter reference. " +
                "Possible infinite chain or very deep nesting. Resolution chain: %s",
                MAX_RESOLUTION_DEPTH, resolutionChain);
            LOGGER.error(message);
            if (tracerService != null && tracerService.isTracingEnabled()) {
                RequestTracer tracer = tracerService.getCurrentTracer();
                if (tracer != null && tracer.isEnabled()) {
                    Map<String, Object> traceContext = new HashMap<>();
                    traceContext.put("maxDepth", MAX_RESOLUTION_DEPTH);
                    traceContext.put("resolutionChain", new ArrayList<>(resolutionChain));
                    traceContext.put("conditionTypeId", conditionTypeId);
                    tracer.trace("Parameter resolution depth exceeded", traceContext);
                }
            }
            return RESOLUTION_ERROR;
        }

        if (isParameterReference(value)) {
            String s = (String) value;
            String referenceKey = s; // Use full string as key for cycle detection

            // Check for cyclic reference
            if (resolutionChain.contains(referenceKey)) {
                String message = String.format(
                    "Circular parameter reference detected: %s. Resolution chain: %s",
                    referenceKey, resolutionChain);
                LOGGER.warn(message);
                if (tracerService != null && tracerService.isTracingEnabled()) {
                    RequestTracer tracer = tracerService.getCurrentTracer();
                    if (tracer != null && tracer.isEnabled()) {
                        Map<String, Object> traceContext = new HashMap<>();
                        traceContext.put("circularReference", referenceKey);
                        traceContext.put("resolutionChain", new ArrayList<>(resolutionChain));
                        traceContext.put("conditionTypeId", conditionTypeId);
                        tracer.trace("Circular parameter reference detected", traceContext);
                    }
                }
                // Return a special marker to indicate cycle (we'll check for this in Map processing)
                return RESOLUTION_ERROR;
            }

            // Add to resolution chain
            resolutionChain.add(referenceKey);

            try {
                Object resolvedValue = null;

                if (s.startsWith(PARAMETER_REFERENCE_PREFIX)) {
                    String paramKey = StringUtils.substringAfter(s, PARAMETER_REFERENCE_PREFIX);
                    resolvedValue = context.get(paramKey);

                    if (resolvedValue == null) {
                        LOGGER.debug("Parameter reference '{}' not found in context", paramKey);
                    }
                } else if (s.startsWith(SCRIPT_EXPRESSION_PREFIX)) {
                    if (scriptExecutor == null) {
                        LOGGER.warn("Script executor is null, cannot execute script expression: {}", s);
                        return RESOLUTION_ERROR;
                    }
                    String script = StringUtils.substringAfter(s, SCRIPT_EXPRESSION_PREFIX);
                    resolvedValue = scriptExecutor.execute(script, context);
                }

                // If resolved value is itself a parameter reference, continue resolving
                if (resolvedValue != null && isParameterReference(resolvedValue)) {
                    Object furtherResolved = parseParameterWithValidationRecursive(
                        context, resolvedValue, scriptExecutor, parameterDefs,
                        tracerService, conditionTypeId, valueTypeValidators, resolutionChain, depth + 1);
                    // If further resolution returns null due to cycle or max depth, propagate it
                    // But if it's just a missing parameter, return null (not a cycle)
                    return furtherResolved;
                }

                // Return resolved value (can be null if parameter not found, which is valid)
                return resolvedValue;
            } finally {
                // Remove from resolution chain when done (allows same reference at different levels)
                resolutionChain.remove(referenceKey);
            }
        } else if (value instanceof Map) {
            Map<String, Object> values = new HashMap<String, Object>();
            for (Map.Entry<String, Object> entry : ((Map<String, Object>) value).entrySet()) {
                String paramName = entry.getKey();
                Object paramValue = entry.getValue();
                Parameter paramDef = parameterDefs != null ? parameterDefs.get(paramName) : null;

                Object parameter = parseParameterWithValidationRecursive(
                    context, paramValue, scriptExecutor, parameterDefs,
                    tracerService, conditionTypeId, valueTypeValidators, resolutionChain, depth);

                // Propagate the error marker so the caller can tell a broken reference from an
                // unset one.
                if (parameter == RESOLUTION_ERROR) {
                    return RESOLUTION_ERROR;
                }

                // A parameter reference the context does not supply voids the whole condition, so
                // that the caller drops it. This is how an optional condition parameter works: a
                // pageViewEventCondition with no pagePath must not become "pagePath equals null",
                // which matches no page at all.
                if (parameter == null && isParameterReference(paramValue)) {
                    return null;
                }

                // Validate type if parameter definition is available and value is not null
                if (parameter != null && paramDef != null && paramDef.getType() != null) {
                    validateParameterType(paramName, parameter, paramDef,
                        conditionTypeId, tracerService, valueTypeValidators);
                }

                // Always put the value, even if null (missing parameter is valid)
                values.put(entry.getKey(), parameter);
            }
            return values;
        } else if (value instanceof List) {
            List<Object> values = new ArrayList<Object>();
            for (Object o : ((List<?>) value)) {
                Object parameter = parseParameterWithValidationRecursive(
                    context, o, scriptExecutor, parameterDefs,
                    tracerService, conditionTypeId, valueTypeValidators, resolutionChain, depth);
                // If resolution returned an error marker, skip this element
                if (parameter == RESOLUTION_ERROR) {
                    continue;
                }
                // Add the value, even if null (missing parameter is valid in lists)
                values.add(parameter);
            }
            return values;
        }
        return value;
    }

    /**
     * Validates that a resolved parameter value matches the expected type.
     * Logs warnings via tracer if type mismatch is detected.
     *
     * @param paramName parameter name
     * @param resolvedValue resolved parameter value
     * @param paramDef parameter definition
     * @param conditionTypeId condition type ID for context
     * @param tracerService optional tracer service
     */
    private static void validateParameterType(
        String paramName,
        Object resolvedValue,
        Parameter paramDef,
        String conditionTypeId,
        TracerService tracerService,
        Map<String, ValueTypeValidator> valueTypeValidators) {

        if (resolvedValue == null || paramDef == null || paramDef.getType() == null) {
            return;
        }

        if (paramDef.isMultivalued()) {
            if (!(resolvedValue instanceof Collection)) {
                String message = String.format(
                    "Parameter '%s' in condition type '%s' must be a collection for multivalued parameter",
                    paramName, conditionTypeId);
                LOGGER.warn(message + " (value type: {})", getValueType(resolvedValue));
                traceParameterTypeMismatch(tracerService, paramName, "collection", getValueType(resolvedValue),
                    resolvedValue, conditionTypeId);
                return;
            }
            int index = 0;
            for (Object item : (Collection<?>) resolvedValue) {
                if (item != null) {
                    validateSingleParameterValue(
                        paramName + "[" + index + "]", item, paramDef, conditionTypeId, tracerService, valueTypeValidators);
                }
                index++;
            }
            return;
        }

        if (resolvedValue instanceof Collection) {
            String message = String.format(
                "Parameter '%s' in condition type '%s' cannot be a collection for non-multivalued parameter",
                paramName, conditionTypeId);
            LOGGER.warn(message + " (value: {})", resolvedValue);
            traceParameterTypeMismatch(tracerService, paramName, paramDef.getType().toLowerCase(Locale.ROOT),
                "collection", resolvedValue, conditionTypeId);
            return;
        }

        validateSingleParameterValue(paramName, resolvedValue, paramDef, conditionTypeId, tracerService, valueTypeValidators);
    }

    private static void validateSingleParameterValue(
        String paramName,
        Object resolvedValue,
        Parameter paramDef,
        String conditionTypeId,
        TracerService tracerService,
        Map<String, ValueTypeValidator> valueTypeValidators) {

        String expectedType = paramDef.getType().toLowerCase(Locale.ROOT);

        ValueTypeValidator validator = valueTypeValidators.get(expectedType);
        if (validator != null) {
            if (!validator.validate(resolvedValue)) {
                String message = String.format(
                    "Parameter '%s' in condition type '%s' has invalid value for type '%s'",
                    paramName, conditionTypeId, expectedType);
                LOGGER.warn(message + " (value: {}). {}", resolvedValue, validator.getValueTypeDescription());
                traceParameterTypeMismatch(tracerService, paramName, expectedType, getValueType(resolvedValue),
                    resolvedValue, conditionTypeId);
            }
            return;
        }

        String actualType = getValueType(resolvedValue);

        // No registered validator for this type (e.g. plain unit tests with no OSGi container running,
        // so ValueTypeValidatorRegistry is empty). "date" parameters are almost always ISO-8601 strings
        // here too, so fall back to the same canonical parser the built-in date validator uses, rather
        // than the coarser actualType/expectedType string matching below.
        boolean compatible = "date".equals(expectedType)
            ? DateUtils.getDate(resolvedValue) != null
            : isTypeCompatible(actualType, expectedType);

        if (!compatible) {
            String message = String.format(
                "Parameter '%s' in condition type '%s' resolved to type '%s' but expected '%s'",
                paramName, conditionTypeId, actualType, expectedType);

            // Only a mismatch against a type isTypeCompatible() truly understands is a
            // confirmed problem worth a WARN. expectedType naming a custom/registry-only type
            // (e.g. "comparisonoperator") with no registered validator is inconclusive, not
            // confirmed — see KNOWN_PRIMITIVE_TYPES javadoc.
            if (KNOWN_PRIMITIVE_TYPES.contains(expectedType)) {
                LOGGER.warn(message + " (value: {})", resolvedValue);
            } else {
                LOGGER.debug(message + " (value: {}); no ValueTypeValidator registered for '{}' "
                        + "to confirm this is a real mismatch", resolvedValue, expectedType);
            }

            traceParameterTypeMismatch(tracerService, paramName, expectedType, actualType, resolvedValue, conditionTypeId);
        }
    }

    private static void traceParameterTypeMismatch(
        TracerService tracerService,
        String paramName,
        String expectedType,
        String actualType,
        Object resolvedValue,
        String conditionTypeId) {
        if (tracerService != null && tracerService.isTracingEnabled()) {
            RequestTracer tracer = tracerService.getCurrentTracer();
            if (tracer != null && tracer.isEnabled()) {
                Map<String, Object> traceContext = new HashMap<>();
                traceContext.put("parameter", paramName);
                traceContext.put("expectedType", expectedType);
                traceContext.put("actualType", actualType);
                traceContext.put("value", resolvedValue);
                traceContext.put("conditionTypeId", conditionTypeId);
                tracer.trace("Parameter type mismatch detected", traceContext);
            }
        }
    }

    /**
     * Gets the type name of a value for validation purposes.
     *
     * @param value the value to check
     * @return type name (e.g., "integer", "date", "string")
     */
    private static String getValueType(Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte) {
            return "integer";
        }
        if (value instanceof Float || value instanceof Double) {
            return "float";
        }
        if (value instanceof Boolean) {
            return "boolean";
        }
        if (value instanceof Date || value instanceof Instant ||
            value instanceof OffsetDateTime || value instanceof ZonedDateTime ||
            value instanceof LocalDateTime) {
            return "date";
        }
        if (value instanceof String) {
            return "string";
        }
        if (value instanceof Condition) {
            return "condition";
        }
        if (value instanceof Collection) {
            return "collection";
        }
        if (value instanceof Map) {
            return "object";
        }
        return value.getClass().getSimpleName().toLowerCase();
    }

    /**
     * Checks if an actual type is compatible with an expected type.
     *
     * @param actualType the actual type of the value
     * @param expectedType the expected type from parameter definition
     * @return true if types are compatible
     */
    private static boolean isTypeCompatible(String actualType, String expectedType) {
        if (actualType == null || expectedType == null) {
            return true; // Can't validate without type info
        }

        // Exact match
        if (actualType.equals(expectedType)) {
            return true;
        }

        // Integer/Long compatibility
        if (("integer".equals(expectedType) || "long".equals(expectedType)) &&
            ("integer".equals(actualType) || "long".equals(actualType))) {
            return true;
        }

        // Float/Double compatibility
        if (("float".equals(expectedType) || "double".equals(expectedType)) &&
            ("float".equals(actualType) || "double".equals(actualType))) {
            return true;
        }

        // Date compatibility (various date types)
        if ("date".equals(expectedType) &&
            (actualType.contains("date") || actualType.contains("time") ||
             actualType.contains("instant"))) {
            return true;
        }

        // String can often be converted, so be lenient
        // But log warnings for type mismatches that might indicate issues

        return false;
    }

    /**
     * Checks if a value or any nested value contains parameter references or script expressions.
     * Recursively checks Maps, Lists, Collections, and Condition objects.
     *
     * @param value the value to check
     * @return true if the value contains any parameter references or script expressions
     */
    public static boolean hasContextualParameter(Object value) {
        if (value == null) {
            return false;
        }

        // Check if value itself is a reference/script
        if (isParameterReference(value)) {
            return true;
        }

        // Check nested conditions
        if (value instanceof Condition) {
            Condition nestedCondition = (Condition) value;
            Map<String, Object> nestedParams = nestedCondition.getParameterValues();
            if (nestedParams != null) {
                for (Object nestedValue : nestedParams.values()) {
                    if (hasContextualParameter(nestedValue)) {
                        return true;
                    }
                }
            }
        } else if (value instanceof Map) {
            for (Object o : ((Map<?, ?>) value).values()) {
                if (hasContextualParameter(o)) {
                    return true;
                }
            }
        } else if (value instanceof Collection) {
            for (Object o : ((Collection<?>) value)) {
                if (hasContextualParameter(o)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Returns the given value when it is a plain value, one that holds no parameter reference and no
     * script expression. Use it for a value that a query compares as it is, such as an identifier.
     *
     * @param value the value to check, which may be a collection or a map of values
     * @param <T> the type of the value
     * @return the value
     * @throws IllegalArgumentException when the value is not a plain value
     */
    public static <T> T plainValue(T value) {
        if (hasContextualParameter(value)) {
            throw new IllegalArgumentException("The value is not a plain value");
        }
        return value;
    }

    /**
     * Checks if a value is a parameter reference or script expression that
     * needs to be resolved later.
     *
     * Parameter references use the format "parameter::key" where key is a
     * key in the context map. Script expressions use the format "script::..."
     * where ... is a script to be evaluated.
     *
     * @param value the value to check
     * @return true if the value is a parameter reference or script expression
     */
    public static boolean isParameterReference(Object value) {
        if (value instanceof String) {
            String stringValue = (String) value;
            return stringValue.startsWith(PARAMETER_REFERENCE_PREFIX) ||
                   stringValue.startsWith(SCRIPT_EXPRESSION_PREFIX);
        }
        return false;
    }

    /**
     * Folds an object's string representation to ASCII.
     *
     * @param object the object to fold
     * @return the folded string, or {@code null}
     */
    public static String forceFoldToASCII(Object object) {
        if (object != null) {
            return foldToASCII(object.toString());
        }
        return null;
    }

    /**
     * Folds each element of a collection to ASCII strings.
     *
     * @param collection the collection to fold
     * @return a new collection of folded strings, or {@code null}
     */
    public static Collection<String> forceFoldToASCII(Collection<?> collection) {
        if (collection != null) {
            return collection.stream().map(ConditionContextHelper::forceFoldToASCII).collect(Collectors.toList());
        }
        return null;
    }

    /**
     * Folds each string in an array to ASCII in place.
     *
     * @param s the string array to fold
     * @return the same array with folded elements
     */
    public static String[] foldToASCII(String[] s) {
        if (s != null) {
            for (int i = 0; i < s.length; i++) {
                s[i] = foldToASCII(s[i]);
            }
        }
        return s;
    }

    /**
     * Folds a string to ASCII using the built-in character mapping.
     *
     * @param s the string to fold
     * @return the folded string, or {@code null}
     */
    public static String foldToASCII(String s) {
        if (s == null) {
            return null;
        }

        s = s.toLowerCase();
        StringBuilder result = new StringBuilder(s.length());

        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            String mapped = FOLD_MAPPING.get(c);

            if (mapped != null) {
                result.append(mapped);
            } else {
                result.append(c);
            }
        }

        return result.toString();
    }

    /**
     * Folds string elements in a collection to ASCII.
     *
     * @param <T> the collection element type
     * @param s the collection to fold
     * @return a new collection with folded strings, or {@code null}
     */
    public static <T> Collection<T> foldToASCII(Collection<T> s) {
        if (s != null) {
            return s.stream().map(o -> {
                if (o instanceof String) {
                    return (T) ConditionContextHelper.foldToASCII((String) o);
                }
                return o;
            }).collect(Collectors.toCollection(ArrayList::new));
        }
        return null;
    }

    /**
     * Result of resolving the sub-conditions of a boolean condition against a context.
     * Unset optional parameters are omitted from {@link #getActive()}; unresolvable
     * references are omitted too and reported via {@link #hasUnresolvable()}, so AND can fail
     * closed while OR refuses only that branch's match.
     */
    public static final class ResolvedBooleanSubConditions {
        private final List<Condition> active;
        private final boolean unresolvable;

        ResolvedBooleanSubConditions(List<Condition> active, boolean unresolvable) {
            this.active = active;
            this.unresolvable = unresolvable;
        }

        /**
         * Sub-conditions that still apply after omitting unset optional parameters.
         *
         * @return the active sub-conditions; never {@code null}
         */
        public List<Condition> getActive() {
            return active;
        }

        /**
         * {@code true} when at least one sub-condition could not be resolved
         * (cycle, depth overrun, or script failure).
         *
         * @return whether an unresolvable sub-condition was seen
         */
        public boolean hasUnresolvable() {
            return unresolvable;
        }
    }

    /**
     * Resolves each boolean sub-condition against the context.
     * A sub-condition whose optional parameter is unset ({@link #getContextualCondition}
     * returns {@code null}) is left out. That is required for OR: an unset branch must not
     * count as a match. For AND, leaving it out preserves the UNOMI-982 behaviour where an
     * unset optional states no constraint.
     *
     * @param subConditions the boolean sub-conditions, may be {@code null}
     * @param context       parameter context
     * @param scriptExecutor script executor, may be {@code null} when no scripts are used
     * @return the resolved active sub-conditions and whether any were unresolvable
     */
    public static ResolvedBooleanSubConditions resolveBooleanSubConditions(
            List<Condition> subConditions,
            Map<String, Object> context,
            ScriptExecutor scriptExecutor) {
        List<Condition> active = new ArrayList<>();
        boolean unresolvable = false;
        if (subConditions == null) {
            return new ResolvedBooleanSubConditions(active, false);
        }
        for (Condition sub : subConditions) {
            if (sub == null) {
                continue;
            }
            Condition resolved = getContextualCondition(sub, context, scriptExecutor);
            if (resolved == null) {
                continue;
            }
            if (resolved == UNRESOLVABLE) {
                unresolvable = true;
                continue;
            }
            if (resolved.getConditionTypeId() == null) {
                // A copy of a sub-condition whose type is not resolved yet keeps its type id, so the
                // dispatcher can still resolve it.
                resolved.setConditionTypeId(sub.getConditionTypeId());
            }
            active.add(resolved);
        }
        return new ResolvedBooleanSubConditions(active, unresolvable);
    }

}
