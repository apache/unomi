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
package org.apache.unomi.persistence.opensearch;

import org.apache.unomi.api.Profile;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenSearchLoadTenantCheckTest {

    @Test
    void anItemOfTheAskingTenantBelongsToIt() {
        Profile profile = new Profile("eu_p1");
        profile.setTenantId("acme");

        assertTrue(OpenSearchPersistenceServiceImpl.belongsToTenant(profile, "acme"));
    }

    @Test
    void anItemOfAnotherTenantDoesNotBelongToTheAskingTenant() {
        // "acme" asking for item "eu_p1" builds the document id "acme_eu_p1", which is also the id
        // of item "p1" of tenant "acme_eu".
        Profile profile = new Profile("p1");
        profile.setTenantId("acme_eu");

        assertFalse(OpenSearchPersistenceServiceImpl.belongsToTenant(profile, "acme"));
    }

    @Test
    void anItemWithoutATenantIdIsAccepted() {
        assertTrue(OpenSearchPersistenceServiceImpl.belongsToTenant(new Profile("p1"), "acme"));
        assertTrue(OpenSearchPersistenceServiceImpl.belongsToTenant(null, "acme"));
    }
}
