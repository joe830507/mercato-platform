package io.github.joe830507.mercato;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Sends request targets exactly as given; {@link java.net.URI} refuses malformed ones such as {@code %zz}. */
final class RawHttp {

    record Response(int status, String contentType, String body) {
    }

    private RawHttp() {
    }

    @SuppressWarnings("deprecation") // The replacement goes through URI.
    static Response get(int port, String target, Map<String, String> headers) throws IOException {
        HttpURLConnection connection =
                (HttpURLConnection) new URL("http://localhost:" + port + target).openConnection();
        headers.forEach(connection::setRequestProperty);
        int status = connection.getResponseCode();
        try (InputStream body = status < 400 ? connection.getInputStream() : connection.getErrorStream()) {
            return new Response(status, connection.getContentType(),
                    body == null ? "" : new String(body.readAllBytes(), StandardCharsets.UTF_8));
        }
    }
}
