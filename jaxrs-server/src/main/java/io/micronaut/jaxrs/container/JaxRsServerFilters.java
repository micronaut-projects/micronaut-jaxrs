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

import io.micronaut.core.annotation.AnnotationMetadata;
import io.micronaut.core.annotation.Internal;
import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.MutableHttpRequest;
import io.micronaut.http.MutableHttpResponse;
import io.micronaut.jaxrs.common.JaxRsIOException;
import io.micronaut.jaxrs.runtime.ext.bind.UriInfoImpl;
import io.micronaut.web.router.RouteAttributes;
import io.micronaut.web.router.RouteInfo;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.web.router.builder.FilterSpec;
import io.micronaut.web.router.builder.HttpRouteBuilder;
import io.micronaut.web.router.builder.HttpRoutes;
import jakarta.inject.Singleton;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Providers;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayDeque;
import java.util.Objects;

/**
 * The container filters of JAX-RS that are not the ones of a resource method: the pre-matching
 * request filters, which run before the request is matched, and the response filters of every
 * response of the application, also of a request no route matched. The request filters of a
 * resource method are filters of its route, see {@link JaxRsRouteSupport#configure}.
 *
 * @author Denis Stepanov
 * @since 5.2.0
 */
@Singleton
@Internal
final class JaxRsServerFilters implements HttpRoutes {

    private final JaxRsApplications applications;
    private final Providers providers;

    JaxRsServerFilters(JaxRsApplications applications, Providers providers) {
        this.applications = applications;
        this.providers = providers;
    }

    /**
     * The application of a request that is not matched yet: the one whose path is the longest
     * prefix of its path.
     */
    private JaxRsApplicationScope preMatching(HttpRequest<?> request) {
        JaxRsApplicationScope single = applications.single();
        return single != null ? single : applications.forPath(request.getPath());
    }

    @Override
    public void routes(HttpRouteBuilder routes) {
        FilterSpec<?> after = routes.serverFilter("/**").preMatching()
            .beforeReplacingAsync(request -> {
                boolean normalized = normalize(request);
                return preMatching(request).containerFilters().filterPreMatchingRequestAsync(request).thenApply(message -> {
                    // the request URI a pre-matching filter set is normalized too
                    if (message == null) {
                        // a request whose URI only changed in the case of its percent-encodings is
                        // equal to the one before, so it is returned for the normalized URI to be kept
                        return normalize(request) || normalized ? request : null;
                    } else if (message instanceof MutableHttpRequest<?> changed) {
                        normalize(changed);
                    }
                    return message;
                });
            }).and()
            .after((request, response) -> {
                try {
                    filterMappedResponse(request, response);
                } finally {
                    // the entity streams the request filters set
                    JaxRsContainerRequestContext.closeEntityStreamsIfProcessed(request);
                    // the resources the request owns, if the server does not destroy them once the response was written
                    JaxRsResourceFactory.destroyOwned(request);
                    // the response is processed: the completion callbacks of an asynchronous response, if
                    // the server does not call them once the response was written
                    JaxRsAsyncResponse.completed(request);
                }
            });
        if (applications.scopes().stream().anyMatch(scope -> scope.containerFilters().mayFilterResponses())) {
            // a response filter can block, e.g. on a database: not on the event loop
            after.executeOn(TaskExecutors.BLOCKING);
        }
    }

    /**
     * Normalize the request URI before it is matched, the one {@code UriInfo} reflects (JAX-RS
     * 3.7.1): the syntax-based normalization of RFC 3986, 6.2.2.
     *
     * Only a request under the application path is normalized: the routes of the rest of the
     * server match the URI as it was received.
     *
     * @return Whether the URI of the request was changed
     */
    private boolean normalize(MutableHttpRequest<?> request) {
        URI uri = request.getUri();
        String rawPath = uri.getRawPath();
        if (rawPath == null || rawPath.indexOf('%') < 0 && rawPath.indexOf('.') < 0) {
            return false;
        }
        String normalized = normalizePath(rawPath);
        if (normalized.equals(rawPath) || !underApplicationPath(normalized)) {
            return false;
        }
        StringBuilder target = new StringBuilder();
        if (uri.getRawAuthority() != null) {
            target.append(uri.getScheme()).append("://").append(uri.getRawAuthority());
        } else if (normalized.startsWith("//")) {
            // an empty authority: a path that starts with two slashes is not an authority and a path
            target.append("//");
        }
        target.append(normalized);
        if (uri.getRawQuery() != null) {
            target.append('?').append(uri.getRawQuery());
        }
        try {
            request.uri(new URI(target.toString()));
            return true;
        } catch (URISyntaxException e) {
            // left as it is
            return false;
        }
    }

    private boolean underApplicationPath(String rawPath) {
        for (JaxRsApplicationScope scope : applications.scopes()) {
            if (underApplicationPath(scope.applicationProvider(), rawPath)) {
                return true;
            }
        }
        return false;
    }

    private static boolean underApplicationPath(ApplicationProvider applicationProvider, String rawPath) {
        // the application path is decoded: the segments of the path are compared decoded, each
        // apart, as an encoded slash is part of a segment, not a separator
        String[] applicationSegments = segments(applicationProvider.getPath());
        String[] segments = segments(rawPath);
        if (segments.length < applicationSegments.length) {
            return false;
        }
        for (int i = 0; i < applicationSegments.length; i++) {
            String segment;
            try {
                segment = ApplicationProvider.decodePath(segments[i]);
            } catch (IllegalArgumentException e) {
                segment = segments[i];
            }
            if (!segment.equals(applicationSegments[i])) {
                return false;
            }
        }
        return true;
    }

    /**
     * @return The segments of a path, without the empty ones of its leading and trailing slashes
     */
    private static String[] segments(String path) {
        int start = path.startsWith("/") ? 1 : 0;
        int end = path.endsWith("/") && path.length() > start ? path.length() - 1 : path.length();
        return start >= end ? new String[0] : path.substring(start, end).split("/", -1);
    }

    /**
     * A raw path normalized (RFC 3986, 6.2.2): the percent-encoded unreserved characters decoded,
     * the hexadecimal digits of the other percent-encodings in upper case, then the dot segments
     * removed (RFC 3986, 5.2.4).
     *
     * @param rawPath The raw path
     * @return The normalized path
     */
    static String normalizePath(String rawPath) {
        StringBuilder decoded = new StringBuilder(rawPath.length());
        for (int i = 0; i < rawPath.length(); i++) {
            char c = rawPath.charAt(i);
            if (c == '%' && i + 2 < rawPath.length()) {
                int high = Character.digit(rawPath.charAt(i + 1), 16);
                int low = Character.digit(rawPath.charAt(i + 2), 16);
                if (high >= 0 && low >= 0) {
                    char value = (char) (high << 4 | low);
                    if (isUnreserved(value)) {
                        decoded.append(value);
                    } else {
                        decoded.append('%').append(Character.toUpperCase(rawPath.charAt(i + 1)))
                            .append(Character.toUpperCase(rawPath.charAt(i + 2)));
                    }
                    i += 2;
                    continue;
                }
            }
            decoded.append(c);
        }
        return removeDotSegments(decoded.toString());
    }

    private static boolean isUnreserved(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-' || c == '.' || c == '_' || c == '~';
    }

    /**
     * RFC 3986, 5.2.4: the segments {@code .} and {@code ..} of an absolute path.
     */
    private static String removeDotSegments(String path) {
        if (!path.startsWith("/") || path.indexOf('.') < 0) {
            return path;
        }
        String[] segments = path.substring(1).split("/", -1);
        ArrayDeque<String> output = new ArrayDeque<>();
        for (int i = 0; i < segments.length; i++) {
            String segment = segments[i];
            boolean last = i == segments.length - 1;
            if (segment.equals(".") || segment.equals("..")) {
                if (segment.equals("..") && !output.isEmpty()) {
                    output.removeLast();
                }
                if (last) {
                    // a path that ends with a dot segment ends with a slash
                    output.addLast("");
                }
            } else {
                output.addLast(segment);
            }
        }
        return "/" + String.join("/", output);
    }

    /**
     * Filter the response of a resource method with the JAX-RS response filters: the response
     * mapped from an exception of a filter is filtered too, the exception of the response mapped
     * already is not mapped again (JAX-RS 4.4).
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void filterMappedResponse(HttpRequest<?> request, MutableHttpResponse<?> response) throws IOException {
        try {
            filterResponse(request, response);
        } catch (RuntimeException | IOException e) {
            Throwable exception = e instanceof JaxRsIOException && e.getCause() != null ? e.getCause() : e;
            if (JaxRsGlobalExceptionHandler.isMapped(request)) {
                throw e;
            }
            Response exceptionResponse = exception instanceof WebApplicationException wae ? wae.getResponse() : null;
            if (exceptionResponse != null && exceptionResponse.hasEntity()) {
                // the response of the exception is used as is, not mapped (JAX-RS 3.3.4)
                replace(response, JaxRsGlobalExceptionHandler.mapped(request, exceptionResponse).toMutableResponse());
                filterResponse(request, response);
                return;
            }
            ExceptionMapper mapper = JaxRsProviders.registeredExceptionMapper(providers, exception.getClass());
            if (mapper == null && exceptionResponse == null) {
                throw e;
            }
            // without a mapper, the response of a WebApplicationException is used (JAX-RS 3.3.4)
            replace(response, (mapper != null ? JaxRsGlobalExceptionHandler.map(request, mapper, exception)
                : JaxRsGlobalExceptionHandler.mapped(request, Objects.requireNonNull(exceptionResponse))).toMutableResponse());
            filterResponse(request, response);
        }
    }

    /**
     * Filter the response of a resource method with the JAX-RS response filters.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void filterResponse(HttpRequest<?> request, MutableHttpResponse<?> response) throws IOException {
        RouteInfo<?> route = RouteAttributes.getRouteInfo(request).orElse(null);
        if (route != null && !isJaxRs(route)) {
            // a route that is not one of a resource method, e.g. of a controller
            return;
        }
        resolveLocation(request, response);
        MutableHttpResponse<?> filtered = applications.current(request).containerFilters().filterResponse(route, request, response);
        if (filtered != response) {
            // the response of a JAX-RS Response entity: the filters run on it
            replace(response, filtered);
        }
    }

    /**
     * A relative location of a response, e.g. of {@code Response.created(URI.create("created"))},
     * is resolved against the base URI of the application (JAX-RS, {@code ResponseBuilder#location}).
     */
    private void resolveLocation(HttpRequest<?> request, MutableHttpResponse<?> response) {
        String location = response.getHeaders().get(HttpHeaders.LOCATION);
        if (location == null) {
            return;
        }
        URI uri;
        try {
            uri = new URI(location);
        } catch (URISyntaxException e) {
            return;
        }
        if (!uri.isAbsolute()) {
            ApplicationProvider applicationProvider = applications.current(request).applicationProvider();
            URI base = new UriInfoImpl(request, applicationProvider.getPath(), applicationProvider.getContextPath()).getBaseUri();
            response.getHeaders().set(HttpHeaders.LOCATION, base.resolve(uri).toString());
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void replace(MutableHttpResponse<?> response, MutableHttpResponse<?> replacement) {
        // the code, a custom one has no HttpStatus
        response.status(replacement.code(), replacement.reason());
        for (String name : response.getHeaders().names()) {
            response.getHeaders().remove(name);
        }
        replacement.getHeaders().forEach((name, values) -> values.forEach(value -> response.getHeaders().add(name, value)));
        replacement.getAttributes().forEach(response::setAttribute);
        ((MutableHttpResponse) response).body(replacement.getBody().orElse(null));
    }

    /**
     * Whether a route is one of a JAX-RS resource method: of a root resource, with its
     * {@code @Path}, or of a sub-resource, whose class may have none, with its request method
     * designator, e.g. {@code @GET}.
     */
    private static boolean isJaxRs(RouteInfo<?> routeInfo) {
        if (JaxRsRouteResource.of(routeInfo) != null) {
            // a route of the JAX-RS resource methods, of a bean or not
            return true;
        }
        AnnotationMetadata metadata = routeInfo.getAnnotationMetadata();
        return metadata.hasAnnotation(Path.class) || metadata.hasStereotype(jakarta.ws.rs.HttpMethod.class);
    }
}
