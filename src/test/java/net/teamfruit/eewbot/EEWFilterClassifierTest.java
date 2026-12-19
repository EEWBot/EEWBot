package net.teamfruit.eewbot;

import net.teamfruit.eewbot.entity.SeismicIntensity;
import net.teamfruit.eewbot.entity.dmdata.DmdataEEWUpdate.DeliveryHistory;
import net.teamfruit.eewbot.entity.jma.telegram.AbstractEEW;
import net.teamfruit.eewbot.entity.jma.telegram.EEW;
import net.teamfruit.eewbot.entity.jma.telegram.VXSE43Impl;
import net.teamfruit.eewbot.entity.jma.telegram.VXSE45Impl;
import net.teamfruit.eewbot.registry.destination.model.ChannelFilter;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

class EEWFilterClassifierTest {

    private static String readFixture(String name) throws IOException {
        try (InputStream in = Objects.requireNonNull(
                EEWFilterClassifierTest.class.getResourceAsStream("/dmdata/eew/" + name))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static EEW parseFixture(String name) throws IOException {
        return parseFixture(name, VXSE45Impl.class);
    }

    private static EEW parseFixture(String name, Class<? extends AbstractEEW> implClass) throws IOException {
        return Codecs.XML_MAPPER.readValue(readFixture(name), implClass);
    }

    @Test
    void classifyEEW_warning_important() {
        ChannelFilter filter = EEWFilterClassifier.classifyEEW(true, true, SeismicIntensity.FIVE_MINUS);

        assertThat(filter.isEewAlertPresent()).isTrue();
        assertThat(filter.getEewAlert()).isTrue();
        assertThat(filter.isEewPredictionPresent()).isFalse();
        assertThat(filter.isEewDecimationPresent()).isFalse();
        assertThat(filter.isIntensityPresent()).isTrue();
        assertThat(filter.getIntensity()).isEqualTo(SeismicIntensity.FIVE_MINUS);
    }

    @Test
    void classifyEEW_prediction_important() {
        ChannelFilter filter = EEWFilterClassifier.classifyEEW(false, true, SeismicIntensity.THREE);

        assertThat(filter.isEewAlertPresent()).isFalse();
        assertThat(filter.isEewPredictionPresent()).isTrue();
        assertThat(filter.getEewPrediction()).isTrue();
        assertThat(filter.isEewDecimationPresent()).isFalse();
        assertThat(filter.getIntensity()).isEqualTo(SeismicIntensity.THREE);
    }

    @Test
    void classifyEEW_warning_notImportant_setsDecimationFalse() {
        ChannelFilter filter = EEWFilterClassifier.classifyEEW(true, false, SeismicIntensity.FOUR);

        assertThat(filter.isEewAlertPresent()).isTrue();
        assertThat(filter.getEewAlert()).isTrue();
        assertThat(filter.isEewDecimationPresent()).isTrue();
        assertThat(filter.getEewDecimation()).isFalse();
    }

    @Test
    void classifyEEW_prediction_notImportant_setsDecimationFalse() {
        ChannelFilter filter = EEWFilterClassifier.classifyEEW(false, false, SeismicIntensity.TWO);

        assertThat(filter.isEewPredictionPresent()).isTrue();
        assertThat(filter.getEewPrediction()).isTrue();
        assertThat(filter.isEewDecimationPresent()).isTrue();
        assertThat(filter.getEewDecimation()).isFalse();
    }

    @Test
    void isDmdataWarning_warningTelegram() throws IOException {
        EEW current = parseFixture("warning_regions.xml", VXSE43Impl.class);

        assertThat(EEWFilterClassifier.isDmdataWarning(current, null)).isTrue();
    }

    @Test
    void isDmdataWarning_forecastTelegram() throws IOException {
        EEW current = parseFixture("forecast_normal.xml");

        assertThat(EEWFilterClassifier.isDmdataWarning(current, null)).isFalse();
    }

    @Test
    void isDmdataWarning_cancel_prevWarning() throws IOException {
        EEW current = parseFixture("cancel.xml");
        EEW prev = parseFixture("warning_regions.xml", VXSE43Impl.class);

        assertThat(EEWFilterClassifier.isDmdataWarning(current, prev)).isTrue();
    }

    @Test
    void isDmdataWarning_cancel_prevForecast() throws IOException {
        EEW current = parseFixture("cancel.xml");
        EEW prev = parseFixture("forecast_normal.xml");

        assertThat(EEWFilterClassifier.isDmdataWarning(current, prev)).isFalse();
    }

    @Test
    void isDmdataWarning_cancel_noPrev() throws IOException {
        EEW current = parseFixture("cancel.xml");

        assertThat(EEWFilterClassifier.isDmdataWarning(current, null)).isFalse();
    }

    @Test
    void isDmdataImportant_noPrev() throws IOException {
        EEW current = parseFixture("forecast_normal.xml");

        assertThat(EEWFilterClassifier.isDmdataImportant(current, null)).isTrue();
    }

    @Test
    void isDmdataImportant_unchanged() throws IOException {
        EEW current = Codecs.XML_MAPPER.readValue(
                readFixture("forecast_normal.xml").replace("<Serial>2</Serial>", "<Serial>3</Serial>"), VXSE45Impl.class);
        EEW prev = parseFixture("forecast_normal.xml");

        assertThat(EEWFilterClassifier.isDmdataImportant(current, prev)).isFalse();
    }

    @Test
    void isDmdataImportant_correctionWithHigherSerialAndUnchangedForecast() throws IOException {
        EEW current = Codecs.XML_MAPPER.readValue(readFixture("forecast_normal.xml")
                .replace("<Serial>2</Serial>", "<Serial>3</Serial>")
                .replace("<InfoType>発表</InfoType>", "<InfoType>訂正</InfoType>"), VXSE45Impl.class);
        EEW prev = parseFixture("forecast_normal.xml");

        assertThat(EEWFilterClassifier.isDmdataImportant(current, prev)).isTrue();
    }

    @Test
    void isDmdataImportant_lastInfo() throws IOException {
        EEW current = parseFixture("final.xml");
        EEW prev = parseFixture("final.xml");

        assertThat(EEWFilterClassifier.isDmdataImportant(current, prev)).isTrue();
    }

    @Test
    void isDmdataImportant_warningStateChanged() throws IOException {
        EEW current = parseFixture("warning_regions.xml", VXSE43Impl.class);
        EEW prev = parseFixture("forecast_normal.xml");

        assertThat(EEWFilterClassifier.isDmdataImportant(current, prev)).isTrue();
    }

    @Test
    void isDmdataImportant_intensityAppeared() throws IOException {
        EEW current = parseFixture("forecast_normal.xml");
        EEW prev = parseFixture("deep.xml");

        assertThat(EEWFilterClassifier.isDmdataImportant(current, prev)).isTrue();
    }

    @Test
    void isDmdataImportant_maxIntensityChanged() throws IOException {
        EEW current = Codecs.XML_MAPPER.readValue(
                readFixture("forecast_normal.xml").replace("<From>4</From>", "<From>5-</From>"),
                VXSE45Impl.class);
        EEW prev = parseFixture("forecast_normal.xml");

        assertThat(EEWFilterClassifier.isDmdataImportant(current, prev)).isTrue();
    }

    @Test
    void isDmdataImportant_hypocenterChanged() throws IOException {
        EEW current = Codecs.XML_MAPPER.readValue(
                readFixture("forecast_normal.xml").replace("石川県能登地方", "能登半島沖"),
                VXSE45Impl.class);
        EEW prev = parseFixture("forecast_normal.xml");

        assertThat(EEWFilterClassifier.isDmdataImportant(current, prev)).isTrue();
    }

    @Test
    void cancellationKeepsSeparateIntensitiesAndIgnoresDecimation() {
        List<ChannelFilter> filters = EEWFilterClassifier.classifyDmdataCancellation(
                new DeliveryHistory(SeismicIntensity.FIVE_PLUS, SeismicIntensity.THREE));

        assertThat(filters).hasSize(2);
        assertThat(filters.get(0).getEewAlert()).isTrue();
        assertThat(filters.get(0).getIntensity()).isEqualTo(SeismicIntensity.FIVE_PLUS);
        assertThat(filters.get(1).getEewPrediction()).isTrue();
        assertThat(filters.get(1).getIntensity()).isEqualTo(SeismicIntensity.THREE);
        assertThat(filters).allSatisfy(filter -> assertThat(filter.isEewDecimationPresent()).isFalse());
    }

    @Test
    void cancellationWithoutHistoryDoesNotFilterIntensityOrDecimation() {
        List<ChannelFilter> filters = EEWFilterClassifier.classifyDmdataCancellation(DeliveryHistory.EMPTY);

        assertThat(filters).hasSize(2);
        assertThat(filters.get(0).getEewAlert()).isTrue();
        assertThat(filters.get(1).getEewPrediction()).isTrue();
        assertThat(filters).allSatisfy(filter -> {
            assertThat(filter.isIntensityPresent()).isFalse();
            assertThat(filter.isEewDecimationPresent()).isFalse();
        });
    }

    @Test
    void cancellationWithKnownUnknownIntensityDoesNotUseMissingHistoryFallback() {
        List<ChannelFilter> filters = EEWFilterClassifier.classifyDmdataCancellation(
                new DeliveryHistory(null, SeismicIntensity.UNKNOWN));

        assertThat(filters).hasSize(1);
        assertThat(filters.getFirst().getEewPrediction()).isTrue();
        assertThat(filters.getFirst().isIntensityPresent()).isTrue();
        assertThat(filters.getFirst().getIntensity()).isEqualTo(SeismicIntensity.UNKNOWN);
    }

    @Test
    void classifyQuakeInfo() {
        ChannelFilter filter = EEWFilterClassifier.classifyQuakeInfo(SeismicIntensity.SIX_MINUS);

        assertThat(filter.isQuakeInfoPresent()).isTrue();
        assertThat(filter.getQuakeInfo()).isTrue();
        assertThat(filter.isIntensityPresent()).isTrue();
        assertThat(filter.getIntensity()).isEqualTo(SeismicIntensity.SIX_MINUS);
        assertThat(filter.isEewAlertPresent()).isFalse();
        assertThat(filter.isTsunamiPresent()).isFalse();
    }

    @Test
    void classifyTsunami() {
        ChannelFilter filter = EEWFilterClassifier.classifyTsunami();

        assertThat(filter.isTsunamiPresent()).isTrue();
        assertThat(filter.getTsunami()).isTrue();
        assertThat(filter.isQuakeInfoPresent()).isFalse();
        assertThat(filter.isEewAlertPresent()).isFalse();
        assertThat(filter.isIntensityPresent()).isFalse();
    }

    /**
     * Every filter set a classifier can produce (one filter, or a cancellation's list matched as a whole) must be
     * warmed up at startup. Classifiers taking only booleans and intensities are exercised with every argument
     * combination; others need an explicit case below, and a classifier that is neither fails here.
     */
    @Test
    void deliveryFilterSetsCoverEverySetTheClassifiersProduce() throws Exception {
        java.util.Set<List<ChannelFilter.SelectionKey>> warmed = new java.util.HashSet<>();
        EEWFilterClassifier.deliveryFilterSets().forEach(set -> warmed.add(keyOf(set)));

        java.util.Set<String> explicitlyCovered = java.util.Set.of("classifyDmdataCancellation", "classifyQuakeInfoCancellation");
        List<List<ChannelFilter>> produced = new java.util.ArrayList<>();
        for (java.lang.reflect.Method method : EEWFilterClassifier.class.getDeclaredMethods()) {
            if (!java.lang.reflect.Modifier.isPublic(method.getModifiers()) || method.getName().equals("deliveryFilterSets")
                    || method.getReturnType() != ChannelFilter.class && method.getReturnType() != List.class)
                continue;
            if (explicitlyCovered.contains(method.getName()))
                continue;
            List<List<Object>> argumentLists = argumentCombinations(method);
            assertThat(argumentLists).as("%s takes arguments this test cannot generate: cover it explicitly", method).isNotNull();
            for (List<Object> args : argumentLists) {
                Object result = method.invoke(null, args.toArray());
                if (result instanceof ChannelFilter filter) produced.add(List.of(filter));
                else produced.add(((List<?>) result).stream().map(ChannelFilter.class::cast).toList());
            }
        }
        for (SeismicIntensity warning : intensitiesOrNull()) {
            for (SeismicIntensity forecast : intensitiesOrNull()) {
                produced.add(EEWFilterClassifier.classifyDmdataCancellation(new DeliveryHistory(warning, forecast)));
            }
        }
        for (SeismicIntensity intensity : intensitiesOrNull()) {
            for (boolean complete : new boolean[]{true, false}) {
                produced.add(List.of(EEWFilterClassifier.classifyQuakeInfoCancellation(new QuakeInfoStore.DeliveryHistory(intensity, complete, "test"))));
            }
        }

        assertThat(produced).isNotEmpty();
        for (List<ChannelFilter> set : produced) {
            assertThat(warmed).as("filter set %s", keyOf(set)).contains(keyOf(set));
        }
    }

    private static List<ChannelFilter.SelectionKey> keyOf(List<ChannelFilter> filters) {
        return filters.stream().map(ChannelFilter::selectionKey).toList();
    }

    private static List<SeismicIntensity> intensitiesOrNull() {
        List<SeismicIntensity> values = new java.util.ArrayList<>(List.of(SeismicIntensity.values()));
        values.add(null);
        return values;
    }

    /** Every combination of arguments, or null if a parameter type is not a boolean or an intensity. */
    private static List<List<Object>> argumentCombinations(java.lang.reflect.Method method) {
        List<List<Object>> combinations = new java.util.ArrayList<>();
        combinations.add(List.of());
        for (Class<?> type : method.getParameterTypes()) {
            List<?> values;
            if (type == boolean.class) values = List.of(true, false);
            else if (type == SeismicIntensity.class) values = intensitiesOrNull();
            else return null;
            List<List<Object>> next = new java.util.ArrayList<>();
            for (List<Object> prefix : combinations) {
                for (Object value : values) {
                    List<Object> args = new java.util.ArrayList<>(prefix);
                    args.add(value);
                    next.add(args);
                }
            }
            combinations = next;
        }
        return combinations;
    }
}
