/*
 * Copyright 2017-2024 original authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.micronaut.jaxrs.client;

import io.micronaut.core.annotation.Internal;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.netty.DefaultHttpClient;
import jakarta.ws.rs.client.Client;
import org.jspecify.annotations.Nullable;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.core.Link;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.sse.SseEventSource;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLContext;
import java.net.URI;
import java.util.Objects;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ForkJoinPool;

/**
 * The implementation of {@link Client}.
 *
 * @author Denis Stepanov
 * @since 4.6
 */
@Internal
public final class JaxRsClient implements Client, JaxRsConfigurable<Client> {

    private final DefaultHttpClient httpClient;
    private final JaxRsConfiguration config;
    private final @Nullable ExecutorService executorService;
    private final @Nullable ScheduledExecutorService scheduledExecutorService;
    private final SSLContext sslContext;
    private final @Nullable HostnameVerifier hostnameVerifier;
    // the event sources opened from the targets of this client, closed with it
    private final Set<SseEventSource> eventSources = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;
    // set by the first close only: closing again has no effect, also concurrently
    private final AtomicBoolean closing = new AtomicBoolean();

    /**
     * @param httpClient       The HTTP client
     * @param config           The configuration
     * @param executorService  The executor service of the builder
     * @param scheduledExecutorService The scheduled executor service of the builder
     * @param sslContext       The SSL context the client connects with
     * @param hostnameVerifier The host name verifier of the builder
     */
    JaxRsClient(DefaultHttpClient httpClient,
                JaxRsConfiguration config,
                @Nullable ExecutorService executorService,
                @Nullable ScheduledExecutorService scheduledExecutorService,
                SSLContext sslContext,
                @Nullable HostnameVerifier hostnameVerifier) {
        this.httpClient = httpClient;
        this.config = config;
        this.executorService = executorService;
        this.scheduledExecutorService = scheduledExecutorService;
        this.sslContext = sslContext;
        this.hostnameVerifier = hostnameVerifier;
    }

    /**
     * @return The executor service of the asynchronous and reactive invocations, the one of the
     * client builder, else a default one
     */
    ExecutorService getExecutorService() {
        return executorService != null ? executorService : ForkJoinPool.commonPool();
    }

    /**
     * @return The scheduled executor service of the builder, which schedules e.g. the reconnects of
     * an event source, {@code null} for the default one
     */
    @Nullable ScheduledExecutorService getScheduledExecutorService() {
        return scheduledExecutorService;
    }

    public HttpClient getHttpClient() {
        return httpClient;
    }

    /**
     * @return The HTTP client, e.g. to receive a body as it arrives
     */
    DefaultHttpClient httpClient() {
        return httpClient;
    }

    @Override
    public Client self() {
        return this;
    }

    @Override
    public void close() {
        // closing again has no effect
        if (closing.compareAndSet(false, true)) {
            // the event sources first, while the client is open: they receive their events
            // through the HTTP client, and a reconnection running meanwhile stops once its source
            // is closed rather than failing on the closed client
            closeEventSources();
            closed = true;
            // the ones opened meanwhile, see #opened
            closeEventSources();
            httpClient.close();
        }
    }

    private void closeEventSources() {
        // a weakly consistent iterator of a concurrent set: removing through it is safe
        for (Iterator<SseEventSource> iterator = eventSources.iterator(); iterator.hasNext(); ) {
            SseEventSource source = iterator.next();
            iterator.remove();
            source.close();
        }
    }

    /**
     * @return Whether an event source of a target of this client is open: closing the client
     * would close it and the connection it receives its events on
     */
    boolean hasOpenEventSources() {
        return !eventSources.isEmpty();
    }

    /**
     * Track an open event source of a target of this client: closing the client closes it.
     *
     * @param source The event source
     */
    void opened(SseEventSource source) {
        eventSources.add(source);
        if (closed && eventSources.remove(source)) {
            // closed meanwhile
            source.close();
        }
    }

    /**
     * @param source An event source that is closed
     */
    void closed(SseEventSource source) {
        eventSources.remove(source);
    }

    /**
     * Fail when the client is closed: its methods and the ones of its web targets cannot be used.
     */
    void checkOpen() {
        if (closed) {
            throw new IllegalStateException("The client is closed");
        }
    }

    @Override
    public JaxRsConfiguration getConfiguration() {
        checkOpen();
        return config;
    }

    @Override
    public JaxRsWebTarget target(String uri) {
        checkOpen();
        return target(UriBuilder.fromUri(Objects.requireNonNull(uri, "uri")));
    }

    @Override
    public JaxRsWebTarget target(URI uri) {
        checkOpen();
        return target(UriBuilder.fromUri(Objects.requireNonNull(uri, "uri")));
    }

    @Override
    public JaxRsWebTarget target(UriBuilder uriBuilder) {
        checkOpen();
        // a copy: a later change of the builder does not change the target (JAX-RS 5.3)
        return new JaxRsWebTarget(this, Objects.requireNonNull(uriBuilder, "uriBuilder").clone(), config.copy());
    }

    @Override
    public JaxRsWebTarget target(Link link) {
        checkOpen();
        return target(UriBuilder.fromLink(Objects.requireNonNull(link, "link")));
    }

    @Override
    public Invocation.Builder invocation(Link link) {
        checkOpen();
        Objects.requireNonNull(link, "link");
        Invocation.Builder request = target(UriBuilder.fromLink(link)).request();
        String type = link.getType();
        if (type != null) {
            request = request.accept(type.split(","));
        }
        return request;
    }

    @Override
    public SSLContext getSslContext() {
        checkOpen();
        return sslContext;
    }

    @Override
    @SuppressWarnings("NullAway") // no host name verifier means the default verification
    public HostnameVerifier getHostnameVerifier() {
        checkOpen();
        return hostnameVerifier;
    }
}
