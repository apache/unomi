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
package org.apache.unomi.router.rest;

import org.apache.cxf.jaxrs.ext.multipart.Attachment;
import org.apache.cxf.jaxrs.ext.multipart.Multipart;
import org.apache.cxf.rs.security.cors.CrossOriginResourceSharing;
import org.apache.unomi.api.ExecutionContext;
import org.apache.unomi.api.security.UnomiRoles;
import org.apache.unomi.api.services.ConfigSharingService;
import org.apache.unomi.api.services.ExecutionContextManager;
import org.apache.unomi.rest.security.RequiresRole;
import org.apache.unomi.router.api.ImportConfiguration;
import org.apache.unomi.router.api.RouterConstants;
import org.apache.unomi.router.api.services.ImportExportConfigurationService;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.validation.constraints.NotNull;
import javax.ws.rs.Consumes;
import javax.ws.rs.POST;
import javax.ws.rs.Path;
import javax.ws.rs.Produces;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.KeyManagementException;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.util.regex.Pattern;

import java.util.List;

/**
 * A JAX-RS endpoint to manage {@link ImportConfiguration}s.
 */
@CrossOriginResourceSharing(
        allowAllOrigins = true,
        allowCredentials = false
)
@Path("/importConfiguration")
@RequiresRole(UnomiRoles.ADMINISTRATOR)
@Component(service=ImportConfigurationServiceEndPoint.class,property = "osgi.jaxrs.resource=true")
public class ImportConfigurationServiceEndPoint extends AbstractConfigurationServiceEndpoint<ImportConfiguration> {

    private static final Logger LOGGER = LoggerFactory.getLogger(ImportConfigurationServiceEndPoint.class.getName());

    /**
     * Checked in the method, not with {@code javax.validation.constraints.Pattern}. CXF OpenAPI
     * casts that annotation to its own copy of the class, and that copy is not the one this bundle loads.
     */
    private static final Pattern IMPORT_CONFIG_ID = Pattern.compile("^[a-zA-Z0-9_.\\-]{1,255}$");

    @Reference
    public void setConfigSharingService(ConfigSharingService configSharingService) {
        this.configSharingService = configSharingService;
    }

    @Reference
    public void setExecutionContextManager(ExecutionContextManager executionContextManager) {
        this.executionContextManager = executionContextManager;
    }

    public ImportConfigurationServiceEndPoint() throws KeyStoreException, NoSuchAlgorithmException, KeyManagementException {
        LOGGER.info("Initializing import configuration service endpoint...");
    }

    @Reference(target="(configDiscriminator=IMPORT)")
    public void setImportConfigurationService(ImportExportConfigurationService<ImportConfiguration> importConfigurationService) {
        configurationService = importConfigurationService;
    }

    /**
     * Returns all import configurations.
     *
     * @return all import configurations (may be empty)
     * @api.status 200 array org.apache.unomi.router.api.ImportConfiguration Import configuration list (may be empty).
     * @api.example [{"itemId":"profile-csv-import","itemType":"importConfig","metadata":{"id":"profile-csv-import","name":"Profile CSV import","scope":"systemscope","enabled":true},"mergingProperty":"itemId"}]
     */
    @Override
    public List<ImportConfiguration> getConfigurations() {
        return super.getConfigurations();
    }

    /**
     * Returns the import configuration with the given id.
     *
     * @param configId the configuration identifier
     * @return the import configuration, or {@code null} when missing
     * @api.status 200 org.apache.unomi.router.api.ImportConfiguration Import configuration found, or empty body when missing.
     * @api.example {"itemId":"profile-csv-import","itemType":"importConfig","metadata":{"id":"profile-csv-import","name":"Profile CSV import","scope":"systemscope","enabled":true},"mergingProperty":"itemId"}
     */
    @Override
    public ImportConfiguration getConfiguration(String configId) {
        return super.getConfiguration(configId);
    }

    /**
     * Creates or updates an import configuration and persists it for Camel routes.
     *
     * @param importConfiguration the import configuration to save
     * @return the persisted import configuration
     * @api.status 200 org.apache.unomi.router.api.ImportConfiguration Import configuration saved.
     * @api.example {"itemId":"profile-csv-import","itemType":"importConfig","metadata":{"id":"profile-csv-import","name":"Profile CSV import","scope":"systemscope","enabled":true},"mergingProperty":"itemId"}
     */
    @Override
    public ImportConfiguration saveConfiguration(ImportConfiguration importConfiguration) {
        return super.saveConfiguration(importConfiguration);
    }

    @Override
    protected String endpointProperty() {
        return "source";
    }

    @Override
    protected String permittedBaseDirsProperty() {
        return RouterConstants.CONFIG_IMPORT_BASE_DIRS;
    }

    /**
     * Deletes the import configuration with the given id.
     *
     * @param configId the configuration identifier
     * @api.status 204 empty Import configuration deleted.
     * @api.example {"itemId":"profile-csv-import","itemType":"importConfig","metadata":{"id":"profile-csv-import","name":"Profile CSV import","scope":"systemscope","enabled":true},"mergingProperty":"itemId"}
     */
    @Override
    public void deleteConfiguration(String configId) {
        this.configurationService.delete(configId);
    }

    /**
     * Uploads a one-shot CSV file for an existing import configuration.
     * <p>
     * The file is stored under the configured one-shot upload directory, in a sub-directory named
     * after the current tenant, as {@code {tenantId}/{importConfigId}.csv}. The Camel route reads the
     * tenant from that directory name.
     *
     * @param importConfigId the import configuration id (multipart field)
     * @param file the CSV file upload (multipart field)
     * @return an empty success response
     * @api.status 200 empty CSV uploaded and ready for processing.
     * @api.status 400 empty Invalid import configuration id, or no current tenant context.
     * @api.status 500 empty Error writing the uploaded file.
     * @api.example {}
     */
    @POST
    @Path("/oneshot")
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    @Produces(MediaType.APPLICATION_JSON)
    public Response processOneshotImportConfigurationCSV(@Multipart(value = "importConfigId") @NotNull String importConfigId,
                                                         @Multipart(value = "file") Attachment file) {
        if (importConfigId == null || !IMPORT_CONFIG_ID.matcher(importConfigId).matches()) {
            LOGGER.warn("One-shot import refused: invalid configuration id");
            return Response.status(Response.Status.BAD_REQUEST).build();
        }
        ExecutionContext context = executionContextManager.getCurrentContext();
        if (context == null || context.getTenantId() == null || context.getTenantId().trim().isEmpty()) {
            LOGGER.warn("One-shot import refused: no current tenant");
            return Response.status(Response.Status.BAD_REQUEST).build();
        }
        String tenantId = context.getTenantId();
        try {
            // The Camel route reads the tenant from the directory holding the file, so the upload
            // writes it there. Without that directory ImportConfigByFileNameProcessor answers
            // "Invalid or missing tenant ID in path" and drops the file, and the import never runs.
            java.nio.file.Path tenantDir = Paths.get(String.valueOf(configSharingService.getProperty(RouterConstants.IMPORT_ONESHOT_UPLOAD_DIR)), tenantId);
            Files.createDirectories(tenantDir);
            java.nio.file.Path path = tenantDir.resolve(importConfigId + ".csv");
            Files.deleteIfExists(path);
            InputStream in = file.getObject(InputStream.class);

            Files.copy(in, path);

        } catch (IOException e) {
            LOGGER.error("Error processing one shot configuration CSV", e);
            return Response.serverError().build();
        }
        return Response.ok().build();
    }
}
