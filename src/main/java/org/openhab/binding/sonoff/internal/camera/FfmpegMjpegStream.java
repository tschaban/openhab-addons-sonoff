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

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;

/**
 * Streams an RTSP camera lens as MJPEG using an on-demand FFmpeg process.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
@NonNullByDefault
public final class FfmpegMjpegStream implements AutoCloseable {
    private static final String BOUNDARY = "sonoffframe";
    public static final String CONTENT_TYPE = "multipart/x-mixed-replace; boundary=" + BOUNDARY;

    private final List<String> command;
    private final ProcessStarter processStarter;

    private volatile boolean closed;
    private boolean writing;
    private @Nullable Process activeProcess;

    @FunctionalInterface
    interface ProcessStarter {
        Process start(List<String> arguments) throws IOException;
    }

    public FfmpegMjpegStream(String executable, URI rtsp, String username, String password) {
        this(executable, rtsp, username, password, FfmpegMjpegStream::startProcess);
    }

    FfmpegMjpegStream(String executable, URI rtsp, String username, String password, ProcessStarter processStarter) {
        String program = executable.strip();
        if (!Path.of(program).isAbsolute()
                || (File.separatorChar == '\\' && !program.toLowerCase(Locale.ROOT).endsWith(".exe"))) {
            throw new IllegalArgumentException("FFmpeg requires an absolute path to the executable");
        }
        String input = streamInput(rtsp, username, password);
        command = List.of(program, "-nostdin", "-hide_banner", "-loglevel", "error", "-protocol_whitelist", "tcp",
                "-rtsp_transport", "tcp", "-timeout", "8000000", "-allowed_media_types", "video", "-f", "rtsp", "-i",
                input, "-map", "0:v:0", "-an", "-vf",
                "fps=2,scale='min(iw,640)':'min(ih,480)':force_original_aspect_ratio=decrease:force_divisible_by=2",
                "-c:v", "mjpeg", "-threads", "1", "-q:v", "5", "-f", "mpjpeg", "-boundary_tag", BOUNDARY,
                "-flush_packets", "1", "pipe:1");
        this.processStarter = processStarter;
    }

    private static String streamInput(URI rtsp, String username, String password) {
        if (!"rtsp".equalsIgnoreCase(rtsp.getScheme()) || rtsp.getHost() == null || rtsp.getRawUserInfo() != null
                || rtsp.getRawFragment() != null || rtsp.getPort() == 0 || rtsp.getPort() > 65535) {
            throw new IllegalArgumentException("Invalid camera RTSP address");
        }
        if (username.indexOf(':') >= 0 || username.chars().anyMatch(Character::isISOControl)
                || password.chars().anyMatch(Character::isISOControl) || (username.isEmpty() && !password.isEmpty())) {
            throw new IllegalArgumentException("Invalid camera RTSP credentials");
        }
        String address = rtsp.toASCIIString().substring("rtsp://".length());
        if (username.isEmpty()) {
            return "rtsp://" + address;
        }
        return "rtsp://" + encodeUserInfo(username) + ":" + encodeUserInfo(password) + "@" + address;
    }

    private static String encodeUserInfo(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static Process startProcess(List<String> arguments) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(arguments).redirectError(ProcessBuilder.Redirect.DISCARD);
        // FFREPORT can record the RTSP credentials from the command line in a diagnostics file.
        builder.environment().remove("FFREPORT");
        return builder.start();
    }

    /** Writes the multipart response without closing the caller's output stream. */
    public void writeTo(OutputStream output) throws IOException {
        synchronized (this) {
            if (closed) {
                throw new IOException("Camera preview is closed");
            }
            Process previous = activeProcess;
            if (writing || (previous != null && previous.isAlive())) {
                throw new IOException("Camera preview already has a viewer");
            }
            activeProcess = null;
            writing = true;
        }
        @Nullable
        Process process = null;
        try {
            try {
                process = processStarter.start(command);
            } catch (IOException e) {
                // Do not pass diagnostics from the process launcher into the HTTP stream.
                throw new IOException("Could not start FFmpeg for the camera preview");
            }
            synchronized (this) {
                if (closed) {
                    return;
                }
                activeProcess = process;
            }
            try (InputStream input = process.getInputStream()) {
                byte[] buffer = new byte[16 * 1024];
                int count = input.read(buffer);
                if (count < 0 && !closed) {
                    throw new IOException("FFmpeg did not return a camera preview");
                }
                while (count >= 0 && !closed) {
                    output.write(buffer, 0, count);
                    output.flush();
                    count = input.read(buffer);
                }
            }
        } finally {
            if (process != null) {
                process.destroyForcibly();
            }
            synchronized (this) {
                if (process != null && !process.isAlive()) {
                    activeProcess = null;
                }
                writing = false;
            }
        }
    }

    @Override
    public void close() {
        @Nullable
        Process process;
        synchronized (this) {
            closed = true;
            process = activeProcess;
            activeProcess = null;
        }
        if (process != null) {
            process.destroyForcibly();
        }
    }
}
