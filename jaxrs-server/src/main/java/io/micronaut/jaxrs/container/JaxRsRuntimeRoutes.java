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

import io.micronaut.jaxrs.common.reflect.JaxRsReflection;
import io.micronaut.context.BeanContext;
import io.micronaut.context.processor.ExecutableMethodProcessor;
import io.micronaut.core.annotation.AnnotationMetadata;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.beans.BeanIntrospection;
import io.micronaut.core.beans.BeanMethod;
import io.micronaut.core.propagation.PropagatedContext;
import io.micronaut.core.type.Argument;
import io.micronaut.core.type.Executable;
import io.micronaut.core.util.SupplierUtil;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.body.AsyncRequestBody;
import io.micronaut.http.body.FormOptions;
import io.micronaut.http.context.ServerRequestContext;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.form.FormData;
import io.micronaut.inject.BeanDefinition;
import io.micronaut.inject.ExecutableMethod;
import io.micronaut.inject.ProxyBeanDefinition;
import io.micronaut.inject.annotation.AnnotationMetadataHierarchy;
import io.micronaut.inject.qualifiers.Qualifiers;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.scheduling.TaskScheduler;
import io.micronaut.scheduling.annotation.ExecuteOn;
import io.micronaut.http.PathVariables;
import io.micronaut.web.router.builder.AsyncBodyRequestHandler;
import io.micronaut.web.router.builder.BodyRequestHandler;
import io.micronaut.web.router.builder.HttpRouteBuilder;
import io.micronaut.web.router.builder.HttpRouteScope;
import io.micronaut.web.router.builder.HttpRouteSpec;
import io.micronaut.web.router.builder.HttpRoutes;
import io.micronaut.web.router.builder.LocatedHttpRouteBuilder;
import io.micronaut.web.router.builder.LocatedRoutes;
import io.micronaut.web.router.builder.SseBodyHandler;
import io.micronaut.http.sse.SseEmitter;
import io.micronaut.http.util.HeaderElement;
import io.micronaut.http.uri.RouteCaptures;
import io.micronaut.http.uri.RouteTemplate;
import io.micronaut.http.HttpHeaders;
import jakarta.inject.Singleton;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.Encoded;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.AsyncResponse;
import jakarta.ws.rs.container.ResourceContext;
import jakarta.ws.rs.container.Suspended;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Form;
import jakarta.ws.rs.core.GenericEntity;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import jakarta.ws.rs.sse.SseEventSink;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;

/**
 * The routes of the JAX-RS resources, built at runtime like the routes of the controllers (see
 * {@code AnnotatedMethodRouteBuilder}): the executable resource methods and sub-resource locators,
 * which the annotation mappers mark with {@link JaxRsResourceMethod}, are processed on startup, and
 * the classes that have them are the root resources, whose methods are routed with handler
 * functions. The handlers read the
 * {@link Argument}s of a method with {@link JaxRsRouteSupport}, call it and convert its result.
 * The methods of a sub-resource are the executable methods of its introspection.
 *
 * <p>A class the annotation processor never saw, which an {@code Application} lists, is described
 * by a reflective introspection.</p>
 *
 * @author Denis Stepanov
 * @since 5.2.0
 */
@Internal
@Singleton
final class JaxRsRuntimeRoutes implements HttpRoutes, ExecutableMethodProcessor<JaxRsResourceMethod> {

    /**
     * The attribute of a request with the form its route read.
     */
    static final String FORM = JaxRsRuntimeRoutes.class.getName() + ".form";

    // the request attribute of the asynchronous response of a call
    static final String ASYNC_RESPONSE = "io.micronaut.jaxrs.asyncResponse";

    private static final Logger LOG = LoggerFactory.getLogger(JaxRsRuntimeRoutes.class);

    private static final Set<String> NO_BODY_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");

    private static final String NAMED = "jakarta.inject.Named";

    private static final String INTRODUCTION = "io.micronaut.aop.Introduction";

    private static final Set<String> CONTEXT_TYPES = Set.of(
        "jakarta.ws.rs.core.HttpHeaders",
        "jakarta.ws.rs.core.UriInfo",
        "jakarta.ws.rs.core.SecurityContext",
        "jakarta.ws.rs.core.Request",
        "jakarta.ws.rs.core.Application",
        "jakarta.ws.rs.core.Configuration",
        "jakarta.ws.rs.ext.Providers",
        "jakarta.ws.rs.container.ResourceContext",
        "jakarta.ws.rs.container.ResourceInfo",
        "jakarta.ws.rs.core.Cookie",
        "io.micronaut.http.HttpRequest",
        "jakarta.servlet.ServletContext",
        "jakarta.servlet.ServletRequest",
        "jakarta.servlet.http.HttpServletRequest",
        "jakarta.servlet.ServletResponse",
        "jakarta.servlet.http.HttpServletResponse",
        "jakarta.servlet.ServletConfig"
    );

    private final BeanContext beanContext;
    private volatile @Nullable JaxRsResourceValidation resourceValidation;
    private final JaxRsRouteSupport support;
    private final Map<Class<?>, Resource<?>> resources = new LinkedHashMap<>();
    // creates the resources, sub-resources and resources of the ResourceContext for a request
    private final JaxRsResourceFactory resourceFactory;
    // the routes of the classes of located targets: one instance per class, for which the router keeps a route table
    private final Map<Class<?>, LocatedRoutes<?>> locatedRoutes = new ConcurrentHashMap<>();
    // the scheduler of the timeouts of the asynchronous responses, resolved when one is set
    private final Supplier<@Nullable TaskScheduler> scheduler;
    // the executor of the callbacks of the asynchronous responses, which can block
    private final Supplier<@Nullable Executor> callbackExecutor;

    JaxRsRuntimeRoutes(BeanContext beanContext, JaxRsRouteSupport support) {
        this.beanContext = beanContext;
        this.support = support;
        this.resourceFactory = new JaxRsResourceFactory(beanContext, support);
        this.scheduler = SupplierUtil.memoized(() ->
            beanContext.findBean(TaskScheduler.class, Qualifiers.byName(TaskExecutors.SCHEDULED)).orElse(null));
        this.callbackExecutor = SupplierUtil.memoized(() ->
            beanContext.findBean(ExecutorService.class, Qualifiers.byName(TaskExecutors.BLOCKING))
                .or(() -> beanContext.findBean(ExecutorService.class, Qualifiers.byName(TaskExecutors.IO)))
                .orElse(null));
    }

    @Override
    public <B> void process(BeanDefinition<B> beanDefinition, ExecutableMethod<B, ?> method) {
        if (beanDefinition.hasStereotype(Controller.class) || beanDefinition.hasStereotype(INTRODUCTION)) {
            // routed as a controller, e.g. compiled by another language, or an interface
            // implemented by introduction advice, e.g. a declarative HTTP client
            return;
        }
        resource(beanDefinition).methods().add(method);
    }

    /**
     * The resource of a bean definition, by the class of the resource, not the one of its AOP
     * proxy.
     */
    @SuppressWarnings("unchecked")
    private <B> Resource<B> resource(BeanDefinition<B> beanDefinition) {
        Class<?> type = beanDefinition instanceof ProxyBeanDefinition<?> proxy ? proxy.getTargetType() : beanDefinition.getBeanType();
        return (Resource<B>) resources.computeIfAbsent(type, t -> new Resource<>(beanDefinition, new ArrayList<>()));
    }

    @Override
    public void routes(HttpRouteBuilder routes) {
        // the resources of each application, under its path
        for (JaxRsApplicationScope scope : beanContext.getBean(JaxRsApplications.class).scopes()) {
            support.routes(routes, scope, group -> {
                Routes<@Nullable Void> root = new GroupRoutes<>(group, false);
                rootResources(scope).forEach((type, resource) -> {
                    if (scope.isRegistered(type)) {
                        route(root, type, resource);
                    }
                });
            });
        }
    }

    private <B> void route(Routes<@Nullable Void> routes, Class<?> type, Root<B> root) {
        String rootPath = root.metadata().stringValue(Path.class).orElse("");
        // the root resource class is selected first by the specificity of its @Path, also when
        // empty: the templates of located targets have none
        String rootPrefix = strip(rootPath);
        // a singleton is not created per request: its @Context members are proxies of the current request
        JaxRsResourceFactory.RequestType<B> requestType = root.shared() ? null : resourceFactory.requestType(root.type(), root.definition());
        MatchedSegments rootSegments = MatchedSegments.of(rootPath);
        Map<String, Integer> rootVariables = ScopedPathVariables.occurrences(rootPath);
        Supplier<B> instances = root.instances();
        Instances<@Nullable Void, B> instance = requestType == null
            ? (request, pathVariables, form, target) -> support.matched(request,
                root.shared() ? instances.get()
                    : root.definition() != null ? resourceFactory.ownedBean(request, root.type()) : resourceFactory.owned(request, instances.get()),
                rootSegments.count(pathVariables))
            : (request, pathVariables, form, target) -> {
                // its path parameters are the ones of its @Path; its matrix parameters are of the
                // last segment of the request, as the TCK expects (JAXRSClientIT.matrixParamOnFieldTest)
                return support.matched(request, resourceFactory.create(requestType, request, ScopedPathVariables.of(pathVariables, rootVariables), form),
                    rootSegments.count(pathVariables));
            };
        declare(routes, type, root.methods(), rootPrefix, instance, requestType != null && requestType.usesForm(),
            requestType != null && requestType.encodedForm());
    }

    /**
     * The routes of the class of a target a locator located at runtime: the routes of the class
     * relative to the prefix of the locator, whose handlers get the target. One instance per
     * class, as the router keeps a route table per instance.
     *
     * @param type The class of the target
     * @return The routes
     */
    LocatedRoutes<?> locatedRoutes(Class<?> type) {
        return locatedRoutes.computeIfAbsent(type, this::newLocatedRoutes);
    }

    private <T> LocatedRoutes<T> newLocatedRoutes(Class<T> type) {
        return new LocatedRoutes<>() {
            @Override
            public Argument<T> targetType() {
                return Argument.of(type);
            }

            @Override
            public void routes(LocatedHttpRouteBuilder<T> routes) {
                support.locatedRoutes(routes, group -> {
                    Instances<T, T> instances = (request, pathVariables, form, target) -> Objects.requireNonNull(target, "target");
                    declare(new GroupRoutes<T>(group, true), type, methods(type), null, instances, false, false);
                });
            }
        };
    }

    /**
     * The root resources: the processed bean definitions, and the classes and instances of the
     * {@code Application}.
     */
    private Map<Class<?>, Root<?>> rootResources(JaxRsApplicationScope scope) {
        Map<Class<?>, Root<?>> roots = new LinkedHashMap<>();
        Application application = scope.application();
        Map<Class<?>, Object> singletons = new LinkedHashMap<>();
        if (application != null) {
            for (Object singleton : application.getSingletons()) {
                singletons.put(singleton.getClass(), singleton);
            }
        }
        // the instances of the application are its resources (JAX-RS 2.3), also when it is not
        // started by the Java SE bootstrap, which registers them as beans
        singletons.forEach((type, singleton) -> {
            Root<?> root = singletonRoot(singleton);
            if (root != null) {
                roots.put(type, root);
            }
        });
        resources.forEach((type, resource) -> {
            // a class without a @Path is a sub-resource (JAX-RS 3.1), also when the application lists it
            if (!roots.containsKey(type) && resource.definition().hasAnnotation(Path.class)) {
                roots.put(type, root(resource));
            }
        });
        // the resources the annotation processor did not describe, e.g. the instances of an
        // application the Java SE bootstrap registers as beans: routed from their introspection
        for (BeanDefinition<?> definition : beanContext.getBeanDefinitions(Qualifiers.byStereotype(Path.class))) {
            if (!definition.hasStereotype(Controller.class) && !definition.hasStereotype(INTRODUCTION)
                && !roots.containsKey(definition.getBeanType())) {
                Root<?> root = beanRoot(definition);
                if (root != null) {
                    roots.put(definition.getBeanType(), root);
                }
            }
        }
        if (application != null) {
            for (Class<?> type : application.getClasses()) {
                if (!roots.containsKey(type)) {
                    Root<?> root = classRoot(type);
                    if (root != null) {
                        roots.put(type, root);
                    }
                }
            }
        }
        return roots;
    }

    private <B> Root<B> root(Resource<B> resource) {
        BeanDefinition<B> definition = resource.definition();
        List<JaxRsMethod<B>> methods = new ArrayList<>();
        for (ExecutableMethod<B, ?> method : resource.methods()) {
            methods.add(new JaxRsMethod<>(method.getMethodName(), method.getArguments(), method.getReturnType().asArgument(),
                methodMetadata(method.getAnnotationMetadata()), method));
        }
        return new Root<>(definition.getBeanType(), definition, definition.getAnnotationMetadata(), methods, resourceFactory.instances(definition), definition.isSingleton());
    }

    private <B> @Nullable Root<B> beanRoot(BeanDefinition<B> definition) {
        Class<B> type = definition.getBeanType();
        BeanIntrospection<B> introspection = introspection(type);
        if (introspection == null) {
            return null;
        }
        List<JaxRsMethod<B>> methods = methods(introspection);
        return methods.isEmpty() ? null
            : new Root<>(type, definition, definition.getAnnotationMetadata(), methods, resourceFactory.instances(definition), definition.isSingleton());
    }

    /**
     * The root resource of an instance of the application: a singleton, whose {@code @Context}
     * fields are injected once, with proxies of the current request.
     */
    @SuppressWarnings("unchecked")
    private <T> @Nullable Root<T> singletonRoot(T singleton) {
        Class<T> type = (Class<T>) singleton.getClass();
        if (!classMetadata(type).hasAnnotation(Path.class)) {
            // e.g. a provider, or a sub-resource
            return null;
        }
        List<JaxRsMethod<T>> methods = methods(type);
        if (methods.isEmpty()) {
            return null;
        }
        JaxRsReflection.get().injectFields(singleton, Context.class, contextType -> beanContext.findBean(contextType).orElse(null));
        return new Root<>(type, null, classMetadata(type), methods, () -> singleton, true);
    }

    /**
     * The root resource of a class of the application that is not a bean: a class the
     * annotation processors never saw.
     */
    private <T> @Nullable Root<T> classRoot(Class<T> type) {
        BeanIntrospection<T> introspection = introspection(type);
        if (introspection == null || !isRootResource(introspection)) {
            return null;
        }
        return new Root<>(type, null, introspection.getAnnotationMetadata(), methods(introspection),
            () -> beanContext.inject(introspection.instantiate()), false);
    }

    private static boolean isRootResource(BeanIntrospection<?> introspection) {
        // a class without a @Path is a sub-resource (JAX-RS 3.1)
        return introspection.hasAnnotation(Path.class);
    }

    /**
     * The introspection of a class: generated, or else reflective, for a class the annotation
     * processor never saw.
     */
    private static <T> @Nullable BeanIntrospection<T> introspection(Class<T> type) {
        return JaxRsReflection.get().introspection(type);
    }

    /**
     * The resource methods and sub-resource locators of a class: of its bean definition, else of
     * its introspection.
     */
    private <T> List<JaxRsMethod<T>> methods(Class<T> type) {
        BeanDefinition<T> definition = beanContext.findBeanDefinition(type).orElse(null);
        if (definition != null && !definition.hasStereotype(Controller.class)) {
            List<JaxRsMethod<T>> methods = executableMethods(definition);
            if (!methods.isEmpty()) {
                return methods;
            }
        }
        BeanIntrospection<T> introspection = introspection(type);
        return introspection == null ? List.of() : methods(introspection);
    }

    private static <T> List<JaxRsMethod<T>> executableMethods(BeanDefinition<T> definition) {
        List<JaxRsMethod<T>> methods = new ArrayList<>();
        for (ExecutableMethod<T, ?> method : definition.getExecutableMethods()) {
            AnnotationMetadata metadata = methodMetadata(method.getAnnotationMetadata());
            if (metadata.hasStereotype(JaxRsResourceMethod.class)) {
                methods.add(new JaxRsMethod<>(method.getMethodName(), method.getArguments(), method.getReturnType().asArgument(),
                    metadata, method));
            }
        }
        return methods;
    }

    private static <T> List<JaxRsMethod<T>> methods(BeanIntrospection<T> introspection) {
        List<JaxRsMethod<T>> methods = new ArrayList<>();
        for (BeanMethod<T, Object> method : introspection.getBeanMethods()) {
            AnnotationMetadata metadata = methodMetadata(method.getAnnotationMetadata());
            // marked by the annotation processor, else a public method of a class it never saw
            boolean routed = metadata.hasStereotype(JaxRsResourceMethod.class)
                || httpMethod(metadata) != null || metadata.hasDeclaredAnnotation(Path.class);
            if (routed) {
                methods.add(new JaxRsMethod<>(method.getName(), method.getArguments(), method.getReturnType().asArgument(),
                    metadata, method));
            }
        }
        return methods;
    }

    /**
     * The annotations of a method, without the ones of its class.
     */
    private static AnnotationMetadata methodMetadata(AnnotationMetadata metadata) {
        return metadata instanceof AnnotationMetadataHierarchy hierarchy ? hierarchy.getDeclaredMetadata() : metadata;
    }

    /**
     * Declare the routes of the resource methods and locators of a class.
     */
    private <L, B> void declare(Routes<L> routes, Class<?> type, List<JaxRsMethod<B>> methods, @Nullable String root,
                                Instances<L, B> instances, boolean rootUsesForm, boolean rootEncodedForm) {
        AnnotationMetadata classMetadata = classMetadata(type);
        boolean typeUsesResourceContext = usesResourceContext(type);
        for (JaxRsMethod<B> method : methods) {
            AnnotationMetadata metadata = method.metadata();
            String httpMethod = httpMethod(metadata);
            String methodPath = metadata.stringValue(Path.class).orElse(null);
            if (httpMethod != null) {
                String path = template("", methodPath == null ? "" : methodPath);
                // a method with a @Path is a sub-resource method, also with @Path("/") (JAX-RS 3.7.2, step 2(a))
                boolean subResourceMethod = methodPath != null;
                ResourceMethod<B> resourceMethod = resourceMethod(type, classMetadata, method, httpMethod,
                    () -> routes.template(root, path, false, subResourceMethod));
                if (resourceMethod != null) {
                    boolean usesResourceContext = typeUsesResourceContext
                        || Arrays.stream(method.arguments()).anyMatch(argument -> usesResourceContext(argument, 0));
                    route(routes, classMetadata, resourceMethod, instances, rootUsesForm, rootEncodedForm, usesResourceContext);
                }
            } else if (methodPath != null) {
                // a resource method is selected before a locator: the template of its prefix knows it is one
                locator(routes, classMetadata, method, () -> routes.template(root, template("", methodPath), true, false), instances,
                    rootUsesForm, rootEncodedForm);
            }
        }
    }

    private AnnotationMetadata classMetadata(Class<?> type) {
        Resource<?> resource = resources.get(type);
        if (resource != null) {
            return resource.definition().getAnnotationMetadata();
        }
        BeanIntrospection<?> introspection = introspection(type);
        return introspection == null ? AnnotationMetadata.EMPTY_METADATA : introspection.getAnnotationMetadata();
    }

    /**
     * Route a sub-resource locator. A locator is located by the router, which matches the rest
     * of the path with the routes of the class of the target it returns, once it selected the
     * locator (JAX-RS 3.7.2, step 2): the target may be of a subclass of the declared type
     * (JAX-RS 3.4.1), and the locator reads its parameters from its own prefix. A locator that
     * reads a form parameter, or one of a resource that does, reads the form before it locates
     * its target, and the located routes read the same form. A locator that returns a class
     * creates an instance of exactly that class.
     */
    private <L, B> void locator(Routes<L> routes, AnnotationMetadata classMetadata, JaxRsMethod<B> method, Supplier<RouteTemplate> prefixTemplate,
                                Instances<L, B> instances, boolean rootUsesForm, boolean rootEncodedForm) {
        Argument<?>[] arguments = arguments(method);
        Reader[] readers = new Reader[arguments.length];
        boolean usesForm = rootUsesForm;
        boolean encodedForm = rootEncodedForm;
        for (int i = 0; i < arguments.length; i++) {
            Argument<?> argument = arguments[i];
            if (!JaxRsResourceFactory.isRequestAnnotated(argument.getAnnotationMetadata())) {
                LOG.info("The JAX-RS sub-resource locator {} has a parameter that is not read from the request: it is not routed", method.name());
                return;
            }
            readers[i] = reader(argument, method.metadata(), classMetadata);
            usesForm |= JaxRsResourceFactory.usesForm(argument);
            encodedForm |= JaxRsResourceFactory.usesEncodedForm(argument, encoded(argument, method.metadata(), classMetadata));
        }
        // the application of the routes of the target it locates, which have none
        JaxRsApplicationScope scope = support.declaring();
        Locator<L> locator = (request, pathVariables, target, form) -> {
            if (scope != null) {
                request.setAttribute(JaxRsApplicationScope.ATTRIBUTE, scope);
            }
            // the captures of its locator route: where its variables and the rest of the path are
            RouteCaptures captures = LocatedRoutes.locatorRouteCapture(pathVariables);
            int segments = support.locatorSegments(request, captures);
            // the provenance of its variables, for UriInfo and PathSegment parameters: the located route
            // has only the last value of a variable that repeats
            JaxRsMatched.addLocator(request, pathVariables, captures, segments);
            B instance = instances.get(request, pathVariables, form, target);
            return support.matched(request, locate(method, instance, readers, request, pathVariables, form, segments), segments);
        };
        routes.locate(executor(method.metadata(), classMetadata), prefixTemplate.get(), usesForm, encodedForm, locator);
    }

    /**
     * The name of the executor a locator runs on, off the event loop as it
     * may block: the one of its {@code @ExecuteOn}, or of its class, like a resource method,
     * otherwise {@link TaskExecutors#BLOCKING}.
     */
    private static String executor(AnnotationMetadata methodMetadata, AnnotationMetadata classMetadata) {
        return methodMetadata.stringValue(ExecuteOn.class)
            .or(() -> classMetadata.stringValue(ExecuteOn.class))
            .orElse(TaskExecutors.BLOCKING);
    }

    /**
     * Call a locator: its target, or an instance created for the request of the class it returns.
     * Its matrix parameters are the ones of the last segment it matched, see
     * {@link JaxRsRouteSupport#MATCHED_SEGMENTS}.
     */
    private <B> Object locate(JaxRsMethod<B> method, B instance, Reader[] readers, HttpRequest<?> request, PathVariables pathVariables,
                              @Nullable FormData form, int segments) {
        JaxRsResourceValidation validation = validation();
        validation.validateResource(instance);
        Object[] arguments = new Object[readers.length];
        Object previous = request.getAttribute(JaxRsRouteSupport.MATCHED_SEGMENTS).orElse(null);
        request.setAttribute(JaxRsRouteSupport.MATCHED_SEGMENTS, segments);
        try {
            for (int i = 0; i < readers.length; i++) {
                arguments[i] = readers[i].read(request, pathVariables, form, null);
            }
        } finally {
            if (previous == null) {
                request.removeAttribute(JaxRsRouteSupport.MATCHED_SEGMENTS, Object.class);
            } else {
                request.setAttribute(JaxRsRouteSupport.MATCHED_SEGMENTS, previous);
            }
        }
        validation.validateParameters(instance, method.name(), method.executable(), method.returnType(), arguments);
        // a locator returning null is a 404; while it runs, UriInfo#getMatchedURIs ends with its prefix
        Object result;
        JaxRsMatched.locating(request, segments);
        try {
            result = method.executable().invoke(instance, arguments);
        } finally {
            JaxRsMatched.locating(request, null);
        }
        Object target = support.located(result);
        if (target instanceof Class<?> targetClass) {
            // the locator returned the class: an instance is created for the request
            return resourceFactory.createLocated(targetClass, request, pathVariables, form);
        }
        return target;
    }

    /**
     * A resource of {@code ResourceContext.getResource} for a request, see
     * {@link JaxRsResourceFactory#resource}.
     *
     * @param type          The class of the resource
     * @param request       The request
     * @param pathVariables The path variables of the request
     * @param <T>           The type
     * @return The resource
     */
    <T> T resource(Class<T> type, HttpRequest<?> request, PathVariables pathVariables) {
        return resourceFactory.resource(type, request, pathVariables);
    }

    /**
     * Initialize a resource of {@code ResourceContext.initResource} for a request, see
     * {@link JaxRsResourceFactory#initResource}.
     *
     * @param resource      The resource
     * @param request       The request
     * @param pathVariables The path variables of the request
     * @param <T>           The type
     * @return The resource
     */
    <T> T initResource(T resource, HttpRequest<?> request, PathVariables pathVariables) {
        return resourceFactory.initResource(resource, request, pathVariables);
    }

    private <L, B> void route(Routes<L> routes, AnnotationMetadata classMetadata, ResourceMethod<B> method, Instances<L, B> instances,
                              boolean chainUsesForm, boolean chainEncodedForm, boolean usesResourceContext) {
        String name = method.httpMethod();
        Declaration declaration = new Declaration(name, method.template(), method.metadata(), method.responseType());
        boolean body = method.entity() >= 0 && !method.formEntity() && !"GET".equals(name);
        boolean usesForm = method.usesForm() || chainUsesForm;
        // the form is read raw for an @Encoded form parameter of the method, or of a resource or locator up to it
        boolean encodedForm = method.encodedForm() || chainEncodedForm;
        // a form is read for a method that can have one and reads no entity
        boolean form = method.form() || (usesForm && !NO_BODY_METHODS.contains(name) && method.entity() < 0);
        // the resources of the ResourceContext read the form of the entity: a method that reads
        // neither reads the entity for them, whatever its type
        boolean contextEntity = usesResourceContext && !form && !body && !NO_BODY_METHODS.contains(name);
        body |= contextEntity;
        // a route that reads the entity and form parameters, or the entity of a method that uses
        // the ResourceContext: the form is parsed from the bytes of the entity, read once
        boolean entityForm = body && !form && (usesForm || usesResourceContext);
        // with its raw values for an @Encoded form parameter, or the @Encoded form members of the resources of the ResourceContext,
        // also for a form read apart from the entity
        boolean rawEntityForm = encodedForm || usesResourceContext;
        if (method.events()) {
            boolean readsBody = body;
            routes.handleEvents(declaration, (request, pathVariables, target, requestBody, events) -> {
                // the response starts on the first event (JAX-RS 9.5): the method runs apart, as it
                // may wait for its events to be sent
                JaxRsSseEventSink sink = support.sseEventSink(request, events);
                CompletionStage<?> called;
                if (form) {
                    called = support.formAsync(request, pathVariables, requestBody, rawEntityForm,
                        (readRequest, readPathVariables, value) -> callEvents(method, instances, readRequest, readPathVariables, target, value, null, sink));
                } else if (readsBody) {
                    called = support.entityAsync(request, pathVariables, requestBody,
                        (readRequest, readPathVariables, value) -> callEvents(method, instances, readRequest, readPathVariables, target,
                            entityForm ? support.entityForm(readRequest, value) : null, value, sink));
                } else {
                    called = CompletableFuture.supplyAsync(() -> callEvents(method, instances, request, pathVariables, target, null, null, sink),
                        support.executor(request));
                }
                called.whenComplete((ignored, failure) -> {
                    if (failure != null) {
                        eventsFailed(sink, failure);
                    }
                });
            });
        } else if (method.async()) {
            if (form) {
                routes.handleAsync(declaration, (request, pathVariables, target, requestBody) -> support.formAsync(request, pathVariables, requestBody,
                    rawEntityForm, (readRequest, readPathVariables, value) -> callAsync(method, instances, readRequest, readPathVariables, target, value, null)));
            } else if (body) {
                // the entity is read by the router, the method runs on its executor
                routes.handleEntityAsync(declaration, executor(method.method().metadata(), classMetadata),
                    (request, pathVariables, target, value) -> callAsync(method, instances, request, pathVariables, target,
                        entityForm ? support.entityForm(request, value) : null, value));
            } else {
                // the body is not read
                routes.handleAsync(declaration, (request, pathVariables, target, requestBody) ->
                    callAsync(method, instances, request, pathVariables, target, null, null));
            }
        } else if (form && encodedForm && method.formEntity()) {
            // the form of the entity, with its raw values: an url-encoded form, the only one with encoded values
            routes.handleEntity(declaration, (request, pathVariables, target, value) ->
                call(method, instances, request, pathVariables, target, support.entityForm(request, value), null));
        } else if (form && (encodedForm || usesResourceContext)) {
            // an @Encoded form parameter, or the resources of the ResourceContext that may have @Encoded form members:
            // an url-encoded form, the only one with encoded values, is read with its raw view, whose raw values the
            // @Encoded form parameters read; a multipart form is read as it is
            routes.handleAsync(declaration, (request, pathVariables, target, requestBody) -> support.formAsync(request, pathVariables, requestBody,
                true, (readRequest, readPathVariables, value) -> CompletableFuture.completedFuture(
                    call(method, instances, readRequest, readPathVariables, target, value, null))));
        } else if (form) {
            routes.handleForm(declaration, (request, pathVariables, target, value) ->
                call(method, instances, request, pathVariables, target, support.filteredForm(request, value), null));
        } else if (body) {
            routes.handleEntity(declaration, (request, pathVariables, target, value) ->
                call(method, instances, request, pathVariables, target, entityForm ? support.entityForm(request, value) : null, value));
        } else {
            routes.handle(declaration, (request, pathVariables, target, value) ->
                call(method, instances, request, pathVariables, target, null, null));
        }
    }

    /**
     * Call a resource method and convert its result to the response.
     */
    private <L, B> HttpResponse<?> call(ResourceMethod<B> method, Instances<L, B> instances, HttpRequest<?> request,
                                        PathVariables pathVariables, @Nullable L target, @Nullable FormData form,
                                        byte @Nullable [] body) throws Exception {
        Object result = invoke(method, instances, request, pathVariables, target, form, body);
        return method.completion().complete(request, pathVariables, method.converter().convert(request, result));
    }

    /**
     * Call a resource method with an event sink: its result, or the one of its stage for an
     * asynchronous method, answers the request unless its first event started the event stream.
     */
    private <L, B> CompletionStage<HttpResponse<?>> callEvents(ResourceMethod<B> method, Instances<L, B> instances, HttpRequest<?> request,
                                                               PathVariables pathVariables, @Nullable L target, @Nullable FormData form,
                                                               byte @Nullable [] body, JaxRsSseEventSink sink) {
        try {
            if (method.async()) {
                callAsync(method, instances, request, pathVariables, target, form, body).whenComplete((value, failure) -> {
                    if (failure == null) {
                        eventsReturned(sink, value);
                    } else {
                        eventsFailed(sink, failure);
                    }
                });
            } else {
                eventsReturned(sink, call(method, instances, request, pathVariables, target, form, body));
            }
        } catch (Exception e) {
            eventsFailed(sink, e);
        }
        return CompletableFuture.completedFuture(null);
    }

    /**
     * The response of a resource method with an event sink: an error answers the request instead
     * of the events, if none was sent yet; the headers of a success are those of the event stream.
     */
    private static void eventsReturned(JaxRsSseEventSink sink, HttpResponse<?> response) {
        SseEmitter events = sink.events();
        try {
            if (response.code() >= 300) {
                events.respond(response);
                return;
            }
            for (Map.Entry<String, List<String>> header : response.getHeaders()) {
                if (!HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(header.getKey()) && !HttpHeaders.CONTENT_LENGTH.equalsIgnoreCase(header.getKey())) {
                    for (String value : header.getValue()) {
                        events.header(header.getKey(), value);
                    }
                }
            }
            // the response is sent when the method returns, not with the first event, which may come much later
            sink.start();
        } catch (IllegalStateException e) {
            // the events started, or the stream ended: the response was sent
        }
    }

    /**
     * A failure of a resource method with an event sink: answered by the error routes before its
     * first event, ends the event stream after.
     */
    private static void eventsFailed(JaxRsSseEventSink sink, Throwable failure) {
        sink.events().fail(failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure);
    }

    /**
     * Call an asynchronous resource method: the stage of its response.
     */
    private <L, B> CompletionStage<HttpResponse<?>> callAsync(ResourceMethod<B> method, Instances<L, B> instances, HttpRequest<?> request,
                                                             PathVariables pathVariables, @Nullable L target, @Nullable FormData form,
                                                             byte @Nullable [] body) throws Exception {
        if (method.suspended()) {
            return callSuspended(method, instances, request, pathVariables, target, form, body);
        }
        CompletionStage<?> stage = (CompletionStage<?>) invoke(method, instances, request, pathVariables, target, form, body);
        if (stage == null) {
            throw new IllegalStateException("The asynchronous resource method " + method.method().name() + " returned no stage");
        }
        Converter converter = method.converter();
        Completion completion = method.completion();
        // the value of the stage is negotiated like the result of a method that is not asynchronous
        // in the context of the request
        Executor inRequest = inRequest(request);
        CompletableFuture<HttpResponse<?>> response = new CompletableFuture<>();
        stage.whenComplete((value, failure) -> inRequest.execute(() -> {
            if (failure != null) {
                response.completeExceptionally(failure);
                return;
            }
            HttpResponse<?> converted;
            try {
                converted = completion.complete(request, pathVariables, converter.convert(request, value));
            } catch (Throwable e) {
                response.completeExceptionally(e);
                return;
            }
            response.complete(converted);
        }));
        return response;
    }

    /**
     * Runs a task in the context of a request on the blocking executor, e.g. when the application
     * completes an asynchronous response: the response is converted there, the writers may block,
     * also when the response is completed on an event loop, and they may read the request, e.g.
     * its {@code UriInfo} (JAX-RS 10.1). Without that executor, the task runs on the calling thread.
     */
    private Executor inRequest(HttpRequest<?> request) {
        PropagatedContext context = PropagatedContext.getOrEmpty();
        return task -> {
            Runnable run = () -> {
                try (PropagatedContext.Scope ignored = context.propagate()) {
                    ServerRequestContext.with(request, task);
                }
            };
            Executor executor = callbackExecutor.get();
            if (executor != null) {
                try {
                    executor.execute(run);
                    return;
                } catch (RejectedExecutionException e) {
                    // the executor is shut down: run on this thread
                }
            }
            run.run();
        };
    }

    /**
     * Call a resource method with a {@code @Suspended} asynchronous response (JAX-RS 8.2): the stage
     * of the response it is resumed with.
     */
    private <L, B> CompletionStage<HttpResponse<?>> callSuspended(ResourceMethod<B> method, Instances<L, B> instances, HttpRequest<?> request,
                                                                 PathVariables pathVariables, @Nullable L target, @Nullable FormData form,
                                                                 byte @Nullable [] body) {
        Converter converter = method.converter();
        Completion completion = method.completion();
        // the resumed value is negotiated like the result of a method that is not asynchronous
        JaxRsAsyncResponse asyncResponse = new JaxRsAsyncResponse(
            value -> completion.complete(request, pathVariables, converter.convert(request, value)), scheduler, callbackExecutor, inRequest(request));
        request.setAttribute(ASYNC_RESPONSE, asyncResponse);
        // the completion and connection callbacks, if the server reports the response and the client
        asyncResponse.bind(request);
        try {
            invoke(method, instances, request, pathVariables, target, form, body);
        } catch (Exception e) {
            // answered like an exception the response is resumed with
            if (!asyncResponse.resume(e)) {
                LOG.warn("The JAX-RS resource method {} failed after its asynchronous response was resumed", method.method().name(), e);
            }
        }
        return asyncResponse.response();
    }

    /**
     * Get the instance, read the parameters and call a resource method.
     */
    private <L, B> @Nullable Object invoke(ResourceMethod<B> method, Instances<L, B> instances, HttpRequest<?> request,
                                           PathVariables pathVariables, @Nullable L target, @Nullable FormData form,
                                           byte @Nullable [] body) throws Exception {
        if (method.consumes()) {
            // an unparseable content type matches none of the consumed types
            support.consumable(request);
        }
        if (form != null) {
            // for the resources of the ResourceContext
            request.setAttribute(FORM, form);
        }
        B instance = instances.get(request, pathVariables, form, target);
        JaxRsResourceValidation validation = validation();
        // its fields and properties, then its parameters, then its return value (JAX-RS 7.6)
        validation.validateResource(instance);
        Reader[] readers = method.readers();
        Object[] arguments = new Object[readers.length];
        for (int i = 0; i < readers.length; i++) {
            arguments[i] = readers[i].read(request, pathVariables, form, body);
        }
        JaxRsMethod<B> called = method.method();
        validation.validateParameters(instance, called.name(), called.executable(), called.returnType(), arguments);
        Object result = called.executable().invoke(instance, arguments);
        return validation.validateReturnValue(instance, called.name(), called.executable(), called.returnType(), result);
    }

    /**
     * The Bean Validation of the resources, when it is on the classpath (JAX-RS chapter 7).
     */
    private JaxRsResourceValidation validation() {
        JaxRsResourceValidation validation = resourceValidation;
        if (validation == null) {
            validation = beanContext.findBean(JaxRsResourceValidation.class).orElse(JaxRsResourceValidation.NONE);
            resourceValidation = validation;
        }
        return validation;
    }

    /**
     * How to convert the result of a method to its response, selected from its declared type.
     */
    private Converter converter(Argument<?> type, boolean async) {
        Class<?> raw = type.getType();
        if (raw == void.class || (raw == Void.class && !async)) {
            return (request, result) -> support.noContent();
        }
        if (raw == Object.class || type.isTypeVariable()) {
            // known only at runtime
            return (request, result) -> support.anyResponse(result);
        }
        if (Response.class.isAssignableFrom(raw)) {
            return (request, result) -> support.jaxRsResponse((Response) result);
        }
        if (HttpResponse.class.isAssignableFrom(raw)) {
            return (request, result) -> support.httpResponse((HttpResponse<?>) result);
        }
        if (GenericEntity.class.isAssignableFrom(raw)) {
            // the type of the generic entity selects the message body writer
            return (request, result) -> support.genericEntityResponse(request, (GenericEntity<?>) result);
        }
        // the declared type of the route selects the message body writer, see responseType
        // with the class of the entity as its raw type, see genericEntityResponse
        return (request, result) -> support.genericEntityResponse(request, result, type);
    }

    /**
     * The declared type of the entity of a method, {@code null} for a method that returns a
     * response, a generic entity, no entity or an entity known only at runtime.
     */
    private static @Nullable Argument<?> responseType(Argument<?> type) {
        Class<?> raw = type.getType();
        if (raw == void.class || raw == Void.class || raw == Object.class || type.isTypeVariable()
            || Response.class.isAssignableFrom(raw) || HttpResponse.class.isAssignableFrom(raw)
            || GenericEntity.class.isAssignableFrom(raw)) {
            return null;
        }
        return type;
    }

    /**
     * How to complete the response of a method, or the value of the stage of an asynchronous one.
     */
    private Completion completion(List<String> produces, Argument<?> returnType) {
        if (!produces.isEmpty()) {
            List<MediaType> producedTypes = new ArrayList<>(produces.size());
            for (String produced : produces) {
                producedTypes.add(new MediaType(produced));
            }
            // the entity has the negotiated type, also when a HEAD request drops it (JAX-RS 3.8)
            return (request, pathVariables, response) -> support.produced(request, pathVariables, response, producedTypes, returnType);
        }
        // the type of the response from the JAX-RS writers of its entity
        return (request, pathVariables, response) -> support.negotiate(request, response, returnType);
    }

    private <B> @Nullable ResourceMethod<B> resourceMethod(Class<?> owner, AnnotationMetadata classMetadata,
                                                           JaxRsMethod<B> method, String httpMethod, Supplier<RouteTemplate> template) {
        Argument<?>[] arguments = arguments(method);
        Reader[] readers = new Reader[arguments.length];
        boolean suspended = false;
        boolean form = false;
        boolean usesForm = false;
        boolean encodedForm = false;
        int entity = -1;
        for (int i = 0; i < arguments.length; i++) {
            Argument<?> argument = arguments[i];
            AnnotationMetadata metadata = argument.getAnnotationMetadata();
            if (metadata.hasAnnotation(Suspended.class)) {
                if (argument.getType() != AsyncResponse.class) {
                    LOG.error("The @Suspended parameter of the JAX-RS resource method {} is not an AsyncResponse: it is not routed", method.name());
                    return null;
                }
                // the asynchronous response of the call, see callSuspended
                readers[i] = (request, pathVariables, f, body) -> request.getAttribute(ASYNC_RESPONSE, AsyncResponse.class).orElse(null);
                suspended = true;
                continue;
            }
            if (metadata.hasAnnotation(FormParam.class) && NO_BODY_METHODS.contains(httpMethod)) {
                // no form without a body: the default, never the query (FormParam javadoc)
                readers[i] = reader(argument, method.metadata(), classMetadata);
            } else if (JaxRsResourceFactory.isRequestAnnotated(metadata)) {
                readers[i] = reader(argument, method.metadata(), classMetadata);
                form |= metadata.hasAnnotation(FormParam.class);
                usesForm |= metadata.hasAnnotation(BeanParam.class) && JaxRsResourceFactory.usesForm(argument);
                encodedForm |= (metadata.hasAnnotation(FormParam.class) && encoded(argument, method.metadata(), classMetadata))
                    || (metadata.hasAnnotation(BeanParam.class) && JaxRsResourceFactory.usesEncodedForm(argument.getType(), 0));
            } else if (CONTEXT_TYPES.contains(argument.getType().getName())) {
                String named = metadata.stringValue(NAMED).orElse(null);
                readers[i] = (request, pathVariables, f, body) -> support.context(request, argument, named);
            } else {
                if (entity >= 0) {
                    LOG.error("The JAX-RS resource method {} has more than one entity parameter: it is not routed", method.name());
                    return null;
                }
                entity = i;
            }
        }
        boolean formEntity = false;
        if (entity >= 0) {
            Argument<?> argument = arguments[entity];
            if (form) {
                Class<?> entityType = argument.getType();
                if (entityType != MultivaluedMap.class && entityType != Form.class) {
                    LOG.error("The entity of the JAX-RS resource method {} with @FormParam parameters must be a form: it is not routed", method.name());
                    return null;
                }
                formEntity = true;
                readers[entity] = (request, pathVariables, f, body) -> f == null ? null : support.formEntity(request, f, argument);
            } else {
                // the readers see the annotations of the parameter
                readers[entity] = (request, pathVariables, f, body) -> support.entity(request, body, argument);
            }
        }
        Argument<?> returnType = method.returnType();
        Class<?> returnClass = returnType.getType();
        // any stage, of the JDK or a subclass of the application (JAX-RS 8.2.2)
        boolean async = CompletionStage.class.isAssignableFrom(returnClass);
        // the type of the value of a stage of the JDK, whose type parameter is the one of the
        // stage; a subclass may have none or others, the writer is selected for its value
        boolean jdkStage = returnClass.getName().startsWith("java.util.concurrent.");
        Argument<?> valueType = !async ? returnType
            : jdkStage ? returnType.getFirstTypeVariable().orElse(Argument.OBJECT_ARGUMENT) : stageValueType(returnClass);
        if (valueType.getType() == Void.class && async) {
            valueType = Argument.VOID;
        }
        if (suspended) {
            // the response is resumed with a value known only at runtime, the result is ignored
            async = true;
            valueType = Argument.OBJECT_ARGUMENT;
        }
        List<String> produces = mediaTypes(method.metadata(), classMetadata, Produces.class);
        List<String> consumes = mediaTypes(method.metadata(), classMetadata, Consumes.class);
        JaxRsRouteSupport.RouteMetadata metadata = new JaxRsRouteSupport.RouteMetadata(owner, method.name(),
            Argument.toClassArray(method.arguments()), produces.toArray(String[]::new), consumes.toArray(String[]::new));
        return new ResourceMethod<>(method, httpMethod, template.get(), readers, form, formEntity, usesForm, encodedForm, entity, async,
            !produces.isEmpty(), !consumes.isEmpty(), converter(valueType, async), completion(produces, valueType), responseType(valueType), metadata,
            suspended);
    }

    /**
     * The type of the value of a stage subclass of the application: the type argument it gives
     * {@code CompletionStage}, if known, e.g. {@code List<String>} for a
     * {@code CompletableFuture<List<String>>} subclass.
     */
    private static Argument<?> stageValueType(Class<?> stageClass) {
        Argument<?> stage = JaxRsReflection.get().resolveGeneric(stageClass, CompletionStage.class);
        return stage == null ? Argument.OBJECT_ARGUMENT : stage.getFirstTypeVariable().orElse(Argument.OBJECT_ARGUMENT);
    }

    /**
     * The parameters of a method, with the annotations JAX-RS gives them (section 3.6): a method
     * that declares a JAX-RS annotation itself inherits none from the method it overrides, on the
     * method or its parameters.
     */
    private static Argument<?>[] arguments(JaxRsMethod<?> method) {
        Argument<?>[] arguments = method.arguments();
        boolean declares = false;
        for (String name : method.metadata().getDeclaredMetadata().getAnnotationNames()) {
            if (name.startsWith("jakarta.ws.rs.")) {
                declares = true;
                break;
            }
        }
        if (!declares) {
            return arguments;
        }
        Argument<?>[] declared = new Argument<?>[arguments.length];
        for (int i = 0; i < arguments.length; i++) {
            Argument<?> argument = arguments[i];
            AnnotationMetadata own = argument.getAnnotationMetadata().getDeclaredMetadata();
            declared[i] = own == argument.getAnnotationMetadata() ? argument
                : Argument.of(argument.getType(), argument.getName(), own, argument.getTypeParameters());
        }
        return declared;
    }

    private Reader reader(Argument<?> argument, AnnotationMetadata methodMetadata, AnnotationMetadata classMetadata) {
        JaxRsParameterBinding.ValueReader reader = support.reader(argument.getAnnotationMetadata(), argument, encoded(argument, methodMetadata, classMetadata));
        if (reader == null) {
            return (request, pathVariables, form, body) -> null;
        }
        return (request, pathVariables, form, body) -> reader.read(request, pathVariables, form);
    }

    /**
     * @return Whether a parameter is {@code @Encoded}, or its method, or its class
     */
    private static boolean encoded(Argument<?> argument, AnnotationMetadata methodMetadata, AnnotationMetadata classMetadata) {
        return argument.getAnnotationMetadata().hasAnnotation(Encoded.class) || methodMetadata.hasAnnotation(Encoded.class)
            || classMetadata.hasAnnotation(Encoded.class);
    }

    /**
     * The request method of a resource method: a standard one by its name in upper case, like
     * the router matches it, a custom one as it is spelled, method names are case-sensitive
     * (RFC 9110, 9.1).
     */
    private static @Nullable String httpMethod(AnnotationMetadata metadata) {
        return metadata.stringValue(HttpMethod.class).map(name -> io.micronaut.http.HttpMethod.parse(name) == io.micronaut.http.HttpMethod.CUSTOM
            ? name : name.toUpperCase(Locale.ENGLISH)).orElse(null);
    }

    private static List<String> mediaTypes(AnnotationMetadata methodMetadata, AnnotationMetadata classMetadata,
                                           Class<? extends Annotation> annotation) {
        String[] values = methodMetadata.stringValues(annotation);
        if (values.length == 0 && !methodMetadata(methodMetadata).hasAnnotation(annotation)) {
            // an explicitly empty annotation of the method is the default, not the one of its class
            values = classMetadata.stringValues(annotation);
        }
        List<String> mediaTypes = new ArrayList<>();
        for (String value : values) {
            // a comma in a quoted parameter value does not separate media types
            mediaTypes.addAll(HeaderElement.splitList(value));
        }
        return mediaTypes;
    }

    /**
     * @param type A resource class
     * @return Whether it has a {@link ResourceContext} injected in a constructor, field or setter
     */
    private boolean usesResourceContext(Class<?> type) {
        BeanDefinition<?> definition = beanContext.findBeanDefinition(type).orElse(null);
        if (definition != null && (definition.getInjectedFields().stream().anyMatch(field -> field.getType() == ResourceContext.class)
            || definition.getInjectedMethods().stream()
                .anyMatch(injected -> Arrays.stream(injected.getArguments()).anyMatch(argument -> argument.getType() == ResourceContext.class))
            || Arrays.stream(definition.getConstructor().getArguments()).anyMatch(argument -> argument.getType() == ResourceContext.class))) {
            return true;
        }
        return usesResourceContext(type, 0);
    }

    /**
     * @param argument A parameter, constructor argument or property
     * @param depth    The depth of the bean parameters it is in
     * @return Whether it is a {@link ResourceContext}, or a {@code @BeanParam} that has one injected
     */
    private boolean usesResourceContext(Argument<?> argument, int depth) {
        return argument.getType() == ResourceContext.class
            || argument.getAnnotationMetadata().hasAnnotation(BeanParam.class) && usesResourceContext(argument.getType(), depth + 1);
    }

    /**
     * @return Whether an introspected class, or a {@code @BeanParam} nested in it, has a {@link ResourceContext} injected
     */
    private boolean usesResourceContext(Class<?> type, int depth) {
        BeanIntrospection<?> introspection = depth > 8 ? null : introspection(type);
        return introspection != null
            && (introspection.getBeanProperties().stream().anyMatch(property -> usesResourceContext(property.asArgument(), depth))
            || Arrays.stream(introspection.getConstructorArguments()).anyMatch(argument -> usesResourceContext(argument, depth)));
    }

    /**
     * A route template in the language of JAX-RS: the paths joined by a slash.
     */
    static String template(String prefix, String path) {
        StringBuilder template = new StringBuilder();
        for (String part : new String[]{prefix, path}) {
            String trimmed = strip(part);
            if (!trimmed.isEmpty()) {
                template.append('/').append(trimmed);
            }
        }
        return template.isEmpty() ? "/" : template.toString();
    }

    /**
     * The number of path segments a template matches, a variable with a regular expression
     * counted as one.
     */
    static int segments(String template) {
        int segments = 0;
        int depth = 0;
        boolean inSegment = false;
        for (int i = 0; i < template.length(); i++) {
            char c = template.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
            }
            if (c == '/' && depth == 0) {
                inSegment = false;
            } else if (!inSegment) {
                inSegment = true;
                segments++;
            }
        }
        return segments;
    }

    private static String strip(String path) {
        int start = 0;
        int end = path.length();
        while (start < end && path.charAt(start) == '/') {
            start++;
        }
        while (end > start && path.charAt(end - 1) == '/') {
            end--;
        }
        return path.substring(start, end);
    }

    /**
     * The number of path segments a template matched: its segments, plus the further segments
     * the values of its variables with a regular expression span, e.g. two for {@code a/b} of
     * {@code {rest: .+}}.
     *
     * @param literal        The segments of the template, a variable with a regular expression
     *                       counted as one
     * @param regexVariables The variables with a regular expression, in their order in the
     *                       template
     */
    private record MatchedSegments(int literal, List<String> regexVariables) {

        static MatchedSegments of(String template) {
            return new MatchedSegments(segments(template), regexVariables(template));
        }

        /**
         * @return The names of the variables with a regular expression, in their order in the
         * template: the regular expression of a variable can have braces
         */
        private static List<String> regexVariables(String template) {
            List<String> names = new ArrayList<>();
            int i = 0;
            while (i < template.length()) {
                if (template.charAt(i) != '{') {
                    i++;
                    continue;
                }
                int depth = 1;
                int end = i + 1;
                while (end < template.length() && depth > 0) {
                    char c = template.charAt(end);
                    if (c == '{') {
                        depth++;
                    } else if (c == '}') {
                        depth--;
                    }
                    end++;
                }
                String variable = template.substring(i + 1, Math.max(i + 1, end - 1));
                int colon = variable.indexOf(':');
                if (colon >= 0) {
                    names.add(variable.substring(0, colon).trim());
                }
                i = end;
            }
            return List.copyOf(names);
        }

        /**
         * @param pathVariables The variables of the matched route, whose template starts with
         *                      the template of these segments
         * @return The number of segments matched
         */
        int count(PathVariables pathVariables) {
            if (regexVariables.isEmpty()) {
                return literal;
            }
            PathVariables raw = pathVariables.raw();
            int count = literal;
            Map<String, Integer> seen = new HashMap<>();
            for (String name : regexVariables) {
                // the occurrences of a variable that repeats are named from the last one, which
                // may follow in the rest of the template
                int occurrence = seen.merge(name, 1, Integer::sum);
                int occurrences = 1;
                while (raw.findString(JaxRsRouteTemplateEngine.repeated(name, occurrences)).isPresent()) {
                    occurrences++;
                }
                int fromLast = occurrences - occurrence;
                String value = raw.findString(fromLast <= 0 ? name : JaxRsRouteTemplateEngine.repeated(name, fromLast)).orElse("");
                for (int i = 0; i < value.length(); i++) {
                    if (value.charAt(i) == '/') {
                        count++;
                    }
                }
            }
            return count;
        }
    }

    /**
     * Converts the result of a method to its response.
     */
    @FunctionalInterface
    private interface Converter {
        HttpResponse<?> convert(HttpRequest<?> request, @Nullable Object result);
    }

    /**
     * Completes the response of a method with its media type.
     */
    @FunctionalInterface
    private interface Completion {
        HttpResponse<?> complete(HttpRequest<?> request, PathVariables pathVariables, HttpResponse<?> response);
    }

    /**
     * Gets the instance a route calls.
     *
     * @param <L> The type of the target the route is located on, {@code Void} for a root route
     * @param <B> The type of the instance
     */
    @FunctionalInterface
    private interface Instances<L, B> {
        B get(HttpRequest<?> request, PathVariables pathVariables, @Nullable FormData form, @Nullable L target) throws Exception;
    }

    /**
     * Handles a request of a route, with the target it is located on and its entity or form.
     *
     * @param <L> The type of the target
     * @param <V> The type of the entity or form
     */
    @FunctionalInterface
    private interface Handler<L, V> {
        HttpResponse<?> handle(HttpRequest<?> request, PathVariables pathVariables, @Nullable L target, @Nullable V value) throws Exception;
    }

    /**
     * Handles a request of an asynchronous route, with the target it is located on.
     *
     * @param <L> The type of the target
     */
    @FunctionalInterface
    private interface AsyncHandler<L> {
        CompletionStage<? extends HttpResponse<?>> handle(HttpRequest<?> request, PathVariables pathVariables,
                                                          @Nullable L target, AsyncRequestBody body) throws Exception;
    }

    /**
     * Handles a request of an asynchronous route with the entity the router read.
     *
     * @param <L> The type of the target
     */
    @FunctionalInterface
    private interface AsyncEntityHandler<L> {
        CompletionStage<? extends HttpResponse<?>> handle(HttpRequest<?> request, PathVariables pathVariables,
                                                          @Nullable L target, byte @Nullable [] entity) throws Exception;
    }

    /**
     * Handles a request of an event stream route, with the target it is located on.
     *
     * @param <L> The type of the target
     */
    @FunctionalInterface
    private interface EventsHandler<L> {
        void handle(HttpRequest<?> request, PathVariables pathVariables, @Nullable L target, AsyncRequestBody body, SseEmitter events) throws Exception;
    }

    /**
     * Locates the target of a locator, with the form it read, {@code null} if it reads none.
     *
     * @param <L> The type of the target the locator is located on
     */
    @FunctionalInterface
    private interface Locator<L> {
        @Nullable Object locate(HttpRequest<?> request, PathVariables pathVariables, @Nullable L target, @Nullable FormData form) throws Exception;
    }

    /**
     * The declaration of a route: the HTTP method and the template of a resource method, its
     * metadata and the declared type of its entity.
     *
     * @param method       The name of the HTTP method
     * @param template     The template
     * @param metadata     The metadata of the resource method
     * @param responseType The declared type of the entity, or {@code null}
     */
    private record Declaration(String method, RouteTemplate template, JaxRsRouteSupport.RouteMetadata metadata, @Nullable Argument<?> responseType) {
    }

    /**
     * Declares the routes of a class: the root routes, or the routes of a class located at runtime,
     * whose handlers get the target. The routes are in a group with the templates and the route
     * selection of JAX-RS.
     *
     * @param <L> The type of the target, {@code Void} for the root routes
     */
    private interface Routes<L> {

        RouteTemplate template(@Nullable String root, String path, boolean locator, boolean subResourceMethod);

        void handle(Declaration route, Handler<L, Void> handler);

        void handleEntity(Declaration route, Handler<L, byte[]> handler);

        void handleForm(Declaration route, Handler<L, FormData> handler);

        void handleAsync(Declaration route, AsyncHandler<L> handler);

        void handleEntityAsync(Declaration route, String executor, AsyncEntityHandler<L> handler);

        void handleEvents(Declaration route, EventsHandler<L> handler);

        void locate(String executor, RouteTemplate prefix, boolean form, boolean rawForm, Locator<L> locator);
    }

    /**
     * The routes of a group: the root routes, or the routes of a class located at runtime, whose
     * handlers get the target, {@code null} for a root route.
     *
     * @param <L> The type of the target
     */
    private final class GroupRoutes<L> implements Routes<L> {
        private final HttpRouteScope routes;
        private final boolean located;

        GroupRoutes(HttpRouteScope routes, boolean located) {
            this.routes = routes;
            this.located = located;
        }

        @Override
        public RouteTemplate template(@Nullable String root, String path, boolean locator, boolean subResourceMethod) {
            return support.template(root, path, locator, subResourceMethod);
        }

        /**
         * The route of a declaration, with its settings: the writer is selected for the declared
         * type of the entity, like the return type of a controller method.
         */
        private HttpRouteSpec spec(Declaration route) {
            HttpRouteSpec spec = support.configure(routes.route(route.method(), route.template()), route.metadata());
            return route.responseType() == null ? spec : spec.responseType(route.responseType());
        }

        @SuppressWarnings("unchecked")
        private static <L> @Nullable L target(PathVariables pathVariables) {
            return (L) LocatedRoutes.locatedTarget(pathVariables);
        }

        @Override
        public void handle(Declaration route, Handler<L, Void> handler) {
            spec(route).handle((request, pathVariables) -> handler.handle(request, pathVariables, target(pathVariables), null));
        }

        @Override
        public void handleEntity(Declaration route, Handler<L, byte[]> handler) {
            spec(route).body(JaxRsRouteSupport.ENTITY_ARGUMENT).handle((BodyRequestHandler<byte[]>) (request, pathVariables, body) ->
                handler.handle(request, pathVariables, target(pathVariables), body));
        }

        @Override
        public void handleForm(Declaration route, Handler<L, FormData> handler) {
            spec(route).form().handle((BodyRequestHandler<FormData>) (request, pathVariables, form) ->
                handler.handle(request, pathVariables, target(pathVariables), form));
        }

        @Override
        public void handleEntityAsync(Declaration route, String executor, AsyncEntityHandler<L> handler) {
            spec(route).executeOn(executor).body(JaxRsRouteSupport.ENTITY_ARGUMENT).handleAsync((AsyncBodyRequestHandler<byte[]>) (request, pathVariables, body) ->
                handler.handle(request, pathVariables, target(pathVariables), body));
        }

        @Override
        public void handleEvents(Declaration route, EventsHandler<L> handler) {
            spec(route).body().sse((SseBodyHandler<AsyncRequestBody>) (request, pathVariables, body, events) ->
                handler.handle(request, pathVariables, target(pathVariables), body, events));
        }

        @Override
        public void handleAsync(Declaration route, AsyncHandler<L> handler) {
            spec(route).body().handleAsync((AsyncBodyRequestHandler<AsyncRequestBody>) (request, pathVariables, body) ->
                handler.handle(request, pathVariables, target(pathVariables), body));
        }

        /**
         * The router does not select a locator route as JAX-RS does: a root resource class with a
         * more specific {@code @Path} that matches the path, but none of whose routes does, answers 404.
         */
        private boolean commits(HttpRequest<?> request, RouteTemplate prefix) {
            return located || support.commitsToLocator(request, prefix);
        }

        @Override
        public void locate(String executor, RouteTemplate prefix, boolean form, boolean rawForm, Locator<L> locator) {
            if (!form) {
                routes.<Object>locateOn(executor, prefix, (request, pathVariables) -> commits(request, prefix)
                    ? locator.locate(request, pathVariables, target(pathVariables), null) : null, support.locatedRoutes());
            } else {
                // with the raw view of an url-encoded form for @Encoded form parameters; the router
                // runs the locator on its executor once the form is read
                FormOptions options = rawForm ? FormOptions.defaults().withRawView() : FormOptions.defaults();
                routes.locator(prefix).executeOn(executor).form(options).<Object>locate((request, pathVariables, read) -> commits(request, prefix)
                    ? support.locateWithForm(request, read, value -> locator.locate(request, pathVariables, target(pathVariables), value))
                    : null, support.locatedRoutes());
            }
        }
    }

    /**
     * Reads the value of a parameter of a resource method.
     */
    @FunctionalInterface
    private interface Reader {
        @Nullable Object read(HttpRequest<?> request, PathVariables pathVariables, @Nullable FormData form, byte @Nullable [] body);
    }

    /**
     * A resource: its bean definition, and its executable resource methods and locators.
     *
     * @param definition The bean definition
     * @param methods    The methods
     * @param <B>        The type of the bean
     */
    private record Resource<B>(BeanDefinition<B> definition, List<ExecutableMethod<B, ?>> methods) {
    }

    /**
     * A root resource.
     *
     * @param type       Its class
     * @param definition Its bean definition, {@code null} for a class the processor never saw
     * @param metadata   The annotations of its class
     * @param methods    Its resource methods and locators
     * @param instances  Gets its instance
     * @param shared     Whether it is a singleton, not created per request
     * @param <B>        Its type
     */
    private record Root<B>(Class<B> type, @Nullable BeanDefinition<B> definition, AnnotationMetadata metadata,
                           List<JaxRsMethod<B>> methods, Supplier<B> instances, boolean shared) {
    }

    /**
     * A resource method or a locator, an executable method of a bean definition or an
     * introspection.
     *
     * @param name       The name
     * @param arguments  The parameters
     * @param returnType The return type
     * @param metadata   The annotations of the method
     * @param executable Calls it
     * @param <B>        The type of the instances it is called on
     */
    @SuppressWarnings("java:S6218") // never compared: the identity of its arrays is enough
    private record JaxRsMethod<B>(String name, Argument<?>[] arguments, Argument<?> returnType, AnnotationMetadata metadata,
                                  Executable<B, ?> executable) {
    }

    /**
     * A resource method, and how to call it.
     *
     * @param method     The method
     * @param httpMethod The name of its HTTP method
     * @param template   Its template
     * @param readers    How to read its parameters
     * @param form       Whether it has form parameters
     * @param formEntity Whether its entity is the form
     * @param usesForm   Whether a bean parameter reads the form
     * @param encodedForm Whether it has {@code @Encoded} form parameters, which need the raw values of the form
     * @param entity     The index of its entity parameter, -1 without one
     * @param async      Whether it returns a stage of its result
     * @param produces   Whether it declares the media types it produces
     * @param consumes   Whether it declares the media types it consumes
     * @param converter  Converts its result to its response
     * @param completion Completes its response
     * @param responseType The declared type of its entity, {@code null} for none
     * @param metadata   Its route metadata
     * @param suspended  Whether it has a {@code @Suspended} asynchronous response
     * @param <B>        The type of the instances it is called on
     */
    @SuppressWarnings("java:S6218") // never compared: the identity of its arrays is enough
    private record ResourceMethod<B>(JaxRsMethod<B> method, String httpMethod, RouteTemplate template, Reader[] readers, boolean form,
                                     boolean formEntity, boolean usesForm, boolean encodedForm, int entity, boolean async, boolean produces,
                                     boolean consumes, Converter converter, Completion completion, @Nullable Argument<?> responseType,
                                     JaxRsRouteSupport.RouteMetadata metadata, boolean suspended) {

        /**
         * @return Whether the method has an event sink parameter (JAX-RS 9.3)
         */
        boolean events() {
            for (Argument<?> argument : method.arguments()) {
                if (argument.getType() == SseEventSink.class) {
                    return true;
                }
            }
            return false;
        }
    }

}
