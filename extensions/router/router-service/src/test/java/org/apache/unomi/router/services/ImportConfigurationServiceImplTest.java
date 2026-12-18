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

import org.apache.unomi.api.Item;
import org.apache.unomi.persistence.spi.PersistenceService;
import org.apache.unomi.router.api.ImportConfiguration;
import org.apache.unomi.router.api.RouterConstants;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;

public class ImportConfigurationServiceImplTest {

    private final Map<String, Item> storedItems = new HashMap<>();
    private Runnable onSave = () -> {
    };
    private ImportConfigurationServiceImpl service;

    @Before
    public void setUp() {
        service = new ImportConfigurationServiceImpl();
        service.setPersistenceService(persistenceService());
    }

    /**
     * The route update task of the router runs every second, on its own thread, and reads the configuration of
     * each route to update. A run that starts while save() works must not see a configuration that is not saved.
     */
    @Test
    public void testSaveWritesTheConfigurationBeforeTheRouteUpdate() {
        Map<String, RouterConstants.CONFIG_CAMEL_REFRESH> seenDuringSave = new HashMap<>();
        onSave = () -> seenDuringSave.putAll(service.consumeConfigsToBeRefresh());

        ImportConfiguration saved = service.save(importConfiguration("import-1"), true);

        Assert.assertTrue("The route update must not see the configuration before it is saved", seenDuringSave.isEmpty());
        Assert.assertEquals("import-1", saved.getItemId());
        Assert.assertEquals(RouterConstants.CONFIG_CAMEL_REFRESH.UPDATED, service.consumeConfigsToBeRefresh().get("import-1"));
    }

    @Test
    public void testSaveWithoutRouteUpdate() {
        service.save(importConfiguration("import-2"), false);

        Assert.assertTrue(service.consumeConfigsToBeRefresh().isEmpty());
        Assert.assertNotNull(service.load("import-2"));
    }

    private ImportConfiguration importConfiguration(String itemId) {
        ImportConfiguration importConfiguration = new ImportConfiguration();
        importConfiguration.setItemId(itemId);
        return importConfiguration;
    }

    /**
     * A persistence service that keeps the items in memory. It runs {@link #onSave} before it stores an item.
     */
    private PersistenceService persistenceService() {
        return (PersistenceService) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{PersistenceService.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "save":
                            onSave.run();
                            Item item = (Item) args[0];
                            storedItems.put(item.getItemId(), item);
                            return true;
                        case "load":
                            return storedItems.get((String) args[0]);
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });
    }
}
