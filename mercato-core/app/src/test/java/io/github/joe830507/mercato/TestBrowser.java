package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Just enough of a browser for Keycloak's login pages: cookies, redirects and one form per page. It stops at a
 * redirect to the frontend, which does not run in tests.
 */
final class TestBrowser {

    private static final Pattern FORM = Pattern.compile("<form[^>]*\\saction=\"([^\"]+)\"");
    private static final Pattern INPUT = Pattern.compile("<input[^>]*>");
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    // Not java.net.CookieManager: it withholds secure cookies from http://localhost, unlike real browsers.
    private final Map<String, String> cookies = new HashMap<>();
    private URI address;
    private String page = "";

    TestBrowser open(String uri) throws Exception {
        return follow(HttpRequest.newBuilder(URI.create(uri)).GET(), URI.create(uri));
    }

    /** Opens the first link whose address contains the text. */
    TestBrowser click(String text) throws Exception {
        Matcher link = Pattern.compile("href=\"([^\"]*" + Pattern.quote(text) + "[^\"]*)\"").matcher(page);
        assertThat(link.find()).as("link to %s at %s: %s", text, address, page).isTrue();
        return open(address.resolve(unescape(link.group(1))).toString());
    }

    /** Sends the page's form with its hidden fields and the given pairs of names and values. */
    TestBrowser submit(String... namesAndValues) throws Exception {
        Matcher form = FORM.matcher(page);
        assertThat(form.find()).as("form at %s: %s", address, page).isTrue();
        Map<String, String> fields = new LinkedHashMap<>();
        Matcher inputs = INPUT.matcher(page);
        while (inputs.find()) {
            if (inputs.group().contains("type=\"hidden\"")) {
                fields.put(attribute(inputs.group(), "name"), attribute(inputs.group(), "value"));
            }
        }
        for (int i = 0; i < namesAndValues.length; i += 2) {
            fields.put(namesAndValues[i], namesAndValues[i + 1]);
        }
        String body = fields.entrySet().stream()
                .map(field -> field.getKey() + "=" + URLEncoder.encode(field.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        URI target = address.resolve(unescape(form.group(1)));
        return follow(HttpRequest.newBuilder(target).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)), target);
    }

    String hidden(String name) {
        Matcher input = Pattern.compile("<input[^>]*name=\"" + name + "\"[^>]*>").matcher(page);
        assertThat(input.find()).as("field %s at %s: %s", name, address, page).isTrue();
        return attribute(input.group(), "value");
    }

    boolean hasLinkTo(String uri) {
        return unescape(page).contains("href=\"" + uri + "\"");
    }

    /** The code an authenticator app shows for the secret: RFC 6238 with SHA-1, 30 seconds and 6 digits. */
    static String totp(String secret) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
        byte[] hash = mac.doFinal(ByteBuffer.allocate(8).putLong(System.currentTimeMillis() / 30_000).array());
        int code = ByteBuffer.wrap(hash, hash[hash.length - 1] & 0xf, 4).getInt() & 0x7fffffff;
        return "%06d".formatted(code % 1_000_000);
    }

    /** Whether Keycloak has sent the user back to the frontend with an authorization code. */
    boolean isSignedIn() {
        return address.getQuery() != null && address.getQuery().contains("code=");
    }

    @Override
    public String toString() {
        return address + "\n" + page;
    }

    private TestBrowser follow(HttpRequest.Builder request, URI uri) throws Exception {
        address = uri;
        while (true) {
            HttpRequest.Builder next = request;
            if (!cookies.isEmpty()) {
                next.header("Cookie", cookies.entrySet().stream()
                        .map(cookie -> cookie.getKey() + "=" + cookie.getValue()).collect(Collectors.joining("; ")));
            }
            HttpResponse<String> response = HTTP.send(next.build(), HttpResponse.BodyHandlers.ofString());
            for (String cookie : response.headers().allValues("Set-Cookie")) {
                String[] pair = cookie.split(";", 2)[0].split("=", 2);
                if (cookie.contains("Max-Age=0") || pair[1].isEmpty()) {
                    cookies.remove(pair[0]);
                } else {
                    cookies.put(pair[0], pair[1]);
                }
            }
            page = response.body();
            if (response.statusCode() / 100 != 3) {
                return this;
            }
            int port = address.getPort();
            address = address.resolve(response.headers().firstValue("Location").orElseThrow());
            if (address.getPort() != port) {
                return this;
            }
            request = HttpRequest.newBuilder(address).GET();
        }
    }

    private static String attribute(String tag, String name) {
        Matcher attribute = Pattern.compile("\\s" + name + "=\"([^\"]*)\"").matcher(tag);
        return attribute.find() ? unescape(attribute.group(1)) : "";
    }

    private static String unescape(String html) {
        return html.replace("&amp;", "&").replace("&#x2F;", "/").replace("&#x3D;", "=").replace("&quot;", "\"");
    }
}
