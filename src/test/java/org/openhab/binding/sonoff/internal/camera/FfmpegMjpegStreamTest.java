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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

/**
 * Tests FFmpeg startup and cleanup without opening a camera or running FFmpeg.
 *
 * @author tschaban/SmartnyDom - Initial contribution
 */
class FfmpegMjpegStreamTest {
    private static final String PROGRAM = Path.of("ffmpeg tools", "ffmpeg.exe").toAbsolutePath().toString();
    private static final URI RTSP = URI.create("rtsp://192.0.2.34:554/av_stream1/main?media=%2F");
    private static final byte[] FRAME = "--sonoffframe\r\nContent-Type: image/jpeg\r\n\r\npreview"
            .getBytes(StandardCharsets.US_ASCII);

    @Test
    void startsOnDemandWithTcpAndEscapedRtspCredentials() throws IOException {
        Process ffmpeg = frameProcess();
        AtomicReference<List<String>> captured = new AtomicReference<>();
        try (FfmpegMjpegStream stream = new FfmpegMjpegStream(PROGRAM, RTSP, "user@camera", "p:a%ss word#?",
                command -> {
                    captured.set(command);
                    return ffmpeg;
                })) {
            assertNull(captured.get());
            ByteArrayOutputStream response = new ByteArrayOutputStream();
            stream.writeTo(response);
            List<String> command = captured.get();
            assertEquals(PROGRAM, command.getFirst());
            assertEquals("tcp", command.get(command.indexOf("-rtsp_transport") + 1));
            assertEquals("8000000", command.get(command.indexOf("-timeout") + 1));
            assertEquals("rtsp://user%40camera:p%3Aa%25ss%20word%23%3F@192.0.2.34:554/av_stream1/main?media=%2F",
                    command.get(command.indexOf("-i") + 1));
            assertEquals("pipe:1", command.getLast());
            assertEquals("multipart/x-mixed-replace; boundary=" + command.get(command.indexOf("-boundary_tag") + 1),
                    FfmpegMjpegStream.CONTENT_TYPE);
            assertArrayEquals(FRAME, response.toByteArray());
            verify(ffmpeg).destroyForcibly();
        }
    }

    @Test
    void releasesProcessWhenTheViewerDisconnectsAndAllowsReopening() throws IOException {
        Process failedStream = frameProcess();
        Process reopenedStream = frameProcess();
        AtomicInteger starts = new AtomicInteger();
        try (FfmpegMjpegStream stream = new FfmpegMjpegStream(PROGRAM, RTSP, "", "",
                command -> starts.getAndIncrement() == 0 ? failedStream : reopenedStream)) {
            OutputStream disconnected = new OutputStream() {
                @Override
                public void write(int data) throws IOException {
                    throw new IOException("Connection closed");
                }
            };
            assertThrows(IOException.class, () -> stream.writeTo(disconnected));
            verify(failedStream).destroyForcibly();
            ByteArrayOutputStream response = new ByteArrayOutputStream();
            stream.writeTo(response);
            assertArrayEquals(FRAME, response.toByteArray());
            verify(reopenedStream).destroyForcibly();
        }
    }

    @Test
    void reportsWhenFfmpegExitsWithoutSendingPreviewData() {
        Process ffmpeg = mock(Process.class);
        when(ffmpeg.getInputStream()).thenReturn(InputStream.nullInputStream());
        try (FfmpegMjpegStream stream = new FfmpegMjpegStream(PROGRAM, RTSP, "", "", command -> ffmpeg)) {
            assertThrows(IOException.class, () -> stream.writeTo(OutputStream.nullOutputStream()));
            verify(ffmpeg).destroyForcibly();
        }
    }

    @Test
    void hidesProcessLauncherDiagnosticsAndAllowsRetry() throws IOException {
        AtomicInteger starts = new AtomicInteger();
        try (FfmpegMjpegStream stream = new FfmpegMjpegStream(PROGRAM, RTSP, "user", "secret", command -> {
            if (starts.getAndIncrement() == 0) {
                throw new IOException("Unable to launch " + command);
            }
            return frameProcess();
        })) {
            IOException error = assertThrows(IOException.class, () -> stream.writeTo(OutputStream.nullOutputStream()));
            assertEquals("Could not start FFmpeg for the camera preview", error.getMessage());
            assertNull(error.getCause());
            ByteArrayOutputStream response = new ByteArrayOutputStream();
            stream.writeTo(response);
            assertArrayEquals(FRAME, response.toByteArray());
        }
    }

    @Test
    void rejectsAnotherViewerAndStopsTheCurrentProcessWhenClosed() throws Exception {
        Process ffmpeg = mock(Process.class);
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(1);
        when(ffmpeg.getInputStream()).thenReturn(new InputStream() {
            @Override
            public int read() throws IOException {
                reading.countDown();
                await(stopped);
                return -1;
            }
        });
        when(ffmpeg.destroyForcibly()).thenAnswer(invocation -> {
            stopped.countDown();
            return ffmpeg;
        });
        ExecutorService viewer = Executors.newSingleThreadExecutor();
        try (FfmpegMjpegStream stream = new FfmpegMjpegStream(PROGRAM, RTSP, "", "", command -> ffmpeg)) {
            var streaming = viewer.submit(() -> {
                stream.writeTo(OutputStream.nullOutputStream());
                return null;
            });
            assertTrue(reading.await(5, TimeUnit.SECONDS));
            assertThrows(IOException.class, () -> stream.writeTo(OutputStream.nullOutputStream()));
            stream.close();
            streaming.get(5, TimeUnit.SECONDS);
            assertThrows(IOException.class, () -> stream.writeTo(OutputStream.nullOutputStream()));
        } finally {
            stopped.countDown();
            viewer.shutdownNow();
        }
    }

    @Test
    void closeDuringStartupStopsTheProcessBeforeItWrites() throws Exception {
        Process ffmpeg = frameProcess();
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        ExecutorService viewer = Executors.newSingleThreadExecutor();
        try (FfmpegMjpegStream stream = new FfmpegMjpegStream(PROGRAM, RTSP, "", "", command -> {
            starting.countDown();
            await(resume);
            return ffmpeg;
        })) {
            ByteArrayOutputStream response = new ByteArrayOutputStream();
            var streaming = viewer.submit(() -> {
                stream.writeTo(response);
                return null;
            });
            assertTrue(starting.await(5, TimeUnit.SECONDS));
            stream.close();
            resume.countDown();
            streaming.get(5, TimeUnit.SECONDS);
            verify(ffmpeg).destroyForcibly();
            assertEquals(0, response.size());
        } finally {
            resume.countDown();
            viewer.shutdownNow();
        }
    }

    @Test
    void rejectsUntrustedUrlsAndRelativeExecutables() {
        assertThrows(IllegalArgumentException.class, () -> new FfmpegMjpegStream("ffmpeg.exe", RTSP, "", ""));
        assertThrows(IllegalArgumentException.class,
                () -> new FfmpegMjpegStream(PROGRAM, URI.create("http://192.0.2.34/video"), "", ""));
        assertThrows(IllegalArgumentException.class,
                () -> new FfmpegMjpegStream(PROGRAM, URI.create("rtsp://user@192.0.2.34/video"), "", ""));
    }

    private static Process frameProcess() {
        Process ffmpeg = mock(Process.class);
        when(ffmpeg.getInputStream()).thenReturn(new ByteArrayInputStream(FRAME));
        return ffmpeg;
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IOException("Timed out waiting for the preview test");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Preview test interrupted", e);
        }
    }
}
