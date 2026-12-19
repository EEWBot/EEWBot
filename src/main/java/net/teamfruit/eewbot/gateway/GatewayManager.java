package net.teamfruit.eewbot.gateway;

import net.teamfruit.eewbot.*;
import net.teamfruit.eewbot.entity.SeismicIntensity;
import net.teamfruit.eewbot.entity.dmdata.DmdataEEWUpdate;
import net.teamfruit.eewbot.entity.external.ExternalData;
import net.teamfruit.eewbot.entity.jma.AbstractJMAReport;
import net.teamfruit.eewbot.entity.jma.JMAXmlType;
import net.teamfruit.eewbot.entity.jma.QuakeInfo;
import net.teamfruit.eewbot.entity.jma.telegram.EEW;
import net.teamfruit.eewbot.entity.jma.telegram.VTSE41;
import net.teamfruit.eewbot.entity.jma.telegram.VXSE52;
import net.teamfruit.eewbot.entity.jma.telegram.VXSE53;
import net.teamfruit.eewbot.entity.jma.telegram.VXSE61;
import net.teamfruit.eewbot.registry.config.ConfigV2;
import net.teamfruit.eewbot.entity.EmbedContext;
import net.teamfruit.eewbot.quakeinfo.QuakeInfoSnapshotPublisher;
import net.teamfruit.eewbot.quakeinfo.RemoteQuakeInfoSnapshotClient;
import net.teamfruit.eewbot.registry.destination.model.ChannelFilter;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.Nullable;
import org.slf4j.MDC;

import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.concurrent.*;

public class GatewayManager implements AutoCloseable {

    private final ScheduledExecutorService scheduledExecutor;
    private final ScheduledExecutorService dmdataReconnectExecutor;
    private final ExecutorService messageExecutor;
    private final EEWService service;
    private final ConfigV2 config;
    private final long applicationId;
    private final HttpClient httpClient;
    private final QuakeInfoStore quakeInfoStore;
    private final ExternalWebhookService externalWebhookService;

    private final List<ScheduledFuture<?>> scheduledTasks = new ArrayList<>();
    private DmdataGateway dmdataGateway;
    ScheduledExecutorService livenessExecutor;
    ScheduledExecutorService jmaXmlExecutor;
    private Thread jmaXmlInitialLoad;
    private QuakeInfoSnapshotPublisher quakeInfoPublisher;

    public void initQuakeInfoPublisher(EmbedContext context) {
        if (!this.config.getQuakeInfoPublisher().isEnabled()) return;
        var client = new RemoteQuakeInfoSnapshotClient(this.config.getQuakeInfoPublisher());
        try {
            this.quakeInfoPublisher = new QuakeInfoSnapshotPublisher(
                    this.quakeInfoStore, context, client, this.config.getQuakeInfoPublisher());
            this.quakeInfoPublisher.start();
        } catch (RuntimeException e) { client.close(); throw e; }
    }

    public GatewayManager(
            EEWService service,
            ConfigV2 config,
            long applicationId,
            ScheduledExecutorService scheduledExecutor,
            ScheduledExecutorService dmdataReconnectExecutor,
            HttpClient httpClient,
            QuakeInfoStore quakeInfoStore,
            ExternalWebhookService externalWebhookService
    ) {
        this(service, config, applicationId, scheduledExecutor, dmdataReconnectExecutor, httpClient, quakeInfoStore, externalWebhookService,
                Executors.newVirtualThreadPerTaskExecutor());
    }

    GatewayManager(
            EEWService service,
            ConfigV2 config,
            long applicationId,
            ScheduledExecutorService scheduledExecutor,
            ScheduledExecutorService dmdataReconnectExecutor,
            HttpClient httpClient,
            QuakeInfoStore quakeInfoStore,
            ExternalWebhookService externalWebhookService,
            ExecutorService messageExecutor
    ) {
        this.service = service;
        this.config = config;
        this.applicationId = applicationId;
        this.scheduledExecutor = scheduledExecutor;
        this.dmdataReconnectExecutor = dmdataReconnectExecutor;
        this.httpClient = httpClient;
        this.quakeInfoStore = quakeInfoStore;
        this.externalWebhookService = externalWebhookService;
        this.messageExecutor = messageExecutor;
    }

    public void init() {
        initEEWGateway();
        initJMAXmlGateways();
        initWebhookSenderHealth();
    }

    private void initEEWGateway() {
        DmdataAPI dmdataAPI = new DmdataAPI(this.httpClient, this.config.getDmdata().getAPIKey(), this.config.getDmdata().getOrigin());
        String wsBaseTest = this.config.getDebug().getDmdataWsBaseUri();
        this.dmdataGateway = new DmdataGateway(this.httpClient, dmdataAPI, this.applicationId, this.config.getDmdata().isMultiSocketConnect(), this::handleDmdataEEW, this.dmdataReconnectExecutor, wsBaseTest);
        this.dmdataReconnectExecutor.execute(this.dmdataGateway);

        AbstractDmdataWsLivenessChecker livenessChecker;
        if (StringUtils.isNotEmpty(wsBaseTest)) {
            Log.logger.info("DMDATA WebSocket test mode: using debug liveness checker (DMDATA API dead check disabled)");
            livenessChecker = new DmdataWsDebugLivenessChecker(this.dmdataGateway, this.dmdataReconnectExecutor);
        } else {
            livenessChecker = new DmdataWsLivenessChecker(this.dmdataGateway, this.dmdataReconnectExecutor);
        }

        // The check only submits work, so it gets its own thread: blocking tasks on the shared worker pool must not delay it.
        this.livenessExecutor = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "eewbot-dmdata-liveness"));
        this.scheduledTasks.add(
                this.livenessExecutor.scheduleAtFixedRate(PeriodicTask.guarded("dmdata-liveness", livenessChecker), 30, 30, TimeUnit.SECONDS)
        );
    }

    void handleDmdataEEW(DmdataEEWUpdate update) {
        EEW eew = update.current();
        MDC.put("gateway", "dmdata");
        MDC.put("event.type", "eew");
        MDC.put("event.id", eew.getEventId());
        try {
            if (!update.isDeliveryTarget())
                return;

            if (eew.isCancelReport()) {
                if (update.deliveryHistory().isEmpty())
                    Log.logger.warn("DMDATA cancellation without delivery history: eventId={}, serial={}; using unfiltered EEW subscriptions",
                            eew.getEventId(), eew.getSerial());
                List<ChannelFilter> filters = EEWFilterClassifier.classifyDmdataCancellation(update.deliveryHistory());
                submitDelivery(() -> this.service.sendMessage(filters, eew), eew);
                return;
            }

            boolean isWarning = EEWFilterClassifier.isDmdataWarning(eew, update.prev());
            boolean isImportant = EEWFilterClassifier.isDmdataImportant(eew, update.prev());
            SeismicIntensity maxIntensity = update.maxIntensityEEW();
            ChannelFilter filter = EEWFilterClassifier.classifyEEW(isWarning, isImportant, maxIntensity);
            submitDelivery(() -> this.service.sendMessage(filter, eew), eew);
        } finally {
            MDC.clear();
        }
    }

    private void initJMAXmlGateways() {
        int currentSecond = Calendar.getInstance().get(Calendar.SECOND);
        int jmaXMLInitialDelay = 20 - currentSecond;
        if (jmaXMLInitialDelay < 0) {
            jmaXMLInitialDelay += 60;
        }

        int debugInterval = this.config.getDebug().getJmaXmlPollIntervalSeconds();
        int pollIntervalSeconds = debugInterval > 0 ? debugInterval : 60;

        JMAXmlGateway jmaXmlGateway = new JMAXmlGateway(this.httpClient, this.quakeInfoStore, this::handleJMAReport, this.config.getDebug().getJmaXmlFeedRoot());
        // The poll is the origin of quake and tsunami delivery, so blocking work on the shared worker pool must not delay it.
        this.jmaXmlExecutor = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "eewbot-jmaxml"));
        this.scheduledTasks.add(
                this.jmaXmlExecutor.scheduleAtFixedRate(PeriodicTask.guarded("jma-xml-poll", jmaXmlGateway), jmaXMLInitialDelay, pollIntervalSeconds, TimeUnit.SECONDS)
        );

        // The one-shot initial load fetches many reports; keep it off the poll thread so it cannot delay the first poll.
        this.jmaXmlInitialLoad = Thread.ofVirtual().name("eewbot-jmaxml-l").start(
                new JMAXmlLGateway(this.httpClient, this.quakeInfoStore, this.config.getDebug().getJmaXmlFeedRoot(),
                        () -> { if (this.quakeInfoPublisher != null) this.quakeInfoPublisher.requestSync(); }));
    }

    void handleJMAReport(AbstractJMAReport data) {
        MDC.put("gateway", "jma-xml");
        MDC.put("event.id", data.getEventId());
        if (data instanceof VTSE41) {
            MDC.put("event.type", "tsunami");
        } else if (data instanceof QuakeInfo) {
            MDC.put("event.type", "quake-info");
        } else {
            MDC.put("event.type", "report");
        }
        try {
            ChannelFilter filter = data instanceof QuakeInfo quakeInfo
                    ? classifyQuakeInfo(data, quakeInfo)
                    : data instanceof VTSE41 ? EEWFilterClassifier.classifyTsunami() : null;
            // Accept both destinations in one submission so a rejection cannot partially accept a report.
            submitDelivery(() -> {
                if (filter != null)
                    this.service.sendMessage(filter, data);
            }, data instanceof ExternalData externalData ? externalData : null);
            if (data instanceof QuakeInfo quakeInfo && !data.isCancelReport() && filter != null)
                this.quakeInfoStore.recordDelivery(quakeInfo, filter.getIntensity());
        } finally {
            MDC.clear();
        }
    }

    private ChannelFilter classifyQuakeInfo(AbstractJMAReport report, QuakeInfo quakeInfo) {
        if (!report.isCancelReport()) {
            SeismicIntensity intensity = quakeInfo.getQuakeInfoMaxInt(this.quakeInfoStore).orElse(null);
            boolean missingObservedIntensity = report instanceof VXSE53 && intensity == null;
            boolean missingReferenceIntensity = (report instanceof VXSE61 || report instanceof VXSE52)
                    && (intensity == null || intensity == SeismicIntensity.UNKNOWN);
            if (missingObservedIntensity || missingReferenceIntensity) {
                Log.logger.warn("JMA intensity unavailable: eventId={}, type={}; ignoring intensity filter",
                        report.getEventId(), JMAXmlType.from(report.getClass()));
                return EEWFilterClassifier.classifyQuakeInfo(null);
            }
            return EEWFilterClassifier.classifyQuakeInfo(intensity != null ? intensity : SeismicIntensity.UNKNOWN);
        }
        JMAXmlType type = JMAXmlType.from(report.getClass());
        QuakeInfoStore.DeliveryHistory history = this.quakeInfoStore.getDeliveryHistory(report.getEventId(), type);
        if (!history.complete())
            Log.logger.warn("JMA cancellation without complete delivery history: eventId={}, type={}, reason={}; ignoring intensity filter",
                    report.getEventId(), type, history.reason());
        return EEWFilterClassifier.classifyQuakeInfoCancellation(history);
    }

    private void initWebhookSenderHealth() {
        if (StringUtils.isNotEmpty(this.config.getWebhookSender().getAddress())) {
            this.scheduledTasks.add(
                    this.scheduledExecutor.scheduleAtFixedRate(PeriodicTask.guarded("webhook-sender-notfounds", this.service::handleWebhookSenderNotFounds), 15, 15, TimeUnit.SECONDS)
            );
        }
    }

    private void submitMessageOrThrow(Runnable task) {
        this.messageExecutor.submit(MdcUtil.wrapWithMdc(task));
    }

    private void submitDelivery(Runnable discordDelivery, @Nullable ExternalData externalData) {
        submitMessageOrThrow(() -> {
            // External webhooks only hand off to their own scheduler (serialization included), so start them
            // before Discord delivery, which blocks on its webhook fan-out.
            try {
                if (externalData != null)
                    this.externalWebhookService.sendExternalWebhook(externalData);
            } catch (Exception error) {
                Log.logger.error("External webhook dispatch failed after queue acceptance: {}", error.getClass().getSimpleName());
            }
            try {
                discordDelivery.run();
            } catch (Exception error) {
                Log.logger.error("Discord dispatch failed after queue acceptance: {}", LogSanitizer.safeExceptionMessage(error));
            }
        });
    }

    @Override
    public void close() {
        if (this.quakeInfoPublisher != null) this.quakeInfoPublisher.close();
        // 1. Cancel pending reconnects via DmdataGateway.close()
        if (this.dmdataGateway != null) {
            this.dmdataGateway.close();
        }

        // 2. Cancel scheduled tasks (stops liveness checker from firing again)
        for (ScheduledFuture<?> task : this.scheduledTasks) {
            task.cancel(true);
        }
        // The liveness check only submits work, so there is nothing to drain.
        if (this.livenessExecutor != null)
            this.livenessExecutor.shutdownNow();
        // An interrupted poll keeps its unprocessed entries pending and returns; nothing needs draining.
        if (this.jmaXmlExecutor != null)
            this.jmaXmlExecutor.shutdownNow();
        if (this.jmaXmlInitialLoad != null)
            this.jmaXmlInitialLoad.interrupt();

        // 3. Drain in-flight reconnects on the dedicated executor
        if (this.dmdataReconnectExecutor != null) {
            this.dmdataReconnectExecutor.shutdown();
            try {
                if (!this.dmdataReconnectExecutor.awaitTermination(5, TimeUnit.SECONDS))
                    this.dmdataReconnectExecutor.shutdownNow();
            } catch (InterruptedException e) {
                this.dmdataReconnectExecutor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }

        // 4. Shutdown message executor
        this.messageExecutor.shutdown();
        try {
            if (!this.messageExecutor.awaitTermination(10, TimeUnit.SECONDS)) {
                this.messageExecutor.shutdownNow();
            }
        } catch (final InterruptedException e) {
            this.messageExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
