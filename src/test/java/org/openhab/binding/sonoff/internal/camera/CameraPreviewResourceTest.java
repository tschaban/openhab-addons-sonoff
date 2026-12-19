/**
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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.openhab.binding.sonoff.internal.handler.SonoffCameraBridgeHandler;
import org.openhab.core.auth.Role;
import org.openhab.core.thing.Thing;
import org.openhab.core.thing.ThingRegistry;
import org.openhab.core.thing.ThingUID;

import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;

/**
 * Tests preview routing without starting FFmpeg or connecting to a camera.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
class CameraPreviewResourceTest {
    private static final String CAMERA_UID = "sonoff:279:bridge:cam";

    @Test
    void resourceRequiresOpenhabUserOrAdministratorRole() {
        RolesAllowed roles = CameraPreviewResource.class.getAnnotation(RolesAllowed.class);
        assertNotNull(roles);
        assertEquals(java.util.Set.of(Role.USER, Role.ADMIN), java.util.Set.of(roles.value()));
    }

    @Test
    void missingOrUnrelatedThingsAndInvalidLensReturnNotFound() {
        ThingRegistry registry = mock(ThingRegistry.class);
        CameraPreviewResource resource = new CameraPreviewResource(registry);
        assertEquals(404, resource.getPreview(CAMERA_UID, "fixed.mjpeg").getStatus());

        Thing other = mock(Thing.class);
        when(registry.get(new ThingUID(CAMERA_UID))).thenReturn(other);
        assertEquals(404, resource.getPreview(CAMERA_UID, "fixed.mjpeg").getStatus());
        assertEquals(404, resource.getPreview(CAMERA_UID, "other.mjpeg").getStatus());
        assertEquals(404, resource.getPreview(CAMERA_UID, "../fixed.mjpeg").getStatus());
        assertEquals(404, resource.getPreview("not-a-thing-uid", "fixed.mjpeg").getStatus());
    }

    @Test
    void unavailablePreviewReturnsServiceUnavailable() {
        ThingRegistry registry = mock(ThingRegistry.class);
        Thing camera = mock(Thing.class);
        SonoffCameraBridgeHandler handler = mock(SonoffCameraBridgeHandler.class);
        when(registry.get(new ThingUID(CAMERA_UID))).thenReturn(camera);
        when(camera.getHandler()).thenReturn(handler);
        CameraPreviewResource resource = new CameraPreviewResource(registry);
        assertEquals(503, resource.getPreview(CAMERA_UID, "fixed.mjpeg").getStatus());
        verify(handler).getPreview("fixed");
    }

    @Test
    void readyPreviewReturnsNonCachedMjpegStreamForEitherLens() {
        ThingRegistry registry = mock(ThingRegistry.class);
        Thing camera = mock(Thing.class);
        SonoffCameraBridgeHandler handler = mock(SonoffCameraBridgeHandler.class);
        FfmpegMjpegStream preview = mock(FfmpegMjpegStream.class);
        when(registry.get(new ThingUID(CAMERA_UID))).thenReturn(camera);
        when(camera.getHandler()).thenReturn(handler);
        when(handler.getPreview("fixed")).thenReturn(preview);
        when(handler.getPreview("ptz")).thenReturn(preview);
        CameraPreviewResource resource = new CameraPreviewResource(registry);

        for (String lens : new String[] { "fixed", "ptz" }) {
            try (Response response = resource.getPreview(CAMERA_UID, lens + ".mjpeg")) {
                assertEquals(200, response.getStatus());
                assertTrue(response.getMediaType().toString().startsWith("multipart/x-mixed-replace"));
                assertTrue(response.getHeaderString("Cache-Control").contains("no-store"));
                assertInstanceOf(StreamingOutput.class, response.getEntity());
            }
            verify(handler).getPreview(lens);
        }
    }
}
