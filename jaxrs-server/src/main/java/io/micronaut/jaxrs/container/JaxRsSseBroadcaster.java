/*
 * Copyright 2017-2026 original authors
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
package io.micronaut.jaxrs.container;

import io.micronaut.core.annotation.Internal;
import jakarta.ws.rs.sse.OutboundSseEvent;
import jakarta.ws.rs.sse.SseBroadcaster;
import jakarta.ws.rs.sse.SseEventSink;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Sends an event to the sinks registered with it (JAX-RS 9.5).
 *
 * @author Denis Stepanov
 * @since 5.2.0
 */
@Internal
final class JaxRsSseBroadcaster implements SseBroadcaster {

    private static final Logger LOG = LoggerFactory.getLogger(JaxRsSseBroadcaster.class);

    private final List<SseEventSink> sinks = new CopyOnWriteArrayList<>();
    private final List<BiConsumer<SseEventSink, Throwable>> onError = new CopyOnWriteArrayList<>();
    private final List<Consumer<SseEventSink>> onClose = new CopyOnWriteArrayList<>();
    // removes the close callback a registered sink holds, released when the broadcaster closes
    private final Map<SseEventSink, Runnable> registrations = new ConcurrentHashMap<>();
    private volatile boolean closed;

    @Override
    public void onError(BiConsumer<SseEventSink, Throwable> onError) {
        checkOpen();
        this.onError.add(onError);
    }

    @Override
    public void onClose(Consumer<SseEventSink> onClose) {
        checkOpen();
        this.onClose.add(onClose);
    }

    @Override
    public void register(SseEventSink sink) {
        // atomic to close: a sink is not added after close took the sinks to close
        synchronized (this) {
            if (closed) {
                throw new IllegalStateException("The broadcaster is closed");
            }
            if (sinks.contains(sink)) {
                // registered already: it receives each event once
                return;
            }
            sinks.add(sink);
        }
        if (sink instanceof JaxRsSseEventSink eventSink) {
            // the client disconnected, or the application closed the sink
            Runnable registration = eventSink.onClose(() -> closed(sink));
            boolean stale;
            synchronized (this) {
                // closed while the callback was added, e.g. a sink closed already: not kept
                stale = closed || !sinks.contains(sink);
                if (!stale) {
                    registrations.put(sink, registration);
                }
            }
            if (stale) {
                registration.run();
            }
        }
    }

    @Override
    public CompletionStage<?> broadcast(OutboundSseEvent event) {
        if (closed) {
            throw new IllegalStateException("The broadcaster is closed");
        }
        CompletableFuture<?>[] sent = sinks.stream().map(sink -> {
            if (sink.isClosed()) {
                closed(sink);
                return CompletableFuture.completedFuture(null);
            }
            CompletionStage<?> stage;
            try {
                stage = sink.send(event);
            } catch (RuntimeException e) {
                // e.g. closed since: reported like a failed send, the other sinks still get the event
                stage = CompletableFuture.failedFuture(e);
            }
            return stage.toCompletableFuture().whenComplete((result, failure) -> {
                if (failure != null) {
                    for (BiConsumer<SseEventSink, Throwable> callback : onError) {
                        try {
                            callback.accept(sink, failure);
                        } catch (RuntimeException e) {
                            // a failing callback does not skip the other callbacks
                            LOG.warn("An SSE broadcaster error callback failed", e);
                        }
                    }
                }
            });
        }).toArray(CompletableFuture[]::new);
        return CompletableFuture.allOf(sent);
    }

    @Override
    public void close() {
        close(true);
    }

    @Override
    public void close(boolean cascading) {
        List<SseEventSink> registered;
        synchronized (this) {
            if (closed) {
                // closed again, e.g. by a close callback: ignored (JAX-RS, SseBroadcaster#close)
                return;
            }
            closed = true;
            registered = List.copyOf(sinks);
        }
        for (SseEventSink sink : registered) {
            Runnable registration = registrations.remove(sink);
            if (registration != null) {
                // a sink outliving the broadcaster does not keep it
                registration.run();
            }
            if (!cascading) {
                // the sink stays open: it is not closed (JAX-RS, SseBroadcaster#onClose)
                synchronized (this) {
                    sinks.remove(sink);
                }
                continue;
            }
            try {
                sink.close();
            } catch (IOException e) {
                for (BiConsumer<SseEventSink, Throwable> callback : onError) {
                    try {
                        callback.accept(sink, e);
                    } catch (RuntimeException failure) {
                        LOG.warn("An SSE broadcaster error callback failed", failure);
                    }
                }
            }
            closed(sink);
        }
    }

    /**
     * Once closed, the methods other than close fail (JAX-RS, SseBroadcaster#close).
     */
    private void checkOpen() {
        if (closed) {
            throw new IllegalStateException("The broadcaster is closed");
        }
    }

    /**
     * @return The number of sinks holding a close callback of this broadcaster
     */
    int registrations() {
        return registrations.size();
    }

    private void closed(SseEventSink sink) {
        boolean removed;
        synchronized (this) {
            registrations.remove(sink);
            removed = sinks.remove(sink);
        }
        if (removed) {
            for (Consumer<SseEventSink> callback : onClose) {
                try {
                    callback.accept(sink);
                } catch (RuntimeException e) {
                    // a failing callback neither skips the other callbacks nor keeps the other sinks open
                    LOG.warn("An SSE broadcaster close callback failed", e);
                }
            }
        }
    }
}
