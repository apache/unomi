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

package org.apache.unomi.graphql.servlet.auth;

import org.apache.unomi.api.ExecutionContext;
import org.apache.unomi.api.security.SecurityService;
import org.apache.unomi.api.security.UnomiRoles;
import org.apache.unomi.api.services.ExecutionContextManager;
import org.apache.unomi.api.tenants.AdminTenantConfig;
import org.apache.unomi.api.tenants.ApiKey;
import org.apache.unomi.api.tenants.Tenant;
import org.apache.unomi.api.tenants.TenantService;
import org.apache.unomi.graphql.limits.GraphQLLimitsConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import javax.security.auth.Subject;
import javax.security.auth.callback.Callback;
import javax.security.auth.callback.CallbackHandler;
import javax.security.auth.callback.NameCallback;
import javax.security.auth.callback.PasswordCallback;
import javax.security.auth.callback.UnsupportedCallbackException;
import javax.security.auth.login.AppConfigurationEntry;
import javax.security.auth.login.Configuration;
import javax.security.auth.login.LoginException;
import javax.security.auth.spi.LoginModule;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.refEq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Covers the JAAS-authenticated tenant resolution branch of {@link GraphQLServletSecurityValidator},
 * WebSocket upgrade auth (subscriptions are never public), and malformed Basic handling.
 */
@ExtendWith(MockitoExtension.class)
class GraphQLServletSecurityValidatorTest {

    private static final String TENANT_HEADER = "X-Unomi-Tenant-Id";
    private static final String BASIC_AUTH = "Basic " + Base64.getEncoder().encodeToString("user:pass".getBytes());

    private Configuration previousConfiguration;

    @Mock
    private TenantService tenantService;
    @Mock
    private SecurityService securityService;
    @Mock
    private ExecutionContextManager executionContextManager;
    @Mock
    private HttpServletRequest request;
    @Mock
    private HttpServletResponse response;
    @Mock
    private GraphQLLimitsConfig limitsConfig;

    private GraphQLServletSecurityValidator validator;

    @BeforeEach
    void setUp() {
        previousConfiguration = Configuration.getConfiguration();
        Configuration.setConfiguration(new AlwaysSucceedingKarafConfiguration());
        lenient().when(limitsConfig.getMaxQueryLengthChars()).thenReturn(262144);
        lenient().when(limitsConfig.isPublicApiKeyAccessEnabled()).thenReturn(true);
        validator = new GraphQLServletSecurityValidator(
                tenantService, securityService, executionContextManager,
                () -> AdminTenantConfig.DEFAULT_ADMIN_TENANT_ID, limitsConfig);
        // Back request attributes with a map, as a servlet container does.
        Map<String, Object> attributes = new HashMap<>();
        lenient().doAnswer(invocation -> attributes.put(invocation.getArgument(0), invocation.getArgument(1)))
                .when(request).setAttribute(anyString(), any());
        lenient().when(request.getAttribute(anyString()))
                .thenAnswer(invocation -> attributes.get(invocation.<String>getArgument(0)));
    }

    private Tenant givenDefaultTenant() {
        Tenant tenant = new Tenant();
        tenant.setItemId(AdminTenantConfig.DEFAULT_ADMIN_TENANT_ID);
        when(tenantService.getTenant(AdminTenantConfig.DEFAULT_ADMIN_TENANT_ID)).thenReturn(tenant);
        ExecutionContext context = new ExecutionContext(AdminTenantConfig.DEFAULT_ADMIN_TENANT_ID, null, null);
        lenient().when(executionContextManager.createContext(AdminTenantConfig.DEFAULT_ADMIN_TENANT_ID))
                .thenReturn(context);
        return tenant;
    }

    @AfterEach
    void tearDown() {
        Configuration.setConfiguration(previousConfiguration);
    }

    /** Grants the administrator role the JAAS branch now requires before it will authorize anything. */
    private void givenAdministratorRole() {
        lenient().when(securityService.hasRole(UnomiRoles.ADMINISTRATOR)).thenReturn(true);
    }

    @Test
    void validate_withInvalidTenantHeader_isRejected() throws IOException {
        // A tenant header that names no known tenant is refused; it must not fall back to the system
        // context, which is inherited by every tenant.
        givenAdministratorRole();
        when(request.getHeader("Authorization")).thenReturn(BASIC_AUTH);
        when(request.getHeader(TENANT_HEADER)).thenReturn("not-a-real-tenant");
        when(tenantService.getTenantByApiKey(any(), eq(ApiKey.ApiKeyType.PRIVATE))).thenReturn(null);
        when(tenantService.getTenant("not-a-real-tenant")).thenReturn(null);

        boolean authenticated = validator.validate(null, null, request, response);

        assertFalse(authenticated);
        verify(executionContextManager, never()).setCurrentContext(refEq(ExecutionContext.systemContext()));
        // Valid credentials, unusable tenant: 400 as on REST, not the 401 of wrong credentials.
        verify(response).sendError(HttpServletResponse.SC_BAD_REQUEST, "Unknown tenant: not-a-real-tenant");
        verify(response, never()).sendError(HttpServletResponse.SC_UNAUTHORIZED);
    }

    @Test
    void validate_withSystemTenantHeaderWithoutFullAdministrator_isForbidden() throws IOException {
        lenient().when(securityService.hasRole(UnomiRoles.ADMINISTRATOR)).thenReturn(false);
        lenient().when(securityService.hasRole(UnomiRoles.TENANT_ADMINISTRATOR)).thenReturn(true);
        when(request.getHeader("Authorization")).thenReturn(BASIC_AUTH);
        when(request.getHeader(TENANT_HEADER)).thenReturn("system");
        when(tenantService.getTenantByApiKey(any(), eq(ApiKey.ApiKeyType.PRIVATE))).thenReturn(null);

        boolean authenticated = validator.validate(null, null, request, response);

        assertFalse(authenticated);
        verify(executionContextManager, never()).setCurrentContext(any());
        verify(response).sendError(eq(HttpServletResponse.SC_FORBIDDEN), anyString());
    }

    @Test
    void validate_withoutUnomiRole_isRejected() throws IOException {
        // A realm account that carries no Unomi role (the shipped health-check account, for one) must
        // not obtain access, even though the realm login itself succeeds.
        when(request.getHeader("Authorization")).thenReturn(BASIC_AUTH);
        when(tenantService.getTenantByApiKey(any(), eq(ApiKey.ApiKeyType.PRIVATE))).thenReturn(null);

        boolean authenticated = validator.validate(null, null, request, response);

        assertFalse(authenticated);
        verify(executionContextManager, never()).setCurrentContext(any());
        // Once before authenticating, and once more to drop the role-less subject it logged in.
        verify(securityService, times(2)).clearCurrentSubject();
        verify(response).sendError(HttpServletResponse.SC_UNAUTHORIZED);
    }

    @Test
    void validate_withTenantHeaderButNoAuthorityOverIt_isRejected() throws IOException {
        Tenant tenant = new Tenant();
        tenant.setItemId("someone-elses-tenant");

        givenAdministratorRole();
        when(request.getHeader("Authorization")).thenReturn(BASIC_AUTH);
        when(request.getHeader(TENANT_HEADER)).thenReturn("someone-elses-tenant");
        when(tenantService.getTenantByApiKey(any(), eq(ApiKey.ApiKeyType.PRIVATE))).thenReturn(null);
        when(tenantService.getTenant("someone-elses-tenant")).thenReturn(tenant);
        when(securityService.hasSystemAccess()).thenReturn(false);
        when(securityService.hasTenantAccess("someone-elses-tenant")).thenReturn(false);

        boolean authenticated = validator.validate(null, null, request, response);

        assertFalse(authenticated);
        verify(executionContextManager, never()).createContext("someone-elses-tenant");
        verify(response).sendError(HttpServletResponse.SC_UNAUTHORIZED);
    }

    @Test
    void validate_withoutTenantHeaderAndMissingDefaultTenant_isRejected() throws IOException {
        // No header uses the admin default tenant; if that tenant is missing, refuse.
        givenAdministratorRole();
        when(request.getHeader("Authorization")).thenReturn(BASIC_AUTH);
        when(request.getHeader(TENANT_HEADER)).thenReturn(null);
        when(tenantService.getTenantByApiKey(any(), eq(ApiKey.ApiKeyType.PRIVATE))).thenReturn(null);
        when(tenantService.getTenant(AdminTenantConfig.DEFAULT_ADMIN_TENANT_ID)).thenReturn(null);

        boolean authenticated = validator.validate(null, null, request, response);

        assertFalse(authenticated);
        verify(executionContextManager, never()).setCurrentContext(any());
        verify(response).sendError(HttpServletResponse.SC_BAD_REQUEST,
                "Admin default tenant does not exist: " + AdminTenantConfig.DEFAULT_ADMIN_TENANT_ID);
    }

    @Test
    void validate_withValidTenantHeader_createsTenantContext() throws IOException {
        Tenant tenant = new Tenant();
        tenant.setItemId("known-tenant");

        givenAdministratorRole();
        when(request.getHeader("Authorization")).thenReturn(BASIC_AUTH);
        when(request.getHeader(TENANT_HEADER)).thenReturn("known-tenant");
        when(tenantService.getTenantByApiKey(any(), eq(ApiKey.ApiKeyType.PRIVATE))).thenReturn(null);
        when(tenantService.getTenant("known-tenant")).thenReturn(tenant);
        when(securityService.hasTenantAccess("known-tenant")).thenReturn(true);
        ExecutionContext tenantContext = new ExecutionContext("known-tenant", null, null);
        when(executionContextManager.createContext("known-tenant")).thenReturn(tenantContext);

        boolean authenticated = validator.validate(null, null, request, response);

        assertTrue(authenticated);
        verify(executionContextManager).createContext("known-tenant");
        verify(executionContextManager).setCurrentContext(tenantContext);
        verify(executionContextManager, never()).setCurrentContext(refEq(ExecutionContext.systemContext()));
    }

    @Test
    void validate_withNoTenantHeader_usesAdminDefaultTenant() throws IOException {
        givenAdministratorRole();
        givenDefaultTenant();
        when(request.getHeader("Authorization")).thenReturn(BASIC_AUTH);
        when(request.getHeader(TENANT_HEADER)).thenReturn(null);
        when(tenantService.getTenantByApiKey(any(), eq(ApiKey.ApiKeyType.PRIVATE))).thenReturn(null);
        when(securityService.hasSystemAccess()).thenReturn(true);

        boolean authenticated = validator.validate(null, null, request, response);

        assertTrue(authenticated);
        verify(executionContextManager).createContext(AdminTenantConfig.DEFAULT_ADMIN_TENANT_ID);
        verify(executionContextManager, never()).setCurrentContext(refEq(ExecutionContext.systemContext()));
        verify(response, never()).sendError(any(Integer.class));
        verify(response, never()).sendError(anyInt(), any());
    }

    @Test
    void validate_withSystemTenantHeader_usesSystemContext() throws IOException {
        givenAdministratorRole();
        when(request.getHeader("Authorization")).thenReturn(BASIC_AUTH);
        when(request.getHeader(TENANT_HEADER)).thenReturn("system");
        when(tenantService.getTenantByApiKey(any(), eq(ApiKey.ApiKeyType.PRIVATE))).thenReturn(null);

        boolean authenticated = validator.validate(null, null, request, response);

        assertTrue(authenticated);
        verify(executionContextManager).setCurrentContext(refEq(ExecutionContext.systemContext()));
        verify(response, never()).sendError(any(Integer.class));
        verify(response, never()).sendError(anyInt(), any());
    }

    @Test
    void validate_withoutAuthorizationHeader_isRejected() throws IOException {
        when(request.getHeader("Authorization")).thenReturn(null);

        boolean authenticated = validator.validate(null, null, request, response);

        assertFalse(authenticated);
        verify(response).sendError(HttpServletResponse.SC_UNAUTHORIZED);
    }

    @Test
    void validateWebSocketUpgrade_withoutAuthorization_isRejected() throws IOException {
        when(request.getHeader("Authorization")).thenReturn(null);

        boolean authenticated = validator.validateWebSocketUpgrade(request, response);

        assertFalse(authenticated);
        verify(response).sendError(HttpServletResponse.SC_UNAUTHORIZED);
        verify(securityService, never()).setCurrentSubject(any());
    }

    @Test
    void validateWebSocketUpgrade_withBasicAuth_isAccepted() throws IOException {
        givenAdministratorRole();
        givenDefaultTenant();
        when(securityService.hasSystemAccess()).thenReturn(true);
        when(request.getHeader("Authorization")).thenReturn(BASIC_AUTH);
        when(tenantService.getTenantByApiKey(any(), eq(ApiKey.ApiKeyType.PRIVATE))).thenReturn(null);

        boolean authenticated = validator.validateWebSocketUpgrade(request, response);

        assertTrue(authenticated);
        verify(securityService).setCurrentSubject(any(Subject.class));
        verify(response, never()).sendError(any(Integer.class));
        verify(response, never()).sendError(anyInt(), any());
    }

    /** Valid credentials but a missing admin default tenant: 400 on the upgrade too, not 401. */
    @Test
    void validateWebSocketUpgrade_withMissingDefaultTenant_isBadRequest() throws IOException {
        givenAdministratorRole();
        when(request.getHeader("Authorization")).thenReturn(BASIC_AUTH);
        when(tenantService.getTenantByApiKey(any(), eq(ApiKey.ApiKeyType.PRIVATE))).thenReturn(null);
        when(tenantService.getTenant(AdminTenantConfig.DEFAULT_ADMIN_TENANT_ID)).thenReturn(null);

        boolean authenticated = validator.validateWebSocketUpgrade(request, response);

        assertFalse(authenticated);
        verify(response).sendError(HttpServletResponse.SC_BAD_REQUEST,
                "Admin default tenant does not exist: " + AdminTenantConfig.DEFAULT_ADMIN_TENANT_ID);
        verify(response, never()).sendError(HttpServletResponse.SC_UNAUTHORIZED);
    }

    /** HTTP authentication scheme names are case-insensitive. */
    @Test
    void validateWebSocketUpgrade_withLowercaseScheme_isAccepted() throws IOException {
        givenAdministratorRole();
        givenDefaultTenant();
        when(securityService.hasSystemAccess()).thenReturn(true);
        when(request.getHeader("Authorization")).thenReturn(BASIC_AUTH.replaceFirst("Basic", "basic"));
        when(tenantService.getTenantByApiKey(any(), eq(ApiKey.ApiKeyType.PRIVATE))).thenReturn(null);

        boolean authenticated = validator.validateWebSocketUpgrade(request, response);

        assertTrue(authenticated);
        verify(securityService).setCurrentSubject(any(Subject.class));
        verify(response, never()).sendError(any(Integer.class));
        verify(response, never()).sendError(anyInt(), any());
    }

    @Test
    void validateWebSocketUpgrade_rejectsPublicApiKeyOnly() throws IOException {
        // No Authorization header — public API key alone must not open subscriptions.
        // validateWebSocketUpgrade never reads X-Unomi-Api-Key; stub documents the scenario.
        when(request.getHeader("Authorization")).thenReturn(null);
        lenient().when(request.getHeader("X-Unomi-Api-Key")).thenReturn("public-api-key");

        boolean authenticated = validator.validateWebSocketUpgrade(request, response);

        assertFalse(authenticated);
        verify(response).sendError(HttpServletResponse.SC_UNAUTHORIZED);
    }

    @Test
    void validateWebSocketUpgrade_withMalformedBasic_isRejected() throws IOException {
        when(request.getHeader("Authorization")).thenReturn("Basic !!!");

        boolean authenticated = validator.validateWebSocketUpgrade(request, response);

        assertFalse(authenticated);
        verify(response).sendError(HttpServletResponse.SC_UNAUTHORIZED);
        // A 401 must carry a challenge whichever branch produced it.
        verify(response).addHeader("WWW-Authenticate", "Basic realm=\"karaf\"");
        verify(securityService, never()).setCurrentSubject(any());
    }

    @Test
    void validate_subscriptionQuery_withoutAuthorization_isRejected() throws IOException {
        // HTTP contrast: subscriptions are never public — same invariant the WS upgrade must enforce.
        when(request.getHeader("Authorization")).thenReturn(null);

        boolean authenticated = validator.validate(
                "subscription { eventListener { id } }", null, request, response);

        assertFalse(authenticated);
        verify(response).sendError(HttpServletResponse.SC_UNAUTHORIZED);
        verify(securityService, never()).setCurrentSubject(any());
    }

    @Test
    void validate_subscriptionQuery_rejectsPublicApiKeyOnly() throws IOException {
        // Subscriptions are never public: public API key must not authenticate a subscription query.
        when(request.getHeader("Authorization")).thenReturn(null);
        lenient().when(request.getHeader("X-Unomi-Api-Key")).thenReturn("public-api-key");
        stubValidPublicKey();

        boolean authenticated = validator.validate(
                "subscription { eventListener { id } }", null, request, response);

        assertFalse(authenticated);
        verify(response).sendError(HttpServletResponse.SC_UNAUTHORIZED);
        verify(securityService, never()).setCurrentSubject(any());
    }

    @Test
    void validate_withMalformedBasic_isRejected() throws IOException {
        when(request.getHeader("Authorization")).thenReturn("Basic not-valid-base64");

        boolean authenticated = validator.validate(null, null, request, response);

        assertFalse(authenticated);
        verify(response).sendError(HttpServletResponse.SC_UNAUTHORIZED);
        verify(securityService, never()).setCurrentSubject(any());
    }

    @Test
    void validate_operationAuthorizationBypasses_areRejectedForPublicApiKey() throws IOException {
        // Even holding a valid public API key, none of these documents may run: each is a way the
        // public-operation gate could be tricked into classifying a privileged or ambiguous document as
        // public. They must all fail closed - no public branch, and with no Authorization header, 401.
        lenient().when(request.getHeader("X-Unomi-Api-Key")).thenReturn("public-api-key");
        stubValidPublicKey();

        // A privileged mutation smuggled as a second operation and selected by operationName.
        assertNotPublic("query GetProfile { cdp { getProfile(profileID:{id:\"x\"}) { id } } } "
                + "mutation Pwn { cdp { deleteAllPersonalData(profileID:{id:\"v\"}) } }", "Pwn");
        // A privileged query whose operation is merely NAMED IntrospectionQuery.
        assertNotPublic("query IntrospectionQuery { cdp { findProfiles(first:1000) { edges { node { properties } } } } }", null);
        // A leading fragment definition in front of a privileged operation.
        assertNotPublic("fragment f on Query { __typename } query Q { cdp { deleteProfile(profileID:{id:\"v\"}) } }", "Q");
        // A privileged field hidden inside a fragment spread.
        assertNotPublic("query Q { cdp { ...priv } } fragment priv on CDP_Query { findProfiles(first:10) { edges { node { id } } } }", "Q");
        // An extra non-cdp root field alongside an allowed one.
        assertNotPublic("query Q { cdp { getProfile(profileID:{id:\"x\"}) { id } } segments { edges { node { id } } } }", "Q");
        // Multiple operations with no operationName: the executed operation is ambiguous.
        assertNotPublic("query A { cdp { getProfile(profileID:{id:\"x\"}) { id } } } "
                + "query B { cdp { findProfiles(first:1) { edges { node { id } } } } }", null);
        // A syntactically invalid document.
        assertNotPublic("query { cdp { getProfile ", null);

        verify(securityService, never()).setCurrentSubject(any());
    }

    @Test
    void validate_legitimatePublicOperation_isAuthenticatedWithPublicApiKey() throws IOException {
        Tenant tenant = new Tenant();
        tenant.setItemId("pub-tenant");
        when(request.getHeader("Authorization")).thenReturn(null);
        when(request.getHeader("X-Unomi-Api-Key")).thenReturn("public-api-key");
        when(tenantService.getTenantByApiKey("public-api-key", ApiKey.ApiKeyType.PUBLIC)).thenReturn(tenant);
        when(securityService.createSubject("pub-tenant", false)).thenReturn(new Subject());
        ExecutionContext context = new ExecutionContext("pub-tenant", null, null);
        when(executionContextManager.createContext("pub-tenant")).thenReturn(context);

        boolean authenticated = validator.validate(
                "query { cdp { getProfile(profileID:{id:\"x\"}) { id } } }", null, request, response);

        assertTrue(authenticated);
        verify(executionContextManager).setCurrentContext(context);
    }

    @Test
    void validate_rejectsOversizedQueryBeforeAuth() throws IOException {
        when(limitsConfig.getMaxQueryLengthChars()).thenReturn(16);

        boolean authenticated = validator.validate(
                "query { cdp { getProfile(profileID:{id:\"x\"}) { id } } }", null, request, response);

        assertFalse(authenticated);
        verify(response).sendError(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE,
                "GraphQL query exceeds the configured size limit");
        verify(securityService, never()).setCurrentSubject(any());
        verify(request, never()).getHeader("Authorization");
        verify(tenantService, never()).getTenantByApiKey(anyString(), any());
    }

    @Test
    void validate_withAuthorization_doesNotTryPublicApiKey() throws IOException {
        givenAdministratorRole();
        givenDefaultTenant();
        when(securityService.hasSystemAccess()).thenReturn(true);
        when(request.getHeader("Authorization")).thenReturn(BASIC_AUTH);
        when(tenantService.getTenantByApiKey(any(), eq(ApiKey.ApiKeyType.PRIVATE))).thenReturn(null);
        lenient().when(request.getHeader("X-Unomi-Api-Key")).thenReturn("public-api-key");

        boolean authenticated = validator.validate(
                "query { cdp { getProfile(profileID:{id:\"x\"}) { id } } }", null, request, response);

        assertTrue(authenticated);
        verify(tenantService, never()).getTenantByApiKey(eq("public-api-key"), eq(ApiKey.ApiKeyType.PUBLIC));
    }

    /**
     * A stray or stale Basic header (cached browser credential, injecting proxy) must not turn a valid
     * public API key call into a 401: the public path is still tried, as on the REST public endpoints.
     */
    @Test
    void validate_withFailingAuthorization_fallsBackToPublicApiKey() throws IOException {
        Tenant tenant = new Tenant();
        tenant.setItemId("pub-tenant");
        when(request.getHeader("Authorization")).thenReturn("Basic not-valid-base64");
        when(request.getHeader("X-Unomi-Api-Key")).thenReturn("public-api-key");
        when(tenantService.getTenantByApiKey("public-api-key", ApiKey.ApiKeyType.PUBLIC)).thenReturn(tenant);
        Subject publicSubject = new Subject();
        when(securityService.createSubject("pub-tenant", false)).thenReturn(publicSubject);
        ExecutionContext context = new ExecutionContext("pub-tenant", null, null);
        when(executionContextManager.createContext("pub-tenant")).thenReturn(context);

        boolean authenticated = validator.validate(
                "query { cdp { getProfile(profileID:{id:\"x\"}) { id } } }", null, request, response);

        assertTrue(authenticated);
        verify(securityService).setCurrentSubject(publicSubject);
        verify(executionContextManager).setCurrentContext(context);
        verify(response, never()).sendError(anyInt());
    }

    /** The fallback only covers public operations: a privileged one with a failing Basic header stays 401. */
    @Test
    void validate_withFailingAuthorization_andPrivilegedOperation_isRejected() throws IOException {
        when(request.getHeader("Authorization")).thenReturn("Basic not-valid-base64");
        lenient().when(request.getHeader("X-Unomi-Api-Key")).thenReturn("public-api-key");
        stubValidPublicKey();

        boolean authenticated = validator.validate(
                "query { cdp { findProfiles(first:10) { edges { node { id } } } } }", null, request, response);

        assertFalse(authenticated);
        verify(response).sendError(HttpServletResponse.SC_UNAUTHORIZED);
        verify(securityService, never()).setCurrentSubject(any());
    }

    /** A failing Basic header with an unknown public key is still a 401, never public access. */
    @Test
    void validate_withFailingAuthorization_andUnknownPublicKey_isRejected() throws IOException {
        when(request.getHeader("Authorization")).thenReturn("Basic not-valid-base64");
        when(request.getHeader("X-Unomi-Api-Key")).thenReturn("unknown-key");
        when(tenantService.getTenantByApiKey("unknown-key", ApiKey.ApiKeyType.PUBLIC)).thenReturn(null);

        boolean authenticated = validator.validate(
                "query { cdp { getProfile(profileID:{id:\"x\"}) { id } } }", null, request, response);

        assertFalse(authenticated);
        verify(response).addHeader("WWW-Authenticate", "Basic realm=\"karaf\"");
        verify(response).sendError(HttpServletResponse.SC_UNAUTHORIZED);
        verify(securityService, never()).setCurrentSubject(any());
    }

    /** With the setting off (the default), a valid public key does not open any operation. */
    @Test
    void validate_publicApiKeyAccessDisabled_rejectsPublicOperation() throws IOException {
        when(limitsConfig.isPublicApiKeyAccessEnabled()).thenReturn(false);
        when(request.getHeader("Authorization")).thenReturn(null);
        lenient().when(request.getHeader("X-Unomi-Api-Key")).thenReturn("public-api-key");
        stubValidPublicKey();

        boolean authenticated = validator.validate(
                "query { cdp { getProfile(profileID:{id:\"x\"}) { id } } }", null, request, response);

        assertFalse(authenticated);
        verify(response).sendError(HttpServletResponse.SC_UNAUTHORIZED);
        verify(securityService, never()).setCurrentSubject(any());
        verify(tenantService, never()).getTenantByApiKey(anyString(), eq(ApiKey.ApiKeyType.PUBLIC));
    }

    /** With the setting off, introspection needs credentials like everything else. */
    @Test
    void validate_publicApiKeyAccessDisabled_rejectsIntrospection() throws IOException {
        when(limitsConfig.isPublicApiKeyAccessEnabled()).thenReturn(false);
        when(request.getHeader("Authorization")).thenReturn(null);
        lenient().when(request.getHeader("X-Unomi-Api-Key")).thenReturn("public-api-key");
        stubValidPublicKey();

        assertFalse(validator.validate("query { __schema { types { name } } }", null, request, response));
        verify(securityService, never()).setCurrentSubject(any());
    }

    /** With the setting off, a private key still works. */
    @Test
    void validate_publicApiKeyAccessDisabled_keepsPrivateKeyAccess() throws IOException {
        lenient().when(limitsConfig.isPublicApiKeyAccessEnabled()).thenReturn(false);
        Tenant tenant = new Tenant();
        tenant.setItemId("tenant-a");
        when(request.getHeader("Authorization"))
                .thenReturn("Basic " + Base64.getEncoder().encodeToString("tenant-a:private-key".getBytes()));
        when(tenantService.getTenantByApiKey("private-key", ApiKey.ApiKeyType.PRIVATE)).thenReturn(tenant);
        lenient().when(securityService.createSubject("tenant-a", true)).thenReturn(new Subject());
        lenient().when(executionContextManager.createContext("tenant-a"))
                .thenReturn(new ExecutionContext("tenant-a", null, null));

        assertTrue(validator.validate(
                "query { cdp { getProfile(profileID:{id:\"x\"}) { id } } }", null, request, response));
    }

    /** An unknown public key is refused without the document being parsed. */
    @Test
    void validate_unknownPublicKey_isRejectedWhateverTheDocument() throws IOException {
        when(request.getHeader("Authorization")).thenReturn(null);
        when(request.getHeader("X-Unomi-Api-Key")).thenReturn("unknown-key");
        when(tenantService.getTenantByApiKey("unknown-key", ApiKey.ApiKeyType.PUBLIC)).thenReturn(null);

        assertFalse(validator.validate("query { cdp { getProfile ", null, request, response));
        verify(response).sendError(HttpServletResponse.SC_UNAUTHORIZED);
        verify(securityService, never()).setCurrentSubject(any());
    }

    /** A privileged operation sent with a valid public key is refused after the key was looked up. */
    @Test
    void validate_publicKeyIsLookedUpBeforeTheDocumentIsClassified() throws IOException {
        when(request.getHeader("Authorization")).thenReturn(null);
        when(request.getHeader("X-Unomi-Api-Key")).thenReturn("public-api-key");
        stubValidPublicKey();

        assertFalse(validator.validate(
                "query { cdp { findProfiles(first:10) { edges { node { id } } } } }", null, request, response));
        verify(tenantService).getTenantByApiKey("public-api-key", ApiKey.ApiKeyType.PUBLIC);
        verify(securityService, never()).setCurrentSubject(any());
    }

    /** Public API key access is off unless the configuration turns it on. */
    @Test
    void publicApiKeyAccess_isOffByDefault() {
        assertFalse(new GraphQLLimitsConfig().isPublicApiKeyAccessEnabled());
    }

    /** The key itself is valid, so a refusal can only come from the document. */
    private void stubValidPublicKey() {
        Tenant tenant = new Tenant();
        tenant.setItemId("pub-tenant");
        lenient().when(tenantService.getTenantByApiKey("public-api-key", ApiKey.ApiKeyType.PUBLIC)).thenReturn(tenant);
    }

    private void assertNotPublic(String query, String operationName) throws IOException {
        assertFalse(validator.validate(query, operationName, request, response),
                "Expected document to be denied for a public API key: " + query);
    }

    /**
     * An unset {@code org.apache.unomi.security.root.password} resolves to the empty string, which
     * {@code PropertiesLoginModule} accepts as the shipped administrator's password (UNOMI-974).
     * This servlet logs in against the karaf realm directly, outside the REST
     * {@code AuthenticationFilter}, so it carries its own refusal.
     * <p>
     * The realm stubbed here accepts <em>any</em> credential, so this only passes if the empty
     * password is refused before JAAS is ever consulted — asserting on the 401 alone would prove
     * nothing, since a rejecting realm answers 401 too.
     */
    @Test
    void validate_withBlankPassword_isRejectedBeforeReachingJaas() throws IOException {
        when(request.getHeader("Authorization"))
                .thenReturn("Basic " + Base64.getEncoder().encodeToString("karaf:".getBytes()));

        boolean authenticated = validator.validate(null, null, request, response);

        assertFalse(authenticated);
        verify(response).sendError(HttpServletResponse.SC_UNAUTHORIZED);
        verify(securityService, never()).setCurrentSubject(any());
        verify(executionContextManager, never()).setCurrentContext(any());
    }

    /** Control: a non-blank credential still reaches the realm and is accepted by it. */
    @Test
    void validate_withNonBlankPassword_reachesJaas() throws IOException {
        // Role + authority over the admin default tenant are required after JAAS when no header is set.
        givenAdministratorRole();
        givenDefaultTenant();
        when(securityService.hasSystemAccess()).thenReturn(true);
        when(request.getHeader("Authorization")).thenReturn(BASIC_AUTH);
        when(tenantService.getTenantByApiKey(any(), eq(ApiKey.ApiKeyType.PRIVATE))).thenReturn(null);

        boolean authenticated = validator.validate(null, null, request, response);

        assertTrue(authenticated);
        verify(response, never()).sendError(any(Integer.class));
        verify(response, never()).sendError(anyInt(), any());
    }

    /**
     * Minimal JAAS configuration that makes {@code new LoginContext("karaf", ...)} succeed
     * without requiring a real Karaf realm, so the post-login branches under test can run
     * as a plain unit test.
     */
    private static class AlwaysSucceedingKarafConfiguration extends Configuration {
        @Override
        public AppConfigurationEntry[] getAppConfigurationEntry(String name) {
            if (!"karaf".equals(name)) {
                return null;
            }
            return new AppConfigurationEntry[]{
                    new AppConfigurationEntry(
                            AlwaysSucceedingLoginModule.class.getName(),
                            AppConfigurationEntry.LoginModuleControlFlag.REQUIRED,
                            new HashMap<>())
            };
        }
    }

    public static class AlwaysSucceedingLoginModule implements LoginModule {
        private Subject subject;
        private CallbackHandler callbackHandler;

        @Override
        public void initialize(Subject subject, CallbackHandler callbackHandler, Map<String, ?> sharedState, Map<String, ?> options) {
            this.subject = subject;
            this.callbackHandler = callbackHandler;
        }

        @Override
        public boolean login() throws LoginException {
            try {
                NameCallback nameCallback = new NameCallback("name");
                PasswordCallback passwordCallback = new PasswordCallback("password", false);
                callbackHandler.handle(new Callback[]{nameCallback, passwordCallback});
            } catch (IOException | UnsupportedCallbackException e) {
                throw new LoginException(e.getMessage());
            }
            return true;
        }

        @Override
        public boolean commit() {
            return true;
        }

        @Override
        public boolean abort() {
            return true;
        }

        @Override
        public boolean logout() {
            subject.getPrincipals().clear();
            return true;
        }
    }
}
