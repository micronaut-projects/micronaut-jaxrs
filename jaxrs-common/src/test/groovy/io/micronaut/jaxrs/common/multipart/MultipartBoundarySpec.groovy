package io.micronaut.jaxrs.common.multipart

import jakarta.ws.rs.core.EntityPart
import jakarta.ws.rs.core.GenericType
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.MultivaluedHashMap
import spock.lang.Specification

import java.lang.annotation.Annotation

/**
 * The boundary of a multipart entity is written as is: one that is not valid (RFC 2046) is rejected.
 */
class MultipartBoundarySpec extends Specification {

    void "a boundary with a line break is rejected"() {
        given:
        def type = new MediaType("multipart", "form-data", [boundary: "b\r\nX-Injected: yes"])

        when:
        new JaxRsMultipartMessageBodyWriter().writeTo([], List, new GenericType<List<EntityPart>>() {}.type, new Annotation[0], type,
                new MultivaluedHashMap<String, Object>(), new ByteArrayOutputStream())

        then:
        thrown(IllegalArgumentException)
    }

    void "the boundary #boundary is valid: #valid"() {
        expect:
        JaxRsMultipartMessageBodyWriter.isValidBoundary(boundary) == valid

        where:
        boundary              | valid
        "Boundary_abc123"     | true
        "a'()+_,-./:=? b"     | true
        ""                    | false
        "ends with space "    | false
        "x" * 71              | false
        "semi;colon"          | false
    }
}
