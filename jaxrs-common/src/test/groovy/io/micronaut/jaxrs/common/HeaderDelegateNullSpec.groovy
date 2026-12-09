package io.micronaut.jaxrs.common

import jakarta.ws.rs.core.Response
import spock.lang.Specification

/**
 * A header delegate rejects a null value with an IllegalArgumentException (JAX-RS, HeaderDelegate#toString).
 */
class HeaderDelegateNullSpec extends Specification {

    void "toString of null is an IllegalArgumentException for #delegate.class.simpleName"() {
        when:
        delegate.toString(null)

        then:
        thrown(IllegalArgumentException)

        where:
        delegate << [CacheControlDelegate.INSTANCE, new NewCookieHeaderDelegate(), new EntityTagDelegate()]
    }

    void "a link without a URI is an IllegalArgumentException"() {
        when:
        Response.ok().link((URI) null, "self")

        then:
        thrown(IllegalArgumentException)
    }
}
