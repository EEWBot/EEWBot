package net.teamfruit.eewbot;

import net.teamfruit.eewbot.entity.webhooksender.WebhookSenderRequest;
import net.teamfruit.eewbot.registry.destination.delivery.WebhookSenderBatch;
import net.teamfruit.eewbot.registry.config.ConfigV2;
import org.apache.commons.lang3.StringUtils;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Existing webhook-sender transport shared by delivery and local Interactions. */
public final class WebhookSenderClient {

    /**
     * webhook-sender answers once it has parsed and queued a request (its queue is unbounded), without waiting for
     * Discord, so a healthy sender replies within milliseconds. A short timeout lets a stalled sender fall back to
     * direct webhooks quickly; it also bounds how long an interrupted delivery waits for requests in flight.
     */
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(1);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(1);

    // [{"targets":[...],"body":{...},"retry_limit":10}], the JSON Gson writes for List.of(WebhookSenderRequest).
    private static final byte[] REQUEST_TARGETS = "[{\"targets\":[".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] REQUEST_BODY = "],\"body\":".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] REQUEST_RETRY_LIMIT = (",\"retry_limit\":" + WebhookSenderRequest.DEFAULT_RETRY_LIMIT + "}]")
            .getBytes(StandardCharsets.US_ASCII);

    private final HttpClient httpClient;
    private final URI address;
    private final String[] header;

    /**
     * A client with its own connection pool for webhook-sender: HTTP/1.1 over plain http://, where the default
     * HTTP/2 client would offer an h2c upgrade on every new connection, and HTTP/2 over https://.
     */
    public WebhookSenderClient(ConfigV2.WebhookSender config) {
        this(HttpClient.newBuilder()
                .version(httpVersionFor(config.getAddress()))
                .connectTimeout(CONNECT_TIMEOUT)
                .build(), config);
    }

    static HttpClient.Version httpVersionFor(String address) {
        if (StringUtils.isNotEmpty(address) && "https".equalsIgnoreCase(URI.create(address).getScheme()))
            return HttpClient.Version.HTTP_2;
        return HttpClient.Version.HTTP_1_1;
    }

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
     * Send one batch of targets for one page as a single webhook-sender request, without waiting.
     * The body is spliced from the pre-serialized targets and the page's serialized webhook, nothing is copied.
     *
     * @param webhookJson the {@code body} (a serialized {@link net.teamfruit.eewbot.entity.discord.DiscordWebhook}), UTF-8
     */
    public CompletableFuture<HttpResponse<String>> sendAsync(WebhookSenderBatch batch, byte[] webhookJson) {
        HttpRequest.BodyPublisher body = HttpRequest.BodyPublishers.concat(
                HttpRequest.BodyPublishers.ofByteArray(REQUEST_TARGETS),
                HttpRequest.BodyPublishers.ofByteArray(batch.json(), batch.offset(), batch.length()),
                HttpRequest.BodyPublishers.ofByteArray(REQUEST_BODY),
                HttpRequest.BodyPublishers.ofByteArray(webhookJson),
                HttpRequest.BodyPublishers.ofByteArray(REQUEST_RETRY_LIMIT));
        return this.httpClient.sendAsync(sendRequest(body), HttpResponse.BodyHandlers.ofString());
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
