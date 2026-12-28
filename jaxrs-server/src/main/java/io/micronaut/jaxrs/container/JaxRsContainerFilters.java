/*
 * Copyright 2017-2020 original authors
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

import io.micronaut.http.exceptions.BufferLengthExceededException;
import io.micronaut.http.exceptions.ContentLengthExceededException;
import io.micronaut.context.BeanContext;
import io.micronaut.context.BeanRegistration;
import io.micronaut.core.annotation.Internal;
import org.jspecify.annotations.Nullable;
import io.micronaut.core.type.Argument;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpMessage;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MutableHttpRequest;
import io.micronaut.http.MutableHttpResponse;
import io.micronaut.core.propagation.PropagatedContext;
import io.micronaut.http.ServerHttpRequest;
import io.micronaut.http.body.ByteBody;
import io.micronaut.http.body.CloseableAvailableByteBody;
import io.micronaut.http.context.ServerHttpRequestContext;
import io.micronaut.core.util.SupplierUtil;
import io.micronaut.inject.qualifiers.Qualifiers;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.jaxrs.common.JaxRsContainerMessageBodyHandlerRegistry;
import io.micronaut.jaxrs.common.JaxRsGenericEntity;
import io.micronaut.jaxrs.common.JaxRsUtils;
import io.micronaut.jaxrs.common.NameBindingPredicate;
import io.micronaut.jaxrs.runtime.ext.bind.HttpHeadersBinder;
import io.micronaut.jaxrs.runtime.ext.bind.UriInfoImpl;
import io.micronaut.web.router.RouteInfo;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.Response;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.util.Comparator;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.function.ToIntFunction;

/**
 * The container filters of JAX-RS (section 6): the pre-matching and post-matching request
 * filters, and the response filters, with the ones the dynamic features registered for a resource
 * method. Independent of how they are plugged into the request processing, see {@link JaxRsServerFilters} and {@link JaxRsRouteSupport#configure}.
 *
 * @author graemerocher
 * @author Denis Stepanov
 * @since 5.2.0
 */
@Internal
final class JaxRsContainerFilters {

    /**
     * The attribute of a request with the {@link JaxRsRouteSupport.UnwritableEntity} of its
     * response: unless a response filter repairs it, the response is not acceptable.
     */
    static final String UNWRITABLE_ENTITY = ContainerResponseFilter.class.getName() + ".unwritable";

    private static final String REQUEST_CONTEXT_KEY = ContainerRequestFilter.class.getName();

    private final ApplicationProvider applicationProvider;
    private final BeanContext beanContext;
    private final List<ContainerRequestFilter> preMatchingRequestFilters;
    private final List<BeanRegistration<ContainerRequestFilter>> requestFilters;
    private final List<BeanRegistration<ContainerResponseFilter>> containerResponseFilters;
    private final NameBindingPredicate nameBindingPredicate;
    private final JaxRsFeatures features;
    private final JaxRsEntityPreparation entityPreparation = new JaxRsEntityPreparation();
    // the executor of the filters, which can block, resolved when first used
    private final Supplier<@Nullable Executor> blockingExecutor;

    JaxRsContainerFilters(ApplicationProvider applicationProvider,
                 BeanContext beanContext,
                 NameBindingPredicate nameBindingPredicate,
                 JaxRsFeatures features,
                 JaxRsContainerMessageBodyHandlerRegistry registry) {
        this.applicationProvider = applicationProvider;
        this.beanContext = beanContext;
        this.features = features;
        this.blockingExecutor = SupplierUtil.memoized(() ->
            beanContext.findBean(ExecutorService.class, Qualifiers.byName(TaskExecutors.BLOCKING))
                .<Executor>map(e -> e)
                .orElse(null));
        // the filters the features register are beans too
        features.configure();
        // the ones registered with the application, like the other providers (JAX-RS 2.3)
        // for the contracts, with the priorities, a feature registered them with
        // only the registered ones are created
        List<BeanRegistration<ContainerRequestFilter>> requestFilters = new ArrayList<>(
            features.registered(ContainerRequestFilter.class));
        requestFilters.removeIf(br -> !registry.isRegistered(br.getBeanDefinition().getBeanType()));
        List<BeanRegistration<ContainerResponseFilter>> containerResponseFilters = new ArrayList<>(
            features.registered(ContainerResponseFilter.class));
        containerResponseFilters.removeIf(br -> !registry.isRegistered(br.getBeanDefinition().getBeanType()));
        this.nameBindingPredicate = nameBindingPredicate;
        Map<Boolean, List<BeanRegistration<ContainerRequestFilter>>> matching = requestFilters.stream().collect(Collectors.groupingBy(br -> br.getBeanDefinition().hasAnnotation(PreMatching.class)));
        List<BeanRegistration<ContainerRequestFilter>> preMatching = new ArrayList<>(matching.getOrDefault(true, List.of()));
        JaxRsUtils.sortRegistrationsByPriority(preMatching);
        this.preMatchingRequestFilters = preMatching.stream().map(BeanRegistration::getBean).toList();
        this.requestFilters = new ArrayList<>(matching.getOrDefault(false, List.of()));
        JaxRsUtils.sortRegistrationsByPriority(this.requestFilters);
        this.containerResponseFilters = containerResponseFilters;
        JaxRsUtils.sortRegistrationsByPriorityReversed(this.containerResponseFilters);
    }

    /**
     * The context of the filters of a request, with the security context and the JAX-RS request of
     * the request.
     */
    private JaxRsContainerRequestContext newContext(MutableHttpRequest<?> request, boolean preMatching) {
        JaxRsContainerRequestContext context = new JaxRsContainerRequestContext(request, applicationProvider, preMatching)
            .withSecurityContext(() -> beanContext.getBean(JaxRsContextSecurityContext.class).resolve(request));
        // the request of the context: with the method a pre-matching filter replaced
        JaxRsContextRequest contextRequest = new JaxRsContextRequest(context::currentRequest);
        return context.withRequest(() -> contextRequest);
    }

    /**
     * Add the negotiated fields to the {@code Vary} header of a response, unless it has them or
     * varies with everything ({@code *}).
     */
    private static void mergeVary(MutableHttpResponse<?> response, String vary) {
        List<String> existing = response.getHeaders().getAll(io.micronaut.http.HttpHeaders.VARY);
        Set<String> fields = new LinkedHashSet<>();
        for (String value : existing) {
            for (String field : value.split(",")) {
                if (!field.isBlank()) {
                    fields.add(field.trim());
                }
            }
        }
        if (fields.contains("*")) {
            return;
        }
        List<String> merged = new ArrayList<>(fields);
        for (String field : vary.split(",")) {
            String name = field.trim();
            if (fields.stream().noneMatch(name::equalsIgnoreCase)) {
                merged.add(name);
            }
        }
        if (merged.size() > fields.size()) {
            response.getHeaders().set(io.micronaut.http.HttpHeaders.VARY, String.join(", ", merged));
        }
    }

    /**
     * Run the response filters.
     *
     * @param routeInfo           The route of a resource method, {@code null} if no route matched
     * @param request             The request
     * @param mutableHttpResponse The response
     * @return The response
     * @throws IOException If a filter fails
     */
    MutableHttpResponse<?> filterResponse(@Nullable RouteInfo<?> routeInfo,
                                          HttpRequest<?> request,
                                          MutableHttpResponse<?> mutableHttpResponse) throws IOException {
        String vary = request.getAttribute(JaxRsContextRequest.VARY, String.class).orElse(null);
        if (vary != null) {
            // the headers Request#selectVariant negotiated with, beside the ones of the response
            mergeVary(mutableHttpResponse, vary);
        }
        JaxRsEntityPreparation.Prepared prepared = entityPreparation.prepare(routeInfo, request, mutableHttpResponse);
        mutableHttpResponse = prepared.response();
        Object body = prepared.body();
        Argument<?> bodyArgument = prepared.bodyArgument();
        Annotation[] entityAnnotations = prepared.entityAnnotations();
        ByteArrayOutputStream delegateEntityStream = null;
        OutputStream customEntityStream = null;
        JaxRsBoundProviders bound = features.bound(routeInfo);
        if (!containerResponseFilters.isEmpty() || !bound.components().responseFilters().isEmpty()) {
            JaxRsContainerRequestContext requestContext = request.getAttribute(REQUEST_CONTEXT_KEY, JaxRsContainerRequestContext.class)
                .orElseGet(() -> newContext(request.mutate(), false));
            requestContext.finished();
            JaxRsContainerResponseContext responseContext = new JaxRsContainerResponseContext(mutableHttpResponse, bodyArgument, entityAnnotations);
            // with the ones the dynamic features registered for the resource method, in the
            // reverse order of their priorities (JAX-RS 6.9)
            List<ContainerResponseFilter> filters = filters(bound, JaxRsBoundProviders.RESPONSE_FILTERS, containerResponseFilters,
                bound.components().responseFilters(), ContainerResponseFilter.class, true);
            for (ContainerResponseFilter responseFilter : filters) {
                responseFilter.filter(requestContext, responseContext);
            }
            bodyArgument = responseContext.getBodyArgument();
            body = responseContext.getEntity();
            delegateEntityStream = responseContext.getDelegateEntityStream();
            customEntityStream = responseContext.getCustomEntityStream();
        }
        JaxRsRouteSupport.UnwritableEntity unwritable = request.getAttribute(UNWRITABLE_ENTITY, JaxRsRouteSupport.UnwritableEntity.class).orElse(null);
        if (unwritable != null && unwritable.unwritable(body, bodyArgument, mutableHttpResponse.getContentType().orElse(null))) {
            // no filter repaired the entity no writer writes as an acceptable type (JAX-RS 3.8)
            throw JaxRsRouteSupport.UnwritableEntity.failure(unwritable.serverError());
        }
        if (unwritable != null && body != null) {
            unwritable.negotiate(request, mutableHttpResponse, bodyArgument);
        }
        if (body != null) {
            mutableHttpResponse.body(new JaxRsGenericEntity<>(
                body,
                (Argument<? super Object>) bodyArgument,
                delegateEntityStream,
                customEntityStream)
            );
        }
        return mutableHttpResponse;
    }

    /**
     * The filter beans bound to the resource method, merged with the filters the dynamic features
     * registered for it by priority.
     */
    private <F> List<F> filters(JaxRsBoundProviders chains, int kind, List<BeanRegistration<F>> beans, List<F> dynamic,
                                Class<F> contract, boolean reversed) {
        // built once for the resource method and its name bindings
        List<F> chain = chains.chain(kind, beans, () -> filters(beans, dynamic, f -> chains.components().priority(f, contract), reversed));
        // the builder never builds a null chain of filters
        return Objects.requireNonNull(chain);
    }

    /**
     * The filter beans bound to the resource method, merged with the filters the dynamic features
     * registered for it by priority.
     */
    private <F> List<F> filters(List<BeanRegistration<F>> beans, List<F> dynamic, ToIntFunction<F> dynamicPriority, boolean reversed) {
        List<BeanRegistration<F>> bound = beans.stream()
            .filter(br -> nameBindingPredicate.test(br.getBeanDefinition()))
            .toList();
        if (dynamic.isEmpty()) {
            return bound.stream().map(BeanRegistration::getBean).toList();
        }
        record Prioritized<F>(F filter, int priority) {
        }
        List<Prioritized<F>> all = new ArrayList<>();
        for (BeanRegistration<F> registration : bound) {
            all.add(new Prioritized<>(registration.getBean(), JaxRsUtils.getPriorityOrder(registration)));
        }
        for (F filter : dynamic) {
            all.add(new Prioritized<>(filter, dynamicPriority.applyAsInt(filter)));
        }
        Comparator<Prioritized<F>> comparator = Comparator.comparingInt(Prioritized::priority);
        all.sort(reversed ? comparator.reversed() : comparator);
        return all.stream().map(Prioritized::filter).toList();
    }

    /**
     * Whether response filters can filter the response of a route.
     *
     * @param routeInfo The route of a resource method, {@code null} if no route matched
     * @return Whether there are response filters
     */
    boolean filtersResponse(@Nullable RouteInfo<?> routeInfo) {
        return !containerResponseFilters.isEmpty() || !dynamicComponents(routeInfo).responseFilters().isEmpty();
    }

    /**
     * The filters and interceptors the dynamic features registered for the resource method of a
     * route.
     */
    private JaxRsFeatures.Components dynamicComponents(@Nullable RouteInfo<?> routeInfo) {
        return features.components(routeInfo);
    }

    /**
     * Run the pre-matching request filters, see {@link #withBufferedEntity}.
     *
     * @param request The request
     * @return The stage of the response a filter aborted with, the request with the method a
     * filter changed, or {@code null}
     */
    CompletionStage<@Nullable HttpMessage<?>> filterPreMatchingRequestAsync(MutableHttpRequest<?> request) {
        if (preMatchingRequestFilters.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        return withBufferedEntity(request, () -> filterPreMatchingRequest(request));
    }

    /**
     * Run the post-matching request filters of a resource method, see {@link #withBufferedEntity}.
     *
     * @param routeInfo The route of the resource method
     * @param request   The request
     * @return The stage of the response a filter aborted with, or {@code null}
     */
    CompletionStage<@Nullable HttpResponse<?>> filterRequestAsync(RouteInfo<?> routeInfo, MutableHttpRequest<?> request) {
        if (requestFilters.isEmpty() && dynamicComponents(routeInfo).requestFilters().isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        return withBufferedEntity(request, () -> filterRequest(routeInfo, request));
    }

    /**
     * Run request filters. The filters of a request the server received run on the blocking
     * executor, not on the event loop: a filter can block, e.g. on a database, or on the entity
     * it streams with {@link ContainerRequestContext#getEntityStream()}, a copy of the body read
     * only if a filter asks for it, see {@link JaxRsContainerRequestContext#getEntityStream()}.
     * Without a blocking executor the filters run where the request is, which may be the event
     * loop, so a copy of the entity is buffered before they run: it is then bounded by the
     * maximum buffer size of the server. The copy is split with {@code FASTEST} backpressure:
     * the resource method only reads its body once the filters ran, so demand of the copy alone
     * must pull the body, else a body larger than what the server reads ahead, or one sent after
     * {@code 100 Continue}, never completes. The original body keeps what a copy read, bounded
     * by the maximum buffer size of the server, also when the copy is streamed.
     */
    private <M> CompletionStage<@Nullable M> withBufferedEntity(MutableHttpRequest<?> request, Filtering<M> filtering) {
        if (!(request instanceof ServerHttpRequest<?> serverHttpRequest)) {
            return run(filtering);
        }
        Executor executor = blockingExecutor.get();
        // the filters see the request they filter as the current one, e.g. through the proxies of
        // @Context values
        PropagatedContext propagatedContext = PropagatedContext.getOrEmpty().plus(new ServerHttpRequestContext(request));
        if (executor != null) {
            // the entity is streamed if a filter reads it, see JaxRsContainerRequestContext#getEntityStream
            return CompletableFuture.supplyAsync(() -> {
                try (PropagatedContext.Scope ignore = propagatedContext.propagate()) {
                    return run(filtering);
                }
            }, executor).thenCompose(Function.identity());
        }
        if (request.getAttribute(JaxRsContainerRequestContext.BUFFERED_ENTITY).isPresent() || !hasEntity(serverHttpRequest)) {
            return run(filtering);
        }
        Function<CloseableAvailableByteBody, CompletionStage<@Nullable M>> filter = body -> {
            request.setAttribute(JaxRsContainerRequestContext.BUFFERED_ENTITY, body.toByteArray());
            // the filters run in the context of the request, also when the body completes later
            try (PropagatedContext.Scope ignore = propagatedContext.propagate()) {
                return run(filtering);
            }
        };
        return serverHttpRequest.byteBody().split(ByteBody.SplitBackpressureMode.FASTEST).buffer().thenCompose(filter);
    }

    /**
     * Whether a response filter can filter a response, of any route.
     *
     * @return Whether there are response filters, or dynamic features that may register some
     */
    boolean mayFilterResponses() {
        return !containerResponseFilters.isEmpty() || features.hasDynamicFeatures();
    }

    private static boolean hasEntity(ServerHttpRequest<?> request) {
        if (!request.getMethod().permitsRequestBody()) {
            return false;
        }
        // e.g. an HTTP/2 body has neither a length nor a transfer encoding: unknown, it may have content
        java.util.OptionalLong length = request.byteBody().expectedLength();
        return length.isEmpty() || length.getAsLong() > 0;
    }

    private static <M> CompletionStage<@Nullable M> run(Filtering<M> filtering) {
        try {
            return CompletableFuture.completedFuture(filtering.filter());
        } catch (IOException e) {
            // a limit of the server the copy of the entity a filter streams exceeded: answered by its handler, e.g. 413
            if (e.getCause() instanceof BufferLengthExceededException || e.getCause() instanceof ContentLengthExceededException) {
                return CompletableFuture.failedFuture(e.getCause());
            }
            return CompletableFuture.failedFuture(e);
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    /**
     * Run the pre-matching request filters.
     *
     * @param request The request
     * @return The response a filter aborted with, the request with the method a filter changed, or
     * {@code null}
     * @throws IOException If a filter fails
     */
    @Nullable
    HttpMessage<?> filterPreMatchingRequest(MutableHttpRequest<?> request) throws IOException {
        if (preMatchingRequestFilters.isEmpty()) {
            // Intercept only JaxRs routes
            return null;
        }
        JaxRsContainerRequestContext requestContext = newContext(request, true);
        request.setAttribute(UriInfoImpl.PRE_MATCHING, Boolean.TRUE);
        try {
            for (ContainerRequestFilter preMatchingRequestFilter : preMatchingRequestFilters) {
                preMatchingRequestFilter.filter(requestContext);
                Response response = requestContext.getResponse();
                if (response != null) {
                    // a response of the application too, not only of the runtime delegate
                    return JaxRsRouteSupport.toHttpResponse(response);
                }
            }
        } finally {
            request.removeAttribute(UriInfoImpl.PRE_MATCHING, Boolean.class);
        }
        requestContext.finished();
        // the request whose method a filter changed: the route is matched with it
        return requestContext.getMethodChangedRequest();
    }

    /**
     * Run the post-matching request filters of a resource method.
     *
     * @param routeInfo The route of the resource method
     * @param request   The request
     * @return The response a filter aborted with, or {@code null}
     * @throws IOException If a filter fails
     */
    @Nullable
    HttpResponse<?> filterRequest(RouteInfo<?> routeInfo, MutableHttpRequest<?> request) throws IOException {
        JaxRsBoundProviders bound = features.bound(routeInfo);
        JaxRsFeatures.Components dynamic = bound.components();
        if (requestFilters.isEmpty() && dynamic.requestFilters().isEmpty()) {
            return null;
        }
        JaxRsContainerRequestContext requestContext = newContext(request, false);
        if (!containerResponseFilters.isEmpty() || !dynamic.responseFilters().isEmpty()) {
            request.setAttribute(REQUEST_CONTEXT_KEY, requestContext);
        }
        request.setAttribute(HttpHeadersBinder.HEADERS_KEY, request.getHeaders());
        // with the ones the dynamic features registered for the resource method, in the order of
        // their priorities (JAX-RS 6.9)
        List<ContainerRequestFilter> filters = filters(bound, JaxRsBoundProviders.REQUEST_FILTERS, requestFilters,
            dynamic.requestFilters(), ContainerRequestFilter.class, false);
        for (ContainerRequestFilter requestFilter : filters) {
            requestFilter.filter(requestContext);
            Response response = requestContext.getResponse();
            if (response != null) {
                // a response of the application too, not only of the runtime delegate
                return JaxRsRouteSupport.toHttpResponse(response);
            }
        }
        requestContext.finished();
        return null;
    }

    /**
     * Runs request filters.
     *
     * @param <M> The type of message they answer with
     */
    @FunctionalInterface
    private interface Filtering<M> {
        @Nullable M filter() throws IOException;
    }
}
