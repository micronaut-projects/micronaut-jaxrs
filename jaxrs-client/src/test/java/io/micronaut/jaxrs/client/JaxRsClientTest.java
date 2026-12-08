package io.micronaut.jaxrs.client;

import io.micronaut.context.annotation.Property;
import io.micronaut.runtime.server.EmbeddedServer;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientRequestFilter;
import jakarta.ws.rs.client.ClientResponseFilter;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.client.InvocationCallback;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.Feature;
import jakarta.ws.rs.core.FeatureContext;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.MessageBodyWriter;
import jakarta.ws.rs.ext.ReaderInterceptor;
import jakarta.ws.rs.ext.ReaderInterceptorContext;
import jakarta.ws.rs.ext.WriterInterceptor;
import jakarta.ws.rs.ext.WriterInterceptorContext;
import jakarta.ws.rs.sse.InboundSseEvent;
import jakarta.ws.rs.sse.SseEventSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Property(name = "spec.name", value = "JaxRsClient")
@MicronautTest
class JaxRsClientTest {

    @Inject
    EmbeddedServer server;

    Client client;

    @BeforeEach
    void setUp() {
        client = ClientBuilder.newClient();
    }

    @AfterEach
    void tearDown() {
        client.close();
    }

    private WebTarget target(String path) {
        return client.target(server.getURI()).path("client").path(path);
    }

    @Test
    void interceptorContextsShareTheRequestProperties() {
        String result = target("echo")
            .register((ClientRequestFilter) requestContext -> requestContext.setProperty("filter", "filter"))
            .register(new WriterInterceptor() {
                @Override
                public void aroundWriteTo(WriterInterceptorContext context) throws IOException {
                    context.setEntity(context.getEntity() + "|" + context.getProperty("filter"));
                    context.setProperty("writer", "writer");
                    context.proceed();
                }
            })
            .register(new ReaderInterceptor() {
                @Override
                public Object aroundReadFrom(ReaderInterceptorContext context) throws IOException {
                    return context.proceed() + "|" + context.getProperty("filter") + "|" + context.getProperty("writer");
                }
            })
            .request()
            .post(Entity.text("body"), String.class);
        assertEquals("text/plain|body|filter|filter|writer", result);
    }

    @Test
    void theEncodingOfTheEntityVariantIsAHeader() {
        String encoding = target("echo")
            .register((ClientRequestFilter) requestContext -> requestContext.abortWith(
                Response.ok(String.valueOf(requestContext.getHeaderString(HttpHeaders.CONTENT_ENCODING))).build()))
            .request()
            .post(Entity.entity("body", new jakarta.ws.rs.core.Variant(MediaType.TEXT_PLAIN_TYPE, (String) null, "gzip")), String.class);
        assertEquals("gzip", encoding);
    }

    @Test
    void aFailingReaderOfEventDataIsAProcessingException() {
        WebTarget target = target("events").register(new MessageBodyReader<String>() {
            @Override
            public boolean isReadable(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType) {
                return type == String.class;
            }

            @Override
            public String readFrom(Class<String> type, Type genericType, Annotation[] annotations, MediaType mediaType,
                                   MultivaluedMap<String, String> httpHeaders, InputStream entityStream) throws IOException {
                throw new IOException("broken");
            }
        });
        var event = new JaxRsInboundSseEvent(null, null, null, InboundSseEvent.RECONNECT_NOT_SET, "data",
            ((JaxRsWebTarget) target).getConfiguration());
        ProcessingException e = assertThrows(ProcessingException.class, () -> event.readData(String.class));
        assertInstanceOf(IOException.class, e.getCause());
    }

    @Test
    void theWriterOfTheClosestTypeWritesTheEntity() {
        // the String writer is closer to a String than a writer of any object (JAX-RS 4.2.2)
        String result = target("echo").register(new MessageBodyWriter<Object>() {
            @Override
            public boolean isWriteable(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType) {
                return true;
            }

            @Override
            public void writeTo(Object o, Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType,
                                MultivaluedMap<String, Object> httpHeaders, OutputStream entityStream) throws IOException {
                entityStream.write("OBJECT".getBytes(StandardCharsets.UTF_8));
            }
        }).request().post(Entity.text("hello"), String.class);
        assertEquals("text/plain|hello", result);
    }

    @Test
    void aTargetDoesNotFollowItsUriBuilder() {
        jakarta.ws.rs.core.UriBuilder builder = jakarta.ws.rs.core.UriBuilder.fromUri("http://localhost/first");
        WebTarget first = client.target(builder);
        builder.path("second");
        assertEquals("http://localhost/first", first.getUri().toString());
    }

    @Test
    void relativeLinksAreResolvedAgainstTheRequestUri() {
        Response response = target("links").request().get();
        assertEquals(target("first").getUri(), response.getLink("first").getUri());
        assertEquals(URI.create("http://other/last"), response.getLink("last").getUri());
    }

    @Test
    void registeredFeatureIsConfigured() {
        WebTarget target = target("header/X-Feature").register(HeaderFeature.class);

        assertTrue(target.getConfiguration().isEnabled(HeaderFeature.class));
        assertTrue(target.getConfiguration().isRegistered(HeaderFilter.class));
        assertEquals("feature", target.request().get(String.class));
    }

    @Test
    void featureThatDeclinesIsNotEnabled() {
        DecliningFeature feature = new DecliningFeature();
        WebTarget target = target("hello").register(feature);

        assertTrue(feature.configured);
        assertFalse(target.getConfiguration().isEnabled(feature));
        assertFalse(target.getConfiguration().isEnabled(DecliningFeature.class));
    }

    @Test
    void requestFiltersRunBeforeTheEntityIsWritten() {
        AtomicReference<Object> seen = new AtomicReference<>();
        String echoed = target("echo")
            .register(ItemWriter.class)
            .register((ClientRequestFilter) context -> {
                seen.set(context.getEntity());
                // a new entity and media type, which select the writer
                context.setEntity(new Item("replaced"), new Annotation[0], MediaType.valueOf("text/x-item"));
            })
            .request()
            .post(Entity.entity(new Item("original"), MediaType.TEXT_PLAIN_TYPE), String.class);

        assertEquals(new Item("original"), seen.get());
        assertEquals("text/x-item|item:replaced@text/x-item", echoed);
    }

    @Test
    void filterChangesTheContentTypeTheWriterSees() {
        String echoed = target("echo")
            .register(ItemWriter.class)
            .register((ClientRequestFilter) context -> context.getHeaders().putSingle(HttpHeaders.CONTENT_TYPE, "text/x-other"))
            .request()
            .post(Entity.entity(new Item("a"), MediaType.TEXT_PLAIN_TYPE), String.class);

        assertEquals("text/x-other|item:a@text/x-other", echoed);
    }

    @Test
    void nullEntities() {
        assertEquals("text/plain|", target("echo").request().post(Entity.entity(null, MediaType.TEXT_PLAIN_TYPE), String.class));

        AtomicReference<Boolean> hasEntity = new AtomicReference<>();
        String echoed = target("echo")
            .register((ClientRequestFilter) context -> {
                context.setEntity(null);
                hasEntity.set(context.hasEntity());
            })
            .request()
            .post(Entity.text("body"), String.class);
        assertFalse(hasEntity.get());
        assertEquals("text/plain|", echoed);

        echoed = target("echo")
            .register((ClientRequestFilter) context -> context.setEntity(null, null, null))
            .request()
            .post(Entity.text("body"), String.class);
        assertEquals("text/plain|", echoed);
    }

    @Test
    void responseFiltersRunForErrorResponsesOfTypedInvocations() {
        AtomicInteger filtered = new AtomicInteger();
        NotFoundException e = assertThrows(NotFoundException.class, () -> target("missing")
            .register(ErrorReader.class)
            .register((ClientResponseFilter) (request, response) -> filtered.incrementAndGet())
            .request()
            .get(String.class));

        assertEquals(1, filtered.get());
        assertEquals(new Error("the error"), e.getResponse().readEntity(Error.class));
    }

    @Test
    void entityOfAnErrorResponseIsItsStream() throws IOException {
        NotFoundException e = assertThrows(NotFoundException.class, () -> target("missing").request().get(String.class));

        Object entity = e.getResponse().getEntity();
        assertInstanceOf(InputStream.class, entity);
        assertEquals("the error", new String(((InputStream) entity).readAllBytes(), StandardCharsets.UTF_8));
    }

    @Test
    void responseOfAnErrorStatusHasItsEntity() {
        try (Response response = target("missing").request().get()) {
            assertEquals(404, response.getStatus());
            assertTrue(response.hasEntity());
            assertEquals("the error", response.readEntity(String.class));
        }
    }

    @Test
    void responseFilterChangesTheStatusOfATypedInvocation() {
        String body = target("missing")
            .register((ClientResponseFilter) (request, response) -> response.setStatus(200))
            .request()
            .get(String.class);

        assertEquals("the error", body);
    }

    @Test
    void customMethod() {
        assertEquals("PURGE", target("method").request().method("PURGE", String.class));
        assertEquals("PURGE", target("method").request().build("PURGE").invoke(String.class));
    }

    @Test
    void requestPropertiesReachTheFilters() {
        ClientRequestFilter filter = context -> context.getHeaders().putSingle("X-Property", String.valueOf(context.getProperty("name")));
        WebTarget target = target("header/X-Property").register(filter);

        assertEquals("builder", target.request().property("name", "builder").get(String.class));
        assertEquals("invocation", target.request().buildGet().property("name", "invocation").invoke(String.class));
        assertEquals("null", target.request().property("name", "removed").property("name", null).get(String.class));
        assertNull(target.getConfiguration().getProperty("name"));
    }

    @Test
    void callbackFailsWithTheExceptionOfTheStatus() throws Exception {
        CompletableFuture<Throwable> failure = new CompletableFuture<>();
        target("missing").request().async().get(new InvocationCallback<String>() {
            @Override
            public void completed(String response) {
                failure.complete(null);
            }

            @Override
            public void failed(Throwable throwable) {
                failure.complete(throwable);
            }
        });

        assertInstanceOf(NotFoundException.class, failure.get(10, TimeUnit.SECONDS));

        Throwable stageFailure = target("missing").request().rx().get(String.class)
            .handle((value, throwable) -> throwable)
            .toCompletableFuture()
            .get(10, TimeUnit.SECONDS);
        assertInstanceOf(NotFoundException.class, stageFailure);
    }

    @Test
    void callbacksRunOnTheExecutorService() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, "jaxrs-test-executor"));
        Client executorClient = ClientBuilder.newBuilder().executorService(executor).build();
        try {
            WebTarget target = executorClient.target(server.getURI()).path("client").path("hello");
            CompletableFuture<String> result = new CompletableFuture<>();
            target.request().async().get(new InvocationCallback<String>() {
                @Override
                public void completed(String response) {
                    // a nested synchronous invocation does not deadlock
                    result.complete(Thread.currentThread().getName() + ":" + response + ":" + target.request().get(String.class));
                }

                @Override
                public void failed(Throwable throwable) {
                    result.completeExceptionally(throwable);
                }
            });

            assertEquals("jaxrs-test-executor:hello:hello", result.get(10, TimeUnit.SECONDS));
            assertEquals("jaxrs-test-executor", target.request().rx().get(String.class)
                .thenApply(value -> Thread.currentThread().getName())
                .toCompletableFuture()
                .get(10, TimeUnit.SECONDS));
        } finally {
            executorClient.close();
            executor.shutdownNow();
        }
    }

    @Test
    void zeroReadTimeoutIsInfinite() {
        Client timeoutClient = ClientBuilder.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build();
        try {
            assertEquals("slow", timeoutClient.target(server.getURI()).path("client").path("slow").request().get(String.class));
        } finally {
            timeoutClient.close();
        }
    }

    @Test
    void negativeTimeoutsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> ClientBuilder.newBuilder().readTimeout(-1, TimeUnit.SECONDS));
        assertThrows(IllegalArgumentException.class, () -> ClientBuilder.newBuilder().connectTimeout(-1, TimeUnit.SECONDS));
    }

    @Test
    void invocationCancelledBeforeItRunsIsNotSent() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Client executorClient = ClientBuilder.newBuilder().executorService(executor).build();
        try {
            CountDownLatch release = new CountDownLatch(1);
            // the only thread of the executor is busy
            executor.execute(() -> {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            int before = ClientTestController.POSTED.get();
            var future = executorClient.target(server.getURI()).path("client").path("posted").request()
                .async().post(Entity.text("x"));
            assertTrue(future.cancel(true));
            release.countDown();
            // a later invocation on the same executor is sent: the cancelled one would be before it
            executorClient.target(server.getURI()).path("client").path("posted").request()
                .async().post(Entity.text("y")).get(10, TimeUnit.SECONDS);
            assertEquals(before + 1, ClientTestController.POSTED.get());
        } finally {
            executorClient.close();
            executor.shutdownNow();
        }
    }

    @Test
    void invocationCancelledAfterItWasSentIsNotCompleted() throws Exception {
        AtomicReference<String> called = new AtomicReference<>();
        Future<String> future = target("held").request().async().get(new InvocationCallback<String>() {
            @Override
            public void completed(String response) {
                called.set("completed");
            }

            @Override
            public void failed(Throwable throwable) {
                called.set("failed " + throwable);
            }
        });
        assertTrue(ClientTestController.HELD.tryAcquire(10, TimeUnit.SECONDS));
        assertTrue(future.cancel(true));
        assertThrows(CancellationException.class, future::get);
        assertNull(called.get());
        // the client is still usable
        assertEquals("hello", target("hello").request().get(String.class));
    }

    @Test
    void cancellingWhileTheFirstChunkIsAwaitedReleasesTheBody() throws Exception {
        // a server that sends the headers of a response of an unknown length, then no chunk, and
        // tells when the client closes the connection
        try (ServerSocket serverSocket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            CountDownLatch headersSent = new CountDownLatch(1);
            CountDownLatch released = new CountDownLatch(1);
            Thread serverThread = new Thread(() -> {
                try (Socket socket = serverSocket.accept()) {
                    InputStream in = socket.getInputStream();
                    // the request, up to the end of its headers
                    int matched = 0;
                    byte[] end = {'\r', '\n', '\r', '\n'};
                    while (matched < end.length) {
                        int b = in.read();
                        if (b < 0) {
                            return;
                        }
                        matched = b == end[matched] ? matched + 1 : (b == end[0] ? 1 : 0);
                    }
                    OutputStream out = socket.getOutputStream();
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nTransfer-Encoding: chunked\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    headersSent.countDown();
                    // blocks until the client closes the connection
                    while (in.read() >= 0) {
                        // the client sends nothing more
                    }
                    released.countDown();
                } catch (IOException e) {
                    released.countDown();
                }
            }, "held-body-server");
            serverThread.setDaemon(true);
            serverThread.start();
            Future<Response> future = client.target("http://127.0.0.1:" + serverSocket.getLocalPort() + "/held-body")
                .request().async().get();
            assertTrue(headersSent.await(10, TimeUnit.SECONDS));
            // the headers arrive, and the first chunk is awaited
            Thread.sleep(500);
            assertFalse(future.isDone());
            assertTrue(future.cancel(true));
            // the body is released before any chunk arrives: the connection is closed
            assertTrue(released.await(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void cancelledInvocationWhoseResponseTaskIsRejectedCallsNoCallback() throws Exception {
        // an executor that runs the first task, the sending, and rejects the next ones
        ExecutorService delegate = Executors.newSingleThreadExecutor();
        AtomicInteger submitted = new AtomicInteger();
        Executor firstOnly = task -> {
            if (submitted.incrementAndGet() > 1) {
                throw new RejectedExecutionException("rejected");
            }
            delegate.execute(task);
        };
        ExecutorService executor = new java.util.concurrent.AbstractExecutorService() {
            @Override
            public void execute(Runnable command) {
                firstOnly.execute(command);
            }

            @Override
            public void shutdown() {
                delegate.shutdown();
            }

            @Override
            public List<Runnable> shutdownNow() {
                return delegate.shutdownNow();
            }

            @Override
            public boolean isShutdown() {
                return delegate.isShutdown();
            }

            @Override
            public boolean isTerminated() {
                return delegate.isTerminated();
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
                return delegate.awaitTermination(timeout, unit);
            }
        };
        Client executorClient = ClientBuilder.newBuilder().executorService(executor).build();
        try {
            AtomicReference<String> called = new AtomicReference<>();
            Future<String> future = executorClient.target(server.getURI()).path("client").path("held").request()
                .async().get(new InvocationCallback<String>() {
                    @Override
                    public void completed(String response) {
                        called.set("completed");
                    }

                    @Override
                    public void failed(Throwable throwable) {
                        called.set("failed " + throwable);
                    }
                });
            assertTrue(ClientTestController.HELD.tryAcquire(10, TimeUnit.SECONDS));
            assertTrue(future.cancel(true));
            // the cancelled exchange schedules its response task, which the executor rejects
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (submitted.get() < 2 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertTrue(submitted.get() >= 2);
            assertNull(called.get());
        } finally {
            executorClient.close();
            delegate.shutdownNow();
        }
    }

    @Test
    void invocationWhoseCallbackIsRunningCannotBeCancelled() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<String> future = target("hello").request().async().get(new InvocationCallback<String>() {
            @Override
            public void completed(String response) {
                entered.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            @Override
            public void failed(Throwable throwable) {
                entered.countDown();
            }
        });
        assertTrue(entered.await(10, TimeUnit.SECONDS));
        // the result is being delivered: it is no longer cancelled
        assertFalse(future.cancel(false));
        release.countDown();
        assertEquals("hello", future.get(10, TimeUnit.SECONDS));
    }

    @Test
    void invocationOnAShutDownExecutorFails() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        executor.shutdown();
        Client executorClient = ClientBuilder.newBuilder().executorService(executor).build();
        try {
            CompletableFuture<Throwable> callbackFailure = new CompletableFuture<>();
            Future<String> future = executorClient.target(server.getURI()).path("client").path("hello").request()
                .async().get(new InvocationCallback<String>() {
                    @Override
                    public void completed(String response) {
                        callbackFailure.complete(null);
                    }

                    @Override
                    public void failed(Throwable throwable) {
                        callbackFailure.complete(throwable);
                    }
                });
            ExecutionException failure = assertThrows(ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS));
            assertInstanceOf(ProcessingException.class, failure.getCause());
            assertInstanceOf(RejectedExecutionException.class, failure.getCause().getCause());
            assertSame(failure.getCause(), callbackFailure.get(10, TimeUnit.SECONDS));
        } finally {
            executorClient.close();
        }
    }

    @Test
    void eventSourceRunsTheResponseFilters() throws Exception {
        AtomicInteger filtered = new AtomicInteger();
        WebTarget target = target("events")
            .register((ClientRequestFilter) context -> context.getHeaders().putSingle("Authorization", "Bearer token"))
            .register((ClientResponseFilter) (request, response) -> filtered.incrementAndGet());
        CountDownLatch received = new CountDownLatch(1);
        try (SseEventSource source = SseEventSource.target(target).build()) {
            source.register(event -> received.countDown());
            source.open();
            assertTrue(received.await(10, TimeUnit.SECONDS));
        }
        assertEquals(1, filtered.get());
    }

    @Test
    void derivedTargetsHaveTheirOwnConfiguration() {
        WebTarget parent = target("header/X-Filter");
        WebTarget child = parent.path("child");
        WebTarget sibling = parent.queryParam("q", "v");
        ClientRequestFilter filter = context -> context.getHeaders().putSingle("X-Filter", "child");

        child.register(filter);

        assertTrue(child.getConfiguration().isRegistered(filter));
        assertFalse(parent.getConfiguration().isRegistered(filter));
        assertFalse(sibling.getConfiguration().isRegistered(filter));
        assertEquals("none", parent.request().get(String.class));
        // a target derived after the registration inherits it
        assertTrue(child.path("grandchild").getConfiguration().isRegistered(filter));
    }

    @Test
    void classComponentIsInstantiatedOnce() {
        CountingFilter.INSTANCES.set(0);
        CountingFilter.FILTERED.set(0);
        WebTarget target = target("hello").register(CountingFilter.class);

        for (int i = 0; i < 3; i++) {
            assertEquals("hello", target.request().get(String.class));
        }
        assertEquals("hello", target.path("").request().get(String.class));

        assertEquals(1, CountingFilter.INSTANCES.get());
        assertEquals(4, CountingFilter.FILTERED.get());
    }

    @Test
    void eventSourceRunsTheRequestFilters() throws Exception {
        WebTarget target = target("events")
            .register((ClientRequestFilter) context -> context.getHeaders().putSingle("Authorization", "Bearer token"));
        var recorder = new SseRecorder(2);
        try (SseEventSource source = SseEventSource.target(target).build()) {
            recorder.register(source);
            source.open();
            recorder.await();
        }
        assertEquals(List.of("one", "two"), recorder.events.subList(0, 2));
        assertTrue(recorder.errors.isEmpty(), recorder.errors::toString);
    }

    @Test
    void eventSourceUsesTheConfigurationOfTheClient() throws Exception {
        // without the filter, the server refuses the request
        CompletableFuture<Throwable> error = new CompletableFuture<>();
        try (SseEventSource source = SseEventSource.target(target("events")).build()) {
            source.register((InboundSseEvent event) -> error.complete(null), error::complete);
            source.open();
            assertTrue(error.get(10, TimeUnit.SECONDS).getMessage().contains("Unauthorized"));
        }
    }

    public record Item(String name) {
    }

    public record Error(String message) {
    }

    public static final class ItemWriter implements MessageBodyWriter<Item> {

        @Override
        public boolean isWriteable(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType) {
            return type == Item.class;
        }

        @Override
        public void writeTo(Item item, Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType,
                            MultivaluedMap<String, Object> httpHeaders, OutputStream entityStream) throws java.io.IOException {
            entityStream.write(("item:" + item.name() + "@" + mediaType).getBytes(StandardCharsets.UTF_8));
        }
    }

    public static final class ErrorReader implements MessageBodyReader<Error> {

        @Override
        public boolean isReadable(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType) {
            return type == Error.class;
        }

        @Override
        public Error readFrom(Class<Error> type, Type genericType, Annotation[] annotations, MediaType mediaType,
                              MultivaluedMap<String, String> httpHeaders, InputStream entityStream) throws java.io.IOException {
            return new Error(new String(entityStream.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    public static final class HeaderFilter implements ClientRequestFilter {
        @Override
        public void filter(ClientRequestContext requestContext) {
            requestContext.getHeaders().putSingle("X-Feature", "feature");
        }
    }

    public static final class HeaderFeature implements Feature {
        @Override
        public boolean configure(FeatureContext context) {
            context.register(HeaderFilter.class);
            return true;
        }
    }

    public static final class DecliningFeature implements Feature {
        volatile boolean configured;

        @Override
        public boolean configure(FeatureContext context) {
            configured = true;
            return false;
        }
    }

    public static final class CountingFilter implements ClientRequestFilter {
        static final AtomicInteger INSTANCES = new AtomicInteger();
        static final AtomicInteger FILTERED = new AtomicInteger();

        public CountingFilter() {
            INSTANCES.incrementAndGet();
        }

        @Override
        public void filter(ClientRequestContext requestContext) {
            FILTERED.incrementAndGet();
        }
    }
}
