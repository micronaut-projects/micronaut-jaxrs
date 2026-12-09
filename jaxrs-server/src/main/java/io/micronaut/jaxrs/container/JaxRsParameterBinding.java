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
import io.micronaut.core.beans.BeanConstructor;
import io.micronaut.core.beans.BeanIntrospection;
import io.micronaut.core.convert.ConversionService;
import io.micronaut.core.type.Argument;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.PathVariables;
import io.micronaut.http.form.FormData;
import io.micronaut.jaxrs.common.JaxRsArgumentUtil;
import io.micronaut.jaxrs.common.reflect.JaxRsReflection;
import io.micronaut.jaxrs.common.reflect.WritableMember;
import io.micronaut.jaxrs.runtime.ext.bind.JaxRsRequestUri;
import io.micronaut.jaxrs.runtime.ext.bind.UriInfoImpl;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.Encoded;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.MatrixParam;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.EntityPart;
import jakarta.ws.rs.core.PathSegment;
import jakarta.ws.rs.ext.ParamConverter;
import jakarta.ws.rs.ext.ParamConverterProvider;
import org.jspecify.annotations.Nullable;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The binding of the parameters of resource methods, resource classes and bean parameters: how
 * the readers of the routes read the values of a request, convert them, with the
 * {@link ParamConverterProvider}s, and apply their default values.
 *
 * @author Denis Stepanov
 * @since 5.2.0
 */
@Internal
final class JaxRsParameterBinding {

    // the @BeanParam types whose binders are built on this thread, see #beanParamBinder
    private static final ThreadLocal<Set<Class<?>>> BUILDING_BEAN_PARAMS = ThreadLocal.withInitial(HashSet::new);
    private final JaxRsRouteSupport support;

    private final Function<HttpRequest<?>, ApplicationProvider> applicationProvider;

    private final ConversionService conversionService;

    private final Supplier<List<ParamConverterProvider>> paramConverterProviders;

    private final Map<Class<?>, BeanParamBinder> beanParams = new ConcurrentHashMap<>();

    /**
     * @param support                 The route support, which reads the context values and the parts of forms
     * @param applicationProvider     The application of a request
     * @param conversionService       The conversion service
     * @param paramConverterProviders The registered parameter converter providers, resolved when first used
     */
    JaxRsParameterBinding(JaxRsRouteSupport support, Function<HttpRequest<?>, ApplicationProvider> applicationProvider, ConversionService conversionService,
                          Supplier<List<ParamConverterProvider>> paramConverterProviders) {
        this.support = support;
        this.applicationProvider = applicationProvider;
        this.conversionService = conversionService;
        this.paramConverterProviders = paramConverterProviders;
    }

    /**
     * @param request A request
     * @return Its URI information, relative to the path of its application
     */
    private UriInfoImpl uriInfo(HttpRequest<?> request) {
        ApplicationProvider application = applicationProvider.apply(request);
        return new UriInfoImpl(request, application.getPath(), application.getContextPath());
    }

    /**
     * @param request       The request
     * @param pathVariables The path variables of the matched route
     * @param name          The name of the path parameter
     * @param conversion    The conversion of the parameter
     * @param encoded       Whether the value is kept encoded ({@code @Encoded})
     * @return The value, converted
     */
    private @Nullable Object pathParam(HttpRequest<?> request, PathVariables pathVariables, String name, Conversion conversion,
                                       boolean encoded) {
        Argument<?> argument = conversion.argument;
        // an @Encoded parameter gets the value as it appears in the path
        PathVariables variables = encoded ? pathVariables.raw() : pathVariables;
        Optional<String> value = variables.findString(name);
        Class<?> type = argument.getType();
        Supplier<List<PathSegment>> relative = () -> uriInfo(request)
            .getPathSegments(!encoded);
        if (type == PathSegment.class) {
            return value.map(v -> JaxRsPathSegments.pathSegment(request, pathVariables, name, v, encoded, relative)).orElse(null);
        }
        if (type == List.class && argument.getFirstTypeVariable().map(Argument::getType).orElse(null) == PathSegment.class) {
            // a variable over several segments
            return value.map(v -> JaxRsPathSegments.pathSegments(request, pathVariables, name, v, encoded, relative))
                .orElse(List.of());
        }
        List<String> values;
        if (value.isEmpty()) {
            values = List.of();
        } else {
            // a variable that repeats: the values of every occurrence, the last one first
            Optional<String> earlier = variables.findString(JaxRsRouteTemplateEngine.repeated(name, 1));
            if (earlier.isEmpty()) {
                values = List.of(value.get());
            } else {
                values = new ArrayList<>();
                values.add(value.get());
                for (int i = 1; earlier.isPresent(); earlier = variables.findString(JaxRsRouteTemplateEngine.repeated(name, ++i))) {
                    values.add(earlier.get());
                }
            }
        }
        return conversion.convert(values, true);
    }

    /**
     * @param request      The request
     * @param name         The name of the query parameter
     * @param conversion   The conversion of the parameter
     * @param encoded      Whether the value is kept encoded ({@code @Encoded})
     * @return The value, converted
     */
    private @Nullable Object queryParam(HttpRequest<?> request, String name, Conversion conversion, boolean encoded) {
        // the name is decoded, with @Encoded the values are not
        List<String> values = JaxRsRequestUri.of(request).rawQueryValues(name);
        if (!encoded && !values.isEmpty()) {
            List<String> decoded = new ArrayList<>(values.size());
            for (String value : values) {
                decoded.add(UriInfoImpl.decodeQuery(value));
            }
            values = decoded;
        }
        return conversion.convert(values, true);
    }

    /**
     * @param request      The request
     * @param name         The name of the matrix parameter, of the last segment of the path, or
     *                     of the last one a sub-resource locator matched
     * @param conversion   The conversion of the parameter
     * @param encoded      Whether the value is kept encoded ({@code @Encoded})
     * @return The value, converted
     */
    private @Nullable Object matrixParam(HttpRequest<?> request, String name, Conversion conversion, boolean encoded) {
        int matched = request.getAttribute(JaxRsRouteSupport.MATCHED_SEGMENTS, Integer.class).orElse(-1);
        if (matched > 0) {
            // a parameter of a sub-resource locator: of the last segment it matched
            List<PathSegment> segments = uriInfo(request)
                .getPathSegments(!encoded);
            List<String> values = new ArrayList<>(1);
            if (matched <= segments.size()) {
                // the name is decoded, with @Encoded the values are not
                segments.get(matched - 1).getMatrixParameters().forEach((key, keyValues) -> {
                    if ((encoded ? JaxRsPathSegments.decode(key) : key).equals(name)) {
                        keyValues.forEach(value -> values.add(value == null ? "" : value));
                    }
                });
            }
            return conversion.convert(values, true);
        }
        return conversion.convert(JaxRsPathSegments.values(request, name, encoded), true);
    }

    /**
     * @param request      The request
     * @param name         The name of the header
     * @param conversion   The conversion of the parameter
     * @return The value, converted
     */
    private static @Nullable Object headerParam(HttpRequest<?> request, String name, Conversion conversion) {
        return conversion.convert(request.getHeaders().getAll(name), false);
    }

    /**
     * @param request      The request
     * @param name         The name of the cookie
     * @param conversion   The conversion of the parameter
     * @return The value, converted
     */
    private static @Nullable Object cookieParam(HttpRequest<?> request, String name, Conversion conversion) {
        Optional<io.micronaut.http.cookie.Cookie> cookie = request.getCookies().findCookie(name);
        String defaultValue = conversion.defaultValue;
        if (conversion.argument.getType() == Cookie.class) {
            return cookie.map(JaxRsParameterBinding::cookie)
                .orElseGet(() -> defaultValue == null ? null : new Cookie.Builder(name).value(defaultValue).build());
        }
        if (conversion.target.getType() == Cookie.class && conversion.argument.getType() != SortedSet.class) {
            // the elements of a collection or array of cookies are the cookie, or one of the name with the
            // default value
            Cookie element = cookie.map(JaxRsParameterBinding::cookie)
                .orElseGet(() -> defaultValue == null ? null : new Cookie.Builder(name).value(defaultValue).build());
            List<Cookie> elements = element == null ? List.of() : List.of(element);
            Class<?> type = conversion.argument.getType();
            if (type.isArray()) {
                return elements.toArray(new Cookie[0]);
            }
            // read-only, like the collections of every parameter
            return type == Set.class ? Set.copyOf(elements) : elements;
        }
        return conversion.convert(cookie.map(c -> List.of(c.getValue())).orElse(List.of()), false);
    }

    private static Cookie cookie(io.micronaut.http.cookie.Cookie c) {
        return new Cookie.Builder(c.getName()).value(c.getValue()).path(c.getPath()).domain(c.getDomain()).build();
    }

    /**
     * @param request      The request
     * @param form         The form
     * @param name         The name of the field
     * @param conversion   The conversion of the parameter
     * @param encoded      Whether the value is kept encoded ({@code @Encoded})
     * @return The value, converted
     */
    private @Nullable Object formParam(HttpRequest<?> request, @Nullable FormData form, String name, Conversion conversion,
                                       boolean encoded) {
        Class<?> type = conversion.argument.getType();
        if (form == null) {
            // no form entity: the default, never the query (FormParam javadoc)
            return type == EntityPart.class || type == InputStream.class ? null : conversion.convert(List.of(), false);
        }
        if (type == EntityPart.class || type == InputStream.class) {
            // a part of a multipart form (JAX-RS 3.1 section 3.5.4)
            if (type == InputStream.class) {
                return support.formStream(request, form, name);
            }
            return support.formPart(request, form, name);
        }
        // the form of a route with an @Encoded form parameter is read with its raw view; else the
        // values as sent: a multipart form has no encoded values, and encoding the decoded values
        // again does not give the values as they were sent
        List<String> values = (encoded ? raw(form) : form).getValues(name);
        return conversion.convert(values, false);
    }

    /**
     * The raw view of a form, with the values as they appear in the body: the form itself if it
     * has none, e.g. a form not read with its raw view.
     */
    private static FormData raw(FormData form) {
        try {
            return form.raw();
        } catch (UnsupportedOperationException e) {
            return form;
        }
    }

    /**
     * The binder of a {@code @BeanParam} type, built once: not in a {@code computeIfAbsent}, as
     * building it builds the binders of the bean parameters it has.
     */
    private BeanParamBinder beanParamBinder(Class<?> type) {
        BeanParamBinder binder = beanParams.get(type);
        if (binder == null) {
            Set<Class<?>> building = BUILDING_BEAN_PARAMS.get();
            if (!building.add(type)) {
                // a type that contains itself, e.g. a field of its own type, would never end
                throw new IllegalStateException("The @BeanParam type " + type.getName() + " contains itself as a bean parameter");
            }
            try {
                binder = newBeanParamBinder(type);
            } finally {
                building.remove(type);
                if (building.isEmpty()) {
                    BUILDING_BEAN_PARAMS.remove();
                }
            }
            BeanParamBinder existing = beanParams.putIfAbsent(type, binder);
            if (existing != null) {
                binder = existing;
            }
        }
        return binder;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private BeanParamBinder newBeanParamBinder(Class<?> type) {
        BeanIntrospection<Object> introspection = (BeanIntrospection<Object>) Optional.ofNullable(JaxRsReflection.get().introspection(type))
            .orElseThrow(() -> new IllegalStateException("The @BeanParam type " + type.getName() + " is not introspected"));
        boolean encoded = introspection.hasAnnotation(Encoded.class);
        BeanConstructor<Object> constructor = beanParamConstructor(introspection);
        // an @Encoded constructor keeps the values of its parameters encoded
        boolean encodedConstructor = encoded || constructor.getAnnotationMetadata().hasAnnotation(Encoded.class);
        Argument<?>[] constructorArguments = constructor.getArguments();
        ValueReader[] constructorReaders = new ValueReader[constructorArguments.length];
        for (int i = 0; i < constructorArguments.length; i++) {
            ValueReader reader = reader(constructorArguments[i].getAnnotationMetadata(), constructorArguments[i], encodedConstructor);
            constructorReaders[i] = reader == null ? (r, p, f) -> null : reader;
        }
        List<Map.Entry<WritableMember<Object>, ValueReader>> properties = new ArrayList<>();
        for (WritableMember<Object> property : WritableMember.of(introspection)) {
            ValueReader reader = reader(property.getAnnotationMetadata(), property.asArgument(), encoded);
            if (reader != null) {
                properties.add(Map.entry(property, reader));
            }
        }
        return (request, pathVariables, form) -> {
            Object[] arguments = new Object[constructorReaders.length];
            for (int i = 0; i < arguments.length; i++) {
                arguments[i] = constructorReaders[i].read(request, pathVariables, form);
            }
            Object instance = constructor == introspection.getConstructor() && arguments.length == 0 ? introspection.instantiate()
                : constructor.instantiate(arguments);
            for (Map.Entry<WritableMember<Object>, ValueReader> property : properties) {
                property.getKey().write(instance, property.getValue().read(request, pathVariables, form));
            }
            return instance;
        };
    }

    /**
     * The constructor a bean parameter is created with: the one of its introspection, unless the
     * introspection describes others, as a reflective one does, and one of them has more
     * parameters, all read from the request (JAX-RS 3.1.2).
     *
     * @param introspection The introspection of the bean parameter
     * @param <T>           The type
     * @return The constructor
     */
    static <T> BeanConstructor<T> beanParamConstructor(BeanIntrospection<T> introspection) {
        BeanConstructor<T> selected = introspection.getConstructor();
        if (!allRequestAnnotated(selected.getArguments())) {
            selected = null;
        }
        for (BeanConstructor<T> constructor : introspection.getConstructors()) {
            Argument<?>[] arguments = constructor.getArguments();
            if (arguments.length > 0 && allRequestAnnotated(arguments)
                && (selected == null || arguments.length > selected.getArguments().length)) {
                selected = constructor;
            }
        }
        return selected == null ? introspection.getConstructor() : selected;
    }

    private static boolean allRequestAnnotated(Argument<?>[] arguments) {
        for (Argument<?> argument : arguments) {
            if (!JaxRsResourceFactory.isRequestAnnotated(argument.getAnnotationMetadata())) {
                return false;
            }
        }
        return true;
    }

    /**
     * How to read the value of an annotated constructor argument or property of a bean parameter.
     */
    @Nullable ValueReader reader(AnnotationMetadata metadata, Argument<?> argument, boolean encodedType) {
        String defaultValue = metadata.stringValue(DefaultValue.class).orElse(null);
        boolean encoded = encodedType || metadata.hasAnnotation(Encoded.class);
        String pathParam = metadata.stringValue(PathParam.class).orElse(null);
        String queryParam = metadata.stringValue(QueryParam.class).orElse(null);
        String matrixParam = metadata.stringValue(MatrixParam.class).orElse(null);
        String headerParam = metadata.stringValue(HeaderParam.class).orElse(null);
        String cookieParam = metadata.stringValue(CookieParam.class).orElse(null);
        String formParam = metadata.stringValue(FormParam.class).orElse(null);
        Conversion conversion = new Conversion(argument, defaultValue);
        if (defaultValue != null && (pathParam != null || queryParam != null || matrixParam != null || headerParam != null
            || cookieParam != null || formParam != null)) {
            convertDefault(conversion, defaultValue);
        }
        if (pathParam != null) {
            return (request, pathVariables, form) -> pathParam(request, pathVariables, pathParam, conversion, encoded);
        } else if (queryParam != null) {
            return (request, pathVariables, form) -> queryParam(request, queryParam, conversion, encoded);
        } else if (matrixParam != null) {
            return (request, pathVariables, form) -> matrixParam(request, matrixParam, conversion, encoded);
        } else if (headerParam != null) {
            return (request, pathVariables, form) -> headerParam(request, headerParam, conversion);
        } else if (cookieParam != null) {
            return (request, pathVariables, form) -> cookieParam(request, cookieParam, conversion);
        } else if (formParam != null) {
            return (request, pathVariables, form) -> formParam(request, form, formParam, conversion, encoded);
        } else if (metadata.hasAnnotation(BeanParam.class)) {
            // built with the routes: the default values of its members are converted eagerly too
            BeanParamBinder binder = beanParamBinder(argument.getType());
            return binder::bind;
        } else if (metadata.hasAnnotation(jakarta.ws.rs.core.Context.class)) {
            String named = metadata.stringValue("jakarta.inject.Named").orElse(null);
            return (request, pathVariables, form) -> support.context(request, argument, named);
        }
        return null;
    }

    /**
     * Convert the default value of a parameter with its {@link ParamConverter} when the routes are
     * built: a converter that is not {@link ParamConverter.Lazy} converts it eagerly, and a
     * failure fails the deployment (see {@link ParamConverter}).
     */
    private void convertDefault(Conversion conversion, String defaultValue) {
        Argument<?> argument = conversion.argument;
        Argument<?> target = conversion.target;
        for (ParamConverterProvider provider : paramConverterProviders.get()) {
            ParamConverter<?> converter = provider.getConverter(target.getType(), target.asType(),
                JaxRsArgumentUtil.annotations(target.getAnnotationMetadata(), provider));
            if (converter == null) {
                continue;
            }
            if (!JaxRsReflection.get().annotationMetadata(converter.getClass()).hasAnnotation(ParamConverter.Lazy.class)) {
                try {
                    converter.fromString(defaultValue);
                } catch (RuntimeException e) {
                    throw new IllegalStateException("The default value [" + defaultValue + "] of the parameter " + argument.getName()
                        + " cannot be converted to " + target.getTypeName() + ": " + e.getMessage(), e);
                }
            }
            return;
        }
    }

    /**
     * The type of the elements of a collection or array parameter, carrying the annotations of the
     * parameter: a {@link ParamConverterProvider} converting an element sees them.
     */
    private static Argument<?> element(Argument<?> element, Argument<?> parameter) {
        return Argument.of(element.getType(), parameter.getName(), parameter.getAnnotationMetadata(), element.getTypeParameters());
    }

    private @Nullable Object missing(Argument<?> argument) {
        Class<?> type = argument.getType();
        if (type == Optional.class) {
            return Optional.empty();
        }
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == char.class) {
            return '\0';
        }
        return conversionService.convertRequired(0, type);
    }

    /**
     * How a parameter of a type is converted from a string, resolved once: by a
     * {@link ParamConverterProvider}, else by the rules of JAX-RS for the type (a static
     * {@code fromString} or {@code valueOf} method, or a constructor with a string), else by the
     * conversion service.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private StringConverter converter(Argument<?> argument, List<ParamConverterProvider> providers) {
        Class<?> type = argument.getType();
        for (ParamConverterProvider provider : providers) {
            ParamConverter paramConverter = provider.getConverter(type, argument.asType(),
                JaxRsArgumentUtil.annotations(argument.getAnnotationMetadata(), provider));
            if (paramConverter != null) {
                return paramConverter::fromString;
            }
        }
        if (type == String.class) {
            return value -> value;
        }
        // a static valueOf or fromString method, or a constructor with a string (JAX-RS 3.2)
        java.util.function.Function<String, Object> conversion = JaxRsReflection.get().stringConversion(type);
        if (conversion != null) {
            return conversion::apply;
        }
        return value -> conversionService.convert(value, argument).orElse(null);
    }

    /**
     * Reads a value of the request.
     */
    @FunctionalInterface
    interface ValueReader {
        @Nullable Object read(HttpRequest<?> request, PathVariables pathVariables, @Nullable FormData form);
    }

    /**
     * Creates a bean parameter.
     */
    @FunctionalInterface
    private interface BeanParamBinder {
        Object bind(HttpRequest<?> request, PathVariables pathVariables, @Nullable FormData form);
    }

    /**
     * Converts the string value of a parameter.
     */
    @FunctionalInterface
    private interface StringConverter {
        @Nullable Object convert(String value) throws Exception;
    }

    /**
     * How the string values of a parameter are converted to its type, decided when its reader is
     * built: its shape (a collection, an array or a single value), the type of its elements, and
     * the converter of the elements, resolved when first used.
     */
    private final class Conversion {
        private final Argument<?> argument;
        private final @Nullable String defaultValue;
        private final Class<?> type;
        // the type a converter converts to: the elements of a collection or array, else the parameter
        private final Argument<?> target;
        private final boolean collection;
        // an Optional<T>: the value is converted to its T, e.g. by a ParamConverterProvider of T
        private final boolean optional;
        // the converter, with the parameter converter providers of the application it was
        // resolved with: a class shared by several applications, e.g. a bean parameter or a
        // located target, converts with the providers of the application of the request
        private volatile @Nullable ResolvedConverter converter;

        Conversion(Argument<?> argument, @Nullable String defaultValue) {
            this.argument = argument;
            this.defaultValue = defaultValue;
            this.type = argument.getType();
            this.collection = type == List.class || type == Set.class || type == SortedSet.class || type == Collection.class;
            this.optional = type == Optional.class;
            if (collection || optional) {
                target = element(argument.getFirstTypeVariable().orElse(Argument.STRING), argument);
            } else if (type.isArray()) {
                target = element(Argument.of(type.getComponentType()), argument);
            } else {
                target = argument;
            }
        }

        @SuppressWarnings("unchecked")
        @Nullable Object convert(List<String> values, boolean notFound) {
            if (collection) {
                List<String> elements = values.isEmpty() && defaultValue != null ? List.of(defaultValue) : values;
                Collection<Object> result = type == Set.class ? new LinkedHashSet<>() : type == SortedSet.class ? new TreeSet<>() : new ArrayList<>();
                for (String element : elements) {
                    result.add(convertOne(element, notFound));
                }
                // read-only, like the collections of every parameter
                if (type == List.class || type == Collection.class) {
                    return List.copyOf(result);
                }
                return type == SortedSet.class ? Collections.unmodifiableSortedSet((SortedSet<Object>) result) : Collections.unmodifiableSet((Set<Object>) result);
            }
            if (type.isArray()) {
                List<String> elements = values.isEmpty() && defaultValue != null ? List.of(defaultValue) : values;
                List<Object> converted = new ArrayList<>(elements.size());
                for (String element : elements) {
                    converted.add(convertOne(element, notFound));
                }
                return conversionService.convertRequired(converted, type);
            }
            String value = values.isEmpty() ? defaultValue : values.get(0);
            if (value == null) {
                return missing(argument);
            }
            return optional ? Optional.of(convertOne(value, notFound)) : convertOne(value, notFound);
        }

        private Object convertOne(String value, boolean notFound) {
            Object converted;
            try {
                converted = converter().convert(value);
            } catch (WebApplicationException e) {
                throw e;
            } catch (Exception e) {
                throw notFound ? new NotFoundException(e) : new BadRequestException(e);
            }
            if (converted == null) {
                IllegalArgumentException cause = new IllegalArgumentException("Cannot convert [" + value + "] to " + target.getTypeName());
                throw notFound ? new NotFoundException(cause) : new BadRequestException(cause);
            }
            return converted;
        }

        /**
         * The converter of the elements, resolved when first used.
         */
        private StringConverter converter() {
            List<ParamConverterProvider> providers = paramConverterProviders.get();
            ResolvedConverter c = converter;
            if (c == null || c.providers() != providers) {
                c = new ResolvedConverter(providers, JaxRsParameterBinding.this.converter(target, providers));
                converter = c;
            }
            return c.converter();
        }
    }

    /**
     * A converter, and the parameter converter providers it was resolved with.
     *
     * @param providers The providers
     * @param converter The converter
     */
    private record ResolvedConverter(List<ParamConverterProvider> providers, StringConverter converter) {
    }
}
