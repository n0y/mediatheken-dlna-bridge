/*
 * MIT License
 *
 * Copyright (c) 2020-2025 Mediatheken DLNA Bridge Authors.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package de.corelogics.mediaview.service.playback.prefetched;

import de.corelogics.mediaview.client.mediathekview.ClipEntry;
import de.corelogics.mediaview.config.MainConfiguration;
import de.corelogics.mediaview.service.ClipContentUrlGenerator;
import de.corelogics.mediaview.service.base.networking.WebServer;
import de.corelogics.mediaview.service.playback.prefetched.downloader.*;
import de.corelogics.mediaview.service.repository.clip.ClipRepository;
import de.corelogics.mediaview.util.HttpUtils;
import de.corelogics.mediaview.util.IdUtils;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.extern.log4j.Log4j2;
import lombok.val;
import org.apache.commons.io.IOUtils;
import org.eclipse.jetty.ee8.servlet.ServletContextHandler;
import org.eclipse.jetty.ee8.servlet.ServletHolder;
import org.jetbrains.annotations.Nullable;

import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import static javax.servlet.http.HttpServletResponse.*;

@Log4j2
public class PrefetchingProxy implements ClipContentUrlGenerator {
    protected class PrefetchingServlet extends HttpServlet {
        @Override
        public void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            handleGetClip(req, resp);
        }

        @Override
        public void doHead(HttpServletRequest req, HttpServletResponse resp) throws IOException {
            handleHead(req, resp);
        }
    }

    private final ClipRepository clipRepository;
    private final MainConfiguration mainConfiguration;
    private final DownloadManager downloadManager;

    @Getter(AccessLevel.PACKAGE)
    private final PrefetchingServlet servlet = new PrefetchingServlet();

    public PrefetchingProxy(MainConfiguration mainConfiguration, WebServer webServer, ClipRepository clipRepository, DownloadManager downloadManager) {
        this.mainConfiguration = mainConfiguration;
        this.downloadManager = downloadManager;
        this.clipRepository = clipRepository;

        val servletHandler = new ServletContextHandler(ServletContextHandler.NO_SESSIONS);
        servletHandler.setDisplayName("Buffered Playback");
        servletHandler.setContextPath("/api/v1/clip-contents");
        val holder = new ServletHolder("jUpnpServlet", this.servlet);
        servletHandler.addServlet(holder, "/*");
        webServer.addHandler(servletHandler);
        log.debug("Successfully registering prefetching HTTP servlet.");
    }

    @Override
    public String createLinkTo(ClipEntry e, @Nullable InetAddress optionalLocalAddressQueried) {
        var baseUrl = mainConfiguration.publicBaseUrl()
            .orElseGet(() -> null == optionalLocalAddressQueried ?
                "" :
                "http://%s:%d".formatted(optionalLocalAddressQueried.getHostName(), mainConfiguration.publicHttpPort()));
        return "%s%sapi/v1/clip-contents/%s".formatted(
            baseUrl,
            baseUrl.endsWith("/") ? "" : "/",
            IdUtils.encodeId(e.getId()));
    }

    private void handleHead(HttpServletRequest request, HttpServletResponse response) throws IOException {
        val clipId = extractClipId(request);
        val optionalClip = clipRepository.findClipById(clipId);
        if (optionalClip.isPresent()) {
            val clip = optionalClip.get();
            val byteRange = new ByteRange(0, 1);
            try (val stream = downloadManager.openStreamFor(clip, byteRange)) {
                try {
                    response.addHeader(HttpUtils.HEADER_CONTENT_TYPE, stream.getContentType());
                    response.addHeader(HttpUtils.HEADER_ACCEPT_RANGES, "bytes");
                    response.addHeader(HttpUtils.HEADER_CONTENT_LENGTH, Long.toString(stream.getMaxSize()));
                } finally {
                    log.debug("Closing consumer stream");
                }
            } catch (UpstreamNotFoundException e) {
                log.info("Clip {} wasn't found at upstream url {}", clip::getTitle, clip::getBestUrl);
                response.sendError(SC_NOT_FOUND);
            } catch (EOFException e) {
                log.info("Requested range {} of clip {} is beyond clip. Redirecting client to original url: {}", byteRange, clip.getId(), clip.getBestUrl());
                log.debug("e");
                response.sendError(SC_REQUESTED_RANGE_NOT_SATISFIABLE);
            } catch (UpstreamReadFailedException e) {
                log.info("Upstream server failed for clip {}[{}]. Redirecting client to original url: {}", clip.getId(), byteRange, clip.getBestUrl());
                log.debug(e);
                response.sendRedirect(clip.getBestUrl());
            } catch (TooManyConcurrentConnectionsException e) {
                log.info("Can't proxy clip {}[{}], because there are too many concurrent connections open. Redirecting client to original url: {}", clip.getId(), byteRange, clip.getBestUrl());
                response.sendRedirect(clip.getBestUrl());
            } catch (ContentTypeUncachableException e) {
                log.info("Clip {}[{}] has content type {}, which can't be cached. Redirecting client to original url: {}", clip.getId(), byteRange, e.getContentType(), clip.getBestUrl());
                response.sendRedirect(clip.getBestUrl());
            } catch (CacheSizeExhaustedException e) {
                log.info("Cache size exhausted when requesting clip {}[{}]. Redirecting client to original url: {}", clip.getId(), byteRange, clip.getBestUrl());
                log.debug(e);
                response.sendRedirect(clip.getBestUrl());
            }
        } else {
            log.debug("Head request for {}: not found", clipId);
            response.sendError(SC_NOT_FOUND);
        }
    }

    private void handleGetClip(HttpServletRequest request, HttpServletResponse response) throws IOException {
        val clipId = extractClipId(request);
        val optionalClip = clipRepository.findClipById(clipId);
        if (optionalClip.isPresent()) {
            val clip = optionalClip.get();
            val byteRange = new ByteRange(request.getHeader(HttpUtils.HEADER_RANGE));
            try (val stream = downloadManager.openStreamFor(clip, byteRange)) {
                try {
                    if (byteRange.getFirstPosition() >= stream.getMaxSize()) {
                        response.setStatus(SC_REQUESTED_RANGE_NOT_SATISFIABLE);
                    } else {
                        if (byteRange.isPartial()) {
                            response.setStatus(SC_PARTIAL_CONTENT);
                            response.addHeader(HttpUtils.HEADER_CONTENT_RANGE, "bytes " + byteRange.getFirstPosition() + "-" + byteRange.getLastPosition().orElse(stream.getMaxSize() - 1) + "/" + stream.getMaxSize());
                            response.addHeader(HttpUtils.HEADER_CONTENT_LENGTH, Long.toString(byteRange.getLastPosition().orElse(stream.getMaxSize()) - byteRange.getFirstPosition()));
                        } else {
                            response.setStatus(SC_OK);
                            response.addHeader(HttpUtils.HEADER_CONTENT_LENGTH, Long.toString(stream.getMaxSize()));
                        }
                        log.debug("Answering with: {}", headerStrings(response));
                        copyBytes(stream.getStream(), response);
                    }
                } finally {
                    log.debug("Closing consumer stream");
                }
            } catch (UpstreamNotFoundException e) {
                log.info("Clip {} wasn't found at upstream url {}", clip::getTitle, clip::getBestUrl);
                response.sendError(SC_NOT_FOUND);
            } catch (EOFException e) {
                log.info("Requested range {} of clip {} is beyond clip. Redirecting client to original url: {}", byteRange, clip.getId(), clip.getBestUrl());
                log.debug("e");
                response.sendError(SC_REQUESTED_RANGE_NOT_SATISFIABLE);
            } catch (UpstreamReadFailedException e) {
                log.info("Upstream server failed for clip {}[{}]. Redirecting client to original url: {}", clip.getId(), byteRange, clip.getBestUrl());
                log.debug(e);
                response.sendRedirect(clip.getBestUrl());
            } catch (TooManyConcurrentConnectionsException e) {
                log.info("Can't proxy clip {}[{}], because there are too many concurrent connections open. Redirecting client to original url: {}", clip.getId(), byteRange, clip.getBestUrl());
                response.sendRedirect(clip.getBestUrl());
            } catch (ContentTypeUncachableException e) {
                log.info("Clip {}[{}] has content type {}, which can't be cached. Redirecting client to original url: {}", clip.getId(), byteRange, e.getContentType(), clip.getBestUrl());
                response.sendRedirect(clip.getBestUrl());
            } catch (CacheSizeExhaustedException e) {
                log.info("Cache size exhausted when requesting clip {}[{}]. Redirecting client to original url: {}", clip.getId(), byteRange, clip.getBestUrl());
                log.debug(e);
                response.sendRedirect(clip.getBestUrl());
            }
        } else {
            log.info("Requested clipId {} wasn't found in DB.", clipId);
            response.sendError(SC_NOT_FOUND);
        }
    }

    private String extractClipId(HttpServletRequest request) {
        val pathInContextString = request.getPathInfo();
        val pathInContext = pathInContextString.split("/");
        if (pathInContext.length == 0) {
            throw new RuntimeException("cant extract clip from URL " + pathInContextString);
        }
        val clipIdString = pathInContext[pathInContext.length - 1];
        val clipId = new String(Base64.getDecoder().decode(clipIdString), StandardCharsets.UTF_8);
        log.debug(
            "Loading clip for {} request: clip {}, {}",
            request::getMethod,
            clipId::toString,
            () -> String.join(
                ",",
                "H:" + request.getServerName(),
                "P:" + pathInContextString,
                headerStrings(request)));
        return clipId;
    }

    private String headerStrings(HttpServletRequest request) {
        return StreamSupport.stream(((Iterable<String>) () -> request.getHeaderNames().asIterator()).spliterator(), false)
            .map(h -> h + ": " + request.getHeader(h))
            .collect(Collectors.joining(","));
    }

    private String headerStrings(HttpServletResponse response) {
        return response.getHeaderNames().stream()
            .map(h -> h + ": " + response.getHeader(h))
            .collect(Collectors.joining(","));
    }

    private void copyBytes(InputStream from, HttpServletResponse to) {
        try (val toStream = to.getOutputStream()) {
            IOUtils.copy(from, toStream);
        } catch (final IOException e) {
            log.debug("Client closed connection. Aborting.");
        }
    }
}
