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
package io.micronaut.jaxrs.servlet;

import io.micronaut.context.BeanContext;
import io.micronaut.core.convert.ArgumentConversionContext;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.bind.binders.TypedRequestArgumentBinder;
import io.micronaut.jaxrs.runtime.ext.bind.ContextAnnotationBinder;

import java.util.Collection;

/**
 * Extended the context annotation binder to support servlet types.
 *
 * @param <T> The generic type.
 * @author graemerocher
 * @since 4.6.0
 * @deprecated A {@code ServletContext} is bound by the JAX-RS runtime routes: this binder is no
 * longer a bean, and is kept only for binary compatibility.
 */
@Deprecated(since = "5.2.0", forRemoval = true)
public class ServletContextAnnotationBinder<T> extends ContextAnnotationBinder<T> {

    /**
     * Constructor to create a Context binder using all passed in argument binders.
     *
     * @param beanContext     The bean context
     * @param argumentBinders The argument binders
     * @since 3.3.0
     */
    protected ServletContextAnnotationBinder(BeanContext beanContext, Collection<TypedRequestArgumentBinder<?>> argumentBinders) {
        super(beanContext, argumentBinders);
    }

    @Override
    public BindingResult<T> bind(ArgumentConversionContext<T> context, HttpRequest<?> source) {
        // a ServletContext is bound by the runtime routes
        return super.bind(context, source);
    }
}
