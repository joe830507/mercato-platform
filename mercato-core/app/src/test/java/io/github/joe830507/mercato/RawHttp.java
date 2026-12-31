package io.github.joe830507.mercato;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** Sends requests exactly as given, including malformed ones that HTTP clients refuse to send. */
final class RawHttp {

    record Response(int status, String head, String body) {

        String contentType() {
            return header("Content-Type").orElse("");
        }

        Optional<String> header(String name) {
            return head.lines()
                    .filter(line -> line.regionMatches(true, 0, name + ":", 0, name.length() + 1))
                    .map(line -> line.substring(name.length() + 1).trim())
                    .findFirst();
        }
    }

    private RawHttp() {
    }

    static Response get(int port, String target, Map<String, String> headers) throws IOException {
        return send(port, "GET", target, headers, "");
    }

    /** Closes the sending side after the body, so a body shorter than announced ends early. */
    static Response send(int port, String method, String target, Map<String, String> headers, String body)
            throws IOException {
        StringBuilder request = new StringBuilder(method + " " + target + " HTTP/1.1\r\n"
                + "Host: localhost\r\nConnection: close\r\n");
        headers.forEach((name, value) -> request.append(name).append(": ").append(value).append("\r\n"));
        request.append("\r\n").append(body);
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.ISO_8859_1));
            socket.shutdownOutput();
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            int end = response.indexOf("\r\n\r\n");
            String head = response.substring(0, end);
            String received = response.substring(end + 4);
            return new Response(Integer.parseInt(response.substring(9, 12)), head,
                    head.toLowerCase(Locale.ROOT).contains("transfer-encoding: chunked") ? join(received) : received);
        }
    }

    /** Joins the chunks of an ASCII body. */
    private static String join(String chunks) {
        StringBuilder body = new StringBuilder();
        int position = 0;
        while (position < chunks.length()) {
            int lineEnd = chunks.indexOf("\r\n", position);
            int size = Integer.parseInt(chunks.substring(position, lineEnd), 16);
            body.append(chunks, lineEnd + 2, lineEnd + 2 + size);
            position = lineEnd + 4 + size;
        }
        return body.toString();
    }
}
