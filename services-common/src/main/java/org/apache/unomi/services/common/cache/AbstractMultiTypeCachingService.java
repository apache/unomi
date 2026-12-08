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
package org.apache.unomi.services.common.cache;

import org.apache.unomi.api.*;
import org.apache.unomi.api.conditions.Condition;
import org.apache.unomi.api.conditions.ConditionType;
import org.apache.unomi.api.services.SchedulerService;
import org.apache.unomi.api.services.cache.CacheableTypeConfig;
import org.apache.unomi.api.services.cache.MultiTypeCacheService;
import org.apache.unomi.api.tasks.ScheduledTask;
import org.apache.unomi.api.tasks.TaskExecutor;
import org.apache.unomi.api.tenants.AuditService;
import org.apache.unomi.api.tenants.Tenant;
import org.apache.unomi.api.tenants.TenantService;
import org.apache.unomi.persistence.spi.CustomObjectMapper;
import org.apache.unomi.services.common.service.AbstractContextAwareService;
import org.osgi.framework.Bundle;
import org.osgi.framework.BundleContext;
import org.osgi.framework.BundleEvent;
import org.osgi.framework.SynchronousBundleListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.InputStream;
import java.io.Serializable;
import java.net.URL;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.apache.unomi.api.tenants.TenantService.SYSTEM_TENANT;

/**
 * Abstract base for services that cache multiple {@link CacheableTypeConfig} types per tenant.
 * <p>
 * Handles OSGi bundle lifecycle (loading predefined JSON from {@code META-INF/cxs/}), periodic
 * cache refresh via {@link SchedulerService}, tenant-aware persistence queries, and system-tenant
 * inheritance. Concrete implementations include {@code DefinitionsServiceImpl},
 * {@code SegmentServiceImpl}, and {@code RulesServiceImpl}.
 *
 * @see MultiTypeCacheService
 * @see CacheableTypeConfig
 */
public abstract class AbstractMultiTypeCachingService extends AbstractContextAwareService implements SynchronousBundleListener {

    protected final Logger logger = LoggerFactory.getLogger(getClass());
    protected BundleContext bundleContext;
    protected SchedulerService schedulerService;
    protected MultiTypeCacheService cacheService;
    protected TenantService tenantService;
    protected AuditService auditService;

    /**
     * Per-item-type locks ensuring saveItem()/removeItem() (direct writes) and refreshTypeCache()'s
     * persistence-read-then-cache-write cycle can never interleave for the same item type. Without this,
     * refreshTypeCache() could read a snapshot from persistence just before a concurrent direct write
     * commits, then overwrite the cache with that stale snapshot after the direct write's own cache.put()
     * already applied the fresh value. Direct writes only need to exclude a concurrent refresh of the
     * same type, not each other, so they take the read lock (shared, concurrent) while refreshTypeCache()
     * takes the write lock (exclusive) for its whole read-then-cache cycle, including the "remove items no
     * longer in persistence" step, which reads from the same persistence snapshot.
     *
     * Cardinality is bounded by the number of distinct item types a service registers (getTypeConfigs()),
     * typically one to a handful per service, so this map needs no eviction.
     */
    private final Map<String, ReadWriteLock> typeRefreshLocks = new ConcurrentHashMap<>();

    private ReadWriteLock typeRefreshLock(String itemType) {
        return typeRefreshLocks.computeIfAbsent(itemType, k -> new ReentrantReadWriteLock());
    }

    /**
     * Runs a direct write for an item type while refreshTypeCache() for that type is kept out.
     * <p>
     * Every write that changes persistence and the cache together must run through this method,
     * with both changes inside {@code directWrite}. saveItem() and removeItem() already do; a service
     * that writes on its own must call it too. See typeRefreshLocks for the full rationale.
     *
     * @param itemType the item type that is written
     * @param directWrite the change to persistence and to the cache
     */
    protected void writeExcludingRefresh(String itemType, Runnable directWrite) {
        Lock writeGuard = typeRefreshLock(itemType).readLock();
        writeGuard.lock();
        try {
            directWrite.run();
        } finally {
            writeGuard.unlock();
        }
    }

    /**
     * Map tracking which plugin/bundle contributed which items.
     * Key is the bundle ID, value is the list of items contributed by that bundle.
     */
    protected final Map<Long, List<Object>> pluginContributions = new ConcurrentHashMap<>();

    /**
     * Map tracking which plugin/bundle contributed which PluginType items.
     * Key is the bundle ID, value is the list of PluginType items contributed by that bundle.
     */
    protected final Map<Long, List<PluginType>> pluginTypes = new ConcurrentHashMap<>();

    /**
     * IDs of the bundles whose predefined items have started loading (possibly still in progress on
     * another thread). A bundle that starts during the startup scan may be seen both by the scan and
     * by the bundle listener; this set makes the second one a no-op.
     */
    private final Set<Long> loadedBundleIds = ConcurrentHashMap.newKeySet();

    /**
     * Map tracking scheduled tasks for cache refreshes.
     * Key is the task name, value is the ScheduledTask instance.
     */
    protected final Map<String, ScheduledTask> scheduledRefreshTasks = new ConcurrentHashMap<>();

    // Each service defines its supported types
    /**
     * Returns the cache type configurations supported by this service.
     *
     * @return supported cacheable type configurations
     */
    protected abstract Set<CacheableTypeConfig<?>> getTypeConfigs();

    /**
     * Sets the OSGi bundle context used for bundle lifecycle listening and predefined item loading.
     *
     * @param bundleContext the bundle context
     */
    public void setBundleContext(BundleContext bundleContext) {
        this.bundleContext = bundleContext;
    }

    /**
     * Sets the scheduler service used for periodic cache refresh tasks.
     *
     * @param schedulerService the scheduler service
     */
    public void setSchedulerService(SchedulerService schedulerService) {
        this.schedulerService = schedulerService;
    }

    /**
     * Sets the multi-type cache service backing this service.
     *
     * @param cacheService the cache service
     */
    public void setCacheService(MultiTypeCacheService cacheService) {
        this.cacheService = cacheService;
    }

    /**
     * Sets the tenant service used to enumerate tenants during cache refresh.
     *
     * @param tenantService the tenant service
     */
    public void setTenantService(TenantService tenantService) {
        this.tenantService = tenantService;
    }

    /**
     * Sets the audit service used when saving items to persistence.
     *
     * @param auditService the audit service
     */
    public void setAuditService(AuditService auditService) {
        this.auditService = auditService;
    }

    /**
     * Initializes caches, registers a bundle listener, loads predefined items from the bundles
     * already started, loads initial persistence data, and starts refresh timers.
     */
    public void postConstruct() {
        logger.debug("postConstruct {{}}", bundleContext.getBundle());

        initializeCaches();
        loadedBundleIds.clear();

        // Listen before scanning: a bundle that starts while the scan runs (other bundles keep
        // starting on the Karaf feature thread) is then either scanned or notified, never missed.
        bundleContext.addBundleListener(this);

        // Load predefined items from this bundle, then from the bundles already started
        loadPredefinedItems(bundleContext);
        for (Bundle bundle : bundleContext.getBundles()) {
            if (bundle.getBundleContext() != null &&
                bundle.getBundleId() != bundleContext.getBundle().getBundleId()) {
                loadPredefinedItems(bundle.getBundleContext());
            }
        }

        // Load initial data for all types before starting timers
        loadInitialDataForAllTypes();

        initializeTimers();

        logger.debug("{} service initialized.", getClass().getSimpleName());
    }

    /**
     * Loads initial data from persistence for all types.
     * This ensures data is immediately available when the service starts up,
     * without waiting for the first refresh cycle.
     */
    protected void loadInitialDataForAllTypes() {
        for (CacheableTypeConfig<?> config : getTypeConfigs()) {
            try {
                contextManager.executeAsSystem(() -> {
                    try {
                        refreshTypeCache(config);
                    } catch (Exception e) {
                        logger.error("Error loading initial data for type: " + config.getType(), e);
                    }
                    return null;
                });
            } catch (Exception e) {
                logger.error("Error executing initial data load as system subject for type: " + config.getType(), e);
            }
        }
    }

    /**
     * Shuts down the service by removing the bundle listener and cancelling refresh timers.
     */
    public void preDestroy() {
        bundleContext.removeBundleListener(this);
        loadedBundleIds.clear();
        shutdownTimers();
        logger.debug("{} service shutdown.", getClass().getSimpleName());
    }

    /**
     * Registers cache types defined by {@link #getTypeConfigs()}.
     */
    protected void initializeCaches() {
        for (CacheableTypeConfig<?> config : getTypeConfigs()) {
            cacheService.registerType(config);
        }
    }

    /**
     * Schedules periodic refresh tasks for cache types that require them.
     */
    protected void initializeTimers() {
        // Initialize refresh timers for types that need it
        for (CacheableTypeConfig<?> config : getTypeConfigs()) {
            if (config.isRequiresRefresh()) {
                scheduleTypeRefresh(config);
            }
        }
    }

    /**
     * Schedules a periodic refresh task for the given cache type.
     *
     * @param config the cache type configuration
     */
    protected void scheduleTypeRefresh(CacheableTypeConfig<?> config) {
        String taskName = "cache-refresh-" + config.getType().getSimpleName();
        // Avoid rescheduling if a task with the same name already exists
        if (scheduledRefreshTasks.containsKey(taskName)) {
            logger.debug("Cache refresh task {} already scheduled.", taskName);
            return;
        }

        Runnable task = () -> {
            try {
                contextManager.executeAsSystem(() -> {
                    try {
                        refreshTypeCache(config);
                    } catch (Exception e) {
                        logger.error("Error refreshing cache for type: " + config.getType(), e);
                    }
                    return null;
                });
            } catch (Exception e) {
                logger.error("Error executing cache refresh as system subject for type: " + config.getType(), e);
            }
        };

        ScheduledTask scheduledTask = schedulerService.newTask(taskName)
                .nonPersistent()  // Cache reloads should not be persisted
                .withPeriod(config.getRefreshInterval(), TimeUnit.MILLISECONDS)
                .withFixedDelay() // Wait for execution to complete before starting next cycle
                .disallowParallelExecution() // Prevent overlapping refreshes (scheduled vs manual)
                .withSimpleExecutor(task)
                .schedule();

        scheduledRefreshTasks.put(taskName, scheduledTask);
        logger.debug("Scheduled cache refresh for type: {}", config.getType().getSimpleName());
    }

    /**
     * Cancels all scheduled cache refresh tasks.
     */
    protected void shutdownTimers() {
        logger.info("Shutting down cache refresh timers...");
        for (Map.Entry<String, ScheduledTask> entry : scheduledRefreshTasks.entrySet()) {
            String taskName = entry.getKey();
            ScheduledTask task = entry.getValue();
            if (task != null) {
                try {
                    schedulerService.cancelTask(task.getItemId());
                    logger.info("Successfully shut down timer for task: {}", taskName);
                } catch (Exception e) {
                    logger.warn("Could not shut down timer for task: {}", taskName, e);
                }
            }
        }
        scheduledRefreshTasks.clear();
    }

    /**
     * Reloads cached items for a type from persistence.
     *
     * @param <T> the cached item type
     * @param config the cache type configuration
     */
    protected <T extends Serializable> void refreshTypeCache(CacheableTypeConfig<T> config) {
        if (!config.isRequiresRefresh()) {
            return;
        }

        // Excludes any concurrent saveItem()/removeItem() for this item type for the duration of this
        // refresh, so its persistence read can never be overwritten by - or overwrite - a direct write.
        // See typeRefreshLocks for the full rationale.
        Lock refreshLock = typeRefreshLock(config.getItemType()).writeLock();
        refreshLock.lock();
        try {
            refreshTypeCacheLocked(config);
        } finally {
            refreshLock.unlock();
        }
    }

    @SuppressWarnings("unchecked")
    private <T extends Serializable> void refreshTypeCacheLocked(CacheableTypeConfig<T> config) {
        // Only create the global state maps if we need them
        Map<String, Map<String, T>> oldGlobalState = null;
        Map<String, Map<String, T>> newGlobalState = null;
        boolean hasGlobalChanges = false;

        // Initialize global state map if using global callback
        if (config.hasPostRefreshCallback()) {
            oldGlobalState = new HashMap<>();
            newGlobalState = new HashMap<>();
        }

        Class<?> type = config.getType();
        if (Item.class.isAssignableFrom(type)) {
            persistenceService.refreshIndex((Class<? extends Item>) type);
        }

        // Get all tenants
        Set<String> tenants = getTenants();

        // Process each tenant
        for (String tenantId : tenants) {
            // For each tenant, only create the snapshot if we need it for a callback
            Map<String, T> oldTenantState = null;

            // Create snapshot of tenant's current state if needed
            if (config.hasTenantRefreshCallback() || config.hasPostRefreshCallback()) {
                oldTenantState = new HashMap<>(cacheService.getTenantCache(tenantId, config.getType()));

                // If using global callback, add to old global state
                if (config.hasPostRefreshCallback() && !oldTenantState.isEmpty()) {
                    oldGlobalState.put(tenantId, oldTenantState);
                }
            }

            // Always store a reference to the current items to check for deletions later
            // Get a copy of the keys to avoid concurrent modification issues
            final Set<String> oldItemIds = new HashSet<>(cacheService.getTenantCache(tenantId, config.getType()).keySet());

            // Create a set to track IDs loaded from persistence
            final Set<String> persistenceItemIds = new HashSet<>();

            // Reload tenant data
            contextManager.executeAsTenant(tenantId, () -> {
                List<T> items = loadItemsForTenant(tenantId, config);

                // Track IDs of items still in persistence
                for (T item : items) {
                    String id = config.getIdExtractor().apply(item);
                    persistenceItemIds.add(id);
                }

                processAndCacheItems(tenantId, items, config);
            });

            // Remove items no longer in persistence
            if (config.isPersistable()) {
                for (String id : oldItemIds) {
                    if (!persistenceItemIds.contains(id)) {
                        cacheService.remove(config.getItemType(), id, tenantId, config.getType());
                        logger.debug("Removed item {} of type {} for tenant {} as it no longer exists in persistence",
                                id, config.getType().getName(), tenantId);
                    }
                }
            }

            // Process tenant-specific changes if needed
            if (config.hasTenantRefreshCallback() || config.hasPostRefreshCallback()) {
                // Get the updated tenant state
                Map<String, T> newTenantState = new HashMap<>(cacheService.getTenantCache(tenantId, config.getType()));

                // Add to new global state if using global callback
                if (config.hasPostRefreshCallback() && !newTenantState.isEmpty()) {
                    newGlobalState.put(tenantId, newTenantState);
                }

                // Call tenant-specific callback if configured
                if (config.hasTenantRefreshCallback()) {
                    boolean tenantChanges = !oldTenantState.equals(newTenantState);
                    if (tenantChanges) {
                        try {
                            config.getTenantRefreshCallback().accept(tenantId, oldTenantState, newTenantState);
                        } catch (Exception e) {
                            logger.error("Error executing tenant refresh callback for type {} and tenant {}",
                                config.getType().getName(), tenantId, e);
                        }
                        // Mark that we had changes at the global level
                        hasGlobalChanges = true;
                    }
                } else {
                    // Still need to track if there were changes for the global callback
                    if (config.hasPostRefreshCallback() && !oldTenantState.equals(newTenantState)) {
                        hasGlobalChanges = true;
                    }
                }
            }
        }

        // Call global post-refresh callback if configured and there were changes
        if (config.hasPostRefreshCallback() && hasGlobalChanges) {
            try {
                config.getPostRefreshCallback().accept(oldGlobalState, newGlobalState);
            } catch (Exception e) {
                logger.error("Error executing post-refresh callback for type {}", config.getType().getName(), e);
            }
        }
    }

    /**
     * Loads items for a tenant from persistence, including inherited system-tenant items when configured.
     *
     * @param <T> the cached item type
     * @param tenantId the tenant identifier
     * @param config the cache type configuration
     * @return items loaded for the tenant
     */
    @SuppressWarnings("unchecked")
    protected <T extends Serializable> List<T> loadItemsForTenant(String tenantId, CacheableTypeConfig<T> config) {
        List<T> items = new ArrayList<>();

        if (config.isPersistable()) {
            // Create tenant condition
            Condition tenantCondition = new Condition();
            ConditionType itemPropertyConditionType = new ConditionType();
            itemPropertyConditionType.setItemId("itemPropertyCondition");
            itemPropertyConditionType.setConditionEvaluator("propertyConditionEvaluator");
            itemPropertyConditionType.setQueryBuilder("propertyConditionQueryBuilder");

            // Set metadata from JSON
            Metadata metadata = new Metadata();
            metadata.setId("itemPropertyCondition");
            metadata.setName("itemPropertyCondition");
            Set<String> systemTags = new HashSet<>(Arrays.asList(
                "availableToEndUser",
                "sessionBased",
                "profileTags",
                "event",
                "condition",
                "sessionCondition"
            ));
            metadata.setSystemTags(systemTags);
            metadata.setReadOnly(true);
            itemPropertyConditionType.setMetadata(metadata);

            // Set parameters from JSON
            List<Parameter> parameters = new ArrayList<>();
            parameters.add(new Parameter("propertyName", "string", false));
            parameters.add(new Parameter("comparisonOperator", "comparisonOperator", false));
            parameters.add(new Parameter("propertyValue", "string", false));
            parameters.add(new Parameter("propertyValueInteger", "integer", false));
            parameters.add(new Parameter("propertyValueDate", "date", false));
            parameters.add(new Parameter("propertyValueDateExpr", "string", false));
            parameters.add(new Parameter("propertyValues", "string", true));
            parameters.add(new Parameter("propertyValuesInteger", "integer", true));
            parameters.add(new Parameter("propertyValuesDate", "date", true));
            parameters.add(new Parameter("propertyValuesDateExpr", "string", true));
            itemPropertyConditionType.setParameters(parameters);

            tenantCondition.setConditionType(itemPropertyConditionType);
            tenantCondition.setConditionTypeId("itemPropertyCondition");
            Map<String, Object> parameterValues = new HashMap<>();
            parameterValues.put("propertyName", "tenantId");
            parameterValues.put("comparisonOperator", "equals");
            parameterValues.put("propertyValue", tenantId);
            tenantCondition.setParameterValues(parameterValues);

            // Load tenant-specific items
            Class<? extends Item> itemClass = (Class<? extends Item>) config.getType();
            List<T> tenantItems = (List<T>) persistenceService.query(tenantCondition, "priority", itemClass);
            items.addAll(tenantItems);

            // If inheritance is enabled and this is not the system tenant, load inherited items
            if (config.isInheritFromSystemTenant() && !SYSTEM_TENANT.equals(tenantId)) {
                parameterValues.put("propertyValue", SYSTEM_TENANT);
                tenantCondition.setParameterValues(parameterValues);
                List<T> systemItems = (List<T>) persistenceService.query(tenantCondition, "priority", itemClass);

                // Only add system items that don't have tenant overrides
                Set<String> tenantItemIds = tenantItems.stream()
                    .map(config.getIdExtractor())
                    .collect(Collectors.toSet());

                systemItems.stream()
                    .filter(item -> !tenantItemIds.contains(config.getIdExtractor().apply(item)))
                    .forEach(items::add);
            }
        }

        return items;
    }

    /**
     * Applies optional post-processing and stores items in the tenant cache.
     *
     * @param <T> the cached item type
     * @param tenantId the tenant identifier
     * @param items the items to cache
     * @param config the cache type configuration
     */
    protected <T extends Serializable> void processAndCacheItems(String tenantId, List<T> items, CacheableTypeConfig<T> config) {
        for (T item : items) {
            // Apply post-processor if defined
            if (config.getPostProcessor() != null) {
                config.getPostProcessor().accept(item);
            }

            String id = config.getIdExtractor().apply(item);
            cacheService.put(config.getItemType(), id, tenantId, item);
        }
    }

    /**
     * Returns all tenant identifiers, including the system tenant.
     *
     * @return tenant identifiers known to the service
     */
    protected Set<String> getTenants() {
        Set<String> tenants = new HashSet<>();
        for (Tenant tenant : tenantService.getAllTenants()) {
            tenants.add(tenant.getItemId());
        }
        tenants.add(SYSTEM_TENANT);
        return tenants;
    }

    /**
     * Runs an action once under every tenant, system tenant included. A tenant whose run fails is logged
     * and does not stop the others; once the thread is interrupted the remaining tenants are skipped.
     *
     * @param taskName short description of the work, used in log messages
     * @param action   the work to run under each tenant's execution context
     * @return identifiers of the tenants for which the action failed or was skipped, empty when all succeeded
     */
    protected List<String> executeForEachTenant(String taskName, Runnable action) {
        List<String> failedTenants = new ArrayList<>();
        for (String tenantId : getTenants()) {
            if (Thread.currentThread().isInterrupted()) {
                logger.warn("Interrupted during {}, skipping tenant {}", taskName, tenantId);
                failedTenants.add(tenantId);
                continue;
            }
            try {
                contextManager.executeAsTenant(tenantId, action);
            } catch (Exception e) {
                logger.error("Error during {} for tenant {}", taskName, tenantId, e);
                failedTenants.add(tenantId);
            }
        }
        return failedTenants;
    }

    /**
     * Runs a scheduled task's action once under every tenant and reports the outcome to the scheduler:
     * the task completes when every tenant was processed, and fails naming the tenants that were not.
     * A failed task is retried by the scheduler for every tenant, so the action must be safe to repeat.
     *
     * @param taskName short description of the work, used in log messages and in the failure reported
     * @param action   the work to run under each tenant's execution context
     * @param callback the scheduler callback of the running task
     * @return {@code true} when the task completed, {@code false} when it was reported as failed
     */
    protected boolean executeForEachTenant(String taskName, Runnable action, TaskExecutor.TaskStatusCallback callback) {
        List<String> failedTenants = executeForEachTenant(taskName, action);
        if (failedTenants.isEmpty()) {
            callback.complete();
            return true;
        }
        callback.fail("The " + taskName + " failed for tenants " + failedTenants);
        return false;
    }

    /**
     * Loads predefined JSON items from bundle resources for all configured types.
     * Does nothing if an earlier call already started loading this bundle (it may still be running on
     * another thread) and the bundle has not stopped since.
     *
     * @param bundleContext the bundle context used to discover predefined resources
     */
    protected void loadPredefinedItems(BundleContext bundleContext) {
        if (bundleContext == null) return;
        if (!loadedBundleIds.add(bundleContext.getBundle().getBundleId())) return;

        for (CacheableTypeConfig<?> config : getTypeConfigs()) {
            if (config.hasPredefinedItems()) {
                loadPredefinedItemsForType(bundleContext, config);
            }
        }
    }

    /**
     * Retrieves all items contributed by a specific bundle.
     *
     * @param bundleId the ID of the bundle
     * @return a list of items contributed by that bundle, or an empty list if none
     */
    protected List<Object> getItemsForBundle(long bundleId) {
        return pluginContributions.getOrDefault(bundleId, Collections.emptyList());
    }

    /**
     * Track a new item as being contributed by a specific bundle.
     *
     * @param bundleId the ID of the contributing bundle
     * @param item the item being contributed
     */
    protected void addPluginContribution(long bundleId, Object item) {
        pluginContributions.computeIfAbsent(bundleId, k -> new CopyOnWriteArrayList<>()).add(item);
    }

    /**
     * Loads predefined JSON items for one cache type from bundle resources.
     *
     * @param <T> the cached item type
     * @param bundleContext the bundle context used to discover predefined resources
     * @param config the cache type configuration
     */
    @SuppressWarnings("unchecked")
    protected <T extends Serializable> void loadPredefinedItemsForType(BundleContext bundleContext, CacheableTypeConfig<T> config) {
        // Skip if this type doesn't have predefined items
        if (!config.hasPredefinedItems()) {
            return;
        }

        Enumeration<URL> entries = bundleContext.getBundle()
            .findEntries("META-INF/cxs/" + config.getMetaInfPath(), "*.json", true);
        if (entries == null) return;

        // If a URL comparator is defined, sort the URLs
        List<URL> entryList;
        if (config.hasUrlComparator()) {
            entryList = Collections.list(entries);
            entryList.sort(config.getUrlComparator());
        } else {
            entryList = Collections.list(entries);
        }

        for (URL entryURL : entryList) {
            logger.debug("Found predefined {} at {}, loading... ",
                config.getType().getSimpleName(), entryURL);

            try {
                final long bundleId = bundleContext.getBundle().getBundleId();
                T item = null;

                // Use the stream processor if available, otherwise use standard deserialization
                if (config.hasStreamProcessor()) {
                    try (InputStream inputStream = entryURL.openStream()) {
                        item = config.getStreamProcessor().apply(bundleContext, entryURL, inputStream);
                        if (item == null) {
                            logger.warn("Stream processor returned null for {}", entryURL);
                            continue;
                        }
                    } catch (Exception e) {
                        logger.error("Error processing {} with stream processor: {}",
                            entryURL, e.getMessage(), e);
                        continue;
                    }
                } else {
                    // Standard deserialization
                    try (BufferedInputStream bis = new BufferedInputStream(entryURL.openStream())) {
                        item = CustomObjectMapper.getObjectMapper().readValue(bis, config.getType());
                    } catch (Exception e) {
                        logger.error("Error deserializing {}: {}",
                            entryURL, e.getMessage(), e);
                        continue;
                    }
                }

                // Final item variable for lambda
                final T finalItem = item;

                // Process in system context to ensure permissions
                contextManager.executeAsSystem(() -> {
                    try {
                        // Set plugin ID if item supports it
                        if (finalItem instanceof PluginType) {
                            try {
                                PluginType pluginTypeItem = (PluginType) finalItem;
                                pluginTypeItem.setPluginId(bundleId);
                            } catch (Exception e) {
                                logger.warn("Error setting plugin ID on item {}: {}", finalItem, e.getMessage());
                            }
                        }
                        if (finalItem instanceof Item) {
                            Item itemObj = (Item) finalItem;
                            if (itemObj.getTenantId() == null) {
                                itemObj.setTenantId(SYSTEM_TENANT);
                            }
                        }

                        // Apply the URL-aware bundle processor if configured
                        if (config.hasUrlAwareBundleItemProcessor()) {
                            config.getUrlAwareBundleItemProcessor().accept(bundleContext, finalItem, entryURL);
                        }
                        // Apply the bundle-aware processor if configured
                        else if (config.hasBundleItemProcessor()) {
                            config.getBundleItemProcessor().accept(bundleContext, finalItem);
                        }
                        // Apply post-processor if defined
                        else if (config.getPostProcessor() != null) {
                            config.getPostProcessor().accept(finalItem);
                        }

                        // Track contribution
                        addPluginContribution(bundleId, finalItem);

                        // Also track as PluginType if applicable
                        if (finalItem instanceof PluginType) {
                            PluginType pluginTypeItem = (PluginType) finalItem;
                            pluginTypes.computeIfAbsent(bundleId, k -> new CopyOnWriteArrayList<>()).add(pluginTypeItem);
                        }

                        // Add to cache
                        String id = config.getIdExtractor().apply(finalItem);
                        cacheService.put(config.getItemType(), id, SYSTEM_TENANT, finalItem);

                        logger.info("Predefined {} registered: {}",
                            config.getType().getSimpleName(), id);
                    } catch (Exception e) {
                        logger.error("Error processing {} definition {}",
                            config.getType().getSimpleName(), entryURL, e);
                    }
                    return null;
                });
            } catch (Exception e) {
                logger.error("Error loading {} definition {}",
                    config.getType().getSimpleName(), entryURL, e);
            }
        }
    }

    /**
     * Handles OSGi bundle start and stop events to load or remove predefined items.
     *
     * @param event the bundle event
     */
    @Override
    public void bundleChanged(BundleEvent event) {
        contextManager.executeAsSystem(() -> {
            switch (event.getType()) {
                case BundleEvent.STARTED:
                    processBundleStartup(event.getBundle().getBundleContext());
                    break;
                case BundleEvent.STOPPING:
                    processBundleStop(event.getBundle());
                    break;
            }
            return null;
        });
    }

    /**
     * Process bundle startup, loading any predefined items from the bundle.
     * Override to add additional processing.
     *
     * @param bundleContext the context of the started bundle
     */
    protected void processBundleStartup(BundleContext bundleContext) {
        if (bundleContext != null) {
            loadPredefinedItems(bundleContext);
        }
    }

    /**
     * Process bundle stop, removing any items contributed by the bundle.
     * Override to add additional processing.
     *
     * @param bundle the stopping bundle
     */
    protected void processBundleStop(Bundle bundle) {
        if (bundle != null) {
            long bundleId = bundle.getBundleId();
            List<Object> bundleItems = getItemsForBundle(bundleId);

            for (Object item : bundleItems) {
                // Handle removal of cached items - details would depend on item type
                if (item instanceof Item) {
                    Item typedItem = (Item) item;
                    removeItemOnBundleStop(typedItem, typedItem.getItemId(), typedItem.getItemType());
                }
            }

            // Allow subclasses to perform additional cleanup
            onBundleStop(bundle);

            // Clean up the tracking maps
            pluginContributions.remove(bundleId);
            pluginTypes.remove(bundleId);
            loadedBundleIds.remove(bundleId);
        }
    }

    /**
     * Hook method for subclasses to perform additional cleanup when a bundle stops.
     * Default implementation does nothing.
     *
     * @param bundle the stopping bundle
     */
    protected void onBundleStop(Bundle bundle) {
        // Default implementation does nothing
    }

    /**
     * Remove an item from caches and persistence when its contributing bundle stops.
     * Override in subclasses for type-specific handling as needed.
     *
     * @param item the item to remove
     * @param itemId the ID of the item
     * @param itemType the type of the item
     */
    @SuppressWarnings("unchecked")
    protected void removeItemOnBundleStop(Object item, String itemId, String itemType) {
        if (itemId != null && itemType != null) {
            try {
                // Remove from cache with system tenant (predefined items use system tenant)
                Class<?> itemClass = item.getClass();

                // We need to use raw types here due to Java's type erasure
                // and how the remove method is typed - this is safe because
                // the cache service checks types at runtime
                cacheService.remove(itemType, itemId, SYSTEM_TENANT, (Class) itemClass);

                // If persistable, also remove from persistence
                if (item instanceof Item) {
                    persistenceService.remove(itemId, (Class) itemClass);
                }
            } catch (Exception e) {
                logger.error("Error removing {} with ID {} on bundle stop",
                    item.getClass().getSimpleName(), itemId, e);
            }
        }
    }

    /**
     * Retrieves a map of plugin types indexed by contributing bundle identifier.
     *
     * @return map of bundle ID to plugin types contributed by that bundle
     */
    public Map<Long, List<PluginType>> getTypesByPlugin() {
        return pluginTypes;
    }

    /**
     * Retrieves all items of a specific type for the current tenant.
     *
     * @param <T> the type of items to retrieve
     * @param itemClass the class of the items to retrieve
     * @param withInherited {@code true} to include inherited system-tenant items
     * @return a collection of all items of the specified type
     */
    protected <T extends Serializable> Collection<T> getAllItems(Class<T> itemClass, boolean withInherited) {
        String tenantId = contextManager.getCurrentContext().getTenantId();
        if (withInherited) {
            return new ArrayList<>(cacheService.getValuesByPredicateWithInheritance(tenantId, itemClass, t -> true));
        }
        return new ArrayList<>(cacheService.getTenantCache(tenantId, itemClass).values());
    }

    /**
     * Retrieves items of a specific type filtered by tag.
     *
     * @param <T> the type of items to retrieve
     * @param itemClass the class of the items to retrieve
     * @param tag the tag to filter by
     * @return a set of items matching the specified tag
     */
    protected <T extends Item & Serializable> Set<T> getItemsByTag(Class<T> itemClass, String tag) {
        String tenantId = contextManager.getCurrentContext().getTenantId();
        return cacheService.getValuesByPredicateWithInheritance(
            tenantId,
            itemClass,
            item -> item instanceof MetadataItem && ((MetadataItem) item).getMetadata() != null && ((MetadataItem) item).getMetadata().getTags().contains(tag)
        );
    }

    /**
     * Retrieves items of a specific type filtered by system tag.
     *
     * @param <T> the type of items to retrieve
     * @param itemClass the class of the items to retrieve
     * @param systemTag the system tag to filter by
     * @return a set of items matching the specified system tag
     */
    protected <T extends Item & Serializable> Set<T> getItemsBySystemTag(Class<T> itemClass, String systemTag) {
        String tenantId = contextManager.getCurrentContext().getTenantId();
        return cacheService.getValuesByPredicateWithInheritance(
            tenantId,
            itemClass,
            item -> item instanceof MetadataItem && ((MetadataItem) item).getMetadata() != null && ((MetadataItem) item).getMetadata().getSystemTags().contains(systemTag)
        );
    }

    /**
     * Retrieves a specific item by identifier.
     *
     * @param <T> the type of item to retrieve
     * @param id the ID of the item
     * @param itemClass the class of the item
     * @return the item with the specified identifier, or {@code null} if not found
     */
    protected <T extends Serializable> T getItem(String id, Class<T> itemClass) {
        String tenantId = contextManager.getCurrentContext().getTenantId();
        return cacheService.getWithInheritance(id, tenantId, itemClass);
    }

    /**
     * Save an item to the cache and persistence.
     *
     * @param <T> the type of item to save
     * @param item the item to save
     * @param idExtractor function to extract the ID from the item
     * @param itemType the type identifier for the item
     */
    protected <T extends Item & Serializable> void saveItem(T item, Function<T, String> idExtractor, String itemType) {
        if (item instanceof MetadataItem) {
            MetadataItem metadataItem = (MetadataItem) item;

            // If metadata is null, create it with available information from the item
            if (metadataItem.getMetadata() == null) {
                logger.debug("Creating metadata for metadata item of type {} with itemId {}",
                    item.getItemType(), item.getItemId());

                Metadata metadata = new Metadata();
                metadata.setId(item.getItemId());
                metadata.setScope(item.getScope());

                // Set a default name based on item type and ID if available
                if (item.getItemId() != null) {
                    metadata.setName(item.getItemType() + " - " + item.getItemId());
                } else {
                    metadata.setName(item.getItemType());
                }

                metadataItem.setMetadata(metadata);
            } else {
                // If metadata.id is not set but itemId is available, use itemId as fallback
                if (metadataItem.getMetadata().getId() == null && item.getItemId() != null) {
                    logger.debug("Setting metadata.id to itemId {} for metadata item of type {}",
                        item.getItemId(), item.getItemType());
                    metadataItem.getMetadata().setId(item.getItemId());
                } else if (metadataItem.getMetadata().getId() == null) {
                    logger.warn("Cannot save metadata item without metadata ID and no itemId available");
                    return;
                }
            }
        }

        String currentTenant = contextManager.getCurrentContext().getTenantId();
        String itemId = idExtractor.apply(item);

        // Check if item already exists to determine if this is a create or update
        // Try to load from persistence first
        @SuppressWarnings("unchecked")
        Class<T> itemClass = (Class<T>) item.getClass();
        T existingItem = persistenceService.load(itemId, itemClass);

        // Bundle JSON definitions have no creator, and Item() defaults their creation date and
        // version to "now" and 0. If persistence already has create audit (e.g. from migration),
        // carry it over to the incoming item so the save below does not overwrite it (UNOMI-997).
        if (existingItem != null && item.getCreatedBy() == null
                && existingItem.getCreatedBy() != null && existingItem.getCreationDate() != null) {
            item.setCreatedBy(existingItem.getCreatedBy());
            item.setCreationDate(existingItem.getCreationDate());
            if (existingItem.getVersion() != null) {
                item.setVersion(existingItem.getVersion());
            }
        }

        boolean hasCreateAudit = item.getCreatedBy() != null && item.getCreationDate() != null;

        // Set audit metadata for bundle-deployed items
        if (auditService != null) {
            if (hasCreateAudit) {
                auditService.auditUpdate(item, "system-bundle");
            } else {
                auditService.auditCreate(item, "system-bundle");
            }
        }

        writeExcludingRefresh(itemType, () -> {
            persistenceService.save(item);
            cacheService.put(itemType, itemId, currentTenant, item);
        });
    }

    /**
     * Remove an item from the cache and persistence.
     *
     * @param <T> the type of item to remove
     * @param id the ID of the item to remove
     * @param itemClass the class of the item
     * @param itemType the type identifier for the item
     */
    protected <T extends Item & Serializable> void removeItem(String id, Class<T> itemClass, String itemType) {
        String currentTenant = contextManager.getCurrentContext().getTenantId();
        writeExcludingRefresh(itemType, () -> {
            persistenceService.remove(id, itemClass);
            cacheService.remove(itemType, id, currentTenant, itemClass);
            onItemRemoved(id, itemType, currentTenant);
        });
    }

    /**
     * Called inside removeItem() while the type-refresh read lock is held, so subclasses
     * can clean up their own per-tenant state atomically with the persistence removal.
     * The read lock is exclusive with refreshTypeCache()'s write lock, which prevents a
     * concurrent cache refresh from re-populating subclass state after removal.
     * Default implementation is a no-op.
     *
     * @param id the removed item identifier
     * @param itemType the removed item type
     * @param tenantId the tenant that owned the removed item
     */
    protected void onItemRemoved(String id, String itemType, String tenantId) {
    }
}
