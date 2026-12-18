package net.teamfruit.eewbot;

import net.teamfruit.eewbot.entity.webhooksender.WebhookSenderRequest;
import net.teamfruit.eewbot.registry.config.ConfigV2;
import org.apache.commons.lang3.StringUtils;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

/** Existing webhook-sender transport shared by delivery and local Interactions. */
public final class WebhookSenderClient {

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

    private final HttpClient httpClient;
    private final URI address;
    private final String[] header;

    public WebhookSenderClient(HttpClient httpClient, ConfigV2.WebhookSender config) {
        this.httpClient = httpClient;
        this.header = parseHeader(config.getCustomHeader());
        this.address = StringUtils.isNotEmpty(config.getAddress()) ? URI.create(config.getAddress()) : null;
    }

    public boolean isConfigured() {
        return this.address != null;
    }

    public HttpResponse<String> send(List<WebhookSenderRequest> requests) throws IOException, InterruptedException {
        return this.httpClient.send(sendRequest(requests), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * Send an already serialized JSON array of webhook-sender requests.
     */
    public HttpResponse<String> send(byte[] requestsJson) throws IOException, InterruptedException {
        return this.httpClient.send(sendRequest(HttpRequest.BodyPublishers.ofByteArray(requestsJson)), HttpResponse.BodyHandlers.ofString());
    }

    public int sendSingle(WebhookSenderRequest request) throws IOException, InterruptedException {
        return this.httpClient.send(sendRequest(List.of(request)), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    public HttpResponse<String> getNotFounds() throws IOException, InterruptedException {
        return this.httpClient.send(request("/api/notfounds").GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest sendRequest(List<WebhookSenderRequest> requests) {
        return sendRequest(HttpRequest.BodyPublishers.ofString(Codecs.GSON.toJson(requests)));
    }

    private HttpRequest sendRequest(HttpRequest.BodyPublisher body) {
        return request("/api/send")
                .header("Content-Type", "application/json")
                .POST(body)
                .build();
    }

    private HttpRequest.Builder request(String path) {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(replacePathPreservingQuery(this.address, path))
                // A stalled sender must fail so delivery can fall back to direct webhooks.
                .timeout(REQUEST_TIMEOUT)
                .header("User-Agent", "EEWBot");
        if (this.header.length > 0) builder.headers(this.header);
        return builder;
    }

    private static URI replacePathPreservingQuery(URI base, String path) {
        try {
            return new URI(base.getScheme(), base.getRawAuthority(), path, base.getRawQuery(), null);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Invalid URI: " + base + " with path " + path, e);
        }
    }

    private static String[] parseHeader(String customHeader) {
        if (StringUtils.isBlank(customHeader)) return new String[0];
        String[] header = customHeader.split(":", 2);
        if (header.length != 2 || StringUtils.isBlank(header[0]) || StringUtils.isBlank(header[1])) {
            Log.logger.warn("Ignoring invalid webhook sender custom header");
            return new String[0];
        }
        return new String[]{header[0].trim(), header[1].trim()};
    }
}
