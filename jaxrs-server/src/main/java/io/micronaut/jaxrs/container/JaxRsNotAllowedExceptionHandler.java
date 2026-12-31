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

import io.micronaut.core.annotation.Internal;
import io.micronaut.core.annotation.Order;
import io.micronaut.core.order.Ordered;
import io.micronaut.http.HttpMethod;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.annotation.Produces;
import io.micronaut.http.server.exceptions.ExceptionHandler;
import io.micronaut.http.server.exceptions.NotAllowedException;
import io.micronaut.http.server.exceptions.response.ErrorContext;
import io.micronaut.http.server.exceptions.response.ErrorResponseProcessor;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Providers;

import java.util.ArrayList;
import java.util.Objects;

/**
 * Handles JAX-RS exceptions that occur during the execution of an HTTP request.
 *
 * @author Denis Stepanov
 * @since 4.6.0
 */
@Singleton
@Produces
@Internal
@Order(Ordered.HIGHEST_PRECEDENCE)
final class JaxRsNotAllowedExceptionHandler implements ExceptionHandler<NotAllowedException, HttpResponse<?>> {
    private final Providers providers;
    private final ErrorResponseProcessor<?> responseProcessor;
    private final ApplicationProvider applicationProvider;

    /**
     * Constructor.
     *
     * @param providers           The providers
     * @param responseProcessor   The error response processor
     * @param applicationProvider The application
     */
    @Inject
    JaxRsNotAllowedExceptionHandler(Providers providers, ErrorResponseProcessor<?> responseProcessor, ApplicationProvider applicationProvider) {
        this.providers = providers;
        this.responseProcessor = responseProcessor;
        this.applicationProvider = applicationProvider;
    }

    @Override
    public HttpResponse<?> handle(HttpRequest request, NotAllowedException exception) {
        if (!JaxRsHttpStatusExceptionHandler.isInApplication(applicationProvider, request)) {
            // a request outside of the application, e.g. of a controller: the response of Micronaut
            return responseProcessor.processResponse(ErrorContext.builder(request)
                .cause(exception)
                .errorMessage(Objects.requireNonNullElse(exception.getMessage(), "Method Not Allowed"))
                .build(), HttpResponse.notAllowedGeneric(exception.getAllowedMethods()));
        }
        var allowedMethods = new ArrayList<>(exception.getAllowedMethods());
        // OPTIONS is answered automatically without a resource method (JAX-RS 3.3.5), so it is
        // allowed in a 405 response too (RFC 9110, 15.5.6)
        if (!allowedMethods.contains(HttpMethod.OPTIONS.name())) {
            allowedMethods.add(HttpMethod.OPTIONS.name());
        }
        if (request.getMethod() == HttpMethod.OPTIONS) {
            // the automatic response of an OPTIONS request without a resource method (JAX-RS 3.3.5)
            return HttpResponse.ok().headers(headers -> headers.allowGeneric(allowedMethods));
        }
        var notAllowedException = new jakarta.ws.rs.NotAllowedException(
            allowedMethods.get(0),
            allowedMethods.subList(1, allowedMethods.size()).toArray(String[]::new)
        );
        ExceptionMapper exceptionMapper = JaxRsProviders.registeredExceptionMapper(providers, notAllowedException.getClass());
        if (exceptionMapper != null) {
            return JaxRsGlobalExceptionHandler.map(request, exceptionMapper, notAllowedException);
        }
        return JaxRsRouteSupport.toHttpResponse(notAllowedException.getResponse());
    }

}
