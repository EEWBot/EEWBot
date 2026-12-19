package net.teamfruit.eewbot;

import discord4j.core.spec.MessageCreateSpec;
import net.teamfruit.eewbot.entity.EmbedContext;
import net.teamfruit.eewbot.entity.Entity;
import net.teamfruit.eewbot.entity.discord.DiscordWebhook;
import net.teamfruit.eewbot.entity.discord.IEmbedBuilder;
import net.teamfruit.eewbot.entity.discord.PendingEmbed;
import net.teamfruit.eewbot.i18n.I18n;
import net.teamfruit.eewbot.registry.config.ConfigV2;
import net.teamfruit.eewbot.registry.destination.DestinationAdminRegistry;
import net.teamfruit.eewbot.registry.destination.DestinationCleanup;
import net.teamfruit.eewbot.registry.destination.store.RegistryDestinationCleanup;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import net.teamfruit.eewbot.entity.SeismicIntensity;
import net.teamfruit.eewbot.registry.destination.DestinationDeliveryRegistry;
import net.teamfruit.eewbot.registry.destination.delivery.DeliveryPartition;
import net.teamfruit.eewbot.registry.destination.delivery.DeliverySnapshot;
import net.teamfruit.eewbot.registry.destination.model.ChannelWebhook;
import net.teamfruit.eewbot.registry.destination.delivery.DeliveryTarget;
import net.teamfruit.eewbot.registry.destination.model.ChannelFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EEWServiceWebhookSenderFallbackTest {

    private static final String WEBHOOK_URL = "https://discord.com/api/webhooks/123/token";
    private static final String PAGE_1 = "page-one";
    private static final String PAGE_2 = "page-two";

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();

    @AfterEach
    void tearDown() {
        this.executor.shutdownNow();
        Thread.interrupted();
    }

    @Test
    void sendMessageFallsBackToDirectWebhookWhenWebhookSenderIsUnreachable() {
        FakeHttpClient httpClient = FakeHttpClient.failingSend(new IOException("connection refused"));
        EEWService service = createService(httpClient, "");

        service.sendMessage(ChannelFilter.builder().build(), testEntity());

        assertThat(httpClient.sentRequests).hasSize(1);
        assertThat(httpClient.sentRequests.get(0).uri()).isEqualTo(URI.create("http://webhook-sender.test/api/send"));
        assertThat(httpClient.asyncRequests).hasSize(1);
        assertThat(httpClient.asyncRequests.get(0).uri()).isEqualTo(URI.create(WEBHOOK_URL));
    }

    @Test
    void sendMessageFallsBackToDirectWebhookWhenWebhookSenderReturnsAbnormalStatus() {
        FakeHttpClient httpClient = FakeHttpClient.sendStatus(500, "failed");
        EEWService service = createService(httpClient, "");

        service.sendMessage(ChannelFilter.builder().build(), testEntity());

        assertThat(httpClient.sentRequests).hasSize(1);
        assertThat(httpClient.asyncRequests).hasSize(1);
        assertThat(httpClient.asyncRequests.get(0).uri()).isEqualTo(URI.create(WEBHOOK_URL));
    }

    @Test
    void sendMessageDoesNotFallbackWhenWebhookSenderReturnsSuccess() {
        FakeHttpClient httpClient = FakeHttpClient.sendStatus(204, "");
        EEWService service = createService(httpClient, "");

        service.sendMessage(ChannelFilter.builder().build(), testEntity());

        assertThat(httpClient.sentRequests).hasSize(1);
        assertThat(httpClient.asyncRequests).isEmpty();
    }

    @Test
    void imageNotificationsIncludeRecoveryButtonsInSenderWebhookAndBotFallback() throws Exception {
        FakeHttpClient httpClient = FakeHttpClient.sendStatus(500, "failed").withAsyncStatuses(500);
        EEWService service = spy(createService(httpClient, ""));
        doReturn(Mono.empty()).when(service).directSendMessagePassErrors(anyLong(), any());
        Entity entity = (lang, ctx, factory) -> List.of(factory.get()
                .title("notification").image("https://example.com/map.png").toPending());

        service.sendMessage(ChannelFilter.builder().build(), entity);

        assertThat(bodyOf(httpClient.sentRequests.getFirst())).contains("eewimage:refresh", "components");
        assertThat(bodyOf(httpClient.asyncRequests.getFirst())).contains("eewimage:refresh", "components");
        var sent = org.mockito.ArgumentCaptor.forClass(MessageCreateSpec.class);
        verify(service).directSendMessagePassErrors(eq(123L), sent.capture());
        assertThat(sent.getValue().componentsOrElse(List.of())).hasSize(1);
        assertThat(sent.getValue().embedsOrElse(List.of()).getFirst().imageOrElse(null))
                .isEqualTo("https://example.com/map.png");
    }

    @Test
    void sendMessageAcceptsBlankWebhookSenderCustomHeader() {
        FakeHttpClient httpClient = FakeHttpClient.sendStatus(204, "");
        EEWService service = createService(httpClient, "");

        service.sendMessage(ChannelFilter.builder().build(), testEntity());

        assertThat(httpClient.sentRequests).hasSize(1);
        assertThat(httpClient.sentRequests.get(0).headers().map()).doesNotContainKey("");
    }

    @Test
    void sendMessageResumesFromTheFailedChunkWhenWebhookSenderFailsMidway() throws Exception {
        FakeHttpClient httpClient = FakeHttpClient.sendStatuses(204, 500);
        EEWService service = createService(httpClient, "");

        service.sendMessage(ChannelFilter.builder().build(), twoPageEntity());

        assertThat(httpClient.sentRequests).hasSize(2);
        assertThat(httpClient.asyncRequests).hasSize(1);
        assertThat(bodyOf(httpClient.asyncRequests.get(0))).contains(PAGE_2).doesNotContain(PAGE_1);
    }

    @Test
    void sendMessageResendsEveryPageWhenWebhookSenderFailsOnTheFirstChunk() throws Exception {
        FakeHttpClient httpClient = FakeHttpClient.sendStatuses(500);
        EEWService service = createService(httpClient, "");

        service.sendMessage(ChannelFilter.builder().build(), twoPageEntity());

        assertThat(httpClient.sentRequests).hasSize(1);
        assertThat(httpClient.asyncRequests).hasSize(2);
        assertThat(bodyOf(httpClient.asyncRequests.get(0))).contains(PAGE_1);
        assertThat(bodyOf(httpClient.asyncRequests.get(1))).contains(PAGE_2);
    }

    @Test
    void sendMessageResumesFromTheFailedChunkWhenDirectWebhookFailsMidway() {
        FakeHttpClient httpClient = FakeHttpClient.sendStatus(204, "").withAsyncStatuses(204, 500);
        EEWService service = spy(createService(httpClient, "", ""));
        doReturn(Mono.empty()).when(service).directSendMessagePassErrors(anyLong(), any());

        service.sendMessage(ChannelFilter.builder().build(), twoPageEntity());

        assertThat(httpClient.sentRequests).isEmpty();
        assertThat(httpClient.asyncRequests).hasSize(2);
        verify(service, times(1)).directSendMessagePassErrors(eq(123L), any());
        verify(service).directSendMessagePassErrors(123L, messageSpec(PAGE_2));
    }

    @Test
    void webhookDeliveryBuildsOnlyItsLanguagesAndNoBotMessagesUntilAFallback() {
        CountingEntity entity = new CountingEntity();
        createService(FakeHttpClient.sendStatus(204, ""), "").sendMessage(ChannelFilter.builder().build(), entity);

        assertThat(entity.webhookLangs).containsExactly("ja_jp");
        assertThat(entity.messageLangs).isEmpty();
    }

    @Test
    void botFallbackBuildsMessagesOncePerLanguage() throws Exception {
        FakeHttpClient httpClient = FakeHttpClient.sendStatus(500, "failed").withAsyncStatuses(500);
        DeliveryTarget first = new DeliveryTarget(1L, "ja_jp", WEBHOOK_URL);
        DeliveryTarget second = new DeliveryTarget(2L, "ja_jp", "https://discord.com/api/webhooks/456/token");
        EEWService service = spy(createService(httpClient,
                filter -> new DeliveryPartition(Map.of(1L, first, 2L, second), Map.of())));
        doReturn(Mono.empty()).when(service).directSendMessagePassErrors(anyLong(), any());
        CountingEntity entity = new CountingEntity();

        service.sendMessage(ChannelFilter.builder().build(), entity);

        verify(service).directSendMessagePassErrors(eq(1L), any());
        verify(service).directSendMessagePassErrors(eq(2L), any());
        assertThat(entity.webhookLangs).containsExactly("ja_jp");
        assertThat(entity.messageLangs).containsExactly("ja_jp");
    }

    @Test
    void directDeliveryBuildsOnlyItsLanguagesAndNoWebhooks() {
        EEWService service = spy(createService(FakeHttpClient.sendStatus(204, ""),
                filter -> new DeliveryPartition(Map.of(), Map.of(
                        1L, new DeliveryTarget(1L, "en_us", null),
                        2L, new DeliveryTarget(2L, "en_us", null)))));
        doReturn(Mono.empty()).when(service).directSendMessagePassErrors(anyLong(), any());
        CountingEntity entity = new CountingEntity();

        service.sendMessage(ChannelFilter.builder().build(), entity);

        assertThat(entity.messageLangs).containsExactly("en_us");
        assertThat(entity.webhookLangs).isEmpty();
    }

    private static class CountingEntity implements Entity {
        private final List<String> messageLangs = new CopyOnWriteArrayList<>();
        private final List<String> webhookLangs = new CopyOnWriteArrayList<>();

        @Override
        public List<PendingEmbed> createEmbeds(String lang, EmbedContext ctx, Supplier<IEmbedBuilder> factory) {
            return List.of();
        }

        @Override
        public List<MessageCreateSpec> createMessages(String lang, EmbedContext ctx) {
            this.messageLangs.add(lang);
            return List.of(messageSpec("fallback"));
        }

        @Override
        public List<DiscordWebhook> createWebhooks(String lang, EmbedContext ctx) {
            this.webhookLangs.add(lang);
            return List.of(DiscordWebhook.builder().content("webhook").build());
        }
    }

    private EEWService createService(FakeHttpClient httpClient, DestinationDeliveryRegistry registry) {
        ConfigV2 config = new ConfigV2();
        config.getWebhookSender().setAddress("http://webhook-sender.test");
        I18n i18n = new I18n("ja_JP");
        return new EEWService(null, registry, new RegistryDestinationCleanup(mock(DestinationAdminRegistry.class)),
                "https://example.com/avatar.png", i18n, new EmbedContext(null, null, i18n), this.executor, httpClient, config);
    }

    private EEWService createService(FakeHttpClient httpClient, String customHeader) {
        return createService(httpClient, customHeader, "http://webhook-sender.test");
    }

    private EEWService createService(FakeHttpClient httpClient, String customHeader, String senderAddress) {
        return createService(httpClient, customHeader, senderAddress,
                new RegistryDestinationCleanup(mock(DestinationAdminRegistry.class)));
    }

    @ParameterizedTest
    @ValueSource(ints = {204, 403, 404, 500})
    void only404PassesTheActualSentWebhookToCleanup(int status) throws Exception {
        DestinationCleanup cleanup = mock(DestinationCleanup.class);
        FakeHttpClient http = FakeHttpClient.sendStatus(200, "ok").withAsyncStatuses(status);
        EEWService service = spy(createService(http, "", "", cleanup));
        doReturn(Mono.empty()).when(service).directSendMessagePassErrors(anyLong(), any());
        service.sendMessage(ChannelFilter.builder().build(), testEntity());
        this.executor.submit(() -> { }).get(5, TimeUnit.SECONDS);
        if (status == 404) {
            verify(cleanup).webhooksUnavailable(Map.of(123L, new DeliveryTarget(123L, "ja_jp", WEBHOOK_URL)));
            verifyNoMoreInteractions(cleanup);
        } else verifyNoInteractions(cleanup);
    }

    @Test
    void preSerializedSenderTargetsProduceTheSameRequestsAsTheGenericEncoder() throws Exception {
        List<DeliverySnapshot.DeliveryChannel> channels = new ArrayList<>();
        SeismicIntensity[] intensities = SeismicIntensity.values();
        for (int i = 0; i < 40; i++) {
            ChannelWebhook webhook = i % 5 == 0 ? null : ChannelWebhook.of(1000L + i, "tok" + i, i % 3 == 1 ? 9000L + i : null);
            channels.add(new DeliverySnapshot.DeliveryChannel(i, i, null, null,
                    i % 2 == 0, i % 3 != 0, i % 4 == 0, true, false,
                    i % 11 == 0 ? null : intensities[i % intensities.length], i % 7 == 0 ? "en_us" : "ja_jp", webhook));
        }
        DeliverySnapshot snapshot = new DeliverySnapshot(1L, channels);
        ChannelFilter filter = EEWFilterClassifier.classifyEEW(false, false, SeismicIntensity.FIVE_MINUS);
        assertThat(snapshot.getPartitionedByWebhook(filter).webhookSenderTargets()).isNotNull();

        FakeHttpClient fast = FakeHttpClient.sendStatus(204, "");
        createService(fast, snapshot::getPartitionedByWebhook).sendMessage(filter, twoPageEntity());
        FakeHttpClient generic = FakeHttpClient.sendStatus(204, "");
        createService(generic, f -> {
            DeliveryPartition partition = snapshot.getPartitionedByWebhook(f);
            return new DeliveryPartition(partition.webhook(), partition.direct());
        }).sendMessage(filter, twoPageEntity());

        // One request per language and page; the two paths may order languages differently.
        assertThat(fast.sentRequests).hasSize(4).hasSameSizeAs(generic.sentRequests);
        List<JsonElement> fastBodies = new ArrayList<>();
        List<JsonElement> genericBodies = new ArrayList<>();
        for (int i = 0; i < fast.sentRequests.size(); i++) {
            String fastBody = bodyOf(fast.sentRequests.get(i));
            fastBodies.add(normalizeSenderBody(fastBody));
            genericBodies.add(normalizeSenderBody(bodyOf(generic.sentRequests.get(i))));
        }
        assertThat(fastBodies.toString()).contains("thread_id=");
        assertThat(fastBodies).containsExactlyInAnyOrderElementsOf(genericBodies);
    }

    @Test
    void successfulWebhookSenderDeliveryNeverBuildsTheWebhookMap() {
        List<DeliverySnapshot.DeliveryChannel> channels = new ArrayList<>();
        for (int i = 0; i < 600; i++)
            channels.add(new DeliverySnapshot.DeliveryChannel(i, i, null, null, true, false, false, false, false,
                    SeismicIntensity.ONE, i % 2 == 0 ? "ja_jp" : "en_us", ChannelWebhook.of(1000L + i, "tok")));
        DeliverySnapshot snapshot = new DeliverySnapshot(1L, channels);
        List<DeliveryPartition> partitions = new ArrayList<>();
        FakeHttpClient httpClient = FakeHttpClient.sendStatus(204, "");
        createService(httpClient, filter -> {
            DeliveryPartition partition = spy(snapshot.getPartitionedByWebhook(filter));
            partitions.add(partition);
            return partition;
        }).sendMessage(EEWFilterClassifier.classifyEEW(true, true, SeismicIntensity.THREE), testEntity());

        assertThat(httpClient.sentRequests).hasSize(4); // 2 languages x 300 targets, in batches of 250
        verify(partitions.getFirst(), never()).webhook();
    }

    @Test
    void webhookSenderTargetsAreSentInBatchesAndBatchesAcceptedBeforeAFailureDoNotFallBack() throws Exception {
        Map<Long, DeliveryTarget> webhook = webhookTargets(EEWService.SENDER_TARGETS_PER_REQUEST * 2 + 10);
        // Requests complete synchronously here, so batches go one after another: the second fails,
        // which also stops the third from being sent.
        FakeHttpClient httpClient = FakeHttpClient.sendStatuses(204, 500);
        createService(httpClient, filter -> new DeliveryPartition(webhook, Map.of()))
                .sendMessage(ChannelFilter.builder().build(), testEntity());

        assertThat(httpClient.sentRequests).hasSize(2);
        List<String> accepted = senderTargets(httpClient.sentRequests.get(0));
        assertThat(accepted).hasSize(EEWService.SENDER_TARGETS_PER_REQUEST);
        assertThat(senderTargets(httpClient.sentRequests.get(1))).hasSizeLessThanOrEqualTo(EEWService.SENDER_TARGETS_PER_REQUEST);

        // Every channel but the accepted batch's is sent directly, once.
        List<String> expectedDirect = webhook.values().stream().map(DeliveryTarget::webhookUrl)
                .filter(url -> !accepted.contains(url)).toList();
        assertThat(httpClient.asyncRequests.stream().map(r -> r.uri().toString()).toList())
                .containsExactlyInAnyOrderElementsOf(expectedDirect);
    }

    @Test
    void aFailedBatchFallsBackWithoutBuildingTheWebhookMap() throws Exception {
        List<DeliverySnapshot.DeliveryChannel> channels = new ArrayList<>();
        for (int i = 0; i < EEWService.SENDER_TARGETS_PER_REQUEST * 3; i++)
            channels.add(new DeliverySnapshot.DeliveryChannel(i, i, null, null, true, false, false, false, false,
                    SeismicIntensity.ONE, "ja_jp", ChannelWebhook.of(1000L + i, "tok")));
        DeliverySnapshot snapshot = new DeliverySnapshot(1L, channels);
        List<DeliveryPartition> partitions = new ArrayList<>();
        // Synchronous: the first batch is accepted, the second fails, the third is then not sent.
        FakeHttpClient httpClient = FakeHttpClient.sendStatuses(204, 500);
        createService(httpClient, filter -> {
            DeliveryPartition partition = spy(snapshot.getPartitionedByWebhook(filter));
            partitions.add(partition);
            return partition;
        }).sendMessage(EEWFilterClassifier.classifyEEW(true, true, SeismicIntensity.THREE), testEntity());

        verify(partitions.getFirst(), never()).webhook();
        List<String> accepted = senderTargets(httpClient.sentRequests.getFirst());
        List<String> expectedDirect = channels.stream().map(c -> c.webhook().getUrl()).filter(url -> !accepted.contains(url)).toList();
        assertThat(httpClient.asyncRequests.stream().map(r -> r.uri().toString()).toList())
                .containsExactlyInAnyOrderElementsOf(expectedDirect);
    }

    @Test
    void webhookSenderRequestsAreLimitedToTheConcurrencyBound() throws Exception {
        int batches = 20;
        Map<Long, DeliveryTarget> webhook = webhookTargets(EEWService.SENDER_TARGETS_PER_REQUEST * batches);
        FakeHttpClient httpClient = FakeHttpClient.sendStatus(204, "").withSenderDelay(20);
        createService(httpClient, filter -> new DeliveryPartition(webhook, Map.of()))
                .sendMessage(ChannelFilter.builder().build(), testEntity());

        assertThat(httpClient.sentRequests).hasSize(batches);
        assertThat(httpClient.maxSenderInFlight).hasValue(EEWService.SENDER_MAX_CONCURRENT_REQUESTS);
        List<String> sent = new ArrayList<>();
        for (HttpRequest request : httpClient.sentRequests)
            sent.addAll(senderTargets(request));
        assertThat(sent).containsExactlyInAnyOrderElementsOf(webhook.values().stream().map(DeliveryTarget::webhookUrl).toList());
        assertThat(httpClient.asyncRequests).isEmpty();
    }

    @Test
    void aFailingWebhookSenderStopsFurtherBatchesAndEveryChannelFallsBackOnce() {
        int batches = 20;
        Map<Long, DeliveryTarget> webhook = webhookTargets(EEWService.SENDER_TARGETS_PER_REQUEST * batches);
        FakeHttpClient httpClient = FakeHttpClient.sendStatus(500, "failed").withSenderDelay(20);
        createService(httpClient, filter -> new DeliveryPartition(webhook, Map.of()))
                .sendMessage(ChannelFilter.builder().build(), testEntity());

        // Only the first wave reaches the failing sender; nothing waits behind it.
        assertThat(httpClient.sentRequests).hasSize(EEWService.SENDER_MAX_CONCURRENT_REQUESTS);
        assertThat(httpClient.asyncRequests.stream().map(r -> r.uri().toString()).toList())
                .containsExactlyInAnyOrderElementsOf(webhook.values().stream().map(DeliveryTarget::webhookUrl).toList());
    }

    @Test
    void anInterruptSettlesRequestsInFlightBeforeFallingBackAndSendsNothingTwice() throws Exception {
        int batches = 10;
        Map<Long, DeliveryTarget> webhook = webhookTargets(EEWService.SENDER_TARGETS_PER_REQUEST * batches);
        FakeHttpClient httpClient = FakeHttpClient.sendStatus(204, "").withSenderDelay(300);
        EEWService service = createService(httpClient, filter -> new DeliveryPartition(webhook, Map.of()));

        AtomicReference<Boolean> interruptedAfterwards = new AtomicReference<>();
        Thread delivery = new Thread(() -> {
            service.sendMessage(ChannelFilter.builder().build(), twoPageEntity());
            interruptedAfterwards.set(Thread.currentThread().isInterrupted());
        });
        delivery.start();
        long deadline = System.currentTimeMillis() + 5000;
        while (httpClient.senderInFlight.get() < EEWService.SENDER_MAX_CONCURRENT_REQUESTS && System.currentTimeMillis() < deadline)
            Thread.sleep(5);
        delivery.interrupt();
        delivery.join(10_000);
        assertThat(delivery.isAlive()).isFalse();
        assertThat(interruptedAfterwards.get()).isTrue();

        // The 6 first pages in flight were accepted; nothing else reached the sender.
        assertThat(httpClient.sentRequests).hasSize(EEWService.SENDER_MAX_CONCURRENT_REQUESTS);
        java.util.Set<String> accepted = new java.util.HashSet<>();
        for (HttpRequest request : httpClient.sentRequests) {
            assertThat(bodyOf(request)).contains(PAGE_1);
            accepted.addAll(senderTargets(request));
        }

        // Accepted channels get page 2 directly; the never-sent ones get both pages; nobody gets a page twice.
        Map<String, List<String>> directPages = new HashMap<>();
        for (HttpRequest request : httpClient.asyncRequests)
            directPages.computeIfAbsent(request.uri().toString(), k -> new ArrayList<>())
                    .add(bodyOf(request).contains(PAGE_1) ? PAGE_1 : PAGE_2);
        assertThat(directPages).hasSize(webhook.size());
        directPages.forEach((url, pages) -> assertThat(pages).as(url)
                .containsExactlyElementsOf(accepted.contains(url) ? List.of(PAGE_2) : List.of(PAGE_1, PAGE_2)));
    }

    private static Map<Long, DeliveryTarget> webhookTargets(int count) {
        Map<Long, DeliveryTarget> webhook = new HashMap<>();
        for (long id = 0; id < count; id++)
            webhook.put(id, new DeliveryTarget(id, "ja_jp", "https://discord.com/api/webhooks/" + (1000 + id) + "/tok"));
        return webhook;
    }

    private static List<String> senderTargets(HttpRequest request) throws InterruptedException {
        JsonArray requests = JsonParser.parseString(bodyOf(request)).getAsJsonArray();
        assertThat(requests).hasSize(1);
        assertThat(requests.get(0).getAsJsonObject().get("retry_limit").getAsInt()).isEqualTo(10);
        List<String> urls = new ArrayList<>();
        requests.get(0).getAsJsonObject().getAsJsonArray("targets").forEach(t -> urls.add(t.getAsString()));
        return urls;
    }

    /** Targets order is irrelevant to webhook-sender. */
    private static JsonElement normalizeSenderBody(String body) {
        JsonArray requests = JsonParser.parseString(body).getAsJsonArray();
        for (JsonElement request : requests) {
            JsonArray targets = request.getAsJsonObject().getAsJsonArray("targets");
            List<String> sorted = new ArrayList<>();
            targets.forEach(t -> sorted.add(t.getAsString()));
            Collections.sort(sorted);
            JsonArray replaced = new JsonArray();
            sorted.forEach(replaced::add);
            request.getAsJsonObject().add("targets", replaced);
        }
        return requests;
    }

    private EEWService createService(FakeHttpClient httpClient, String customHeader, String senderAddress, DestinationCleanup cleanup) {
        ConfigV2 config = new ConfigV2();
        config.getWebhookSender().setAddress(senderAddress);
        config.getWebhookSender().setCustomHeader(customHeader);

        I18n i18n = new I18n("ja_JP");
        EmbedContext embedContext = new EmbedContext(null, null, i18n);

        return new EEWService(
                null,
                filter -> new DeliveryPartition(
                        Map.of(123L, new DeliveryTarget(123L, "ja_jp", WEBHOOK_URL)),
                        Collections.emptyMap()
                ),
                cleanup,
                "https://example.com/avatar.png",
                i18n,
                embedContext,
                this.executor,
                httpClient,
                config
        );
    }

    private static Entity testEntity() {
        return new Entity() {
            @Override
            public List<PendingEmbed> createEmbeds(String lang, EmbedContext ctx, Supplier<IEmbedBuilder> factory) {
                return List.of();
            }

            @Override
            public List<MessageCreateSpec> createMessages(String lang, EmbedContext ctx) {
                return List.of(MessageCreateSpec.builder().content("fallback").build());
            }

            @Override
            public List<DiscordWebhook> createWebhooks(String lang, EmbedContext ctx) {
                return List.of(DiscordWebhook.builder().content("webhook").build());
            }
        };
    }

    /**
     * An entity that does not fit in one message and is therefore split into two pages.
     */
    private static Entity twoPageEntity() {
        return new Entity() {
            @Override
            public List<PendingEmbed> createEmbeds(String lang, EmbedContext ctx, Supplier<IEmbedBuilder> factory) {
                return List.of();
            }

            @Override
            public List<MessageCreateSpec> createMessages(String lang, EmbedContext ctx) {
                return List.of(messageSpec(PAGE_1), messageSpec(PAGE_2));
            }

            @Override
            public List<DiscordWebhook> createWebhooks(String lang, EmbedContext ctx) {
                return List.of(
                        DiscordWebhook.builder().content(PAGE_1).build(),
                        DiscordWebhook.builder().content(PAGE_2).build()
                );
            }
        };
    }

    private static MessageCreateSpec messageSpec(String content) {
        return MessageCreateSpec.builder().content(content).build();
    }

    private static String bodyOf(HttpRequest request) throws InterruptedException {
        java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
        CountDownLatch done = new CountDownLatch(1);
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                byte[] bytes = new byte[item.remaining()];
                item.get(bytes);
                body.writeBytes(bytes);
            }

            @Override
            public void onError(Throwable throwable) {
                done.countDown();
            }

            @Override
            public void onComplete() {
                done.countDown();
            }
        });
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        return body.toString(StandardCharsets.UTF_8);
    }

    private static class FakeHttpClient extends HttpClient {

        private final AtomicReference<IOException> sendFailure;
        /**
         * Status per {@code send} call; the last entry repeats for any further calls.
         */
        private final int[] sendStatuses;
        private final String sendBody;
        /**
         * Status per {@code sendAsync} call; the last entry repeats for any further calls.
         */
        private int[] asyncStatuses = {204};
        private final List<HttpRequest> sentRequests = new ArrayList<>();
        /** When positive, webhook-sender responses arrive this much later, on another thread. */
        private long senderDelayMillis;
        private final java.util.concurrent.atomic.AtomicInteger senderInFlight = new java.util.concurrent.atomic.AtomicInteger();
        private final java.util.concurrent.atomic.AtomicInteger maxSenderInFlight = new java.util.concurrent.atomic.AtomicInteger();
        private final List<HttpRequest> asyncRequests = new ArrayList<>();

        private FakeHttpClient(IOException sendFailure, int[] sendStatuses, String sendBody) {
            this.sendFailure = new AtomicReference<>(sendFailure);
            this.sendStatuses = sendStatuses;
            this.sendBody = sendBody;
        }

        private static FakeHttpClient failingSend(IOException failure) {
            return new FakeHttpClient(failure, new int[]{200}, "");
        }

        private static FakeHttpClient sendStatus(int statusCode, String body) {
            return new FakeHttpClient(null, new int[]{statusCode}, body);
        }

        private static FakeHttpClient sendStatuses(int... statuses) {
            return new FakeHttpClient(null, statuses, "");
        }

        private FakeHttpClient withSenderDelay(long millis) {
            this.senderDelayMillis = millis;
            return this;
        }

        private FakeHttpClient withAsyncStatuses(int... statuses) {
            this.asyncStatuses = statuses;
            return this;
        }

        private static int statusAt(int[] statuses, int callIndex) {
            return statuses[Math.min(callIndex, statuses.length - 1)];
        }

        @Override
        public Optional<CookieHandler> cookieHandler() {
            return Optional.empty();
        }

        @Override
        public Optional<Duration> connectTimeout() {
            return Optional.empty();
        }

        @Override
        public Redirect followRedirects() {
            return Redirect.NEVER;
        }

        @Override
        public Optional<ProxySelector> proxy() {
            return Optional.empty();
        }

        @Override
        public SSLContext sslContext() {
            return null;
        }

        @Override
        public SSLParameters sslParameters() {
            return null;
        }

        @Override
        public Optional<Authenticator> authenticator() {
            return Optional.empty();
        }

        @Override
        public Version version() {
            return Version.HTTP_1_1;
        }

        @Override
        public Optional<Executor> executor() {
            return Optional.empty();
        }

        @Override
        public synchronized <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler) throws IOException {
            int callIndex = this.sentRequests.size();
            this.sentRequests.add(request);
            IOException failure = this.sendFailure.get();
            if (failure != null) {
                throw failure;
            }
            @SuppressWarnings("unchecked")
            T body = (T) this.sendBody;
            return new SimpleResponse<>(request, statusAt(this.sendStatuses, callIndex), body);
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler) {
            // webhook-sender requests share the send() bookkeeping; everything else is a direct webhook.
            if (request.uri().getHost().equals("webhook-sender.test")) {
                CompletableFuture<HttpResponse<T>> response;
                try {
                    response = CompletableFuture.completedFuture(send(request, responseBodyHandler));
                } catch (IOException e) {
                    response = CompletableFuture.failedFuture(e);
                }
                if (this.senderDelayMillis == 0)
                    return response;
                int inFlight = this.senderInFlight.incrementAndGet();
                this.maxSenderInFlight.accumulateAndGet(inFlight, Math::max);
                return response.handleAsync((r, e) -> {
                    this.senderInFlight.decrementAndGet();
                    if (e != null) throw new CompletionException(e);
                    return r;
                }, CompletableFuture.delayedExecutor(this.senderDelayMillis, TimeUnit.MILLISECONDS));
            }
            int callIndex;
            synchronized (this) {
                callIndex = this.asyncRequests.size();
                this.asyncRequests.add(request);
            }
            return CompletableFuture.completedFuture(new SimpleResponse<>(request, statusAt(this.asyncStatuses, callIndex), null));
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                HttpRequest request,
                HttpResponse.BodyHandler<T> responseBodyHandler,
                HttpResponse.PushPromiseHandler<T> pushPromiseHandler
        ) {
            return sendAsync(request, responseBodyHandler);
        }

        @Override
        public WebSocket.Builder newWebSocketBuilder() {
            throw new UnsupportedOperationException();
        }
    }

    private record SimpleResponse<T>(HttpRequest request, int statusCode, T body) implements HttpResponse<T> {

        @Override
        public Optional<HttpResponse<T>> previousResponse() {
            return Optional.empty();
        }

        @Override
        public HttpHeaders headers() {
            return HttpHeaders.of(Collections.emptyMap(), (name, value) -> true);
        }

        @Override
        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }

        @Override
        public URI uri() {
            return this.request.uri();
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_1_1;
        }
    }
}
