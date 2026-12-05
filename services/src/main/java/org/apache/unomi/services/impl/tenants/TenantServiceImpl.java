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
package org.apache.unomi.services.impl.tenants;

import org.apache.unomi.api.security.SecretHashService;
import org.apache.unomi.api.services.ExecutionContextManager;
import org.apache.unomi.api.services.TenantLifecycleListener;
import org.apache.unomi.api.tenants.ApiKey;
import org.apache.unomi.api.tenants.ApiKeyCreationResult;
import org.apache.unomi.api.tenants.Tenant;
import org.apache.unomi.api.tenants.TenantService;
import org.apache.unomi.api.tenants.TenantStatus;
import org.apache.unomi.persistence.spi.PersistenceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * Default implementation of {@link TenantService}.
 */
public class TenantServiceImpl implements TenantService {
    private static final Logger LOGGER = LoggerFactory.getLogger(TenantServiceImpl.class);
    private static final int MAX_TENANT_ID_LENGTH = 32;
    private static final String TENANT_ID_PATTERN = "^[a-zA-Z0-9][a-zA-Z0-9-_]*[a-zA-Z0-9]$";

    /** Attempts of a compare-and-set tenant write before giving up on a tenant that keeps changing. */
    private static final int WRITE_ATTEMPTS = 5;

    private final List<TenantLifecycleListener> lifecycleListeners = new CopyOnWriteArrayList<>();
    /**
     * How long {@link #getOrCreateTenant} trusts a cached tenant before it reads persistence again.
     * The cache is local to this node, so a change made on another node, or directly in the search
     * engine, goes unnoticed here for about this long, and longer while a reload is still running.
     */
    static final long GET_OR_CREATE_CACHE_TTL_NANOS = TimeUnit.SECONDS.toNanos(30);

    /**
     * Hot-path cache for {@link #getOrCreateTenant}. Compatibility-mode public requests call that
     * method on every context/eventcollector hit; without a cache they serialized on a method lock
     * and re-read the tenant from persistence each time (UNOMI-1002).
     */
    private final ConcurrentHashMap<String, CachedTenant> getOrCreateCache = new ConcurrentHashMap<>();
    /** Serializes load/create so concurrent first requests on this node create the tenant once. */
    private final ReentrantLock getOrCreateLock = new ReentrantLock();
    private final Set<String> reportedOverlappingIds = ConcurrentHashMap.newKeySet();
    /** Replaced in tests to make cache entries expire without waiting. */
    LongSupplier nanoClock = System::nanoTime;
    private PersistenceService persistenceService;
    private ExecutionContextManager executionContextManager;
    private SecretHashService secretHashService;
    /**
     * Hash → tenant index for {@link #getTenantByApiKey}. Built once persistence and the execution
     * context manager are set. Package-visible so unit tests can drive refresh timing.
     */
    TenantApiKeyIndex apiKeyIndex;
    private long apiKeyRefreshInterval = TenantApiKeyIndex.DEFAULT_REFRESH_INTERVAL_MILLIS;
    private long apiKeyMissRefreshInterval = TenantApiKeyIndex.DEFAULT_MISS_REFRESH_INTERVAL_MILLIS;

    /**
     * Sets the persistence service via Blueprint dependency injection.
     *
     * @param persistenceService the persistence service
     */
    public void setPersistenceService(PersistenceService persistenceService) {
        this.persistenceService = persistenceService;
        rebuildApiKeyIndex();
    }

    /**
     * Sets the execution context manager.
     *
     * @param executionContextManager the execution context manager
     */
    public void setExecutionContextManager(ExecutionContextManager executionContextManager) {
        this.executionContextManager = executionContextManager;
        rebuildApiKeyIndex();
    }

    /**
     * Sets the secret hash service for API key hashing.
     *
     * @param secretHashService the secret hash service
     */
    public void setSecretHashService(SecretHashService secretHashService) {
        this.secretHashService = secretHashService;
    }

    /**
     * How often, in milliseconds, the API key index is reloaded in full to pick up keys created on other
     * nodes ({@code tenant.apikey.refresh.interval}).
     *
     * @param apiKeyRefreshInterval a positive interval; anything else keeps the default
     */
    public void setApiKeyRefreshInterval(long apiKeyRefreshInterval) {
        this.apiKeyRefreshInterval = positiveOrDefault("tenant.apikey.refresh.interval", apiKeyRefreshInterval,
                TenantApiKeyIndex.DEFAULT_REFRESH_INTERVAL_MILLIS);
        rebuildApiKeyIndex();
    }

    /**
     * Minimum time, in milliseconds, between API key index reloads triggered by unknown keys
     * ({@code tenant.apikey.miss.refresh.interval}). Bounds the load requests with invalid keys can cause.
     *
     * @param apiKeyMissRefreshInterval a positive interval; anything else keeps the default
     */
    public void setApiKeyMissRefreshInterval(long apiKeyMissRefreshInterval) {
        this.apiKeyMissRefreshInterval = positiveOrDefault("tenant.apikey.miss.refresh.interval", apiKeyMissRefreshInterval,
                TenantApiKeyIndex.DEFAULT_MISS_REFRESH_INTERVAL_MILLIS);
        rebuildApiKeyIndex();
    }

    private static long positiveOrDefault(String name, long value, long defaultValue) {
        if (value > 0) {
            return value;
        }
        LOGGER.warn("{} must be a positive number of milliseconds, got {}; using {}", name, value, defaultValue);
        return defaultValue;
    }

    private void rebuildApiKeyIndex() {
        if (persistenceService == null || executionContextManager == null) {
            return;
        }
        apiKeyIndex = new TenantApiKeyIndex(
                () -> {
                    List<Tenant> tenants = executionContextManager.executeAsSystem(() -> persistenceService.getAllItems(Tenant.class));
                    warnAboutOverlappingIds(tenants);
                    return tenants;
                },
                tenantId -> executionContextManager.executeAsSystem(() -> persistenceService.load(tenantId, Tenant.class)),
                nanoClock, apiKeyRefreshInterval, apiKeyMissRefreshInterval);
    }

    private void notifyApiKeyIndexSaved(Tenant tenant) {
        TenantApiKeyIndex index = apiKeyIndex;
        if (index != null) {
            index.tenantSaved(tenant);
        }
    }

    private void notifyApiKeyIndexRemoved(String tenantId) {
        TenantApiKeyIndex index = apiKeyIndex;
        if (index != null) {
            index.tenantRemoved(tenantId);
        }
    }

    /**
     * Registers a tenant lifecycle listener.
     *
     * @param listener the listener to add
     */
    public void bindListener(TenantLifecycleListener listener) {
        lifecycleListeners.add(listener);
        LOGGER.debug("Added tenant lifecycle listener: {}", listener.getClass().getName());
    }

    /**
     * Unregisters a tenant lifecycle listener.
     *
     * @param listener the listener to remove
     */
    public void unbindListener(TenantLifecycleListener listener) {
        if (listener != null) {
            lifecycleListeners.remove(listener);
            LOGGER.debug("Removed tenant lifecycle listener: {}", listener.getClass().getName());
        } else {
            LOGGER.warn("Null tenant lifecycle listener found when trying to unbind");
        }
    }

    private void validateTenantId(String tenantId) {
        if (tenantId == null || tenantId.trim().isEmpty()) {
            throw new IllegalArgumentException("Tenant ID cannot be null or empty");
        }
        if (tenantId.length() > MAX_TENANT_ID_LENGTH) {
            throw new IllegalArgumentException("Tenant ID cannot be longer than " + MAX_TENANT_ID_LENGTH + " characters");
        }
        if (!tenantId.matches(TENANT_ID_PATTERN)) {
            throw new IllegalArgumentException("Tenant ID can only contain alphanumeric characters, hyphens, and underscores, and cannot start or end with a hyphen or underscore");
        }
        if (SYSTEM_TENANT.equalsIgnoreCase(tenantId)) {
            throw new IllegalArgumentException("Cannot create tenant with reserved ID: " + SYSTEM_TENANT);
        }
        if (getTenant(tenantId) != null) {
            throw new IllegalArgumentException("Tenant with ID " + tenantId + " already exists");
        }
        refuseOverlappingId(tenantId);
    }

    /** Refuses an ID for a new tenant that overlaps the reserved ID or an existing tenant's ID (see {@link #idsOverlap}). */
    private void refuseOverlappingId(String tenantId) {
        if (idsOverlap(tenantId, SYSTEM_TENANT)) {
            throw new IllegalArgumentException("Tenant ID cannot start with the reserved ID " + SYSTEM_TENANT + " followed by an underscore");
        }
        for (Tenant existing : getAllTenants()) {
            if (idsOverlap(tenantId, existing.getItemId())) {
                throw new IllegalArgumentException("Tenant ID " + tenantId + " cannot be used together with tenant "
                        + existing.getItemId() + ": neither ID may be the other one followed by an underscore");
            }
        }
    }

    /**
     * Tells whether one tenant id is the other one followed by an underscore, as in {@code acme}
     * and {@code acme_eu}. Stored document ids are the tenant id, an underscore and the item id, so
     * two such tenants could build the same document id for different items.
     */
    static List<String> overlappingIdPairs(List<Tenant> tenants) {
        Set<String> ids = new HashSet<>();
        ids.add(SYSTEM_TENANT);
        if (tenants != null) {
            for (Tenant tenant : tenants) {
                if (tenant != null && tenant.getItemId() != null) {
                    ids.add(tenant.getItemId());
                }
            }
        }
        List<String> pairs = new ArrayList<>();
        for (String id : ids) {
            for (int i = id.indexOf('_'); i > 0; i = id.indexOf('_', i + 1)) {
                String prefix = id.substring(0, i);
                if (ids.contains(prefix)) {
                    pairs.add(prefix + " / " + id);
                }
            }
        }
        Collections.sort(pairs);
        return pairs;
    }

    /** Logs, once per pair, tenants that already exist with overlapping ids (see {@link #idsOverlap}). */
    private void warnAboutOverlappingIds(List<Tenant> tenants) {
        for (String pair : overlappingIdPairs(tenants)) {
            if (reportedOverlappingIds.add(pair)) {
                LOGGER.warn("Tenant IDs {} overlap: one is the other followed by an underscore, so their stored "
                        + "document ids can coincide. Recreate one of the two tenants under another ID.", pair);
            }
        }
    }

    static boolean idsOverlap(String first, String second) {
        return first != null && second != null
                && (first.startsWith(second + "_") || second.startsWith(first + "_"));
    }

    @Override
    public Tenant getOrCreateTenant(String tenantId, Map<String, Object> properties) {
        if (tenantId == null) {
            throw new IllegalArgumentException("Tenant ID cannot be null or empty");
        }
        CachedTenant cached = getOrCreateCache.get(tenantId);
        if (isFresh(cached)) {
            return cached.tenant;
        }
        if (cached == null) {
            getOrCreateLock.lock();
        } else if (!getOrCreateLock.tryLock()) {
            // Another thread is already refreshing. Keep answering from the expired entry rather
            // than queue every request behind that read.
            return cached.tenant;
        }
        try {
            cached = getOrCreateCache.get(tenantId);
            if (isFresh(cached)) {
                return cached.tenant;
            }
            Tenant tenant = loadOrCreateTenant(tenantId, properties);
            getOrCreateCache.put(tenantId, new CachedTenant(tenant, nanoClock.getAsLong()));
            return tenant;
        } finally {
            getOrCreateLock.unlock();
        }
    }

    private Tenant loadOrCreateTenant(String tenantId, Map<String, Object> properties) {
        Tenant tenant = getTenant(tenantId);
        if (tenant != null) {
            return tenant;
        }
        try {
            return createTenant(tenantId, properties);
        } catch (IllegalArgumentException e) {
            // Another node created the tenant between the read and the write, which is the outcome
            // this method is asked for. Re-read rather than fail.
            Tenant concurrent = getTenant(tenantId);
            if (concurrent == null) {
                throw e;
            }
            return concurrent;
        }
    }

    private boolean isFresh(CachedTenant cached) {
        return cached != null && nanoClock.getAsLong() - cached.loadedAtNanos < GET_OR_CREATE_CACHE_TTL_NANOS;
    }

    private void invalidateGetOrCreateCache(String tenantId) {
        if (tenantId != null) {
            getOrCreateCache.remove(tenantId);
        }
    }

    private static final class CachedTenant {
        private final Tenant tenant;
        private final long loadedAtNanos;

        private CachedTenant(Tenant tenant, long loadedAtNanos) {
            this.tenant = tenant;
            this.loadedAtNanos = loadedAtNanos;
        }
    }

    @Override
    public Tenant createTenant(String requestedId, Map<String, Object> properties) {
        validateTenantId(requestedId);

        return executionContextManager.executeAsSystem(() -> {
            Tenant tenant = new Tenant();
            tenant.setItemId(requestedId);
            tenant.setProperties(properties);
            tenant.setStatus(TenantStatus.ACTIVE);
            tenant.setCreationDate(new Date());
            tenant.setLastModificationDate(new Date());

            // Save tenant first to ensure it exists
            persistenceService.save(tenant);

            try {
                // Generate both public and private API keys
                generateApiKeyWithType(tenant.getItemId(), ApiKey.ApiKeyType.PUBLIC, null);
                generateApiKeyWithType(tenant.getItemId(), ApiKey.ApiKeyType.PRIVATE, null);
            } catch (RuntimeException e) {
                // Roll back rather than leave a partially-initialized tenant (e.g. missing its
                // private key) persisted after a failure partway through key generation.
                persistenceService.remove(tenant.getItemId(), Tenant.class);
                notifyApiKeyIndexRemoved(tenant.getItemId());
                throw e;
            }

            persistenceService.refreshIndex(Tenant.class);

            // Reload tenant to get the updated version with API keys
            Tenant reloadedTenant = getTenant(tenant.getItemId());
            if (reloadedTenant == null) {
                throw new IllegalStateException("Failed to reload tenant after creation: " + tenant.getItemId());
            }
            notifyApiKeyIndexSaved(reloadedTenant);
            return reloadedTenant;
        });
    }

    @Override
    public ApiKeyCreationResult generateApiKey(String tenantId, Long validityPeriod) {
        return generateApiKeyWithType(tenantId, ApiKey.ApiKeyType.PUBLIC, validityPeriod);
    }

    @Override
    public ApiKeyCreationResult generateApiKeyWithType(String tenantId, ApiKey.ApiKeyType keyType, Long validityPeriod) {
        return executionContextManager.executeAsSystem(() -> {
            String plainTextKey = ApiKey.generatePlainTextKey();

            ApiKey apiKey = new ApiKey();
            apiKey.setItemId(UUID.randomUUID().toString());
            apiKey.setKeyHash(secretHashService.hash(plainTextKey));
            apiKey.setMaskedKey(ApiKey.maskPlainTextKey(plainTextKey));
            apiKey.setKeyType(keyType);
            apiKey.setCreationDate(new Date());
            if (validityPeriod != null) {
                apiKey.setExpirationDate(new Date(System.currentTimeMillis() + validityPeriod));
            }

            // Compare-and-set, so the new key cannot be lost to a concurrent settings update, and that update
            // cannot be lost either: whichever write comes second reloads and reapplies.
            for (int attempt = 1; attempt <= WRITE_ATTEMPTS; attempt++) {
                Tenant tenant = persistenceService.load(tenantId, Tenant.class);
                if (tenant == null) {
                    break;
                }
                // Remove any existing key of the same type
                if (tenant.getApiKeys() == null) {
                    tenant.setApiKeys(new ArrayList<>());
                }
                tenant.getApiKeys().removeIf(existingKey -> existingKey.getKeyType() == keyType);
                tenant.getApiKeys().add(apiKey);
                if (persistenceService.save(tenant, false, false)) {
                    persistenceService.refreshIndex(Tenant.class);
                    invalidateGetOrCreateCache(tenantId);
                    notifyApiKeyIndexSaved(tenant);
                    break;
                }
                if (attempt == WRITE_ATTEMPTS) {
                    throw new ConcurrentModificationException("Tenant " + tenantId + " kept changing while its API key was being replaced");
                }
            }

            return new ApiKeyCreationResult(apiKey, plainTextKey);
        });
    }

    @Override
    public List<Tenant> getAllTenants() {
        return executionContextManager.executeAsSystem(() -> persistenceService.getAllItems(Tenant.class));
    }

    @Override
    public Tenant getTenant(String tenantId) {
        return executionContextManager.executeAsSystem(() -> persistenceService.load(tenantId, Tenant.class));
    }

    @Override
    public void saveTenant(Tenant tenant) {
        // A save under an ID that no tenant has yet creates a tenant, so the ID follows the creation rule.
        if (tenant != null && tenant.getItemId() != null && getTenant(tenant.getItemId()) == null) {
            refuseOverlappingId(tenant.getItemId());
        }
        executionContextManager.executeAsSystem(() -> {
            persistenceService.save(tenant);
            // Searches over tenants (API key lookup, the tracker's tenant origins) see the change at once.
            persistenceService.refreshIndex(Tenant.class);
        });
        if (tenant != null) {
            invalidateGetOrCreateCache(tenant.getItemId());
            notifyApiKeyIndexSaved(tenant);
        }
    }

    @Override
    public Tenant updateTenantSettings(Tenant settings) {
        if (settings == null || settings.getItemId() == null) {
            return null;
        }
        String tenantId = settings.getItemId();
        Tenant saved = executionContextManager.executeAsSystem(() -> {
            for (int attempt = 1; attempt <= WRITE_ATTEMPTS; attempt++) {
                Tenant stored = persistenceService.load(tenantId, Tenant.class);
                if (stored == null) {
                    return null;
                }
                stored.setName(settings.getName());
                stored.setDescription(settings.getDescription());
                stored.setStatus(settings.getStatus());
                stored.setProperties(settings.getProperties());
                stored.setRestrictedEventTypes(settings.getRestrictedEventTypes());
                stored.setAuthorizedIPs(settings.getAuthorizedIPs());
                stored.setLastModificationDate(new Date());
                // Compare-and-set: if the tenant changed since it was loaded (an API key was replaced, say),
                // nothing is written and the settings are applied again on the new version.
                if (persistenceService.save(stored, false, false)) {
                    persistenceService.refreshIndex(Tenant.class);
                    return stored;
                }
            }
            throw new ConcurrentModificationException("Tenant " + tenantId + " kept changing while its settings were being updated");
        });
        invalidateGetOrCreateCache(tenantId);
        if (saved != null) {
            notifyApiKeyIndexSaved(saved);
        }
        return saved;
    }

    @Override
    public void deleteTenant(String tenantId) {
        executionContextManager.executeAsSystem(() -> {
            Tenant tenant = persistenceService.load(tenantId, Tenant.class);
            if (tenant == null) {
                throw new IllegalArgumentException("Tenant not found: " + tenantId);
            }
            // Notify listeners before deletion
            for (TenantLifecycleListener listener : lifecycleListeners) {
                try {
                    listener.onTenantRemoved(tenantId);
                } catch (Exception e) {
                    LOGGER.error("Error notifying listener {} of tenant removal: {}", listener.getClass().getName(), tenantId, e);
                }
            }
            persistenceService.remove(tenantId, Tenant.class);
            persistenceService.refreshIndex(Tenant.class);
        });
        invalidateGetOrCreateCache(tenantId);
        notifyApiKeyIndexRemoved(tenantId);
    }

    @Override
    public boolean validateApiKey(String tenantId, String key) {
        return validateApiKeyWithType(tenantId, key, null);
    }

    @Override
    public boolean validateApiKeyWithType(String tenantId, String key, ApiKey.ApiKeyType requiredType) {
        Tenant tenant = getTenant(tenantId);
        if (tenant == null) {
            return false;
        }
        if (tenant.getApiKeys() == null) {
            return false;
        }
        return tenant.getApiKeys().stream()
                .anyMatch(apiKey -> matchesKey(apiKey, key) &&
                        !apiKey.isRevoked() &&
                        (requiredType == null || apiKey.getKeyType() == requiredType) &&
                        (apiKey.getExpirationDate() == null || apiKey.getExpirationDate().after(new Date())));
    }

    private boolean matchesKey(ApiKey apiKey, String plainTextKey) {
        return plainTextKey != null && apiKey.getKeyHash() != null
                && secretHashService.verify(plainTextKey, apiKey.getKeyHash());
    }

    @Override
    public ApiKey getApiKey(String tenantId, ApiKey.ApiKeyType keyType) {
        return executionContextManager.executeAsSystem(() -> {
            Tenant tenant = persistenceService.load(tenantId, Tenant.class);
            if (tenant != null && tenant.getApiKeys() != null) {
                return tenant.getApiKeys().stream()
                    .filter(key -> key.getKeyType() == keyType)
                    .findFirst()
                    .orElse(null);
            }
            return null;
        });
    }

    @Override
    public Tenant getTenantByApiKey(String apiKey) {
        return getTenantByApiKey(apiKey, null);
    }

    @Override
    public Tenant getTenantByApiKey(String apiKey, ApiKey.ApiKeyType keyType) {
        TenantApiKeyIndex index = apiKeyIndex;
        if (index == null) {
            return null;
        }
        // Hash lookup stays outside executeAsSystem: the index's loaders already run as system. A hit is
        // confirmed against the tenant loaded by id, so revoked, expired and deleted keys are refused.
        return index.find(apiKey, keyType, secretHashService);
    }
}
