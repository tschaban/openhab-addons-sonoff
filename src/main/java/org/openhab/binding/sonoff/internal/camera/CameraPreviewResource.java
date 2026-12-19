/*
 * Copyright (c) 2010-2026 Contributors to the openHAB project
 *
 * See the NOTICE file(s) distributed with this work for additional
 * information.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package org.openhab.binding.sonoff.internal.camera;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.openhab.binding.sonoff.internal.handler.SonoffCameraBridgeHandler;
import org.openhab.core.auth.Role;
import org.openhab.core.io.rest.RESTConstants;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingRegistry;
import org.openhab.core.thing.ThingUID;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.jakartars.whiteboard.JakartarsWhiteboardConstants;
import org.osgi.service.jakartars.whiteboard.propertytypes.JakartarsApplicationSelect;
import org.osgi.service.jakartars.whiteboard.propertytypes.JakartarsResource;

import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;

/**
 * Serves the camera previews through the openHAB REST application.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
@NonNullByDefault
@Component(service = CameraPreviewResource.class)
@JakartarsResource
@JakartarsApplicationSelect("(" + JakartarsWhiteboardConstants.JAKARTA_RS_NAME + "=" + RESTConstants.JAX_RS_NAME + ")")
@Path(CameraPreviewResource.PATH)
@RolesAllowed({ Role.USER, Role.ADMIN })
public class CameraPreviewResource {
    static final String PATH = "sonoff/camera";

    private final ThingRegistry thingRegistry;

    @Activate
    public CameraPreviewResource(@Reference ThingRegistry thingRegistry) {
        this.thingRegistry = thingRegistry;
    }

    public static String previewUrl(ThingUID uid, String lens) {
        return "/rest/" + PATH + "/" + uid + "/" + lens + ".mjpeg";
    }

    @GET
    @Path("/{thingId}/{lens}")
    @Produces(FfmpegMjpegStream.CONTENT_TYPE)
    public Response getPreview(@PathParam("thingId") String thingId, @PathParam("lens") String lens) {
        if (!("fixed.mjpeg".equals(lens) || "ptz.mjpeg".equals(lens))) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        Thing thing;
        try {
            thing = thingRegistry.get(new ThingUID(thingId));
        } catch (IllegalArgumentException e) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        if (thing == null || !(thing.getHandler() instanceof SonoffCameraBridgeHandler handler)) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        FfmpegMjpegStream stream = handler.getPreview(lens.substring(0, lens.length() - ".mjpeg".length()));
        if (stream == null) {
            return Response.status(Response.Status.SERVICE_UNAVAILABLE).header("Cache-Control", "no-store").build();
        }
        return Response.ok((StreamingOutput) stream::writeTo, FfmpegMjpegStream.CONTENT_TYPE)
                .header("Cache-Control", "no-store").build();
    }
}
