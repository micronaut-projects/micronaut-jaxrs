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
package io.micronaut.jaxrs.processor;

import io.micronaut.core.annotation.AnnotationUtil;
import io.micronaut.core.annotation.AnnotationValue;
import io.micronaut.core.annotation.AnnotationValueBuilder;
import io.micronaut.core.annotation.Creator;
import io.micronaut.core.annotation.Internal;
import io.micronaut.core.annotation.Introspected;
import io.micronaut.core.annotation.NextMajorVersion;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import io.micronaut.core.bind.annotation.Bindable;
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Body;
import io.micronaut.http.annotation.Consumes;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.CookieValue;
import io.micronaut.http.annotation.Header;
import io.micronaut.http.annotation.HttpMethodMapping;
import io.micronaut.http.annotation.PathVariable;
import io.micronaut.http.annotation.Produces;
import io.micronaut.http.annotation.UriMapping;
import io.micronaut.inject.ast.ClassElement;
import io.micronaut.inject.ast.ConstructorElement;
import io.micronaut.inject.ast.ElementQuery;
import io.micronaut.inject.ast.FieldElement;
import io.micronaut.inject.ast.MethodElement;
import io.micronaut.inject.ast.ParameterElement;
import io.micronaut.inject.ast.TypedElement;
import io.micronaut.inject.visitor.TypeElementVisitor;
import io.micronaut.inject.visitor.VisitorContext;
import io.micronaut.context.annotation.BeanProperties;
import io.micronaut.context.annotation.Parameter;
import io.micronaut.context.annotation.Prototype;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.Encoded;
import jakarta.ws.rs.FormParam;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.MatrixParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.Provider;

import java.lang.annotation.Annotation;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * A type element visitor that turns a JAX-RS path into a controller.
 *
 * @author graemerocher
 * @since 1.0
 */
@Internal
public class JaxRsTypeElementVisitor implements TypeElementVisitor<Object, Object> {

    public static final int POSITION = 200;
    private static final Class<?>[] BINDABLE_TYPES = new Class<?>[] {Context.class, SecurityContext.class, UriInfo.class};
    // Backwards compatibility: the types of the unannotated parameters that are context values,
    // not the entity, the same as JaxRsRuntimeRoutes.CONTEXT_TYPES
    @NextMajorVersion("Allow only inject values annotated with @Context")
    private static final Set<String> JAX_RS_BINDING_TYPES = Set.of(
        HttpHeaders.class.getName(),
        Cookie.class.getName(),
        SecurityContext.class.getName(),
        UriInfo.class.getName(),
        "jakarta.ws.rs.core.Request",
        "jakarta.ws.rs.core.Application",
        "jakarta.ws.rs.core.Configuration",
        "jakarta.ws.rs.ext.Providers",
        "jakarta.ws.rs.container.ResourceContext",
        "jakarta.ws.rs.container.ResourceInfo",
        "io.micronaut.http.HttpRequest",
        "jakarta.servlet.ServletContext",
        "jakarta.servlet.ServletRequest",
        "jakarta.servlet.http.HttpServletRequest",
        "jakarta.servlet.ServletResponse",
        "jakarta.servlet.http.HttpServletResponse",
        "jakarta.servlet.ServletConfig"
    );
    @Nullable
    private ClassElement currentClassElement;
    private boolean runtimeRoutes;
    // whether the class visited is a provider: its members are not the ones of a resource
    private boolean provider;
    private final StringConversions stringConversions = new StringConversions();

    @Override
    public int getOrder() {
        return POSITION; // higher priority to ensure mutations visible
    }

    @NonNull
    @Override
    public VisitorKind getVisitorKind() {
        return VisitorKind.ISOLATING;
    }

    @Override
    public Set<String> getSupportedAnnotationNames() {
        return Collections.singleton("jakarta.ws.rs.*");
    }

    @Override
    public void visitClass(ClassElement element, VisitorContext context) {
        currentClassElement = element;
        provider = element.hasStereotype(Provider.class);
        if (provider) {
            if (element.isEnum()) {
                return;
            }
            if (!element.hasStereotype(AnnotationUtil.SCOPE)) {
                // a provider is a singleton (JAX-RS 4.1.1), unless it declares another scope
                element.annotate(Singleton.class);
            }
            element.annotate(Named.class);
            if (!element.isAbstract()) {
                // its annotations, e.g. @Priority, and its @Context fields and setters, which an
                // instance registered by the application is injected with, without reflection
                introspect(element);
            }
            if (!element.isAbstract()) {
                // the type arguments of the provider interfaces it implements, e.g. the T of a
                // ContextResolver<T>, without reflection
                context.importTypeHierarchy(element, element);
                providerConstructor(element);
            }
            return;
        }
        JaxRsAnnotationInheritance.normalizeClass(element);
        stringConversions.generate(element, context);
        if (element.isAssignable(Application.class) && !element.isAbstract()) {
            // its @ApplicationPath, constructor and @Context members, without reflection
            introspect(element);
        }
        // the @Path of a class maps to the annotation of a resource method or locator: the
        // methods of the class are not all resource methods
        element.removeStereotype(PathAnnotationMapper.RESOURCE_METHOD);
        element.removeAnnotation(PathAnnotationMapper.RESOURCE_METHOD);
        introspectResourcePath(element);
        if (!runtimeRoutes) {
            // the runtime routes need the JAX-RS server: a compilation without it keeps the resources as controllers
            if (element.hasAnnotation(Path.class) && !element.isAbstract()) {
                context.warn("micronaut-jaxrs-server is not on the compilation classpath: the JAX-RS resource is routed as a Micronaut controller, "
                    + "without the JAX-RS resource lifecycle, @MatrixParam, @BeanParam, @Encoded and request fields", element);
                element.stringValue(Path.class).ifPresent(p -> {
                    element.annotate(Controller.class, builder -> builder.value(p));
                    element.annotate(UriMapping.class, builder -> builder.value(p));
                });
            }
            return;
        }
        // the members and methods of the class, read once: the mutations below do not change them
        JaxRsResources.Analysis analysis = JaxRsResources.analyze(element);
        boolean resource = analysis.resource();
        if ((analysis.routed() || analysis.createdPerRequest()) && !element.isInterface()) {
            // the target of a sub-resource locator, or a resource created per request, also one
            // without resource methods: the runtime routes read its resource methods, locators,
            // constructor and request members
            introspect(element);
        }
        ConstructorElement beanParamConstructor = resource || element.isAssignable(Application.class) ? null
            : JaxRsResources.beanParamConstructor(element);
        if (!resource && !element.isAbstract() && !element.isInterface()
            && (!analysis.requestMembers().isEmpty() || beanParamConstructor != null)) {
            // a @BeanParam type: initialized at runtime from its introspection, with the values of the request,
            // created with its public constructor of the most parameters read from the request
            if (beanParamConstructor != null
                && element.getEnclosedElements(ElementQuery.CONSTRUCTORS).stream().noneMatch(c -> c.hasAnnotation(Creator.class))) {
                beanParamConstructor.annotate(Creator.class);
            }
            introspect(element);
            return;
        }
        if (!element.isAbstract() && !element.isInterface() && !element.hasStereotype(Controller.class) && resource) {
            // a resource or a sub-resource: a bean whose methods are routed at runtime. JAX-RS
            // creates a resource for every request, unless it has a scope, e.g. a singleton
            ConstructorElement requestConstructor = analysis.requestConstructor();
            boolean shared = analysis.shared();
            if (!element.hasStereotype(AnnotationUtil.SCOPE)) {
                element.annotate(Prototype.class);
            }
            if (shared && !analysis.requestMembers().stream().allMatch(member -> member.hasAnnotation(Context.class))) {
                context.warn("The values of the request in the fields and setters of a singleton resource are not injected: only its @Context ones are, with proxies of the current request", element);
            }
            if (requestConstructor != null) {
                requestConstructor.annotate(Inject.class);
                for (ParameterElement parameter : requestConstructor.getParameters()) {
                    if (shared && JaxRsResources.isRequestAnnotated(parameter) && !parameter.hasAnnotation(Context.class)) {
                        // a singleton is created once: there is no request to read the value from
                        context.fail("A singleton resource cannot read values of the request in its constructor: "
                            + "only its @Context parameters are injected, with proxies of the current request", parameter);
                        continue;
                    }
                    // a singleton gets proxies of the current request as its @Context values
                    if (JaxRsResources.isRequestAnnotated(parameter) && !shared) {
                        parameter.annotate(Parameter.class);
                        if (!parameter.isPrimitive()) {
                            parameter.annotate(Nullable.class);
                        }
                    }
                }
            }
        }
    }

    /**
     * The constructor a provider is created with: the public one with the most parameters, which
     * are all {@code @Context} ones (JAX-RS 4.1.3), unless one is annotated with {@code @Inject}.
     */
    private static void providerConstructor(ClassElement element) {
        List<ConstructorElement> constructors = element.getEnclosedElements(ElementQuery.CONSTRUCTORS);
        if (constructors.size() < 2 || constructors.stream().anyMatch(c -> c.hasAnnotation(Inject.class))) {
            return;
        }
        ConstructorElement selected = null;
        for (ConstructorElement constructor : constructors) {
            if (constructor.isPublic() && Arrays.stream(constructor.getParameters()).allMatch(p -> p.hasAnnotation(Context.class))
                && (selected == null || constructor.getParameters().length > selected.getParameters().length)) {
                selected = constructor;
            }
        }
        if (selected != null) {
            // also a no-arg one: the bean context does not choose among several constructors
            selected.annotate(Inject.class);
        }
    }

    @Override
    public void visitMethod(MethodElement element, VisitorContext context) {
        JaxRsAnnotationInheritance.normalizeMethod(element);
        if (provider) {
            return;
        }
        if (runtimeRoutes && element.hasAnnotation(Context.class) && !element.hasStereotype(HttpMethod.class)
            && JaxRsResources.isCreatedPerRequest(element.getOwningType())) {
            // a setter injected by the runtime routes
            element.removeAnnotation(Inject.class);
        }
        // the methods of an interface are public without the modifier
        boolean isPublic = element.isPublic() || element.getDeclaringType().isInterface() && !element.isPrivate();
        if (runtimeRoutes && !isPublic && (element.hasStereotype(HttpMethod.class) || element.hasDeclaredAnnotation(Path.class))) {
            // routed at runtime only when public
            element.removeStereotype(PathAnnotationMapper.RESOURCE_METHOD);
            element.removeAnnotation(PathAnnotationMapper.RESOURCE_METHOD);
            // not a resource method nor a sub-resource locator: only public methods are (JAX-RS 3.3.1),
            // the runtime routes leave it out
            context.warn("The method is not public, so it is not a JAX-RS resource method or sub-resource locator, and it is not routed", element);
        }
        if (element.hasStereotype(HttpMethod.class) && element.isPrivate() && runtimeRoutes) {
            // a private method cannot be executable
            element.removeAnnotationIf(annotation -> annotation.getAnnotationName().startsWith("io.micronaut.http.annotation."));
            return;
        }
        if (runtimeRoutes && isPublic && element.hasStereotype(HttpMethodMapping.class) && !element.getOwningType().hasStereotype(Controller.class)
            && !element.getDeclaringType().isInterface()) {
            // routed at runtime with its JAX-RS annotations, not as the method of a controller: the
            // route validation of the controllers does not apply, e.g. a path variable may be read
            // from a field
            element.removeStereotype(HttpMethodMapping.class);
            element.removeAnnotation(HttpMethodMapping.class);
        }
        if (element.hasStereotype(HttpMethod.class)) {
            if (!runtimeRoutes && currentClassElement != null && !currentClassElement.hasAnnotation(Controller.class) && !currentClassElement.isAbstract()) {
                currentClassElement.annotate(Controller.class);
            }
            if ((currentClassElement == null || !currentClassElement.hasAnnotation(Produces.class)) &&
                !element.hasAnnotation(Produces.class)) {
                element.annotate(Produces.class, b -> b.values(MediaType.ALL));
            }
            if ((currentClassElement == null || !currentClassElement.hasAnnotation(Consumes.class)) &&
                !element.hasAnnotation(Consumes.class)) {
                element.annotate(Consumes.class, b -> b.values(MediaType.ALL));
            }
            final ParameterElement[] parameters = element.getParameters();
            for (ParameterElement parameter : parameters) {
                final List<Class<? extends Annotation>> unsupported = getUnsupportedParameterAnnotations();
                for (Class<? extends Annotation> annType : unsupported) {
                    if (parameter.hasAnnotation(annType)) {
                        context.fail("Unsupported JAX-RS annotation used on method: " + annType.getName(), parameter);
                    }
                }
                visitParamOrField(parameter);
                String parameterTypeName = parameter.getType().getName();
                if (!JaxRsResources.isRequestAnnotated(parameter)
                    && !JAX_RS_BINDING_TYPES.contains(parameterTypeName)) {
                    // unannotated, implicit @Body
                    parameter.annotate(Body.class);
                    parameter.annotate(Nullable.class); // JAX-RS controller bodies are nullable by default
                }
            }
        }
    }

    @Override
    public void visitField(FieldElement element, VisitorContext context) {
        if (provider) {
            return;
        }
        visitParamOrField(element);
        if (runtimeRoutes) {
            // the runtime routes inject the fields of a type created per request
            if (element.hasAnnotation(Context.class) && JaxRsResources.isCreatedPerRequest(element.getOwningType())) {
                element.removeAnnotation(Inject.class);
            }
            return;
        }
        if (JaxRsResources.isParameterAnnotated(element)) {
            context.fail("Request scoped bean parameters are currently not supported", element); // todo
        }
    }

    private static void visitParamOrField(TypedElement parameter) {
        mapParam(parameter, HeaderParam.class, Header.class);
        mapParam(parameter, FormParam.class, Body.class);
        mapParam(parameter, CookieParam.class, CookieValue.class);
        mapParam(parameter, PathParam.class, PathVariable.class);
        if (parameter.hasAnnotation(QueryParam.class)) {
            annotateQueryParam(parameter);
        }
    }

    /**
     * Introspect a class with its fields and methods of any visibility, including its injection
     * points: its {@code @Context} fields and setters, mapped to {@code @Inject}, are set on an
     * instance that is not a bean. A class already annotated with {@code @Introspected} keeps its
     * members, it only includes its injection points.
     */
    private static void introspect(ClassElement element) {
        if (element.hasAnnotation(Introspected.class)) {
            element.annotate(Introspected.class, builder -> builder
                .member(BeanProperties.MEMBER_INCLUDE_INJECTED, true)
                .member("members", true));
        } else {
            element.annotate(Introspected.class, builder -> builder
                .member("accessKind", new Introspected.AccessKind[]{Introspected.AccessKind.FIELD, Introspected.AccessKind.METHOD})
                .member("visibility", new Introspected.Visibility[]{Introspected.Visibility.ANY})
                .member(BeanProperties.MEMBER_INCLUDE_INJECTED, true)
                .member("members", true));
        }
    }

    /**
     * Introspect a class annotated with {@code @Path}, also one without resource methods or
     * compiled without the server: {@code UriBuilder.path(Class)}, {@code Link.fromResource} and
     * {@code UriBuilder.path(Class, String)} read its path and the ones of its methods without
     * reflection.
     */
    private static void introspectResourcePath(ClassElement element) {
        if (element.hasAnnotation(Path.class) && !element.isInterface()) {
            introspect(element);
        }
    }

    private static void annotateQueryParam(TypedElement parameter) {
        AnnotationValueBuilder<QueryParam> builder = AnnotationValue.builder(QueryParam.class);
        annotateDefaultAndNullable(parameter, builder);
        parameter.annotate(
            builder
            .stereotype(AnnotationValue.builder(Bindable.class).build()).build()
        );
    }

    private static void annotateDefaultAndNullable(TypedElement parameter, AnnotationValueBuilder<?> builder) {
        if (!parameter.isNonNull()) {
            if (parameter.isPrimitive()) {
                if (parameter.getType().isAssignable(boolean.class)) {
                    builder.member("defaultValue", "false");
                } else {
                    builder.member("defaultValue", "0");
                }
            } else {
                parameter.annotate(Nullable.class);
            }
        }
    }

    private static <P extends Annotation> void mapParam(TypedElement parameter, Class<P> jakartaAnnotation, Class<? extends Annotation> mnAnnotation) {
        AnnotationValue<P> ann = parameter.getAnnotation(jakartaAnnotation);
        if (ann != null) {
            parameter.annotate(mnAnnotation, builder -> {
                ann.stringValue().ifPresent(builder::value);
                annotateDefaultAndNullable(parameter, builder);
            });
        }
    }

    private List<Class<? extends Annotation>> getUnsupportedParameterAnnotations() {
        return runtimeRoutes
            ? List.of()
            : Arrays.asList(MatrixParam.class, BeanParam.class, Encoded.class);
    }

    @Override
    public void start(VisitorContext visitorContext) {
        stringConversions.reset();
        runtimeRoutes = JaxRsResources.isSupported(visitorContext);
        currentClassElement = null;
        provider = false;
        for (Class<?> type : BINDABLE_TYPES) {
            visitorContext.getClassElement(type).ifPresent(bindable -> bindable.annotate(Bindable.class));
        }
    }
}
