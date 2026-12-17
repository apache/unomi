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
package org.apache.unomi.router.services;

import org.apache.unomi.api.ExecutionContext;
import org.apache.unomi.api.Item;
import org.apache.unomi.api.services.ExecutionContextManager;
import org.apache.unomi.persistence.spi.PersistenceService;
import org.apache.unomi.router.api.ImportConfiguration;
import org.apache.unomi.router.api.RouterConstants;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ImportConfigurationServiceImplTest {

    private static final String TENANT_ID = "tenant-a";

    private final Map<String, Item> storedItems = new HashMap<>();
    private final Map<String, Map<String, RouterConstants.CONFIG_CAMEL_REFRESH>> seenDuringSave = new HashMap<>();
    private ImportConfigurationServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new ImportConfigurationServiceImpl();

        ExecutionContextManager executionContextManager = mock(ExecutionContextManager.class);
        when(executionContextManager.getCurrentContext())
                .thenReturn(new ExecutionContext(TENANT_ID, Collections.emptySet(), Collections.emptySet()));
        service.setExecutionContextManager(executionContextManager);

        PersistenceService persistenceService = mock(PersistenceService.class);
        when(persistenceService.save(any(Item.class))).thenAnswer(invocation -> {
            // The route update task of the router runs every second on its own thread, and can run here.
            seenDuringSave.putAll(service.consumeConfigsToBeRefresh());
            Item item = invocation.getArgument(0);
            storedItems.put(item.getItemId(), item);
            return true;
        });
        when(persistenceService.load(anyString(), eq(ImportConfiguration.class)))
                .thenAnswer(invocation -> storedItems.get(invocation.<String>getArgument(0)));
        service.setPersistenceService(persistenceService);
    }

    @Test
    void save_withRouteUpdate_savesTheConfigurationBeforeTheRouteUpdateSeesIt() {
        ImportConfiguration importConfiguration = new ImportConfiguration();
        importConfiguration.setItemId("import-1");

        ImportConfiguration saved = service.save(importConfiguration, true);

        assertTrue(seenDuringSave.isEmpty(), "The route update must not see the configuration before it is saved");
        assertEquals("import-1", saved.getItemId());
        assertEquals(RouterConstants.CONFIG_CAMEL_REFRESH.UPDATED, service.consumeConfigsToBeRefresh().get(TENANT_ID).get("import-1"));
    }

    @Test
    void save_withoutRouteUpdate_queuesNoRouteUpdate() {
        ImportConfiguration importConfiguration = new ImportConfiguration();
        importConfiguration.setItemId("import-2");

        service.save(importConfiguration, false);

        assertTrue(service.consumeConfigsToBeRefresh().isEmpty());
        assertEquals(importConfiguration, storedItems.get("import-2"));
    }
}
