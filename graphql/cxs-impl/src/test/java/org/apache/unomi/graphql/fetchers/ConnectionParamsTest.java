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
package org.apache.unomi.graphql.fetchers;

import org.apache.unomi.api.Profile;
import org.apache.unomi.graphql.fetchers.profile.ProfileLastEventsConnectionDataFetcher;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ConnectionParamsTest {

    @Test
    void defaultsToTheDefaultPageSizeFromTheStart() {
        final ConnectionParams params = ConnectionParams.create().build();

        assertEquals(ConnectionParams.DEFAULT_PAGE_SIZE, params.getSize());
        assertEquals(0, params.getOffset());
    }

    @Test
    void acceptsPageSizesFromZeroToTheMaximum() {
        assertEquals(0, ConnectionParams.create().first(0).build().getSize());
        assertEquals(ConnectionParams.MAX_PAGE_SIZE, ConnectionParams.create().first(ConnectionParams.MAX_PAGE_SIZE).build().getSize());
        assertEquals(ConnectionParams.MAX_PAGE_SIZE, ConnectionParams.create().last(ConnectionParams.MAX_PAGE_SIZE).build().getSize());
    }

    @Test
    void refusesANegativePageSize() {
        assertThrows(IllegalArgumentException.class, () -> ConnectionParams.create().first(-1).build());
        assertThrows(IllegalArgumentException.class, () -> ConnectionParams.create().last(-1).build());
    }

    @Test
    void refusesAPageSizeAboveTheMaximum() {
        assertThrows(IllegalArgumentException.class,
                () -> ConnectionParams.create().first(ConnectionParams.MAX_PAGE_SIZE + 1).build());
        assertThrows(IllegalArgumentException.class,
                () -> ConnectionParams.create().last(Integer.MAX_VALUE).build());
    }

    @Test
    void neverReturnsANegativeOffset() {
        assertEquals(0, ConnectionParams.create().after("-5").build().getOffset());
        assertEquals(0, ConnectionParams.create().last(10).before("3").build().getOffset());
        assertEquals(0, ConnectionParams.create().after("not-a-number").build().getOffset());
    }

    @Test
    void keepsValidOffsets() {
        assertEquals(20, ConnectionParams.create().first(10).after("20").build().getOffset());
        assertEquals(15, ConnectionParams.create().last(5).before("20").build().getOffset());
    }

    @Test
    void lastEventsCountFollowsTheSameBounds() {
        final Profile profile = new Profile("p1");

        assertThrows(IllegalArgumentException.class, () -> new ProfileLastEventsConnectionDataFetcher(profile, -1));
        assertThrows(IllegalArgumentException.class,
                () -> new ProfileLastEventsConnectionDataFetcher(profile, ConnectionParams.MAX_PAGE_SIZE + 1));
        new ProfileLastEventsConnectionDataFetcher(profile, ConnectionParams.MAX_PAGE_SIZE);
        new ProfileLastEventsConnectionDataFetcher(profile, null);
    }
}
