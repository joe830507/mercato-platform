package io.github.joe830507.mercato;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** Receives what {@link TestKeycloak} sends when both share a network. */
final class TestMailpit extends GenericContainer<TestMailpit> {

    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    TestMailpit(Network network) {
        super(DockerImageName.parse("axllent/mailpit:v1.33.1"));
        withNetwork(network);
        withNetworkAliases("mailpit");
        withExposedPorts(8025);
    }

    /** Texts of the messages sent to the address. */
    List<String> messagesTo(String email) throws Exception {
        List<String> texts = new ArrayList<>();
        for (JsonNode message : get("search?query=to:" + email).get("messages")) {
            texts.add(get("message/" + message.get("ID").asString()).get("Text").asString());
        }
        return texts;
    }

    private JsonNode get(String path) throws Exception {
        URI uri = URI.create("http://" + getHost() + ":" + getMappedPort(8025) + "/api/v1/" + path);
        return JSON.readTree(HTTP.send(
                HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString()).body());
    }
}
