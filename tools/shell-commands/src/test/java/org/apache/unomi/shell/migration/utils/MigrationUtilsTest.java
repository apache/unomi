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
package org.apache.unomi.shell.migration.utils;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class MigrationUtilsTest {

    private static final String UNOMI_EVENT_MAPPING = "{\"dynamic_templates\":[{\"all\":{\"match\":\"*\",\"match_mapping_type\":\"string\","
            + "\"mapping\":{\"type\":\"text\",\"analyzer\":\"folding\"}}}],"
            + "\"properties\":{\"flattenedProperties\":{\"type\":\"flattened\"},\"timeStamp\":{\"type\":\"date\"},"
            + "\"source\":{\"properties\":{\"itemId\":{\"type\":\"keyword\"}}}}}";

    @Test
    public void testFindMappingDifferencesAcceptsTheMappingOfUnomi() {
        String indexMapping = "{\"dynamic_templates\":[{\"all\":{\"match\":\"*\",\"match_mapping_type\":\"string\","
                + "\"mapping\":{\"type\":\"text\",\"analyzer\":\"folding\"}}}],"
                + "\"properties\":{\"flattenedProperties\":{\"type\":\"flattened\"},\"timeStamp\":{\"type\":\"date\"},"
                + "\"source\":{\"properties\":{\"itemId\":{\"type\":\"keyword\"}}},\"scope\":{\"type\":\"text\"}}}";

        assertTrue(MigrationUtils.findMappingDifferences(indexMapping, UNOMI_EVENT_MAPPING).isEmpty());
    }

    @Test
    public void testFindMappingDifferencesIgnoresAFieldThatTheIndexDoesNotMap() {
        String indexMapping = "{\"dynamic_templates\":[{\"all\":{}}],\"properties\":{\"timeStamp\":{\"type\":\"date\"}}}";

        assertTrue(MigrationUtils.findMappingDifferences(indexMapping, UNOMI_EVENT_MAPPING).isEmpty());
    }

    @Test
    public void testFindMappingDifferencesReportsTheDefaultDynamicMapping() {
        String indexMapping = "{\"properties\":{\"flattenedProperties\":{\"properties\":{\"pageInfo\":{\"type\":\"text\"}}},"
                + "\"timeStamp\":{\"type\":\"date\"},"
                + "\"source\":{\"properties\":{\"itemId\":{\"type\":\"text\"}}}}}";

        assertEquals(Arrays.asList("dynamic_templates: missing", "flattenedProperties: object instead of flattened",
                "source.itemId: text instead of keyword"), MigrationUtils.findMappingDifferences(indexMapping, UNOMI_EVENT_MAPPING));
    }
}
