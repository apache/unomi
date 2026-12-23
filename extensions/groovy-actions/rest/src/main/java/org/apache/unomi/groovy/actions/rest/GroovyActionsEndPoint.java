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

package org.apache.unomi.groovy.actions.rest;

import org.apache.commons.io.IOUtils;
import org.apache.cxf.jaxrs.ext.multipart.Attachment;
import org.apache.cxf.jaxrs.ext.multipart.Multipart;
import org.apache.cxf.rs.security.cors.CrossOriginResourceSharing;
import org.apache.unomi.api.security.UnomiRoles;
import org.apache.unomi.groovy.actions.ScriptMetadata;
import org.apache.unomi.groovy.actions.services.GroovyActionsService;
import org.apache.unomi.rest.security.RequiresRole;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.ws.rs.*;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Produces(MediaType.APPLICATION_JSON + ";charset=UTF-8")
@CrossOriginResourceSharing(allowAllOrigins = true, allowCredentials = false)
@Path("/groovyActions")
@RequiresRole(UnomiRoles.ADMINISTRATOR)
@Component(service = GroovyActionsEndPoint.class, property = "osgi.jaxrs.resource=true")
public class GroovyActionsEndPoint {

    private static final Logger LOGGER = LoggerFactory.getLogger(GroovyActionsEndPoint.class.getName());

    @Reference
    private GroovyActionsService groovyActionsService;

    public GroovyActionsEndPoint() {
        LOGGER.info("Initializing groovy actions service endpoint...");
    }

    public void setGroovyActionsService(GroovyActionsService groovyActionsService) {
        this.groovyActionsService = groovyActionsService;
    }

    /**
     * Lists Groovy actions currently loaded for the active tenant.
     * Restricted to system administrators (JAAS).
     *
     * @return action identifiers and names
     */
    @GET
    @Path("/")
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> actions = new ArrayList<>();
        for (ScriptMetadata metadata : groovyActionsService.getAllScriptMetadata()) {
            actions.add(toPayload(metadata, false));
        }
        return actions;
    }

    /**
     * Returns one Groovy action, including its script source.
     * Restricted to system administrators (JAAS).
     *
     * @param actionId the action identifier
     * @return the action payload, or 404 when it is not loaded
     */
    @GET
    @Path("/{actionId}")
    public Response get(@PathParam("actionId") String actionId) {
        ScriptMetadata metadata = groovyActionsService.getScriptMetadata(actionId);
        if (metadata == null) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        return Response.ok(toPayload(metadata, true)).build();
    }

    /**
     * Uploads a Groovy action script and registers a matching action type.
     * <p>
     * The multipart field {@code file} must be a {@code .groovy} file; the action id is derived from the filename.
     * Restricted to system administrators (JAAS); tenant administrators cannot upload scripts.
     *
     * @param file the Groovy script upload
     * @return an empty success response
     * @api.status 200 empty Action saved and action type registered.
     * @api.status 500 empty Error reading or processing the uploaded file.
     * @api.example {}
     */
    @POST
    @Path("/")
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    @Produces(MediaType.APPLICATION_JSON)
    public Response save(@Multipart(value = "file") Attachment file) {
        try {
            groovyActionsService
                    .save(file.getContentDisposition().getFilename().replace(".groovy", ""), IOUtils.toString(file.getDataHandler().getInputStream()));
        } catch (IOException e) {
            LOGGER.error("Error while processing groovy file", e);
            return Response.serverError().build();
        }
        return Response.ok().build();
    }

    /**
     * Deletes the Groovy action and its action type entry.
     * Restricted to system administrators (JAAS).
     *
     * @param actionId the action identifier
     * @api.status 204 empty Action deleted.
     * @api.example {}
     */
    @DELETE
    @Path("/{actionId}")
    public void remove(@PathParam("actionId") String actionId) {
        groovyActionsService.remove(actionId);
    }

    private Map<String, Object> toPayload(ScriptMetadata metadata, boolean includeScript) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", metadata.getActionName());
        payload.put("name", metadata.getActionName());
        if (includeScript) {
            payload.put("script", metadata.getScriptContent());
        }
        return payload;
    }
}
