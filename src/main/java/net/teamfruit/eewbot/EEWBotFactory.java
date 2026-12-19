package net.teamfruit.eewbot;

import discord4j.core.DiscordClient;
import discord4j.core.GatewayDiscordClient;
import discord4j.core.event.domain.channel.TextChannelDeleteEvent;
import discord4j.core.event.domain.guild.GuildDeleteEvent;
import discord4j.core.event.domain.lifecycle.ReadyEvent;
import discord4j.core.event.domain.thread.ThreadChannelDeleteEvent;
import discord4j.core.object.entity.ApplicationInfo;
import discord4j.core.object.entity.User;
import discord4j.core.shard.ShardingStrategy;
import discord4j.gateway.intent.Intent;
import discord4j.gateway.intent.IntentSet;
import net.teamfruit.eewbot.entity.EmbedContext;
import net.teamfruit.eewbot.entity.renderer.RendererQueryFactory;
import net.teamfruit.eewbot.gateway.GatewayManager;
import net.teamfruit.eewbot.i18n.I18n;
import net.teamfruit.eewbot.registry.IntensityEmojiRegistry;
import net.teamfruit.eewbot.registry.JsonRegistry;
import net.teamfruit.eewbot.registry.config.ConfigV2;
import net.teamfruit.eewbot.registry.destination.DestinationAdminRegistry;
import net.teamfruit.eewbot.registry.destination.DestinationBackend;
import net.teamfruit.eewbot.registry.destination.DestinationCleanup;
import net.teamfruit.eewbot.registry.destination.store.RegistryDestinationCleanup;
import net.teamfruit.eewbot.registry.destination.DestinationConfigSource;
import net.teamfruit.eewbot.registry.destination.delivery.RevisionPoller;
import net.teamfruit.eewbot.registry.destination.delivery.SnapshotDeliveryRegistry;
import net.teamfruit.eewbot.registry.destination.store.SqlDestinationBackend;
import net.teamfruit.eewbot.registry.destination.remote.RemoteDestinationBackend;
import net.teamfruit.eewbot.registry.destination.remote.RemoteReadOnlyDestinationCleanup;
import net.teamfruit.eewbot.slashcommand.SlashCommandContext;
import net.teamfruit.eewbot.slashcommand.SlashCommandHandler;
import net.teamfruit.eewbot.registry.destination.model.ChannelFilter;
import reactor.core.Disposable;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

public class EEWBotFactory {

    public static EEWBot create() throws IOException {
        // 1. Config bootstrap
        JsonRegistry<ConfigV2> configRegistry = new JsonRegistry<>(getConfigPath(), ConfigV2::new, ConfigV2.class, Codecs.GSON_PRETTY);
        ConfigV2 config = loadConfig(configRegistry);

        // 2. Environment variable overrides
        final String token = System.getenv("TOKEN");
        if (token != null)
            config.getBase().setDiscordToken(token);

        String dmdataAPIKey = System.getenv("DMDATA_API_KEY");
        if (dmdataAPIKey != null)
            config.getDmdata().setAPIKey(dmdataAPIKey);

        // 3. Validate config
        if (!config.isValid()) {
            throw new IllegalStateException("Configuration is not valid. Please set TOKEN and DMDATA_API_KEY.");
        }

        // 4. Create executors and HTTP client
        ScheduledExecutorService scheduledExecutor = Executors.newScheduledThreadPool(2, r -> new Thread(r, "eewbot-worker"));
        ScheduledExecutorService dmdataReconnectExecutor = Executors.newScheduledThreadPool(2, r -> new Thread(r, "eewbot-dmdata-reconnect"));
        ExecutorService snapshotReloadExecutor = Executors.newSingleThreadExecutor(r -> new Thread(r, "eewbot-snapshot-reload"));
        DestinationBackend backend = null;
        RevisionPoller revisionPoller = null;
        GatewayDiscordClient gateway = null;
        EEWBot bot = null;
        GatewayManager gatewayManager = null;
        ExternalWebhookService externalWebhookService = null;
        List<Disposable> subscriptions = new ArrayList<>();
        try {
            HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
            // webhook-sender gets its own connection pool: HTTP/1.1 over http:// (no h2c upgrade), HTTP/2 over https://.
            WebhookSenderClient webhookSenderClient = new WebhookSenderClient(config.getWebhookSender());

            // 5. Initialize I18n and renderer
            I18n i18n = new I18n(config.getBase().getDefaultLanguage());
            RendererQueryFactory rendererQueryFactory = new RendererQueryFactory(config.getRenderer().getAddress(), config.getRenderer().getKey());
            AtomicBoolean shutdownFlag = new AtomicBoolean(false);

            // 6. Storage setup; the backend owns migration and SQL resource management.
            DestinationBackend selectedBackend = openDestinationBackend(config.getDatabase(),
                    EEWBot.DATA_DIRECTORY != null ? Paths.get(EEWBot.DATA_DIRECTORY) : null);
            DestinationRegistries registries = initializeDestinationRegistries(
                    selectedBackend, snapshotReloadExecutor, scheduledExecutor, EEWFilterClassifier.deliveryFilterSets());
            backend = registries.backend();
            SnapshotDeliveryRegistry deliveryRegistry = registries.deliveryRegistry();
            revisionPoller = registries.revisionPoller();

            // Local writes are composed separately from the read-only delivery runtime.
            DestinationManagement management = createDestinationManagement(backend, deliveryRegistry);
            DestinationCleanup destinationCleanup = management.cleanup();

            // 7. Discord connection
            gateway = DiscordClient.create(config.getBase().getDiscordToken())
                    .gateway()
                    .setSharding(ShardingStrategy.recommended())
                    .setEnabledIntents(IntentSet.of(Intent.GUILDS))
                    .login()
                    .block();
            if (gateway == null)
                throw new RuntimeException("Discordへの接続に失敗しました。");

            // 8. Bot user info
            int shardCount = gateway.getGatewayClientGroup().getShardCount();
            subscriptions.add(gateway.on(ReadyEvent.class)
                    .map(event -> {
                        int count = event.getGuilds().size();
                        Log.logger.info("Connecting {} guilds...", count);
                        return count;
                    })
                    .take(shardCount)
                    .reduce(0, Integer::sum)
                    .subscribe(sum -> Log.logger.info("Connected to {} shard(s), {} guild(s)!", shardCount, sum)));

            ApplicationInfo application = gateway.getApplicationInfo().blockOptional()
                    .orElseThrow(() -> new IllegalStateException("Failed to get application info"));
            long applicationId = application.getId().asLong();
            IntensityEmojiRegistry intensityEmojis = IntensityEmojiRegistry.initializeInBackground(application, httpClient);

            final User self = gateway.getSelf().block();
            String userName;
            String avatarUrl;
            if (self != null) {
                userName = self.getUsername();
                avatarUrl = self.getAvatarUrl();
                Log.logger.info("BotUser: {}", userName);
            } else {
                throw new IllegalStateException("Failed to get bot user");
            }

            // 9. Service construction
            QuakeInfoStore quakeInfoStore = new QuakeInfoStore();
            EmbedContext embedContext = new EmbedContext(rendererQueryFactory, quakeInfoStore, i18n, intensityEmojis);
            EEWService service = new EEWService(
                    gateway, deliveryRegistry, destinationCleanup,
                    avatarUrl, i18n, embedContext,
                    scheduledExecutor, httpClient, webhookSenderClient
            );
            externalWebhookService = new ExternalWebhookService(config, httpClient);
            gatewayManager = new GatewayManager(
                    service, config, applicationId, scheduledExecutor, dmdataReconnectExecutor,
                    httpClient, quakeInfoStore, externalWebhookService
            );

            // 10. Local Interactions: one removable module, including command registration.
            GatewayDiscordClient connectedGateway = gateway;
            startLocalInteractions(management, () -> new SlashCommandHandler(new SlashCommandContext(
                    management.adminRegistry(), i18n, config, connectedGateway, httpClient, webhookSenderClient,
                    userName, avatarUrl, rendererQueryFactory,
                    quakeInfoStore, applicationId, shutdownFlag, intensityEmojis
            )), subscriptions);

            // 11. Build EEWBot
            bot = new EEWBot(
                    gateway, config, deliveryRegistry, backend, destinationCleanup,
                    revisionPoller, gatewayManager, externalWebhookService,
                    snapshotReloadExecutor, scheduledExecutor, shutdownFlag
            );

            // 12. Event listeners (need bot instance)
            bot.setEventSubscriptions(subscriptions);
            EEWBot initializedBot = bot;
            subscriptions.add(gateway.on(GuildDeleteEvent.class)
                    .subscribe(initializedBot::handleGuildDeletion));
            subscriptions.add(gateway.on(TextChannelDeleteEvent.class)
                    .subscribe(event -> initializedBot.handleDeletion(event.getChannel().getId().asLong(), false)));
            subscriptions.add(gateway.on(ThreadChannelDeleteEvent.class)
                    .subscribe(event -> initializedBot.handleDeletion(event.getChannel().getId().asLong(), false)));

            // 13. Gateway init
            gatewayManager.initQuakeInfoPublisher(embedContext);
            gatewayManager.init();

            // 14. Shutdown hook (safety net)
            Runtime.getRuntime().addShutdownHook(new Thread(initializedBot::close));

            return bot;
        } catch (IOException | RuntimeException | Error e) {
            // Every resource is owned as soon as it is acquired. A completed bot
            // uses the normal shutdown order even if listener/gateway init fails.
            if (bot != null) {
                cleanupAfterFailure(e, bot::close);
            } else {
                if (gatewayManager != null) cleanupAfterFailure(e, gatewayManager::close);
                if (revisionPoller != null) cleanupAfterFailure(e, revisionPoller::stop);
                if (gateway != null) {
                    GatewayDiscordClient connectedGateway = gateway;
                    cleanupAfterFailure(e, () -> connectedGateway.logout().block());
                }
                for (Disposable subscription : subscriptions) {
                    cleanupAfterFailure(e, subscription::dispose);
                }
                cleanupAfterFailure(e, () -> EEWBot.awaitExecutorShutdown(scheduledExecutor, 10, TimeUnit.SECONDS));
                cleanupAfterFailure(e, () -> EEWBot.awaitExecutorShutdown(snapshotReloadExecutor, 5, TimeUnit.SECONDS));
                if (backend != null) cleanupAfterFailure(e, backend::close);
                if (externalWebhookService != null) cleanupAfterFailure(e, externalWebhookService::shutdown);
            }
            cleanupAfterFailure(e, dmdataReconnectExecutor::shutdown);
            throw e;
        }
    }

    private static void cleanupAfterFailure(Throwable failure, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (RuntimeException | Error closeFailure) {
            failure.addSuppressed(closeFailure);
        }
    }

    static DestinationRegistries initializeDestinationRegistries(
            DestinationBackend backend,
            ExecutorService snapshotReloadExecutor,
            ScheduledExecutorService scheduledExecutor
    ) {
        return initializeDestinationRegistries(backend, snapshotReloadExecutor, scheduledExecutor, List.of());
    }

    /**
     * Takes ownership of the backend; caller owns it after successful initialization.
     *
     * @param warmUpFilterSets filter sets whose webhook-sender targets every snapshot pre-serializes from the start
     */
    static DestinationRegistries initializeDestinationRegistries(
            DestinationBackend backend,
            ExecutorService snapshotReloadExecutor,
            ScheduledExecutorService scheduledExecutor,
            Collection<List<ChannelFilter>> warmUpFilterSets
    ) {
        RevisionPoller poller = null;
        try {
            DestinationConfigSource source = backend.getConfigSource();
            SnapshotDeliveryRegistry delivery = new SnapshotDeliveryRegistry(source, snapshotReloadExecutor);
            // Registered before the first load, so the snapshot that goes live is already warm.
            delivery.warmUpFilterSets(warmUpFilterSets);
            delivery.initializeSnapshot();
            poller = backend instanceof RemoteDestinationBackend remote
                    ? new RevisionPoller(delivery, source, remote.getPollScheduler(), remote.getPollIntervalMillis(), true)
                    : new RevisionPoller(delivery, source, scheduledExecutor);
            poller.start();
            return new DestinationRegistries(backend, delivery, poller);
        } catch (RuntimeException | Error e) {
            if (poller != null) cleanupAfterFailure(e, poller::stop);
            cleanupAfterFailure(e, backend::close);
            throw e;
        }
    }

    static ConfigV2 loadConfig(JsonRegistry<ConfigV2> configRegistry) throws IOException {
        if (!configRegistry.exists()) {
            configRegistry.init(true);
            return configRegistry.getElement();
        }

        configRegistry.loadAndNormalize(true);
        return configRegistry.getElement();
    }

    static DestinationBackend openDestinationBackend(ConfigV2.Database config, Path dataDirectory) throws IOException {
        return "remote".equalsIgnoreCase(config.getType())
                ? RemoteDestinationBackend.open(config.getRemote())
                : SqlDestinationBackend.open(config, dataDirectory);
    }

    static DestinationManagement createDestinationManagement(DestinationBackend backend, SnapshotDeliveryRegistry delivery) {
        if (backend instanceof SqlDestinationBackend sql) {
            DestinationAdminRegistry admin = sql.createAdminRegistry(delivery::requestReload);
            return new DestinationManagement(admin, new RegistryDestinationCleanup(admin));
        }
        if (backend instanceof RemoteDestinationBackend remote) {
            DestinationCleanup cleanup = remote.getCleanup();
            if (cleanup != null) return new DestinationManagement(null, cleanup);
        }
        return new DestinationManagement(null, new RemoteReadOnlyDestinationCleanup());
    }

    static void startLocalInteractions(DestinationManagement management, Supplier<Disposable> start,
                                       List<Disposable> subscriptions) {
        if (management.adminRegistry() != null) subscriptions.add(start.get());
        else Log.logger.warn("Local Interactions disabled: remote configuration is read-only");
    }

    record DestinationManagement(DestinationAdminRegistry adminRegistry, DestinationCleanup cleanup) {
    }

    private static Path getConfigPath() {
        return EEWBot.CONFIG_DIRECTORY != null ? Paths.get(EEWBot.CONFIG_DIRECTORY, "config.json") : Paths.get("config.json");
    }

    record DestinationRegistries(
            DestinationBackend backend,
            SnapshotDeliveryRegistry deliveryRegistry,
            RevisionPoller revisionPoller
    ) {
    }
}
