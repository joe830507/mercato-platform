package io.github.joe830507.mercato;

import io.github.joe830507.mercato.libs.observability.CorrelationId;
import java.io.IOException;
import java.util.Locale;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ErrorReportValve;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;

/**
 * Replaces Tomcat's HTML error page for requests it refuses before the application sees them (such as
 * {@code %zz} in the path) with the RFC 9457 format every other error uses. Tomcat creates the instance.
 */
public class ProblemReportValve extends ErrorReportValve {

    @Override
    protected void report(Request request, Response response, Throwable throwable) {
        HttpStatus status = HttpStatus.resolve(response.getStatus());
        if (status == null || !status.isError() || response.getContentWritten() > 0 || !response.setErrorReported()) {
            return;
        }
        String correlationId = correlationId(request, response);
        String code = switch (status) {
            case BAD_REQUEST -> "INVALID_REQUEST";
            case INTERNAL_SERVER_ERROR -> "INTERNAL_ERROR";
            default -> status.name();
        };
        // Nothing here comes from the request except the ID, whose characters need no escaping.
        String body = """
                {"type":"https://mercato.dev/problems/%s","title":"%s","status":%d,"detail":"%s",\
                "code":"%s","correlationId":"%s","details":{}}""".formatted(
                code.toLowerCase(Locale.ROOT).replace('_', '-'), status.getReasonPhrase(), status.value(),
                status.is4xxClientError() ? "The request could not be processed" : "An unexpected error occurred",
                code, correlationId);
        try {
            response.setHeader(CorrelationId.HEADER_NAME, correlationId);
            response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            response.getReporter().write(body);
            response.finishResponse();
        } catch (IOException | IllegalStateException ex) {
            // The client is gone or the response is already on its way; Tomcat's own page ignores this too.
        }
    }

    private static String correlationId(Request request, Response response) {
        String assigned = response.getHeader(CorrelationId.HEADER_NAME);
        String candidate = assigned != null ? assigned : request.getHeader(CorrelationId.HEADER_NAME);
        return CorrelationId.isValid(candidate) ? candidate : CorrelationId.generate();
    }
}
