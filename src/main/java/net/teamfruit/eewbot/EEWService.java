package net.teamfruit.eewbot;

import com.google.gson.reflect.TypeToken;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.object.entity.Message;
import discord4j.core.spec.MessageCreateSpec;
import discord4j.rest.http.client.ClientException;
import io.netty.handler.codec.http.HttpResponseStatus;
import net.teamfruit.eewbot.entity.EmbedContext;
import net.teamfruit.eewbot.entity.Entity;
import net.teamfruit.eewbot.entity.discord.EmbedWebhookCost;
import net.teamfruit.eewbot.entity.discord.DiscordWebhook;
import net.teamfruit.eewbot.entity.discord.DiscordWebhookRequest;
import net.teamfruit.eewbot.entity.discord.ImageRefreshButton;
import net.teamfruit.eewbot.entity.webhooksender.WebhookSenderRequest;
import net.teamfruit.eewbot.i18n.I18n;
import net.teamfruit.eewbot.registry.config.ConfigV2;
import net.teamfruit.eewbot.registry.destination.DestinationCleanup;
import net.teamfruit.eewbot.registry.destination.DestinationDeliveryRegistry;
import net.teamfruit.eewbot.registry.destination.delivery.DeliveryPartition;
import net.teamfruit.eewbot.registry.destination.delivery.DeliveryTarget;
import net.teamfruit.eewbot.registry.destination.delivery.WebhookSenderBatch;
import net.teamfruit.eewbot.registry.destination.delivery.WebhookSenderTargets;
import net.teamfruit.eewbot.registry.destination.model.ChannelFilter;
import org.jetbrains.annotations.Nullable;
import org.slf4j.MDC;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;

public class EEWService {

    @FunctionalInterface
    private interface WebhookFallback {
        void onFailed(long channelId, DeliveryTarget target, int fromChunkIndex);
    }

    @FunctionalInterface
    private interface SenderFallback {
        void onFailed(Map<Long, DeliveryTarget> channels, int fromChunkIndex);
    }

    private static final Duration WEBHOOK_REQUEST_TIMEOUT = Duration.ofSeconds(10);
    /**
     * Targets per webhook-sender request. Small enough that webhook-sender can start posting right away.
     */
    static final int SENDER_TARGETS_PER_REQUEST = 250;

    private final GatewayDiscordClient gateway;
    private final String avatarUrl;
    private final I18n i18n;
    private final ScheduledExecutorService executor;
    private final DestinationDeliveryRegistry deliveryRegistry;
    private final DestinationCleanup destinationCleanup;
    private final EmbedContext embedContext;
    private final HttpClient httpClient;
    private final WebhookSenderClient webhookSenderClient;
    private final Scheduler deliveryScheduler;

    public EEWService(
            GatewayDiscordClient gateway,
            DestinationDeliveryRegistry deliveryRegistry,
            DestinationCleanup destinationCleanup,
            String avatarUrl,
            I18n i18n,
            EmbedContext embedContext,
            ScheduledExecutorService executor,
            HttpClient httpClient,
            ConfigV2 config
    ) {
        this(gateway, deliveryRegistry, destinationCleanup, avatarUrl, i18n, embedContext, executor, httpClient,
                new WebhookSenderClient(httpClient, config.getWebhookSender()));
    }

    /**
     * @param httpClient          client for direct webhook delivery
     * @param webhookSenderClient client for webhook-sender, normally with its own HTTP/1.1 connection pool
     */
    public EEWService(
            GatewayDiscordClient gateway,
            DestinationDeliveryRegistry deliveryRegistry,
            DestinationCleanup destinationCleanup,
            String avatarUrl,
            I18n i18n,
            EmbedContext embedContext,
            ScheduledExecutorService executor,
            HttpClient httpClient,
            WebhookSenderClient webhookSenderClient
    ) {
        this(gateway, deliveryRegistry, destinationCleanup, avatarUrl, i18n, embedContext, executor, httpClient, webhookSenderClient,
                Schedulers.parallel());
    }

    EEWService(GatewayDiscordClient gateway, DestinationDeliveryRegistry deliveryRegistry,
               DestinationCleanup destinationCleanup, String avatarUrl, I18n i18n, EmbedContext embedContext,
               ScheduledExecutorService executor, HttpClient httpClient, ConfigV2 config, Scheduler deliveryScheduler) {
        this(gateway, deliveryRegistry, destinationCleanup, avatarUrl, i18n, embedContext, executor, httpClient,
                new WebhookSenderClient(httpClient, config.getWebhookSender()), deliveryScheduler);
    }

    private EEWService(GatewayDiscordClient gateway, DestinationDeliveryRegistry deliveryRegistry,
                       DestinationCleanup destinationCleanup, String avatarUrl, I18n i18n, EmbedContext embedContext,
                       ScheduledExecutorService executor, HttpClient httpClient, WebhookSenderClient webhookSenderClient,
                       Scheduler deliveryScheduler) {
        this.gateway = gateway;
        this.deliveryRegistry = deliveryRegistry;
        this.destinationCleanup = destinationCleanup;
        this.avatarUrl = avatarUrl;
        this.i18n = i18n;
        this.embedContext = embedContext;
        this.executor = executor;
        this.httpClient = httpClient;
        this.deliveryScheduler = deliveryScheduler;
        this.webhookSenderClient = webhookSenderClient;
    }

    public void sendMessage(final ChannelFilter filter, final Entity entity) {
        sendMessage(this.deliveryRegistry.getDeliveryChannels(filter), entity);
    }

    public void sendMessage(final List<ChannelFilter> filters, final Entity entity) {
        sendMessage(this.deliveryRegistry.getDeliveryChannelsMatchingAny(filters), entity);
    }

    public void sendMessage(final DeliveryPartition partition, final Entity entity) {
        Map<Long, DeliveryTarget> directChannels = partition.direct();
        Map<Long, DeliveryTarget> webhookChannels = partition.webhook();

        // Bot messages are built per language on first use: eagerly for direct channels below,
        // and for webhook channels only if a webhook falls back to the bot.
        Map<String, List<MessageCreateSpec>> msgByLang = new ConcurrentHashMap<>();
        Function<String, List<MessageCreateSpec>> messages = lang -> lang == null || !this.i18n.getLanguages().containsKey(lang) ? null
                : msgByLang.computeIfAbsent(lang, l -> entity.createMessages(l, this.embedContext)
                .stream().map(message -> ImageRefreshButton.addTo(message, l, this.i18n)).toList());

        // Direct sends only subscribe, so start them before the webhook path, which blocks until its fan-out completes.
        if (!directChannels.isEmpty()) {
            Log.logger.info("Sending message to {} channels", directChannels.size());
            sendMessageD4J(directChannels, messages);
        }

        if (!webhookChannels.isEmpty()) {
            List<List<DiscordWebhookRequest>> webhookChunks = createWebhookChunks(entity, languagesOf(webhookChannels));

            WebhookFallback botFallback = (id, target, fromChunkIndex) ->
                    sendMessagesInOrder(id, remainingMessages(messages.apply(target.lang()), fromChunkIndex))
                            .onErrorResume(error -> Mono.empty()).subscribe();

            if (!this.webhookSenderClient.isConfigured()) {
                Log.logger.info("Sending webhook message to {} channels", webhookChannels.size());
                sendWebhook(webhookChunks, 0, webhookChannels, botFallback);
            } else {
                Log.logger.info("Sending webhook message to {} channels via webhook sender", webhookChannels.size());
                sendWebhookSender(webhookChunks, webhookChannels, partition.webhookSenderTargets(), (channels, fromChunkIndex) ->
                        sendWebhook(webhookChunks, fromChunkIndex, channels, botFallback));
            }
        }
    }

    private static Set<String> languagesOf(Map<Long, DeliveryTarget> channels) {
        Set<String> langs = new HashSet<>();
        for (DeliveryTarget target : channels.values())
            langs.add(target.lang());
        return langs;
    }

    /**
     * Webhook payloads, chunk by chunk, for the given languages only (in the i18n language order).
     */
    private List<List<DiscordWebhookRequest>> createWebhookChunks(Entity entity, Set<String> langs) {
        List<List<DiscordWebhookRequest>> webhookChunks = new ArrayList<>();
        for (String lang : this.i18n.getLanguages().keySet()) {
            if (!langs.contains(lang))
                continue;
            List<DiscordWebhook> webhooks = entity.createWebhooks(lang, this.embedContext);
            for (int i = 0; i < webhooks.size(); i++) {
                DiscordWebhook webhook = webhooks.get(i);
                ImageRefreshButton.addTo(webhook, lang, this.i18n);
                webhook.avatar_url = this.avatarUrl;
                while (webhookChunks.size() <= i)
                    webhookChunks.add(new ArrayList<>());
                webhookChunks.get(i).add(new DiscordWebhookRequest(lang, webhook));
            }
        }

        if (webhookChunks.size() > 1)
            Log.logger.info("Entity does not fit in one message, splitting into {} messages", webhookChunks.size());
        return webhookChunks;
    }

    Flux<Message> sendMessagesInOrder(long channelId, List<MessageCreateSpec> specs) {
        Map<String, String> context = MDC.getCopyOfContextMap();
        var retry = DeliveryRetry.policy(this.deliveryScheduler, "Discord channel " + channelId);
        return Flux.fromIterable(specs).concatMap(spec -> Mono.defer(() -> directSendMessagePassErrors(channelId, spec))
                .retryWhen(retry)
                .doOnError(error -> MdcUtil.wrapWithMdc(() -> Log.logger.error(
                        "Bot delivery failed: channelId={}, error={}", channelId, DeliveryRetry.describe(error)), context).run()));
    }

    private static List<MessageCreateSpec> remainingMessages(List<MessageCreateSpec> specs, int fromIndex) {
        if (specs == null || fromIndex >= specs.size())
            return Collections.emptyList();
        return specs.subList(fromIndex, specs.size());
    }

    private void submitCleanup(Runnable task) {
        Runnable wrapped = MdcUtil.wrapWithMdc(task);
        try {
            this.executor.execute(wrapped);
        } catch (RejectedExecutionException e) {
            Log.logger.debug("Cleanup task skipped (executor shut down)");
        }
    }

    private void sendMessageD4J(Map<Long, DeliveryTarget> channels, Function<String, List<MessageCreateSpec>> msgByLang) {
        List<Long> erroredChannels = new ArrayList<>();
        Flux.merge(channels.entrySet().stream()
                        .map(entry -> sendMessagesInOrder(entry.getKey(), msgByLang.apply(entry.getValue().lang()))
                                .doOnError(ClientException.class, err -> {
                                    if ((err.getStatus() == HttpResponseStatus.NOT_FOUND || err.getStatus() == HttpResponseStatus.FORBIDDEN)) {
                                        synchronized (erroredChannels) {
                                            erroredChannels.add(entry.getKey());
                                        }
                                    }
                                })
                                .onErrorResume(e -> Mono.empty()))
                        .collect(Collectors.toList()))
                .doOnComplete(() -> {
                    if (!erroredChannels.isEmpty()) {
                        submitCleanup(() -> {
                            Thread.currentThread().setName("eewbot-channel-unregister-thread");

                            erroredChannels.forEach(channelId ->
                                    Log.logger.info("Channel {} permission is missing or has been deleted; requesting cleanup", channelId));
                            try {
                                this.destinationCleanup.destinationsUnavailable(erroredChannels);
                            } catch (IOException e) {
                                Log.logger.error("Failed to save channels", e);
                            }
                        });
                    }
                })
                .subscribe(ignored -> { }, error -> Log.logger.error("Bot delivery fan-out failed: {}", DeliveryRetry.describe(error)));
    }

    private void sendWebhook(List<List<DiscordWebhookRequest>> webhookChunks, int fromChunkIndex, Map<Long, DeliveryTarget> webhookChannels, WebhookFallback onError) {
        List<Map<String, String>> jsonByChunkAndLang = new ArrayList<>(webhookChunks.size() - fromChunkIndex);
        for (int i = fromChunkIndex; i < webhookChunks.size(); i++) {
            Map<String, String> jsonByLang = new HashMap<>();
            webhookChunks.get(i).forEach(req -> {
                String json = Codecs.GSON.toJson(req.getWebhook());
                int cost = EmbedWebhookCost.estimate(req.getWebhook());
                if (cost > EmbedWebhookCost.OBSERVED_BUDGET)
                    Log.logger.error("Webhook payload for language {} has effective cost {}, over the {} budget",
                            req.getLang(), cost, EmbedWebhookCost.OBSERVED_BUDGET);
                jsonByLang.put(req.getLang(), json);
            });
            jsonByChunkAndLang.add(jsonByLang);
        }

        Map<Long, DeliveryTarget> erroredChannels = new ConcurrentHashMap<>();
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        Map<String, String> mdcCtx = MDC.getCopyOfContextMap();

        webhookChannels.forEach((channelId, channel) -> {
            CompletableFuture<Boolean> chain = CompletableFuture.completedFuture(true);
            for (int i = 0; i < jsonByChunkAndLang.size(); i++) {
                String body = jsonByChunkAndLang.get(i).get(channel.lang());
                if (body == null)
                    continue;
                final int chunkIndex = fromChunkIndex + i;
                chain = chain.thenCompose(keepGoing -> {
                    if (!keepGoing)
                        return CompletableFuture.completedFuture(false);
                    HttpRequest request = HttpRequest.newBuilder()
                            .uri(URI.create(channel.webhookUrl()))
                            // Bounds the fan-out wait below and lets a stalled webhook fall back to the bot.
                            .timeout(WEBHOOK_REQUEST_TIMEOUT)
                            .header("User-Agent", "EEWBot")
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(body))
                            .build();
                    return this.httpClient.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                            .handle((response, ex) -> {
                                Map<String, String> prev = MDC.getCopyOfContextMap();
                                if (mdcCtx != null) MDC.setContextMap(mdcCtx);
                                else MDC.clear();
                                try {
                                    if (ex != null) {
                                        Log.logger.info("Failed to send webhook: ChannelID={} Message={}", channelId, LogSanitizer.safeExceptionMessage(ex));
                                        onError.onFailed(channelId, channel, chunkIndex);
                                        return false;
                                    }
                                    if (response.statusCode() < 200 || response.statusCode() >= 300) {
                                        onError.onFailed(channelId, channel, chunkIndex);
                                        if (response.statusCode() == 404) {
                                            erroredChannels.put(channelId, channel);
                                        }
                                        return false;
                                    }
                                    return true;
                                } finally {
                                    if (prev != null) MDC.setContextMap(prev);
                                    else MDC.clear();
                                }
                            });
                });
            }
            futures.add(chain.thenAccept(ignored -> {
            }));
        });

        try {
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get();
        } catch (InterruptedException e) {
            Log.logger.warn("Webhook fan-out interrupted", e);
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            Log.logger.error("Failed to send message", e);
        }

        if (!erroredChannels.isEmpty()) {
            submitCleanup(() -> {
                Thread.currentThread().setName("eewbot-channel-unregister-thread");

                erroredChannels.forEach((channelId, channel) ->
                        Log.logger.info("Webhook for channel {} returned not found; requesting cleanup", channelId));
                try {
                    this.destinationCleanup.webhooksUnavailable(erroredChannels);
                } catch (IOException e) {
                    Log.logger.error("Failed to save channels", e);
                }
            });
        }
    }

    /**
     * Send through webhook-sender in batches of at most {@link #SENDER_TARGETS_PER_REQUEST} targets, all in flight at once.
     * webhook-sender starts posting to Discord as soon as the first small batch arrives, instead of after parsing one
     * request with every target. Each batch sends its pages in order and, if one fails, falls back for its own channels
     * only, from that page on.
     */
    private void sendWebhookSender(List<List<DiscordWebhookRequest>> webhookChunks, Map<Long, DeliveryTarget> webhookChannels,
                                   @Nullable WebhookSenderTargets preSerializedTargets, SenderFallback onError) {
        List<Map<String, byte[]>> webhookJsonByChunkAndLang = new ArrayList<>(webhookChunks.size());
        List<WebhookSenderBatch> batches;
        try {
            for (List<DiscordWebhookRequest> chunk : webhookChunks) {
                Map<String, byte[]> jsonByLang = new HashMap<>();
                for (DiscordWebhookRequest request : chunk)
                    jsonByLang.put(request.getLang(), Codecs.GSON.toJson(request.getWebhook()).getBytes(StandardCharsets.UTF_8));
                webhookJsonByChunkAndLang.add(jsonByLang);
            }
            WebhookSenderTargets targets = preSerializedTargets != null ? preSerializedTargets : WebhookSenderTargets.of(webhookChannels);
            batches = targets.batches(SENDER_TARGETS_PER_REQUEST);
        } catch (Exception e) {
            Log.logger.error("Failed to prepare messages for webhook sender", e);
            onError.onFailed(webhookChannels, 0);
            return;
        }

        Map<String, String> mdcCtx = MDC.getCopyOfContextMap();
        AtomicInteger requests = new AtomicInteger();
        int[] currentChunk = new int[batches.size()];
        List<CompletableFuture<Integer>> results = new ArrayList<>(batches.size());
        for (int b = 0; b < batches.size(); b++)
            results.add(sendSenderBatch(batches.get(b), webhookJsonByChunkAndLang, 0, currentChunk, b, requests, mdcCtx));

        boolean interrupted = false;
        try {
            CompletableFuture.allOf(results.toArray(new CompletableFuture[0])).get();
        } catch (InterruptedException e) {
            Log.logger.error("Interrupted while sending messages to webhook sender", e);
            interrupted = true;
        } catch (ExecutionException e) {
            Log.logger.error("Failed to send message to webhook sender", e);
        }

        // Batches still in flight after an interrupt fall back from the chunk they were sending.
        Map<Integer, Map<Long, DeliveryTarget>> failedFrom = new TreeMap<>();
        int failedBatches = 0;
        for (int b = 0; b < batches.size(); b++) {
            CompletableFuture<Integer> result = results.get(b);
            int fromChunk;
            synchronized (currentChunk) {
                fromChunk = result.isDone() && !result.isCompletedExceptionally() ? result.join() : currentChunk[b];
            }
            if (fromChunk < 0)
                continue;
            failedBatches++;
            Map<Long, DeliveryTarget> channels = failedFrom.computeIfAbsent(fromChunk, k -> new HashMap<>());
            for (long targetId : batches.get(b).targetIds()) {
                DeliveryTarget target = webhookChannels.get(targetId);
                if (target != null)
                    channels.put(targetId, target);
            }
        }

        if (failedBatches == 0) {
            Log.logger.info("Sent message to webhook sender in {} request(s) of {} batch(es)", requests.get(), batches.size());
        } else {
            Log.logger.warn("Webhook sender failed for {} of {} batch(es); falling back to direct webhooks", failedBatches, batches.size());
            failedFrom.forEach((fromChunk, channels) -> onError.onFailed(channels, fromChunk));
        }
        if (interrupted)
            Thread.currentThread().interrupt();
    }

    /**
     * Send the batch's pages from {@code fromChunk} on, one after another.
     *
     * @return a future of the chunk index the batch failed at, or -1 when every page was accepted; never exceptional
     */
    private CompletableFuture<Integer> sendSenderBatch(WebhookSenderBatch batch, List<Map<String, byte[]>> webhookJsonByChunkAndLang,
                                                      int fromChunk, int[] currentChunk, int batchIndex, AtomicInteger requests,
                                                      Map<String, String> mdcCtx) {
        int chunk = fromChunk;
        while (chunk < webhookJsonByChunkAndLang.size() && !webhookJsonByChunkAndLang.get(chunk).containsKey(batch.lang()))
            chunk++;
        if (chunk >= webhookJsonByChunkAndLang.size())
            return CompletableFuture.completedFuture(-1);

        final int chunkIndex = chunk;
        synchronized (currentChunk) {
            currentChunk[batchIndex] = chunkIndex;
        }
        CompletableFuture<HttpResponse<String>> response;
        try {
            requests.incrementAndGet();
            response = this.webhookSenderClient.sendAsync(batch, webhookJsonByChunkAndLang.get(chunkIndex).get(batch.lang()));
        } catch (Exception e) {
            response = CompletableFuture.failedFuture(e);
        }
        return response.handle((res, ex) -> {
            Map<String, String> prev = MDC.getCopyOfContextMap();
            if (mdcCtx != null) MDC.setContextMap(mdcCtx);
            else MDC.clear();
            try {
                if (ex != null) {
                    Log.logger.error("Failed to send message to webhook sender: {}", LogSanitizer.safeExceptionMessage(ex));
                    return false;
                }
                if (res.statusCode() < 200 || res.statusCode() >= 300) {
                    Log.logger.error("Failed to send message to webhook sender: {} {}", res.statusCode(), LogSanitizer.maskDiscordWebhookUrlsInText(res.body()));
                    return false;
                }
                Log.logger.debug("Sent message to webhook sender: {}", LogSanitizer.maskDiscordWebhookUrlsInText(res.body()));
                return true;
            } finally {
                if (prev != null) MDC.setContextMap(prev);
                else MDC.clear();
            }
        }).thenCompose(accepted -> accepted
                ? sendSenderBatch(batch, webhookJsonByChunkAndLang, chunkIndex + 1, currentChunk, batchIndex, requests, mdcCtx)
                : CompletableFuture.completedFuture(chunkIndex));
    }

    Mono<Message> directSendMessagePassErrors(long channelId, MessageCreateSpec spec) {
        return Mono.defer(() -> this.gateway.getRestClient().getChannelService()
                        .createMessage(channelId, spec.asRequest()))
                .map(data -> new Message(this.gateway, data));
    }

    public void handleWebhookSenderNotFounds() {
        Thread.currentThread().setName("eewbot-webhook-sender-handle-not-found-thread");

        try {
            HttpResponse<String> getResponse = this.webhookSenderClient.getNotFounds();
            if (getResponse.statusCode() != 200) {
                Log.logger.error("Failed to fetch not founds from webhook sender: " + getResponse.statusCode() + " " + LogSanitizer.maskDiscordWebhookUrlsInText(getResponse.body()));
                return;
            }

            List<String> notFoundList = Codecs.GSON.fromJson(getResponse.body(), new TypeToken<List<String>>() {
            }.getType());
            if (notFoundList.isEmpty()) {
                return;
            }

            int cleared = this.destinationCleanup.webhookUrlsUnavailable(notFoundList);
            if (cleared > 0) {
                Log.logger.info("Cleared {} channel webhook(s) for {} not-found URL(s)", cleared, notFoundList.size());
            }
        } catch (InterruptedException e) {
            Log.logger.error("Interrupted while fetching not founds from webhook sender", e);
        } catch (Exception e) {
            Log.logger.error("Failed to fetch not founds from webhook sender", e);
        }
    }

}
