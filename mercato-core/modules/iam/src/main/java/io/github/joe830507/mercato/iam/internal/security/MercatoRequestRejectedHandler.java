package io.github.joe830507.mercato.iam.internal.security;

import io.github.joe830507.mercato.iam.internal.web.ProblemDetails;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.web.firewall.RequestRejectedException;
import org.springframework.security.web.firewall.RequestRejectedHandler;
import tools.jackson.databind.ObjectMapper;

/**
 * Translates Spring Security {@link RequestRejectedException} (e.g. {@code StrictHttpFirewall}
 * rejections) into a unified RFC 9457 {@code 400 INVALID_REQUEST} JSON response without echoing
 * the rejected URI.
 */
public class MercatoRequestRejectedHandler implements RequestRejectedHandler {

    private static final Logger log = LoggerFactory.getLogger(MercatoRequestRejectedHandler.class);

    private final ObjectMapper objectMapper;

    public MercatoRequestRejectedHandler(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    @Override
    public void handle(
            HttpServletRequest request,
            HttpServletResponse response,
            RequestRejectedException requestRejectedException
    ) throws IOException {
        String correlationId = CorrelationIdFilter.resolve(request);
        response.setHeader(CorrelationIdFilter.HEADER_NAME, correlationId);
        log.warn("Request rejected by HTTP firewall (correlationId={})", correlationId);

        response.setStatus(HttpStatus.BAD_REQUEST.value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        objectMapper.writeValue(response.getWriter(), problem(correlationId));
    }

    /** The answer to every request the firewall rejects, wherever the rejection surfaces. */
    public static ProblemDetail problem(String correlationId) {
        return ProblemDetails.of(
                HttpStatus.BAD_REQUEST,
                "INVALID_REQUEST",
                "Bad Request",
                "The request was rejected due to invalid characters or structure",
                correlationId
        );
    }
}
