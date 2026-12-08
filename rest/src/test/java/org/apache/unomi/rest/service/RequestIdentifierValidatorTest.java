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
package org.apache.unomi.rest.service;

import org.apache.unomi.rest.exception.InvalidRequestException;
import org.apache.unomi.schema.api.SchemaService;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class RequestIdentifierValidatorTest {

    private final AtomicInteger isValidCalls = new AtomicInteger();

    /**
     * Returns a {@link SchemaService} that answers {@code valid} for the requestIds schema and counts the calls.
     */
    private SchemaService schemaService(boolean valid) {
        return (SchemaService) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{SchemaService.class},
                (proxy, method, args) -> {
                    if (!"isValid".equals(method.getName())) {
                        throw new UnsupportedOperationException(method.getName());
                    }
                    isValidCalls.incrementAndGet();
                    assertEquals(RequestIdentifierValidator.REQUEST_IDS_SCHEMA, args[1]);
                    return valid;
                });
    }

    @Test
    public void requireValidSessionId_skipsNull() {
        RequestIdentifierValidator.requireValidSessionId(schemaService(false), null);
        assertEquals(0, isValidCalls.get());
    }

    @Test
    public void requireValidSessionId_acceptsSchemaMatch() {
        RequestIdentifierValidator.requireValidSessionId(schemaService(true), "dummy-session-id");
        assertEquals(1, isValidCalls.get());
    }

    @Test
    public void requireValidSessionId_rejectsSchemaMismatch() {
        assertThrows(InvalidRequestException.class,
                () -> RequestIdentifierValidator.requireValidSessionId(schemaService(false), "<script>alert();</script>"));
    }
}
