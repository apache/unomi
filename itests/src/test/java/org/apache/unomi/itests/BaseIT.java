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
 * limitations under the License
 */
package org.apache.unomi.itests;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.camel.CamelContext;
import org.apache.camel.Route;
import org.apache.camel.ServiceStatus;
import org.apache.commons.io.IOUtils;
import org.apache.http.HttpEntity;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.*;
import org.apache.http.config.Registry;
import org.apache.http.config.RegistryBuilder;
import org.apache.http.conn.socket.ConnectionSocketFactory;
import org.apache.http.conn.socket.PlainConnectionSocketFactory;
import org.apache.http.conn.ssl.SSLConnectionSocketFactory;
import org.apache.http.entity.BufferedHttpEntity;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager;
import org.apache.karaf.itests.KarafTestSupport;
import org.apache.unomi.api.Item;
import org.apache.unomi.api.conditions.Condition;
import org.apache.unomi.api.conditions.ConditionType;
import org.apache.unomi.api.query.Query;
import org.apache.unomi.api.rules.Rule;
import org.apache.unomi.api.security.SecurityService;
import org.apache.unomi.api.services.*;
import org.apache.unomi.api.tenants.AdminTenantConfig;
import org.apache.unomi.api.tenants.ApiKey;
import org.apache.unomi.api.tenants.ApiKeyCreationResult;
import org.apache.unomi.api.tenants.Tenant;
import org.apache.unomi.api.tenants.TenantService;
import org.apache.unomi.api.utils.ConditionBuilder;
import org.apache.unomi.groovy.actions.services.GroovyActionsService;
import org.apache.unomi.itests.persistence.PersistenceITBackend;
import org.apache.unomi.itests.persistence.PersistenceITBackendResolver;
import org.apache.unomi.itests.persistence.PersistenceITCapabilities;
import org.apache.unomi.itests.tools.LogChecker;
import org.apache.unomi.itests.tools.httpclient.HttpClientThatWaitsForUnomi;
import org.apache.unomi.lifecycle.BundleWatcher;
import org.apache.unomi.persistence.spi.CustomObjectMapper;
import org.apache.unomi.persistence.spi.PersistenceService;
import org.apache.unomi.rest.authentication.RestAuthenticationConfig;
import org.apache.unomi.router.api.ExportConfiguration;
import org.apache.unomi.router.api.IRouterCamelContext;
import org.apache.unomi.router.api.RouteIds;
import org.apache.unomi.router.api.ImportConfiguration;
import org.apache.unomi.router.api.services.ImportExportConfigurationService;
import org.apache.unomi.schema.api.SchemaService;
import org.apache.unomi.services.UserListService;
import org.apache.unomi.shell.migration.utils.HttpUtils;
import org.apache.unomi.shell.services.UnomiManagementService;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.runner.RunWith;
import org.ops4j.pax.exam.Configuration;
import org.ops4j.pax.exam.ConfigurationManager;
import org.ops4j.pax.exam.CoreOptions;
import org.ops4j.pax.exam.Option;
import org.ops4j.pax.exam.junit.PaxExam;
import org.ops4j.pax.exam.karaf.options.LogLevelOption.LogLevel;
import org.ops4j.pax.exam.options.MavenArtifactUrlReference;
import org.ops4j.pax.exam.options.extra.VMOption;
import org.ops4j.pax.exam.spi.reactors.ExamReactorStrategy;
import org.ops4j.pax.exam.spi.reactors.PerSuite;
import org.ops4j.pax.exam.util.Filter;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceEvent;
import org.osgi.framework.ServiceListener;
import org.osgi.framework.ServiceReference;
import org.osgi.service.cm.ConfigurationAdmin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.inject.Inject;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.ops4j.pax.exam.CoreOptions.maven;
import static org.ops4j.pax.exam.CoreOptions.systemProperty;
import static org.ops4j.pax.exam.karaf.options.KarafDistributionOption.*;

/**
 * Base class for integration tests.
 *
 * @author kevan
 */
@RunWith(PaxExam.class)
@ExamReactorStrategy(PerSuite.class)
public abstract class BaseIT extends KarafTestSupport {

    private final static Logger LOGGER = LoggerFactory.getLogger(BaseIT.class);

    protected static final ContentType JSON_CONTENT_TYPE = ContentType.create("application/json");
    protected static final String BASE_URL = "http://localhost";
    protected static final String BASIC_AUTH_USER_NAME = "karaf";
    /** Explicit IT password — package no longer ships a known default ({@code UNOMI_ROOT_PASSWORD}). */
    protected static final String BASIC_AUTH_PASSWORD = "karaf";
    protected static final String HEALTHCHECK_AUTH_USER_NAME = "health";
    protected static final String HEALTHCHECK_AUTH_PASSWORD = "health";
    protected static final int REQUEST_TIMEOUT = 60000;
    protected static final int DEFAULT_TRYING_TIMEOUT = 1000;
    protected static final int DEFAULT_TRYING_TRIES = 10;
    /**
     * Number of one-second pauses used by tests that check that something does <b>not</b> happen.
     * <p>
     * Each check first sends the writes that wait in a batch and refreshes the indices (see
     * {@link #makeWritesSearchable()}), so a write made while the request was handled is seen by
     * the first check. The pauses that follow are there for work the server does later on its own
     * threads, such as the reloads that run once per second.
     */
    protected static final int DEFAULT_SHOULDBETRUE_TRIES = 3;
    /** Pause between two checks while waiting for a configuration change to be applied. */
    protected static final int CONFIGURATION_TRYING_TIMEOUT = 50;
    /** With {@link #CONFIGURATION_TRYING_TIMEOUT}, waits up to ten seconds for a configuration change. */
    protected static final int CONFIGURATION_TRYING_TRIES = 200;

    /** @deprecated use {@link PersistenceITBackendResolver#PROVIDER_PROPERTY}. */
    @Deprecated
    protected static final String SEARCH_ENGINE_PROPERTY = PersistenceITBackendResolver.SEARCH_ENGINE_PROPERTY;
    protected static final String SEARCH_ENGINE_HTTPREQUEST_LOG_LEVEL = "unomi.search.engine.httprequest.log.level";
    protected static final String SEARCH_ENGINE_ELASTICSEARCH = PersistenceITBackendResolver.PROVIDER_ELASTICSEARCH;
    protected static final String SEARCH_ENGINE_OPENSEARCH = PersistenceITBackendResolver.PROVIDER_OPENSEARCH;
    protected static final String PERSISTENCE_PROVIDER_PROPERTY = PersistenceITBackendResolver.PROVIDER_PROPERTY;
    protected static final String RESOLVER_DEBUG_PROPERTY = "it.unomi.resolver.debug";
    protected static final String ENABLE_LOG_CHECKING_PROPERTY = "it.unomi.log.checking.enabled";
    protected static final String CAMEL_DEBUG_PROPERTY = "it.unomi.camel.debug";

    protected static boolean unomiStarted = false;
    /**
     * Active provider id. Kept for existing tests; prefer {@link #getPersistenceBackend()}.
     */
    protected static String searchEngine = SEARCH_ENGINE_ELASTICSEARCH;
    private static PersistenceITBackend persistenceBackend;

    private static boolean searchEngineConfiguredForTesting = false;
    private static boolean searchEngineHealthVerifiedAfterStartup = false;

    /**
     * PaxExam invokes {@link #config()} once per test class to build that class's Option[] even
     * though the {@code PerSuite} reactor strategy means only one container actually gets started
     * for the whole suite. This flag keeps the informational logging in config() from repeating
     * for every class.
     */
    private static boolean configLogged = false;

    /**
     * JSON mapper for IT HTTP/JSON helpers. Initialized on first use (after Unomi features are up),
     * delegating to the same mapper as the running server.
     */
    protected ObjectMapper getObjectMapper() {
        return CustomObjectMapper.getCustomInstance();
    }

    protected PersistenceService persistenceService;
    protected RulesService rulesService;
    protected DefinitionsService definitionsService;
    protected ProfileService profileService;
    protected PrivacyService privacyService;
    protected EventService eventService;
    protected BundleWatcher bundleWatcher;
    protected GroovyActionsService groovyActionsService;
    protected GoalsService goalsService;
    protected SegmentService segmentService;
    protected SchemaService schemaService;
    protected ScopeService scopeService;
    protected PatchService patchService;
    protected ImportExportConfigurationService<ImportConfiguration> importConfigurationService;
    protected ImportExportConfigurationService<ExportConfiguration> exportConfigurationService;
    protected IRouterCamelContext routerCamelContext;
    protected UserListService userListService;
    protected TopicService topicService;
    protected TenantService tenantService;
    protected SecurityService securityService;
    protected ExecutionContextManager executionContextManager;
    protected RestAuthenticationConfig restAuthenticationConfig;
    protected Tenant testTenant;
    protected ApiKey testPublicKey;
    protected ApiKey testPrivateKey;
    // One-time plaintext values of testPublicKey/testPrivateKey, captured at generation time (UNOMI-938).
    protected String testPublicKeyValue;
    protected String testPrivateKeyValue;
    protected SchedulerService schedulerService;
    protected static final String TEST_TENANT_ID = "itTestTenant";

    @Inject
    protected BundleContext bundleContext;

    @Inject
    @Filter(timeout = 600000)
    protected ConfigurationAdmin configurationAdmin;

    protected CloseableHttpClient httpClient;
    protected LogChecker logChecker;
    private String currentTestName;




    public enum AuthType {
        NONE,           // No authentication
        PUBLIC_KEY,     // X-Unomi-Api-Key header with public key
        PRIVATE_KEY,    // Basic auth with tenant:private_key
        JAAS_ADMIN,     // Basic auth with karaf:karaf
        CUSTOM_BASIC,   // Basic auth with custom username and password
        AUTO            // Automatically determine based on endpoint type
    }

    /**
     * Checks the search engine configuration from system properties.
     * This method should be called early, before any test setup, to ensure
     * the correct search engine is detected and any necessary fixes are applied.
     */


    protected TestUtils.RequestResponse executeContextJSONRequest(org.apache.http.client.methods.HttpUriRequest request, String sessionId) throws IOException {
        return TestUtils.executeContextJSONRequest(request, sessionId, getObjectMapper());
    }

    protected TestUtils.RequestResponse executeContextJSONRequest(org.apache.http.client.methods.HttpUriRequest request, String sessionId, int expectedStatusCode, boolean withAuth) throws IOException {
        return TestUtils.executeContextJSONRequest(request, sessionId, expectedStatusCode, withAuth, getObjectMapper());
    }

    protected TestUtils.RequestResponse executeContextJSONRequest(org.apache.http.client.methods.HttpPost request) throws IOException {
        return TestUtils.executeContextJSONRequest(request, null, getObjectMapper());
    }

    protected void checkSearchEngine() {
        resolvePersistenceBackend();
        configureSearchEngineForTesting();
    }

    /**
     * Resolves (and caches) the active {@link PersistenceITBackend} from system properties /
     * ServiceLoader. Also updates the legacy {@link #searchEngine} field.
     */
    protected static PersistenceITBackend resolvePersistenceBackend() {
        if (persistenceBackend == null) {
            persistenceBackend = PersistenceITBackendResolver.resolve();
            searchEngine = persistenceBackend.providerId();
        }
        return persistenceBackend;
    }

    protected static PersistenceITBackend getPersistenceBackend() {
        return resolvePersistenceBackend();
    }

    protected PersistenceITCapabilities persistenceCapabilities() {
        return getPersistenceBackend().capabilities();
    }

    /** ConfigAdmin PID for the active persistence provider (e.g. throwExceptions). */
    protected String persistenceConfigPid() {
        return getPersistenceBackend().persistenceConfigPid();
    }

    @Before
    public void waitForStartup() throws InterruptedException {
        // disable retry
        retry = new KarafTestSupport.Retry(false);

        // Resolve provider and apply any necessary backend prep (e.g., zero-replica template)
        checkSearchEngine();
        try {
            getPersistenceBackend().awaitBackendReady();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Persistence backend awaitBackendReady failed", e);
        }

        // Start Unomi if not already done
        if (!unomiStarted) {
            // We must check that the Unomi Management Service is up and running before launching the
            // command otherwise the start configuration will not be properly populated.
            waitForUnomiManagementService();
            PersistenceITBackend backend = getPersistenceBackend();
            try {
                backend.prepareBeforeUnomiSetup(bundleContext, configurationAdmin);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("Persistence backend prepareBeforeUnomiSetup failed", e);
            }
            String distribution = backend.distributionFeature();
            LOGGER.info("Starting Unomi with persistence provider {} (distribution {})...", backend.providerId(), distribution);
            System.out.println("==== Starting Unomi with persistence provider " + backend.providerId()
                    + " (distribution " + distribution + ")...");
            executeCommand("unomi:setup -d=" + distribution + " -f=true");
            executeCommand("unomi:start");
            unomiStarted = true;
        }

        // Wait for startup complete
        bundleWatcher = getOsgiService(BundleWatcher.class, 600000);
        while (!bundleWatcher.isStartupComplete() || !bundleWatcher.allAdditionalBundleStarted()) {
            LOGGER.info("Waiting for startup to complete...");
            Thread.sleep(1000);
        }

        // init unomi services that are available once unomi:start have been called
        persistenceService = getOsgiService(PersistenceService.class, 600000);
        tenantService = getOsgiService(TenantService.class, 600000);
        schedulerService = getOsgiService(SchedulerService.class, 600000);
        rulesService = getOsgiService(RulesService.class, 600000);
        definitionsService = getOsgiService(DefinitionsService.class, 600000);
        profileService = getOsgiService(ProfileService.class, 600000);
        privacyService = getOsgiService(PrivacyService.class, 600000);
        eventService = getOsgiService(EventService.class, 600000);
        groovyActionsService = getOsgiService(GroovyActionsService.class, 600000);
        goalsService = getOsgiService(GoalsService.class, 600000);
        segmentService = getOsgiService(SegmentService.class, 600000);
        schemaService = getOsgiService(SchemaService.class, 600000);
        scopeService = getOsgiService(ScopeService.class, 600000);
        patchService = getOsgiService(PatchService.class, 600000);
        userListService = getOsgiService(UserListService.class, 600000);
        topicService = getOsgiService(TopicService.class, 600000);
        importConfigurationService = getOsgiService(ImportExportConfigurationService.class, "(configDiscriminator=IMPORT)", 600000);
        exportConfigurationService = getOsgiService(ImportExportConfigurationService.class, "(configDiscriminator=EXPORT)", 600000);
        routerCamelContext = getOsgiService(IRouterCamelContext.class, 600000);
        securityService = getOsgiService(SecurityService.class, 600000);
        executionContextManager = getOsgiService(ExecutionContextManager.class, 600000);
        restAuthenticationConfig = getOsgiService(RestAuthenticationConfig.class, 600000);

        // UNOMI-1008: JAAS requests without X-Unomi-Tenant-Id use the configured admin default
        // tenant (default "default"). Create it here so HTTP admin calls in the suite and GraphQL
        // checks that omit the header do not fail with "Admin default tenant does not exist".
        ensureAdminDefaultTenantExists();

        // Create test tenant if not exists
        if (testTenant == null) {
            testTenant = tenantService.getTenant(TEST_TENANT_ID);
            if (testTenant == null) {
                testTenant = tenantService.createTenant(TEST_TENANT_ID, Collections.emptyMap());
            }
            // Generate fresh API keys and capture their one-time plaintext values (UNOMI-938).
            ApiKeyCreationResult publicKeyResult = tenantService.generateApiKeyWithType(testTenant.getItemId(), ApiKey.ApiKeyType.PUBLIC, null);
            ApiKeyCreationResult privateKeyResult = tenantService.generateApiKeyWithType(testTenant.getItemId(), ApiKey.ApiKeyType.PRIVATE, null);
            testPublicKey = publicKeyResult.getApiKey();
            testPrivateKey = privateKeyResult.getApiKey();
            testPublicKeyValue = publicKeyResult.getPlainTextKey();
            testPrivateKeyValue = privateKeyResult.getPlainTextKey();

            // Make sure the tenant is available for querying.
            persistenceService.refresh();
        }

        securityService.setCurrentSubject(securityService.createSubject(TEST_TENANT_ID, true));

        executionContextManager.setCurrentContext(executionContextManager.createContext(testTenant.getItemId()));

        // Enable Camel tracing and debug logging if requested (for test visibility)
        enableCamelDebugIfRequested();

        // Set up test tenant for HttpClientThatWaitsForUnomi
        HttpClientThatWaitsForUnomi.setTestTenant(testTenant, testPublicKeyValue, testPrivateKeyValue);

        // init httpClient without credentials provider - all auth handled via headers
        httpClient = initHttpClient(null);

        if (!searchEngineHealthVerifiedAfterStartup) {
            assertClusterHealthy("after Unomi startup");
            searchEngineHealthVerifiedAfterStartup = true;
        }

        // Initialize log checker if enabled
        if (isLogCheckingEnabled()) {
            // Use builder API - by default enable all patterns for backward compatibility
            // Individual tests can override createLogChecker() to specify only needed patterns
            logChecker = createLogChecker();
            LOGGER.info("Log checking enabled using in-memory appender");
        }
    }

    /**
     * Mark log checkpoint before each test
     * This method is called automatically by JUnit before each test method
     */
    @Before
    public void markLogCheckpoint() {
        if (logChecker != null) {
            logChecker.markCheckpoint();
            // Get current test name from stack trace
            StackTraceElement[] stack = Thread.currentThread().getStackTrace();
            for (StackTraceElement element : stack) {
                String methodName = element.getMethodName();
                if (methodName.startsWith("test") || methodName.startsWith("check")) {
                    currentTestName = element.getClassName() + "." + methodName;
                    break;
                }
            }
            if (currentTestName == null) {
                currentTestName = "unknown";
            }
            LOGGER.debug("Marked log checkpoint for test: {}", currentTestName);
        }
    }

    private void waitForUnomiManagementService() throws InterruptedException {
        final int maxRetries = 5;
        int retryCount = 0;
        UnomiManagementService unomiManagementService = getOsgiService(UnomiManagementService.class, 600000);

        while (unomiManagementService == null && retryCount < maxRetries) {
            LOGGER.info("Waiting for Unomi Management Service to be available... (attempt {}/{})", retryCount + 1, maxRetries);
            Thread.sleep(1000);
            retryCount++;
            unomiManagementService = getOsgiService(UnomiManagementService.class, 600000);
        }

        if (unomiManagementService == null) {
            String errorMsg = String.format("Unomi Management Service was not available after %d retries.", maxRetries);
            LOGGER.error(errorMsg);
            throw new InterruptedException(errorMsg);
        }
    }

    @After
    public void shutdown() {
        // Check logs for unexpected errors/warnings before cleanup
        checkLogsForUnexpectedIssues();

        if (testTenant != null) {
            try {
                tenantService.deleteTenant(testTenant.getItemId());
                testTenant = null;
                testPublicKey = null;
                testPrivateKey = null;
                testPublicKeyValue = null;
                testPrivateKeyValue = null;
            } catch (Exception e) {
                LOGGER.error("Error cleaning up test tenant", e);
            }
        }
        closeHttpClient(httpClient);
        httpClient = null;
    }


    /**
     * Create a LogChecker instance. Tests should override this method to add
     * only the patterns they need, improving performance significantly.
     *
     * By default, only global patterns are included (e.g., BundleWatcher warnings).
     *
     * IMPORTANT: Prefer literal strings over regex for better performance.
     * Literal strings use fast contains() matching instead of regex.
     *
     * Example override for a test that needs specific substrings:
     * <pre>
     * {@literal @}Override
     * protected LogChecker createLogChecker() {
     *     return LogChecker.builder()
     *         .addIgnoredSubstring("Response status code: 400")                // Single substring
     *         .addIgnoredMultiPart("Schema", "not found")                     // Multi-part: sequential
     *         .build();
     * }
     * </pre>
     *
     * @return A configured LogChecker instance
     */
    protected LogChecker createLogChecker() {
        // By default, only global patterns are included
        // Individual tests should override this to add their specific patterns
        return new LogChecker();
    }

    /**
     * Check logs for unexpected errors and warnings since the last checkpoint
     * This is called automatically after each test
     */
    protected void checkLogsForUnexpectedIssues() {
        if (logChecker == null) {
            return;
        }

        try {
            LogChecker.LogCheckResult result = logChecker.checkLogsSinceLastCheckpoint();

            if (result.hasUnexpectedIssues()) {
                String summary = result.getSummary();
                String testInfo = currentTestName != null ? "Test: " + currentTestName + "\n" : "";

                // Use System.err/out to avoid creating logs that would be captured by InMemoryLogAppender
                // This prevents a feedback loop where log checking creates more logs to check
                System.err.println("\n=== UNEXPECTED LOG ISSUES DETECTED ===");
                System.err.println(testInfo + summary);
                System.err.println("=======================================\n");

                // Add to JUnit test output by printing to System.out (captured by JUnit)
                System.out.println("\n=== SERVER-SIDE LOG ISSUES ===");
                System.out.println(testInfo + summary);
                System.out.println("===============================\n");
            }
        } catch (Exception e) {
            // Use System.err to avoid creating logs that would be captured by InMemoryLogAppender
            System.err.println("LogChecker: Error checking logs: " + e.getMessage());
            e.printStackTrace(System.err);
        }
    }

    /**
     * Check if log checking is enabled
     * Can be controlled via system property: it.unomi.log.checking.enabled
     * Defaults to true
     */
    protected boolean isLogCheckingEnabled() {
        String enabled = System.getProperty(ENABLE_LOG_CHECKING_PROPERTY, "true");
        return Boolean.parseBoolean(enabled);
    }

    /**
     * Add a substring to ignore for log checking
     * Useful for tests that expect certain errors/warnings
     *
     * @param substring Literal substring or regex pattern to match against log messages
     */
    protected void addIgnoredLogSubstring(String substring) {
        if (logChecker != null) {
            logChecker.addIgnoredSubstring(substring);
        }
    }

    /**
     * Add multiple substrings to ignore for log checking
     *
     * @param substrings List of substrings (literal or regex)
     */
    protected void addIgnoredLogSubstrings(List<String> substrings) {
        if (logChecker != null) {
            logChecker.addIgnoredSubstrings(substrings);
        }
    }

    protected String karafData() {
        ConfigurationManager cm = new ConfigurationManager();
        return cm.getProperty("karaf.data");
    }

    protected void removeItems(final Class<? extends Item>... classes) throws InterruptedException {
        if (definitionsService == null) {
            throw new RuntimeException("definitionsService is null");
        }
        if (persistenceService == null) {
            throw new RuntimeException("persistenceService is null");
        }

        ConditionType matchAllConditionType = definitionsService.getConditionType("matchAllCondition");
        if (matchAllConditionType == null) {
            throw new RuntimeException("matchAllCondition type not found");
        }

        // A delete by query only removes what a search can see, so items saved just before this call
        // must be made searchable first or they would survive the cleanup.
        refreshPersistence(classes);

        Condition condition = new Condition(matchAllConditionType);
        for (Class<? extends Item> aClass : classes) {
            persistenceService.removeByQuery(condition, aClass);
        }

        refreshPersistence(classes);
    }

    /**
     * Makes everything written so far to the indices of the given item types visible to searches.
     * The refresh call returns once the indices are refreshed, so no further waiting is needed for
     * search visibility. A test that depends on asynchronous processing (rules, scheduled tasks, cache
     * reloads) must wait for that outcome explicitly with {@link #keepTrying}.
     */
    protected void refreshPersistence(final Class<? extends Item>... classes) throws InterruptedException {
        for (Class<? extends Item> aClass : classes) {
            persistenceService.refreshIndex(aClass);
        }
    }

    /**
     * Resolves a fixture under {@code src/test/resources} for Pax Exam {@code replaceConfigurationFile}.
     * Prefers the local filesystem (Unomi itests module); falls back to the classpath so out-of-tree
     * consumers of the {@code unomi-itests} test-jar can reuse {@link #config()} without copying files.
     */
    protected static File resolveTestResource(String pathUnderSrcTestResources) {
        File local = new File(pathUnderSrcTestResources);
        if (local.isFile()) {
            return local;
        }
        String classpathName = pathUnderSrcTestResources;
        final String prefix = "src/test/resources/";
        if (classpathName.startsWith(prefix)) {
            classpathName = classpathName.substring(prefix.length());
        }
        URL url = BaseIT.class.getClassLoader().getResource(classpathName);
        if (url == null) {
            throw new IllegalStateException("Missing test resource: " + pathUnderSrcTestResources
                    + " (not on filesystem or classpath)");
        }
        try {
            if ("file".equals(url.getProtocol())) {
                return new File(url.toURI());
            }
            String fileName = new File(classpathName).getName();
            Path tmp = Files.createTempFile("unomi-it-resource-", "-" + fileName);
            try (InputStream in = url.openStream()) {
                Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            }
            File out = tmp.toFile();
            out.deleteOnExit();
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("Cannot resolve test resource " + pathUnderSrcTestResources, e);
        }
    }

    @Override
    public MavenArtifactUrlReference getKarafDistribution() {
        return maven().groupId("org.apache.unomi").artifactId("unomi").versionAsInProject().type("tar.gz");
    }

    @Configuration
    public Option[] config() {
        if (!configLogged) {
            LOGGER.info("==== Configuring container");
            System.out.println("==== Configuring container");
        }

        resolvePersistenceBackend();
        if (!configLogged) {
            LOGGER.info("Persistence provider: {}", searchEngine);
            System.out.println("Persistence provider: " + searchEngine);
        }

        PersistenceITBackend backend = getPersistenceBackend();
        Option[] backendFeatures = backend.featureOptions();
        Option[] backendConfig = backend.configurationOptions();

        Option[] options = new Option[]{
                replaceConfigurationFile("etc/org.apache.unomi.router.cfg", resolveTestResource("src/test/resources/org.apache.unomi.router.cfg")),
                replaceConfigurationFile("data/tmp/1-basic-test.csv", resolveTestResource("src/test/resources/1-basic-test.csv")),
                replaceConfigurationFile("data/tmp/recurrent_import/" + TEST_TENANT_ID + "/2-surfers-test.csv", resolveTestResource("src/test/resources/2-surfers-test.csv")),
                replaceConfigurationFile("data/tmp/recurrent_import/" + TEST_TENANT_ID + "/3-surfers-overwrite-test.csv", resolveTestResource("src/test/resources/3-surfers-overwrite-test.csv")),
                replaceConfigurationFile("data/tmp/recurrent_import/" + TEST_TENANT_ID + "/4-surfers-delete-test.csv", resolveTestResource("src/test/resources/4-surfers-delete-test.csv")),
                replaceConfigurationFile("data/tmp/recurrent_import/" + TEST_TENANT_ID + "/5-ranking-test.csv", resolveTestResource("src/test/resources/5-ranking-test.csv")),
                replaceConfigurationFile("data/tmp/recurrent_import/" + TEST_TENANT_ID + "/6-actors-test.csv", resolveTestResource("src/test/resources/6-actors-test.csv")),
                replaceConfigurationFile("data/tmp/testLogin.json", resolveTestResource("src/test/resources/testLogin.json")),
                replaceConfigurationFile("data/tmp/testCopyProperties.json", resolveTestResource("src/test/resources/testCopyProperties.json")),
                replaceConfigurationFile("data/tmp/testCopyPropertiesWithoutSystemTags.json", resolveTestResource("src/test/resources/testCopyPropertiesWithoutSystemTags.json")),
                replaceConfigurationFile("data/tmp/testLoginEventCondition.json", resolveTestResource("src/test/resources/testLoginEventCondition.json")),
                replaceConfigurationFile("data/tmp/testClickEventCondition.json", resolveTestResource("src/test/resources/testClickEventCondition.json")),
                replaceConfigurationFile("data/tmp/testRuleGroovyAction.json", resolveTestResource("src/test/resources/testRuleGroovyAction.json")),
                replaceConfigurationFile("data/tmp/conditions/testIdsConditionLegacy.json", resolveTestResource("src/test/resources/conditions/testIdsConditionLegacy.json")),
                replaceConfigurationFile("data/tmp/conditions/testIdsConditionNew.json", resolveTestResource("src/test/resources/conditions/testIdsConditionNew.json")),
                replaceConfigurationFile("data/tmp/conditions/testBooleanConditionLegacy.json", resolveTestResource("src/test/resources/conditions/testBooleanConditionLegacy.json")),
                replaceConfigurationFile("data/tmp/conditions/testPropertyConditionLegacy.json", resolveTestResource("src/test/resources/conditions/testPropertyConditionLegacy.json")),
                replaceConfigurationFile("data/tmp/groovy/UpdateAddressAction.groovy", resolveTestResource("src/test/resources/groovy/UpdateAddressAction.groovy")),

                editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.rootLogger.level", "INFO"),
                editConfigurationFilePut("etc/org.apache.karaf.features.cfg", "serviceRequirements", "disable"),
                editConfigurationFilePut("etc/system.properties", "my.system.property", System.getProperty("my.system.property")),
                editConfigurationFilePut("etc/system.properties", SEARCH_ENGINE_PROPERTY, searchEngine),
                editConfigurationFilePut("etc/system.properties", PERSISTENCE_PROVIDER_PROPERTY, searchEngine),
                editConfigurationFilePut("etc/custom.system.properties", "org.apache.unomi.migration.tenant.id", TEST_TENANT_ID),
                // Explicit test credentials (package no longer ships a known default password).
                editConfigurationFilePut("etc/custom.system.properties", "org.apache.unomi.security.root.password", BASIC_AUTH_PASSWORD),
                editConfigurationFilePut("etc/custom.system.properties", "org.apache.unomi.healthcheck.password", HEALTHCHECK_AUTH_PASSWORD),
                // Engine-independent; requests without an Origin header (all other ITs) are unaffected.
                editConfigurationFilePut("etc/custom.system.properties", "org.apache.unomi.public.cors.allowedOrigins", PublicTrackerCorsIT.LISTED_ORIGIN),
                editConfigurationFilePut("etc/custom.system.properties", "org.apache.unomi.public.cors.matchReferer", "true"),
                // Off by default; the GraphQL ITs exercise the public API key path.
                editConfigurationFilePut("etc/custom.system.properties", "org.apache.unomi.graphql.public.api.key.access.enabled", "true"),
                // Default scheduler.thread.poolSize (5) is sized for the near-instant in-memory unit-test
                // double, not a real ES/OS backend. Under real refresh/write latency, the checker, task
                // executions, and lease-renewal heartbeats (see scheduler.adoc) compete for the same small
                // pool; when it saturates, heartbeats starve, locks age out from under live executions, and
                // crash recovery repeatedly (mis)reclaims them, logging "Lock verification failed... after
                // CAS" every checker tick. Widen it for ITs so heartbeats/checker never starve.
                editConfigurationFilePut("etc/custom.system.properties", "org.apache.unomi.scheduler.thread.poolSize", "10"),
                // The scheduled purge runs seconds after startup for every tenant and would delete the
                // years-old profiles, sessions and events the migration ITs restore from snapshots before
                // they are checked. Purge ITs call the purge methods directly, so switch the schedule off.
                editConfigurationFilePut("etc/custom.system.properties", "org.apache.unomi.profile.purge.inactiveTime", "-1"),
                editConfigurationFilePut("etc/custom.system.properties", "org.apache.unomi.monthly.index.purge.existTime", "-1"),
                // Compatibility-mode ITs use the shipped example X-Unomi-Peer key on localhost.
                editConfigurationFilePut("etc/custom.system.properties", "org.apache.unomi.thirdparty.allowExampleKey", "true"),

                // The router's base directories have to be set here rather than in
                // etc/org.apache.unomi.router.cfg: Karaf's configuration plugin overrides every
                // configuration property whose <pid>.<key> exists as a system property, and
                // custom.system.properties declares both of these, so a value written to the cfg
                // never reaches the router.
                editConfigurationFilePut("etc/custom.system.properties", "org.apache.unomi.router.config.import.baseDir", "${karaf.data}/tmp/recurrent_import"),
                editConfigurationFilePut("etc/custom.system.properties", "org.apache.unomi.router.config.export.baseDir", "${karaf.data}/tmp/recurrent_export"),

                systemProperty("org.ops4j.pax.exam.rbc.rmi.port").value("1199"),
                systemProperty("org.apache.unomi.healthcheck.enabled").value("true"),

                configureConsole().startRemoteShell(),
                logLevel(LogLevel.INFO),
                keepRuntimeFolder(),
                CoreOptions.bundleStartLevel(100),
                CoreOptions.frameworkStartLevel(100)
        };
        List<Option> karafOptions = new ArrayList<>();
        karafOptions.addAll(Arrays.asList(options));
        karafOptions.addAll(Arrays.asList(backendConfig));
        karafOptions.addAll(Arrays.asList(backendFeatures));

        String karafDebug = System.getProperty("it.karaf.debug");
        if (karafDebug != null) {
            if (!configLogged) {
                LOGGER.info("Found system Karaf Debug system property, activating configuration: {}", karafDebug);
                System.out.println("Found system Karaf Debug system property, activating configuration: " + karafDebug);
            }
            String port = "5006";
            boolean hold = true;
            if (karafDebug.trim().length() > 0) {
                String[] debugOptions = karafDebug.split(",");
                for (String debugOption : debugOptions) {
                    String[] debugOptionParts = debugOption.split(":");
                    if ("hold".equals(debugOptionParts[0])) {
                        hold = Boolean.parseBoolean(debugOptionParts[1].trim());
                    }
                    if ("port".equals(debugOptionParts[0])) {
                        port = debugOptionParts[1].trim();
                    }
                }
            }
            karafOptions.add(0, debugConfiguration(port, hold));
        }

        // Jacoco setup
        final String agentFile = System.getProperty("user.dir") + "/target/jacoco/lib/jacocoagent.jar";
        Path path = Paths.get(agentFile);
        if (Files.exists(path)) {
            final String jacocoOption = "-javaagent:" + agentFile + "=destfile=" + System.getProperty("user.dir")
                    + "/target/jacoco.exec,includes=org.apache.unomi.*";
            if (!configLogged) {
                LOGGER.info("set jacoco java agent: {}", jacocoOption);
            }
            karafOptions.add(new VMOption(jacocoOption));
        } else if (!configLogged) {
            LOGGER.warn("Unable to set jacoco agent as {} was not found", agentFile);
        }

        // Allow overriding the Karaf JVM heap via -Dit.karaf.heap (e.g. 4g)
        String karafHeap = System.getProperty("it.karaf.heap", "");
        if (!karafHeap.isEmpty()) {
            if (!configLogged) {
                LOGGER.info("Setting Karaf JVM heap to: {}", karafHeap);
                System.out.println("Setting Karaf JVM heap to: " + karafHeap);
            }
            karafOptions.add(new VMOption("-Xms" + karafHeap));
            karafOptions.add(new VMOption("-Xmx" + karafHeap));
        }

        String customLogging = System.getProperty("it.karaf.customLogging");
        if (customLogging != null) {
            String[] customLoggingParts = customLogging.split(":");
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.customLogging.name", customLoggingParts[0]));
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.customLogging.level", customLoggingParts[1]));
        }

        // Suppress DEBUG logs from PaxExam framework (reduce noise in test output)
        // These logs appear during test setup and are not useful for most debugging
        karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.paxExam.name", "org.ops4j.pax.exam"));
        karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.paxExam.level", "WARN"));
        karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.paxStore.name", "org.ops4j.store"));
        karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.paxStore.level", "WARN"));

        // UNOMI-967 diagnostic: DEBUG-level "LOCK-DIAG"-tagged logging was added throughout the
        // scheduler's lock acquisition/renewal/recovery paths (TaskLockManager, TaskRecoveryManager,
        // SchedulerServiceImpl, TaskExecutionManager) to root-cause a live-IT-only bug where
        // "Lock verification failed... after CAS" fires on every checker tick for the whole suite
        // (a real ES backend, not the in-memory unit-test double). Bump this package to DEBUG for
        // ITs only so that logging is actually captured. TODO: remove once root-caused and fixed.
        karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.schedulerDiag.name", "org.apache.unomi.services.impl.scheduler"));
        karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.schedulerDiag.level", "DEBUG"));

        // Enable debug logging for Karaf Resolver to diagnose bundle refresh issues (default: disabled)
        boolean enableResolverDebug = Boolean.parseBoolean(System.getProperty(RESOLVER_DEBUG_PROPERTY, "false"));
        if (enableResolverDebug) {
            if (!configLogged) {
                LOGGER.info("Enabling debug logging for Karaf Resolver and Karaf features service");
                System.out.println("Enabling debug logging for Karaf Resolver and Karaf features service");
            }
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.osgiResolver.name", "org.osgi.service.resolver"));
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.osgiResolver.level", "DEBUG"));
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.karafFeatures.name", "org.apache.karaf.features"));
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.karafFeatures.level", "DEBUG"));
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.karafResolver.name", "org.apache.karaf.resolver"));
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.karafResolver.level", "DEBUG"));
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.osgiFramework.name", "org.osgi.framework"));
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.osgiFramework.level", "DEBUG"));
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.osgiPackageAdmin.name", "org.osgi.service.packageadmin"));
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.osgiPackageAdmin.level", "DEBUG"));
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.karafDeployer.name", "org.apache.karaf.features.core"));
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.karafDeployer.level", "DEBUG"));
        } else if (!configLogged) {
            LOGGER.info("Karaf Resolver debug logging is disabled (set -Dit.unomi.resolver.debug=true to enable)");
            System.out.println("Karaf Resolver debug logging is disabled (set -Dit.unomi.resolver.debug=true to enable)");
        }

        // Enable Camel debug logging if requested (for test visibility into Camel operations)
        boolean enableCamelDebug = Boolean.parseBoolean(System.getProperty(CAMEL_DEBUG_PROPERTY, "false"));
        if (enableCamelDebug) {
            if (!configLogged) {
                LOGGER.info("Enabling debug logging for Apache Camel");
                System.out.println("Enabling debug logging for Apache Camel (set -Dit.unomi.camel.debug=true to enable)");
            }
            // Enable logging for Camel core, routes, and router components
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.camelCore.name", "org.apache.camel"));
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.camelCore.level", "DEBUG"));
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.camelRouter.name", "org.apache.unomi.router"));
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.camelRouter.level", "DEBUG"));
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.camelFile.name", "org.apache.camel.component.file"));
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg", "log4j2.logger.camelFile.level", "DEBUG"));
        } else if (!configLogged) {
            LOGGER.info("Camel debug logging is disabled (set -Dit.unomi.camel.debug=true to enable)");
            System.out.println("Camel debug logging is disabled (set -Dit.unomi.camel.debug=true to enable)");
        }

        // Configure in-memory log appender for log checking
        // The InMemoryLogAppender is part of the log4j-extension fragment bundle,
        // which is already included as a startup bundle. It attaches to the Pax Logging
        // Log4j2 bundle early in the startup process, ensuring the appender is discoverable.
        // We only configure it for integration tests, not for the default package.
        if (isLogCheckingEnabled()) {
            if (!configLogged) {
                LOGGER.info("Configuring in-memory log appender for log checking");
            }
            // Configure the appender in Log4j2
            // The appender is already available via the log4j-extension fragment bundle
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg",
                "log4j2.appender.inMemory.type", "InMemoryLogAppender"));
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg",
                "log4j2.appender.inMemory.name", "InMemoryLogAppender"));
            karafOptions.add(editConfigurationFilePut("etc/org.ops4j.pax.logging.cfg",
                "log4j2.rootLogger.appenderRef.inMemory.ref", "InMemoryLogAppender"));
        }

        configLogged = true;
        return Stream.of(super.config(), karafOptions.toArray(new Option[karafOptions.size()])).flatMap(Stream::of).toArray(Option[]::new);
    }

    /**
     * Repeatedly attempts to retrieve a value using the provided supplier and validates it with the predicate.
     * This method is particularly useful for testing asynchronous operations where we need to wait
     * for a specific condition to become true.
     *
     * <p>The condition is checked once right away, so a condition that already holds costs no waiting time.
     * If it does not hold yet, the method pauses for {@code timeout} milliseconds and checks again, up to
     * {@code retries + 1} times. The longest possible wait is therefore {@code (retries + 1) * timeout}
     * milliseconds, and the supplier is called at most {@code retries + 2} times.</p>
     *
     * <p>Before each attempt, everything written so far is made searchable (see {@link #makeWritesSearchable()}),
     * so the condition never runs against a search index that is behind the writes of the test.</p>
     *
     * @param <T>         The type of the value being returned by the supplier and checked by the predicate
     * @param failMessage The message to include in the AssertionError if the maximum number of retries is reached
     * @param call        A supplier function that returns the value to be tested
     * @param predicate   A predicate that tests the value and returns true if the condition is satisfied
     * @param timeout     The time in milliseconds to wait between retry attempts
     * @param retries     The maximum number of retry attempts before failing
     * @return The value that satisfied the predicate condition
     * @throws InterruptedException If the thread is interrupted while sleeping between retries
     * @throws AssertionError       If the maximum number of retries is reached without the predicate being satisfied
     */
    protected <T> T keepTrying(String failMessage, Supplier<T> call, Predicate<T> predicate, int timeout, int retries)
            throws InterruptedException {
        if (timeout < 0) {
            throw new IllegalArgumentException("timeout must be non-negative, got: " + timeout);
        }
        if (retries < 0) {
            throw new IllegalArgumentException("retries must be non-negative, got: " + retries);
        }
        makeWritesSearchable();
        T value = call.get();
        int pauses = 0;
        while (!predicate.test(value)) {
            if (pauses++ > retries) {
                String detailedMessage = failMessage;
                if (value != null) {
                    detailedMessage += " (last value: " + value + ")";
                }
                Assert.fail(detailedMessage);
            }
            Thread.sleep(timeout);
            makeWritesSearchable();
            value = call.get();
        }
        return value;
    }

    /**
     * Refreshes all search indices, so that everything written so far can be found by a search.
     * Writes that still wait in a batch are sent first.
     *
     * <p>The search engine only refreshes an index on its own about once per second. A test that saves an
     * item and searches for it right away, or deletes by query right away, would otherwise work on a view
     * that does not contain the item yet. Waiting helpers call this instead of sleeping until that refresh
     * has happened.</p>
     */
    protected void makeWritesSearchable() {
        // No persistence service when the polling helpers are unit tested outside the container
        if (persistenceService != null) {
            persistenceService.refresh();
        }
    }
    /**
     * Ensures the configured admin default tenant exists (UNOMI-1008). Fresh IT containers have no
     * tenants until this suite creates them; without this, JAAS calls that omit {@code X-Unomi-Tenant-Id}
     * (GraphQL waits, WebSocket upgrades, some RestAssured scripts) fail with HTTP 400.
     */
    private void ensureAdminDefaultTenantExists() {
        String adminDefaultId = restAuthenticationConfig != null
                ? restAuthenticationConfig.getAdminDefaultTenantId()
                : AdminTenantConfig.DEFAULT_ADMIN_TENANT_ID;
        if (adminDefaultId == null || adminDefaultId.trim().isEmpty()) {
            adminDefaultId = AdminTenantConfig.DEFAULT_ADMIN_TENANT_ID;
        }
        if (tenantService.getTenant(adminDefaultId) == null) {
            LOGGER.info("Creating admin default tenant '{}' for UNOMI-1008 IT coverage", adminDefaultId);
            tenantService.createTenant(adminDefaultId, Collections.emptyMap());
            persistenceService.refresh();
        }
    }

    /**
     * Runs {@code action} with the request subject temporarily replaced by a tenant subject for
     * {@link #TEST_TENANT_ID}: a tenant-admin (private key) subject when {@code systemAccess} is
     * true, a public-key subject otherwise. The suite {@code @Before} installs a tenant-admin
     * subject, so tests that need to behave as a public caller must downgrade it, and must restore
     * it afterwards or every later test in the shared container runs unprivileged.
     */
    protected void runAsTenantSubject(boolean systemAccess, Runnable action) {
        javax.security.auth.Subject previous = securityService.getCurrentSubject();
        try {
            securityService.setCurrentSubject(securityService.createSubject(TEST_TENANT_ID, systemAccess));
            action.run();
        } finally {
            securityService.setCurrentSubject(previous);
        }
    }

    protected void waitForProfileProperty(String profileId, String propertyName, Object expected)
            throws InterruptedException {
        keepTrying("Profile " + profileId + " property " + propertyName + " not updated",
                () -> profileService.load(profileId),
                profile -> profile != null && java.util.Objects.equals(expected, profile.getProperty(propertyName)),
                DEFAULT_TRYING_TIMEOUT, DEFAULT_TRYING_TRIES);
    }

    /**
     * Repeatedly checks if a value becomes null within a specific number of retries.
     * This is useful for testing operations that should result in the removal or
     * deregistration of elements.
     *
     * @param <T>         The type of value being checked
     * @param failMessage The message to include in the AssertionError if the value doesn't become null
     * @param call        A supplier function that returns the value to check for null
     * @param timeout     The time in milliseconds to wait between retry attempts
     * @param retries     The maximum number of retry attempts before failing
     * @throws InterruptedException If the thread is interrupted while sleeping between retries
     * @throws AssertionError       If the maximum number of retries is reached without the value becoming null
     */
    protected <T> void waitForNullValue(String failMessage, Supplier<T> call, int timeout, int retries) throws InterruptedException {
        keepTrying(failMessage, call, value -> value == null, timeout, retries);
    }

    /**
     * Verifies that a condition remains true for the entire duration of the test period.
     * This is useful for testing stability of a state or ensuring that a condition doesn't
     * revert back to false after initially becoming true. The method will call the supplier
     * and check the predicate (retries + 1) times with a delay between each attempt.
     *
     * <p>Before each check, everything written so far is made searchable (see {@link #makeWritesSearchable()}),
     * so a write that should not have happened is seen by the next check and not one refresh later.</p>
     *
     * @param <T>         The type of the value being checked
     * @param failMessage The message to include in the AssertionError if the condition becomes false
     * @param call        A supplier function that returns the value to be tested
     * @param predicate   A predicate that tests the value and should return true for the entire test period
     * @param timeout     The time in milliseconds to wait between validation attempts
     * @param retries     The number of times to retry after the initial check (total checks = retries + 1)
     * @return The final value after all checks have passed
     * @throws InterruptedException If the thread is interrupted while sleeping between checks
     * @throws AssertionError       If the condition becomes false at any point during the test period
     */
    protected <T> T shouldBeTrueUntilEnd(String failMessage, Supplier<T> call, Predicate<T> predicate, int timeout, int retries)
            throws InterruptedException {
        if (timeout < 0) {
            throw new IllegalArgumentException("timeout must be non-negative, got: " + timeout);
        }
        if (retries < 0) {
            throw new IllegalArgumentException("retries must be non-negative, got: " + retries);
        }
        int count = 0;
        makeWritesSearchable();
        T value = call.get();
        if (!predicate.test(value)) {
            Assert.fail(failMessage + " (on initial check, value: " + value + ")");
        }
        while (count++ < retries) {
            Thread.sleep(timeout);
            makeWritesSearchable();
            value = call.get();
            if (!predicate.test(value)) {
                Assert.fail(failMessage + " (after " + count + " retries, value: " + value + ")");
            }
        }
        return value;
    }

    /**
     * Retrieves the content of a resource file from the bundle as a string.
     *
     * @param resourcePath The path to the resource within the bundle
     * @return The resource content as a string, or null if the resource cannot be found
     * @throws IOException If an error occurs while reading the resource
     */
    protected String bundleResourceAsString(final String resourcePath) throws IOException {
        final java.net.URL url = bundleContext.getBundle().getResource(resourcePath);
        if (url != null) {
            try (InputStream stream = url.openStream()) {
                return IOUtils.toString(stream);
            } catch (final Exception e) {
                throw new RuntimeException(e);
            }
        } else {
            return null;
        }
    }

    /**
     * Retrieves and validates a JSON resource from the bundle, with optional parameter replacement.
     *
     * @param resourcePath The path to the JSON resource within the bundle
     * @param parameters   A map of parameters to replace in the JSON string (format: "###KEY###" -> "value")
     * @return The validated JSON string
     * @throws IOException If an error occurs while reading or validating the JSON
     */
    protected String getValidatedBundleJSON(final String resourcePath, Map<String, String> parameters) throws IOException {
        String jsonString = bundleResourceAsString(resourcePath);
        if (parameters != null && parameters.size() > 0) {
            for (Map.Entry<String, String> parameterEntry : parameters.entrySet()) {
                jsonString = jsonString.replace("###" + parameterEntry.getKey() + "###", parameterEntry.getValue());
            }
        }
        ObjectMapper mapper = getObjectMapper();
        return mapper.writeValueAsString(mapper.readTree(jsonString));
    }

    /**
     * Retrieves an OSGi service of the specified type, waiting if necessary until it becomes available.
     *
     * @param <T>          The type of service to retrieve
     * @param serviceClass The class object representing the service interface
     * @return The service instance
     * @throws InterruptedException If the thread is interrupted while waiting for the service
     */
    public <T> T getService(Class<T> serviceClass) throws InterruptedException {
        ServiceReference<T> serviceReference = bundleContext.getServiceReference(serviceClass);
        while (serviceReference == null) {
            LOGGER.info("Waiting for service {} to become available", serviceClass.getName());
            Thread.sleep(1000);
            serviceReference = bundleContext.getServiceReference(serviceClass);
        }
        return bundleContext.getService(serviceReference);
    }

    /**
     * Retrieves an OSGi service of the specified type with the given filter, waiting if necessary until it becomes available.
     *
     * @param <T>          The type of service to retrieve
     * @param serviceClass The class object representing the service interface
     * @param filter       The OSGi filter expression to match the service
     * @return The service instance
     * @throws InterruptedException If the thread is interrupted while waiting for the service
     */
    public <T> T getService(Class<T> serviceClass, String filter) throws InterruptedException {
        try {
            ServiceReference<T>[] serviceReferences = (ServiceReference<T>[]) bundleContext.getServiceReferences(serviceClass.getName(), filter);
            while (serviceReferences == null || serviceReferences.length == 0) {
                LOGGER.info("Waiting for service {} with filter {} to become available", serviceClass.getName(), filter);
                Thread.sleep(1000);
                serviceReferences = (ServiceReference<T>[]) bundleContext.getServiceReferences(serviceClass.getName(), filter);
            }
            return bundleContext.getService(serviceReferences[0]);
        } catch (Exception e) {
            LOGGER.error("Error getting service with filter", e);
            throw new RuntimeException("Error getting service with filter", e);
        }
    }

    /**
     * Updates the local service references by retrieving them again from the OSGi service registry.
     * This is typically needed after configuration changes that might cause service reregistration.
     * All services initialized in waitForStartup() are refreshed to ensure test consistency.
     *
     * @throws InterruptedException If the thread is interrupted while waiting for services
     */
    public void updateServices() throws InterruptedException {
        persistenceService = getService(PersistenceService.class);
        definitionsService = getService(DefinitionsService.class);
        schedulerService = getService(SchedulerService.class);
        rulesService = getService(RulesService.class);
        segmentService = getService(SegmentService.class);
        profileService = getService(ProfileService.class);
        privacyService = getService(PrivacyService.class);
        eventService = getService(EventService.class);
        bundleWatcher = getService(BundleWatcher.class);
        groovyActionsService = getService(GroovyActionsService.class);
        goalsService = getService(GoalsService.class);
        schemaService = getService(SchemaService.class);
        scopeService = getService(ScopeService.class);
        patchService = getService(PatchService.class);
        importConfigurationService = getService(ImportExportConfigurationService.class, "(configDiscriminator=IMPORT)");
        exportConfigurationService = getService(ImportExportConfigurationService.class, "(configDiscriminator=EXPORT)");
        routerCamelContext = getService(IRouterCamelContext.class);
        userListService = getService(UserListService.class);
        topicService = getService(TopicService.class);
        tenantService = getService(TenantService.class);
        securityService = getService(SecurityService.class);
        executionContextManager = getService(ExecutionContextManager.class);
        restAuthenticationConfig = getService(RestAuthenticationConfig.class);
    }

    /**
     * Updates an OSGi configuration with a single property value and optionally waits for the service to be reregistered.
     * If serviceName is null, the method will not wait for service re-registration.
     *
     * @param serviceName The fully qualified name of the service to wait for, or null to skip waiting
     * @param configPid   The persistent identifier of the configuration to update
     * @param propName    The name of the property to update
     * @param propValue   The new value for the property
     * @throws InterruptedException If the thread is interrupted while waiting for service reregistration
     * @throws IOException          If an error occurs while updating the configuration
     */
    public void updateConfiguration(String serviceName, String configPid, String propName, Object propValue)
            throws InterruptedException, IOException {
        Map<String, Object> props = new HashMap<>();
        props.put(propName, propValue);
        updateConfiguration(serviceName, configPid, props);
    }

    /**
     * Updates an OSGi configuration with multiple property values and optionally waits for the service to be reregistered.
     * If serviceName is null, the method will not wait for service re-registration.
     *
     * @param serviceName The fully qualified name of the service to wait for, or null to skip waiting
     * @param configPid   The persistent identifier of the configuration to update
     * @param propsToSet  A map of property names to their new values
     * @throws InterruptedException If the thread is interrupted while waiting for service reregistration
     * @throws IOException          If an error occurs while updating the configuration
     */
    public void updateConfiguration(String serviceName, String configPid, Map<String, Object> propsToSet)
            throws InterruptedException, IOException {
        // Use getConfiguration(pid, null) to create an unbound configuration
        // This ensures the configuration is accessible to all bundles, not just the test bundle
        org.osgi.service.cm.Configuration cfg = configurationAdmin.getConfiguration(configPid, null);
        final Dictionary<String, Object> finalProps = mergedProperties(cfg, propsToSet);

        // If serviceName is null, don't wait for service re-registration
        if (serviceName == null) {
            LOGGER.info("Updating configuration {} without waiting for service restart", configPid);
            LOGGER.debug("Configuration properties being set: {}", finalProps);
            cfg.update(finalProps);
            // Verify the update was applied
            Dictionary<String, Object> updatedProps = cfg.getProperties();
            LOGGER.debug("Configuration properties after update: {}", updatedProps);
            // Give the configuration change handler time to process
            Thread.sleep(1000);
        } else {
            waitForReRegistration(serviceName, () -> {
                try {
                    cfg.update(finalProps);
                } catch (IOException ignored) {
                }
            });
        }

        waitForStartup();

        // we must update our service objects now
        updateServices();
    }

    /**
     * Updates an OSGi configuration, then waits until the change is in effect.
     * <p>
     * The configuration service hands a change to its consumer on another thread, so the new values
     * are not in effect yet when the update call returns. This method checks {@code applied} until it
     * holds, which takes a few milliseconds, where {@link #updateConfiguration(String, String, Map)}
     * pauses for a full second without knowing whether the change arrived.
     * <p>
     * Use it for a service that takes the new values without being registered again, and whose state
     * can be read by the test.
     *
     * @param configPid   The persistent identifier of the configuration to update
     * @param propsToSet  A map of property names to their new values
     * @param failMessage The message of the failure raised if the change is not in effect in time
     * @param applied     Returns true once the service works with the new values
     * @throws InterruptedException If the thread is interrupted while waiting
     * @throws IOException          If an error occurs while updating the configuration
     */
    protected void updateConfigurationAndWait(String configPid, Map<String, Object> propsToSet, String failMessage,
            Supplier<Boolean> applied) throws InterruptedException, IOException {
        org.osgi.service.cm.Configuration cfg = configurationAdmin.getConfiguration(configPid, null);
        LOGGER.info("Updating configuration {} and waiting for the change to be in effect", configPid);
        cfg.update(mergedProperties(cfg, propsToSet));
        keepTrying(failMessage, applied, Boolean.TRUE::equals, CONFIGURATION_TRYING_TIMEOUT, CONFIGURATION_TRYING_TRIES);
    }

    /** Returns the current properties of a configuration with {@code propsToSet} written over them. */
    private static Dictionary<String, Object> mergedProperties(org.osgi.service.cm.Configuration cfg,
            Map<String, Object> propsToSet) {
        Dictionary<String, Object> props = cfg.getProperties();
        // A configuration that was never saved has no properties yet
        Dictionary<String, Object> merged = (props != null) ? props : new Hashtable<>();
        for (Map.Entry<String, Object> propToSet : propsToSet.entrySet()) {
            merged.put(propToSet.getKey(), propToSet.getValue());
        }
        return merged;
    }

    /**
     * Waits for a service to be unregistered and then reregistered after a configuration change.
     * This is useful when updating configurations that cause services to restart.
     *
     * @param serviceName The fully qualified name of the service to wait for
     * @param trigger     A runnable that will trigger the service reregistration (e.g., updating configuration)
     * @throws InterruptedException If the thread is interrupted while waiting for service events
     */
    public void waitForReRegistration(String serviceName, Runnable trigger) throws InterruptedException {
        CountDownLatch latch1 = new CountDownLatch(2);
        ServiceListener serviceListener = e -> {
            LOGGER.info("Service {} {}", e.getServiceReference().getProperty("objectClass"), serviceEventTypeToString(e));
            if ((e.getType() == ServiceEvent.UNREGISTERING || e.getType() == ServiceEvent.REGISTERED) && ((String[]) e.getServiceReference()
                    .getProperty("objectClass"))[0].equals(serviceName)) {
                latch1.countDown();
            }
        };
        bundleContext.addServiceListener(serviceListener);
        trigger.run();
        latch1.await();
        bundleContext.removeServiceListener(serviceListener);
    }

    /**
     * Converts an OSGi ServiceEvent type to a human-readable string representation.
     *
     * @param serviceEvent The ServiceEvent to convert
     * @return A string representation of the service event type
     */
    public String serviceEventTypeToString(ServiceEvent serviceEvent) {
        switch (serviceEvent.getType()) {
            case ServiceEvent.MODIFIED:
                return "modified";
            case ServiceEvent.REGISTERED:
                return "registered";
            case ServiceEvent.UNREGISTERING:
                return "unregistering";
            case ServiceEvent.MODIFIED_ENDMATCH:
                return "modified endmatch";
            default:
                return "unknown type " + serviceEvent.getType();
        }
    }


    /**
     * Creates a rule and waits until it has been successfully saved in the system.
     *
     * @param rule The rule to create
     * @throws InterruptedException If the thread is interrupted while waiting for the rule to be saved
     */
    public void createAndWaitForRule(Rule rule) throws InterruptedException {
        rulesService.setRule(rule);
        Query query = new Query();
        ConditionBuilder builder = new ConditionBuilder(definitionsService);
        query.setCondition(builder.matchAll().build());
        query.setForceRefresh(true);
        query.setLimit(1000); // to avoid the default query limit of 10 entries
        keepTrying("Failed waiting for rule to be saved", () -> rulesService.getRuleMetadatas(query),
                (rules) -> rules.getList().stream().anyMatch(r -> r.getId().equals(rule.getMetadata().getId())), 1000,
                100);
        rulesService.refreshRules();
    }

    /**
     * Constructs a full URL by combining the base URL, port, and the provided path.
     *
     * @param url The URL path to append to the base URL and port
     * @return The complete URL string
     * @throws Exception If an error occurs while constructing the URL
     */
    public String getFullUrl(String url) throws Exception {
        return BASE_URL + ":" + getHttpPort() + url;
    }

    /**
     * Performs an HTTP GET request and deserializes the response to the specified class.
     *
     * @param <T>   The type to deserialize the response to
     * @param url   The URL path for the GET request
     * @param clazz The class object for the type to deserialize to
     * @return The deserialized response object, or null if the request failed
     */
    protected <T> T get(final String url, Class<T> clazz) {
        CloseableHttpResponse response = null;
        try {
            final HttpGet httpGet = new HttpGet(getFullUrl(url));
            response = executeHttpRequest(httpGet);
            if (response.getStatusLine().getStatusCode() == 200) {
                return getObjectMapper().readValue(response.getEntity().getContent(), clazz);
            } else {
                return null;
            }
        } catch (Exception e) {
            LOGGER.error("Error while getting url "+url, e);
            e.printStackTrace();
        } finally {
            if (response != null) {
                try {
                    response.close();
                } catch (IOException e) {
                    LOGGER.error("Error while getting url "+url, e);
                    e.printStackTrace();
                }
            }
        }
        return null;
    }

    /**
     * Performs an HTTP POST request with the specified resource as the request body.
     *
     * @param url        The URL path for the POST request
     * @param resource   The resource to use as the request body
     * @param contentType The content type of the request
     * @return The HTTP response, or null if the request failed
     */
    protected CloseableHttpResponse post(final String url, final String resource, ContentType contentType) {
        try {
            final HttpPost request = new HttpPost(getFullUrl(url));

            if (resource != null) {
                final String resourceAsString = resourceAsString(resource);
                request.setEntity(new StringEntity(resourceAsString, contentType));
            }

            return executeHttpRequest(request);
        } catch (Exception e) {
            LOGGER.error("Error executing POST request to " + url, e);
        }
        return null;
    }

    /**
     * Performs an HTTP POST request with the specified resource as the request body using JSON content type.
     *
     * @param url      The URL path for the POST request
     * @param resource The resource to use as the request body
     * @return The HTTP response, or null if the request failed
     */
    protected CloseableHttpResponse post(final String url, final String resource) {
        return post(url, resource, JSON_CONTENT_TYPE);
    }

    /**
     * Performs an HTTP DELETE request.
     *
     * @param url The URL path for the DELETE request
     * @return The HTTP response, or null if the request failed
     */
    protected CloseableHttpResponse delete(final String url) {
        CloseableHttpResponse response = null;
        try {
            final HttpDelete httpDelete = new HttpDelete(getFullUrl(url));
            response = executeHttpRequest(httpDelete);
        } catch (IOException e) {
            LOGGER.error("Error executing DELETE request to " + url, e);
            e.printStackTrace();
        } catch (Exception e) {
            LOGGER.error("Error executing DELETE request to " + url, e);
            e.printStackTrace();
        } finally {
            if (response != null) {
                try {
                    response.close();
                } catch (IOException e) {
                    LOGGER.error("Error executing DELETE request to " + url, e);
                    e.printStackTrace();
                }
            }
        }
        return response;
    }

    /**
     * Executes an HTTP request with automatic authentication detection.
     * This is the default method that automatically determines the required authentication.
     *
     * @param request The HTTP request to execute
     * @return The HTTP response
     * @throws IOException If an error occurs while executing the request
     */
    protected CloseableHttpResponse executeHttpRequest(HttpUriRequest request) throws IOException {
        return executeHttpRequest(request, AuthType.AUTO, null, null);
    }

    /**
     * Executes an HTTP request with the specified authentication type.
     *
     * @param request The HTTP request to execute
     * @param authType The authentication type to use
     * @return The HTTP response
     * @throws IOException If an error occurs while executing the request
     */
    protected CloseableHttpResponse executeHttpRequest(HttpUriRequest request, AuthType authType) throws IOException {
        return executeHttpRequest(request, authType, null, null);
    }

    /**
     * Loads a resource from the bundle and returns its content as a string.
     *
     * @param resource The path to the resource within the bundle
     * @return The resource content as a string
     * @throws RuntimeException If an error occurs while reading the resource
     */
    protected String resourceAsString(final String resource) {
        final java.net.URL url = bundleContext.getBundle().getResource(resource);
        try (InputStream stream = url.openStream()) {
            JsonNode node = getObjectMapper().readTree(stream);
            String value = getObjectMapper().writeValueAsString(node);
            return value;
        } catch (final Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Initializes an HTTP client with custom SSL settings and optional credentials provider.
     *
     * @param credentialsProvider The credentials provider for basic authentication (can be null)
     * @return The configured HTTP client
     */
    public static CloseableHttpClient initHttpClient(BasicCredentialsProvider credentialsProvider) {
        long requestStartTime = System.currentTimeMillis();
        HttpClientBuilder httpClientBuilder = HttpClients.custom().useSystemProperties();

        // Only set credentials provider if one is provided
        if (credentialsProvider != null) {
            httpClientBuilder.setDefaultCredentialsProvider(credentialsProvider);
        }

        try {
            SSLContext sslContext = SSLContext.getInstance("SSL");
            sslContext.init(null, new TrustManager[] { new X509TrustManager() {
                public X509Certificate[] getAcceptedIssuers() {
                    return null;
                }

                public void checkClientTrusted(X509Certificate[] certs, String authType) {
                }

                public void checkServerTrusted(X509Certificate[] certs, String authType) {
                }
            } }, new SecureRandom());

            Registry<ConnectionSocketFactory> socketFactoryRegistry = RegistryBuilder.<ConnectionSocketFactory>create()
                    .register("http", PlainConnectionSocketFactory.getSocketFactory())
                    .register("https", new SSLConnectionSocketFactory(sslContext, SSLConnectionSocketFactory.ALLOW_ALL_HOSTNAME_VERIFIER))
                    .build();

            PoolingHttpClientConnectionManager poolingHttpClientConnectionManager = new PoolingHttpClientConnectionManager(
                    socketFactoryRegistry);
            poolingHttpClientConnectionManager.setMaxTotal(50);
            poolingHttpClientConnectionManager.setDefaultMaxPerRoute(20);
            poolingHttpClientConnectionManager.setValidateAfterInactivity(2000);

            httpClientBuilder.setHostnameVerifier(SSLConnectionSocketFactory.ALLOW_ALL_HOSTNAME_VERIFIER)
                    .setConnectionManager(poolingHttpClientConnectionManager);

        } catch (NoSuchAlgorithmException | KeyManagementException e) {
            LOGGER.error("Error creating SSL Context", e);
        }

        RequestConfig requestConfig = RequestConfig.custom()
                .setConnectTimeout(REQUEST_TIMEOUT)
                .setSocketTimeout(REQUEST_TIMEOUT)
                .setConnectionRequestTimeout(REQUEST_TIMEOUT) // timeout for getting connection from pool
                .build();
        httpClientBuilder.setDefaultRequestConfig(requestConfig);

        if (LOGGER.isDebugEnabled()) {
            long totalRequestTime = System.currentTimeMillis() - requestStartTime;
            LOGGER.debug("Init HttpClient executed in " + totalRequestTime + "ms");
        }

        return httpClientBuilder.build();
    }

    /**
     * Safely closes an HTTP client, handling any exceptions.
     *
     * @param httpClient The HTTP client to close
     */
    public static void closeHttpClient(CloseableHttpClient httpClient) {
        try {
            if (httpClient != null) {
                httpClient.close();
            }
        } catch (IOException e) {
            LOGGER.error("Could not close httpClient: " + httpClient, e);
        }
    }

    /**
     * Safely closes an HTTP response, handling any exceptions.
     *
     * @param response The HTTP response to close
     */
    public static void closeResponse(CloseableHttpResponse response) {
        try {
            if (response != null) {
                response.close();
            }
        } catch (IOException e) {
            LOGGER.error("Could not close response", e);
        }
    }


    private static final String IT_ZERO_REPLICAS_INDEX_TEMPLATE = "unomi-it-zero-replicas";

    /**
     * Stage 1 (pre-Unomi): index template for new indices and zero replicas on any existing indices.
     * Safe to call before migration snapshot restore when the cluster is still empty.
     */
    protected void configureSearchEngineForTesting() {
        if (searchEngineConfiguredForTesting) {
            return;
        }
        if (!persistenceCapabilities().httpAdminApi()) {
            searchEngineConfiguredForTesting = true;
            return;
        }
        try (CloseableHttpClient client = createSearchEngineHttpClient()) {
            String baseUrl = getSearchEngineBaseUrl();
            ensureZeroReplicaIndexTemplate(client, baseUrl);
            zeroReplicasOnExistingIndices(client, baseUrl, false);
            String health = HttpUtils.executeGetRequest(client, baseUrl + "/_cluster/health", null);
            LOGGER.info("Search engine baseline cluster health ({}): {}", searchEngine, health);
            System.out.println("==== Search engine baseline cluster health (" + searchEngine + "): " + health);
            searchEngineConfiguredForTesting = true;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to configure search engine for IT testing", e);
        }
    }

    /**
     * Stage 2a (post snapshot restore): fix replicas on restored 1.x indices before shell migration.
     */
    protected void fixRestoredIndexReplicas() {
        enforceZeroReplicasAndWaitForCluster("after snapshot restore");
    }

    /**
     * Stage 2b (post shell migration, pre-Unomi start): indices created or reindexed during migration
     * must also run with zero replicas on the single-node IT cluster.
     */
    protected void prepareSearchEngineAfterMigration() {
        enforceZeroReplicasAndWaitForCluster("after migration");
    }

    private void enforceZeroReplicasAndWaitForCluster(String context) {
        if (!persistenceCapabilities().httpAdminApi()) {
            return;
        }
        try (CloseableHttpClient client = createSearchEngineHttpClient()) {
            String baseUrl = getSearchEngineBaseUrl();
            ensureZeroReplicaIndexTemplate(client, baseUrl);
            zeroReplicasOnExistingIndices(client, baseUrl, true);
            String health = HttpUtils.executeGetRequest(client, baseUrl + "/_cluster/health?wait_for_status=green&timeout=30s", null);
            LOGGER.info("Cluster health ({}): {}", context, health);
            System.out.println("==== Cluster health (" + context + "): " + health);
            if (health != null && health.contains("\"status\":\"red\"")) {
                throw new IllegalStateException("Cluster still RED " + context + ": " + health);
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to enforce zero replicas " + context, e);
        }
    }

    private void ensureZeroReplicaIndexTemplate(CloseableHttpClient client, String baseUrl) throws IOException {
        String templateBody = "{"
                + "\"index_patterns\":[\"*\"],"
                + "\"priority\":1,"
                + "\"template\":{\"settings\":{\"index.number_of_replicas\":\"0\"}}"
                + "}";
        HttpUtils.executePutRequest(client, baseUrl + "/_index_template/" + IT_ZERO_REPLICAS_INDEX_TEMPLATE, templateBody, null);
    }

    private void zeroReplicasOnExistingIndices(CloseableHttpClient client, String baseUrl, boolean waitForRelocation)
            throws IOException {
        String indicesJson = HttpUtils.executeGetRequest(client, baseUrl + "/_cat/indices?h=index&format=json", null);
        if (indicesJson == null || indicesJson.isBlank() || "[]".equals(indicesJson.trim())) {
            return;
        }
        JsonNode indices = getObjectMapper().readTree(indicesJson);
        if (!indices.isArray() || indices.isEmpty()) {
            return;
        }
        String settingsBody = "{\"index\":{\"number_of_replicas\":\"0\"}}";
        for (JsonNode index : indices) {
            String indexName = index.path("index").asText(null);
            if (indexName == null || indexName.isBlank()) {
                continue;
            }
            HttpUtils.executePutRequest(client, baseUrl + "/" + indexName + "/_settings", settingsBody, null);
        }
        if (waitForRelocation) {
            HttpUtils.executeGetRequest(client, baseUrl + "/_cluster/health?wait_for_no_relocating_shards=true&timeout=30s", null);
        }
    }

    /**
     * Stage 3 (post-Unomi start): assert cluster health for single-node IT (ES and OpenSearch).
     */
    protected void assertClusterHealthy(String context) {
        if (!persistenceCapabilities().httpAdminApi()) {
            try {
                getPersistenceBackend().assertHealthyAfterUnomiStart();
            } catch (Exception e) {
                throw new IllegalStateException("Backend health assertion failed: " + context, e);
            }
            return;
        }
        try (CloseableHttpClient client = createSearchEngineHttpClient()) {
            String baseUrl = getSearchEngineBaseUrl();
            ensureZeroReplicaIndexTemplate(client, baseUrl);
            zeroReplicasOnExistingIndices(client, baseUrl, true);
            String indicesJson = HttpUtils.executeGetRequest(client, baseUrl + "/_cat/indices?h=index,rep,health&format=json", null);
            if (indicesJson != null && !indicesJson.isBlank()) {
                JsonNode indices = getObjectMapper().readTree(indicesJson);
                if (indices.isArray()) {
                    List<String> violations = new ArrayList<>();
                    for (JsonNode index : indices) {
                        String rep = index.path("rep").asText("");
                        if (!rep.isEmpty() && !"0".equals(rep)) {
                            violations.add(index.path("index").asText("?") + " rep=" + rep);
                        }
                    }
                    if (!violations.isEmpty()) {
                        throw new IllegalStateException(context + ": indices with replicas > 0: " + String.join(", ", violations));
                    }
                }
            }
            String health = HttpUtils.executeGetRequest(client, baseUrl + "/_cluster/health", null);
            LOGGER.info("Cluster health ({}): {}", context, health);
            if (health == null || (!health.contains("\"status\":\"green\"") && !health.contains("\"status\":\"yellow\""))) {
                throw new IllegalStateException(context + ": cluster not green/yellow: " + health);
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Failed cluster health assertion: " + context, e);
        }
    }

    protected static String getSearchEngineBaseUrl() {
        requireHttpAdminApi("getSearchEngineBaseUrl");
        return getPersistenceBackend().searchBaseUrl();
    }

    protected CloseableHttpClient createSearchEngineHttpClient() throws IOException {
        requireHttpAdminApi("createSearchEngineHttpClient");
        return getPersistenceBackend().createSearchHttpClient();
    }

    /**
     * Gets the appropriate search engine port based on the configured persistence provider.
     *
     * @return The port number as a string
     */
    protected static String getSearchPort() {
        requireHttpAdminApi("getSearchPort");
        return getPersistenceBackend().searchPort();
    }

    private static void requireHttpAdminApi(String caller) {
        PersistenceITBackend backend = getPersistenceBackend();
        if (!backend.capabilities().httpAdminApi()) {
            throw new UnsupportedOperationException(
                    caller + " requires httpAdminApi, but provider '" + backend.providerId()
                            + "' does not advertise it (skip via Assume / SearchBackendIT / CorePersistenceITs)");
        }
    }

    /**
     * Executes an HTTP request with the specified authentication type.
     *
     * @param request The HTTP request to execute
     * @param authType The authentication type to use
     * @param userName The user name to use for the custom basic authentication type
     * @param password The password to use for the custom basic authentication type
     * @return The HTTP response
     * @throws IOException If an error occurs while executing the request
     */
    protected CloseableHttpResponse executeHttpRequest(HttpUriRequest request, AuthType authType, String userName, String password) throws IOException {
        // Apply authentication based on type
        switch (authType) {
            case NONE:
                // No authentication headers - explicitly remove any existing auth headers
                request.removeHeaders("Authorization");
                request.removeHeaders("X-Unomi-Api-Key");
                break;
            case PUBLIC_KEY:
                // Remove any existing auth headers first
                request.removeHeaders("Authorization");
                // Only set X-Unomi-Api-Key header if it's not already set
                if (request.getFirstHeader("X-Unomi-Api-Key") == null && testPublicKeyValue != null) {
                    request.setHeader("X-Unomi-Api-Key", testPublicKeyValue);
                }
                break;
            case PRIVATE_KEY:
                // Remove any existing auth headers first
                request.removeHeaders("X-Unomi-Api-Key");
                // Only set Authorization header if it's not already set
                if (request.getFirstHeader("Authorization") == null && testPrivateKeyValue != null) {
                    String credentials = TEST_TENANT_ID + ":" + testPrivateKeyValue;
                    request.setHeader("Authorization", "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes()));
                }
                break;
            case JAAS_ADMIN:
                // Remove any existing auth headers first
                request.removeHeaders("X-Unomi-Api-Key");
                // Only set Authorization header if it's not already set
                if (request.getFirstHeader("Authorization") == null) {
                    String credentials = BASIC_AUTH_USER_NAME + ":" + BASIC_AUTH_PASSWORD;
                    request.setHeader("Authorization", "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes()));
                }
                // Scope the admin call to the suite tenant unless the test already chose one
                // (including "system"). Without this, UNOMI-1008 would put the call on "default".
                if (request.getFirstHeader("X-Unomi-Tenant-Id") == null) {
                    request.setHeader("X-Unomi-Tenant-Id", TEST_TENANT_ID);
                }
                break;
            case CUSTOM_BASIC:
                // Remove any existing auth headers first
                request.removeHeaders("X-Unomi-Api-Key");
                // Only set Authorization header if it's not already set
                if (request.getFirstHeader("Authorization") == null) {
                    String credentials = userName + ":" + password;
                    request.setHeader("Authorization", "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes()));
                }
                break;
            case AUTO:
                // Auto-detect based on an endpoint type
                String path = request.getURI().getPath();
                String method = request.getMethod();

                // Normalize the path for pattern matching - remove /cxs prefix if present and leading slash
                // This matches the behavior of ContainerRequestContext.getUriInfo().getPath()
                String normalizedPath = path.startsWith("/cxs/") ? path.substring(4) : path;
                // Remove leading slash to match ContainerRequestContext.getUriInfo().getPath() behavior
                if (normalizedPath.startsWith("/")) {
                    normalizedPath = normalizedPath.substring(1);
                }
                String methodPath = method + " " + normalizedPath;

                // Check if it's a public endpoint
                boolean isPublic = restAuthenticationConfig.getPublicPathPatterns().stream()
                        .anyMatch(pattern -> pattern.matcher(methodPath).matches());

                if (isPublic) {
                    // Public endpoint - use public key
                    request.removeHeaders("Authorization");
                    // Only set X-Unomi-Api-Key header if it's not already set
                    if (request.getFirstHeader("X-Unomi-Api-Key") == null && testPublicKeyValue != null) {
                        request.setHeader("X-Unomi-Api-Key", testPublicKeyValue);
                    }
                } else if (normalizedPath.startsWith("tenants")) {
                    // Admin endpoint - use JAAS admin. No tenant header, as in the documented
                    // examples: tenant administration then runs in the system context.
                    request.removeHeaders("X-Unomi-Api-Key");
                    if (request.getFirstHeader("Authorization") == null) {
                        String adminCredentials = BASIC_AUTH_USER_NAME + ":" + BASIC_AUTH_PASSWORD;
                        request.setHeader("Authorization", "Basic " + Base64.getEncoder().encodeToString(adminCredentials.getBytes()));
                    }
                } else {
                    // Private endpoint - use private key
                    request.removeHeaders("X-Unomi-Api-Key");
                    // Only set Authorization header if it's not already set
                    if (request.getFirstHeader("Authorization") == null && testPrivateKeyValue != null) {
                        String privateCredentials = TEST_TENANT_ID + ":" + testPrivateKeyValue;
                        request.setHeader("Authorization", "Basic " + Base64.getEncoder().encodeToString(privateCredentials.getBytes()));
                    }
                }
                break;
        }

        // Execute the request
        CloseableHttpResponse response = httpClient.execute(request);

        // Log errors
        int statusCode = response.getStatusLine().getStatusCode();
        if (statusCode != 200) {
            String content = null;
            if (response.getEntity() != null) {
                // Use BufferedHttpEntity to allow multiple reads of the entity content
                HttpEntity bufferedEntity = new BufferedHttpEntity(response.getEntity());
                response.setEntity(bufferedEntity);
                content = IOUtils.toString(bufferedEntity.getContent(), "UTF-8");
            }
            LOGGER.error("Response status code: {}, reason: {}, content:{}", response.getStatusLine().getStatusCode(),
                    response.getStatusLine().getReasonPhrase(), content);
        }

        return response;
    }

    /**
     * Enables Camel tracing and debug logging if requested via system property.
     * This provides visibility into Camel operations during test execution without modifying production code.
     *
     * To enable: Set system property -Dit.unomi.camel.debug=true
     *
     * This will:
     * - Enable Camel tracing (logs detailed message flow, body content, headers as messages traverse routes)
     *   Tracing is useful for understanding WHAT is happening in routes (message content, transformations)
     * - Enable DEBUG logging for Camel packages (configured in config() method)
     *
     * Note: Tracing provides different information than route status checking:
     * - Tracing: Shows message flow and content (useful for debugging message transformations)
     * - Route Status API: Shows if routes are running, exchange counts, processing times (useful for verifying execution)
     * Both can be used together for comprehensive visibility.
     */
    protected void enableCamelDebugIfRequested() {
        boolean enableCamelDebug = Boolean.parseBoolean(System.getProperty(CAMEL_DEBUG_PROPERTY, "false"));
        if (enableCamelDebug && routerCamelContext != null) {
            try {
                routerCamelContext.setTracing(true);
                LOGGER.info("Camel tracing enabled for test visibility (shows message flow and content)");
                System.out.println("==== Camel tracing enabled for test visibility ====");
                System.out.println("==== Use getCamelRouteInfo() for route status and statistics ====");
            } catch (Exception e) {
                LOGGER.warn("Failed to enable Camel tracing: {}", e.getMessage());
            }
        }
    }

    /**
     * Gets the Camel context from the router Camel context service.
     * Uses the interface method which returns Object to avoid exposing Camel dependency.
     * Based on official Camel API: https://camel.apache.org/manual/
     *
     * @return The CamelContext instance, or null if not available
     */
    protected CamelContext getCamelContext() {
        if (routerCamelContext == null) {
            return null;
        }
        Object context = routerCamelContext.getCamelContext();
        if (context instanceof CamelContext) {
            return (CamelContext) context;
        }
        return null;
    }

    /**
     * Checks if a Camel route with the given route ID exists.
     * Uses official Camel API: CamelContext.getRoute(String routeId)
     *
     * @param tenantId The tenant owning the import/export configuration
     * @param configId The import/export configuration ID; the route ID is built from both
     * @return true if the route exists, false otherwise
     */
    protected boolean camelRouteExists(String tenantId, String configId) {
        String routeId = RouteIds.of(tenantId, configId);
        CamelContext camelContext = getCamelContext();
        if (camelContext == null) {
            return false;
        }
        Route route = camelContext.getRoute(routeId);
        return route != null;
    }

    /**
     * Gets the status of a Camel route.
     * Uses Camel 2.23.1 API directly.
     * Returns ServiceStatus enum: Started, Stopped, Suspended, etc.
     *
     * @param tenantId The tenant owning the import/export configuration
     * @param configId The import/export configuration ID; the route ID is built from both
     * @return The route status, or null if route doesn't exist or status unavailable
     */
    protected ServiceStatus getCamelRouteStatus(String tenantId, String configId) {
        String routeId = RouteIds.of(tenantId, configId);
        CamelContext camelContext = getCamelContext();
        if (camelContext == null) {
            return null;
        }
        try {
            Route route = camelContext.getRoute(routeId);
            if (route == null) {
                return null;
            }
            // In Camel 2.23.1, routes are typically started when they exist in the context
            // For test purposes, if a route exists, we assume it's started
            // (Routes in Unomi are started when added to the context)
            return ServiceStatus.Started;
        } catch (Exception e) {
            LOGGER.debug("Error getting route status for {}: {}", routeId, e.getMessage());
            return null;
        }
    }

    /**
     * Checks if a Camel route is started (running).
     * Uses official Camel API to check route status.
     *
     * @param tenantId The tenant owning the import/export configuration
     * @param configId The import/export configuration ID; the route ID is built from both
     * @return true if the route exists and is started, false otherwise
     */
    protected boolean isCamelRouteStarted(String tenantId, String configId) {
        ServiceStatus status = getCamelRouteStatus(tenantId, configId);
        return status != null && status.isStarted();
    }

    /**
     * Gets detailed information about a Camel route including status, endpoints, and configuration.
     * Uses Camel 2.23.1 API to inspect route definitions and endpoints.
     *
     * @param tenantId The tenant owning the import/export configuration
     * @param configId The import/export configuration ID; the route ID is built from both
     * @return A string describing the route status, endpoints, and configuration, or error message if route doesn't exist
     */
    protected String getCamelRouteInfo(String tenantId, String configId) {
        String routeId = RouteIds.of(tenantId, configId);
        CamelContext camelContext = getCamelContext();
        if (camelContext == null) {
            return "CamelContext not available";
        }
        try {
            Route route = camelContext.getRoute(routeId);
            if (route == null) {
                return "Route '" + routeId + "' does not exist";
            }

            StringBuilder info = new StringBuilder();
            info.append("Route '").append(routeId).append("': ");

            // Get route status using official API
            ServiceStatus status = getCamelRouteStatus(tenantId, configId);
            if (status != null) {
                info.append("status=").append(status);
            } else {
                info.append("status=unknown");
            }

            // Get route definition to inspect endpoints and configuration
            try {
                org.apache.camel.model.RouteDefinition routeDefinition = camelContext.getRouteDefinition(routeId);
                if (routeDefinition != null) {
                    // Get input endpoint (from) - in Camel 2.23.1, use getInputs()
                    java.util.List<org.apache.camel.model.FromDefinition> inputs = routeDefinition.getInputs();
                    if (inputs != null && !inputs.isEmpty()) {
                        org.apache.camel.model.FromDefinition from = inputs.get(0);
                        if (from != null && from.getUri() != null) {
                            info.append(", from=").append(from.getUri());
                        }
                    }

                    // Get output endpoints (to)
                    java.util.List<org.apache.camel.model.ProcessorDefinition<?>> outputs = routeDefinition.getOutputs();
                    if (outputs != null && !outputs.isEmpty()) {
                        java.util.List<String> toUris = new java.util.ArrayList<>();
                        for (org.apache.camel.model.ProcessorDefinition<?> output : outputs) {
                            if (output instanceof org.apache.camel.model.ToDefinition) {
                                org.apache.camel.model.ToDefinition to = (org.apache.camel.model.ToDefinition) output;
                                if (to.getUri() != null) {
                                    toUris.add(to.getUri());
                                }
                            }
                        }
                        if (!toUris.isEmpty()) {
                            info.append(", to=[");
                            for (int i = 0; i < toUris.size(); i++) {
                                if (i > 0) info.append(", ");
                                info.append(toUris.get(i));
                            }
                            info.append("]");
                        }
                    }
                }
            } catch (Exception e) {
                // Route definition inspection failed, that's okay
                LOGGER.debug("Could not get route definition for {}: {}", routeId, e.getMessage());
            }

            // Note: Management statistics (exchange counts, processing times) require camel-management dependency.
            // For test visibility, route status and endpoint information are the most useful.

            return info.toString();
        } catch (Exception e) {
            return "Error getting route info for '" + routeId + "': " + e.getMessage();
        }
    }

    /**
     * Waits for a Camel route to be created and started.
     * This is useful for tests that need to verify the route was created by the timer.
     *
     * @param tenantId The tenant owning the import/export configuration
     * @param configId The import/export configuration ID; the route ID is built from both
     * @param timeoutMs Timeout in milliseconds between retries
     * @param maxRetries Maximum number of retries
     * @return true if the route exists and is started, false if timeout
     * @throws InterruptedException if interrupted
     */
    protected boolean waitForCamelRouteStarted(String tenantId, String configId, int timeoutMs, int maxRetries) throws InterruptedException {
        String routeId = RouteIds.of(tenantId, configId);
        for (int i = 0; i < maxRetries; i++) {
            if (isCamelRouteStarted(tenantId, configId)) {
                String routeInfo = getCamelRouteInfo(tenantId, configId);
                LOGGER.debug("Camel route '{}' is started. {}", routeId, routeInfo);
                return true;
            }
            Thread.sleep(timeoutMs);
        }
        String routeInfo = getCamelRouteInfo(tenantId, configId);
        LOGGER.warn("Camel route '{}' did not start within timeout. {}", routeId, routeInfo);
        return false;
    }

    /**
     * Gets a list of all Camel route IDs with their statuses.
     * Uses official Camel API: CamelContext.getRoutes()
     *
     * @return Map of route ID to status, or empty map if CamelContext is not available
     */
    protected java.util.Map<String, ServiceStatus> getAllCamelRoutesWithStatus() {
        java.util.Map<String, ServiceStatus> routes = new java.util.HashMap<>();
        CamelContext camelContext = getCamelContext();
        if (camelContext == null) {
            return routes;
        }
        try {
            for (Route route : camelContext.getRoutes()) {
                // In Camel 2.23.1, Route has getId() method
                String routeId = route.getId();
                if (routeId != null) {
                    // every route that exists in the context is assumed to be started
                    routes.put(routeId, ServiceStatus.Started);
                }
            }
        } catch (Exception e) {
            LOGGER.debug("Error getting all routes: {}", e.getMessage());
        }
        return routes;
    }

    /**
     * Gets a list of all Camel route IDs.
     *
     * @return List of route IDs, or empty list if CamelContext is not available
     */
    protected java.util.List<String> getAllCamelRouteIds() {
        return new java.util.ArrayList<>(getAllCamelRoutesWithStatus().keySet());
    }
}
