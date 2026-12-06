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
package org.apache.unomi.graphql.utils;

import org.apache.unomi.api.conditions.Condition;
import org.apache.unomi.api.conditions.ConditionType;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * The values given to {@link ConditionBuilder} are plain values: text written as a parameter reference
 * or as a script is refused instead of being resolved later by the query layer.
 */
class ConditionBuilderTest {

    private final ConditionType type = mock(ConditionType.class);

    private ConditionBuilder builder() {
        return ConditionBuilder.create(type).property("profileId").operator("equals");
    }

    @Test
    void plainValuesAreKept() {
        final Condition condition = builder()
                .parameter("propertyValue", "a parameter::b script::c")
                .parameter("propertyValues", Arrays.asList("one", "two"))
                .parameter("propertyValueInteger", 3)
                .build();

        assertEquals("a parameter::b script::c", condition.getParameter("propertyValue"));
        assertEquals(Arrays.asList("one", "two"), condition.getParameter("propertyValues"));
        assertEquals(3, condition.getParameter("propertyValueInteger"));
    }

    @Test
    void aValueWrittenAsAParameterReferenceIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> builder().parameter("propertyValue", "parameter::x").build());
        assertThrows(IllegalArgumentException.class, () -> builder().eq("parameter::x").build());
    }

    @Test
    void aValueWrittenAsAScriptIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> builder().parameter("propertyValue", "script::x").build());
    }

    @Test
    void aPropertyNameOrOperatorWrittenAsAReferenceIsRefused() {
        assertThrows(IllegalArgumentException.class,
                () -> ConditionBuilder.create(type).property("parameter::x").operator("equals").build());
        assertThrows(IllegalArgumentException.class,
                () -> ConditionBuilder.create(type).property("profileId").operator("script::x").build());
    }

    @Test
    void valuesInsideListsAndMapsAreChecked() {
        assertThrows(IllegalArgumentException.class,
                () -> builder().parameter("propertyValues", Arrays.asList("one", "parameter::x")).build());
        assertThrows(IllegalArgumentException.class,
                () -> builder().values(Arrays.asList("script::x")).build());
        assertThrows(IllegalArgumentException.class,
                () -> builder().parameter("center", Collections.singletonMap("lat", "parameter::x")).build());
    }

    @Test
    void aNestedConditionIsNotCheckedAgain() {
        final Condition nested = new Condition(type);
        nested.setParameter("propertyValue", "parameter::x");

        final Condition condition = ConditionBuilder.create(type)
                .parameter("subConditions", Collections.singletonList(nested))
                .build();

        assertSame(nested, ((java.util.List<?>) condition.getParameter("subConditions")).get(0));
    }
}
