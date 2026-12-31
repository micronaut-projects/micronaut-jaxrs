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
import org.jspecify.annotations.Nullable;
import io.micronaut.core.annotation.Order;
import io.micronaut.core.order.Ordered;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.annotation.Produces;
import io.micronaut.http.exceptions.HttpStatusException;
import io.micronaut.http.server.exceptions.ExceptionHandler;
import io.micronaut.http.server.exceptions.NotAcceptableException;
import io.micronaut.http.server.exceptions.NotFoundException;
import io.micronaut.http.server.exceptions.UnsupportedMediaException;
import io.micronaut.http.server.exceptions.response.ErrorContext;
import io.micronaut.http.server.exceptions.response.ErrorResponseProcessor;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Providers;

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
final class JaxRsHttpStatusExceptionHandler implements ExceptionHandler<HttpStatusException, HttpResponse<?>> {
    private final ErrorResponseProcessor<?> responseProcessor;
    private final Providers providers;
    private final ApplicationProvider applicationProvider;

    /**
     * Constructor.
     *
     * @param responseProcessor Error Response Processor
     * @param providers           The providers
     * @param applicationProvider The application
     */
    @Inject
    JaxRsHttpStatusExceptionHandler(ErrorResponseProcessor<?> responseProcessor, Providers providers, ApplicationProvider applicationProvider) {
        this.responseProcessor = responseProcessor;
        this.providers = providers;
        this.applicationProvider = applicationProvider;
    }

    @Override
    public HttpResponse<?> handle(HttpRequest request, HttpStatusException exception) {
        WebApplicationException webApplicationException = remap(exception);
        if (webApplicationException != null && isInApplication(applicationProvider, request)) {
            ExceptionMapper exceptionMapper = JaxRsProviders.registeredExceptionMapper(providers, webApplicationException.getClass());
            if (exceptionMapper != null) {
                return JaxRsGlobalExceptionHandler.map(request, exceptionMapper, webApplicationException);
            }
            return JaxRsRouteSupport.toHttpResponse(webApplicationException.getResponse());
        }
        return responseProcessor.processResponse(ErrorContext.builder(request)
            .errorMessage(Objects.requireNonNullElse(exception.getMessage(), "Unknown error"))
            .cause(exception)
            .build(), HttpResponse.status(exception.getStatus()));
    }

    /**
     * Whether a request is one of the application, under its path: a request outside of it, e.g.
     * of another application name, does not reach the application, nor its exception mappers.
     *
     * @param applicationProvider The application
     * @param request             The request
     * @return Whether the request is under the path of the application
     */
    static boolean isInApplication(ApplicationProvider applicationProvider, HttpRequest<?> request) {
        String applicationPath = applicationProvider.of(request).getPath();
        if (applicationPath.isEmpty() || "/".equals(applicationPath)) {
            return true;
        }
        String path = request.getPath();
        return path.equals(applicationPath) || path.startsWith(applicationPath + "/");
    }

    @Nullable
    private WebApplicationException remap(HttpStatusException exception) {
        if (exception instanceof NotAcceptableException notAcceptableException) {
            return new jakarta.ws.rs.NotAcceptableException(notAcceptableException.getMessage(), exception);
        }
        if (exception instanceof NotFoundException notFoundException) {
            return new jakarta.ws.rs.NotFoundException(notFoundException.getMessage(), notFoundException);
        }
        if (exception instanceof UnsupportedMediaException notSupportedException) {
            return new jakarta.ws.rs.NotSupportedException(notSupportedException.getMessage(), notSupportedException);
        }
        return null;
    }
}
