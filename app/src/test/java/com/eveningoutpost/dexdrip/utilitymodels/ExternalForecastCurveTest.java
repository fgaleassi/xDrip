package com.eveningoutpost.dexdrip.utilitymodels;

import com.eveningoutpost.dexdrip.RobolectricTestWithConfig;
import com.eveningoutpost.dexdrip.models.JoH;
import com.eveningoutpost.dexdrip.xdrip;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.robolectric.RuntimeEnvironment;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import lecho.lib.hellocharts.model.Line;
import lecho.lib.hellocharts.model.PointValue;
import lecho.lib.hellocharts.model.ValueShape;

import static com.google.common.truth.Truth.assertThat;

public class ExternalForecastCurveTest extends RobolectricTestWithConfig {

    private static final long SAMPLE_TS = Instant.parse("2026-12-30T12:00:00Z").toEpochMilli();
    private static final long NOW_FRESH = SAMPLE_TS + 2L * 60_000L; // 2 min old

    private static final String VALID_GLYCCURVE_ARRAY = "[{"
            + "\"device\":\"glyc-curve\","
            + "\"created_at\":\"2026-12-30T12:00:00Z\","
            + "\"glycCurve\":{"
            + "  \"generated_at\":\"2026-12-30T12:00:05Z\","
            + "  \"sample_time\":\"2026-12-30T12:00:00Z\","
            + "  \"glucose\":112.0,"
            + "  \"points\":["
            + "    {\"t_min\":5,\"value\":112.5},"
            + "    {\"t_min\":10,\"value\":113.0},"
            + "    {\"t_min\":15,\"value\":114.2},"
            + "    {\"t_min\":20,\"value\":115.1},"
            + "    {\"t_min\":25,\"value\":116.4},"
            + "    {\"t_min\":30,\"value\":117.2}"
            + "  ],"
            + "  \"curve_min_10_30\":113.0"
            + "},"
            + "\"openaps\":{\"suggested\":{\"predBGs\":{\"IOB\":[112,150,155,160,165,170,175]}}}"
            + "}]";

    @Before
    @Override
    public void setUp() {
        super.setUp();
        xdrip.setContextAlways(RuntimeEnvironment.application);
        ExternalForecastCurve.resetForTests();
        Pref.setBoolean(ExternalForecastCurve.PREF_ENABLED, false);
        Pref.setString(ExternalForecastCurve.PREF_NIGHTSCOUT_BASE, "");
    }

    @After
    public void tearDown() {
        ExternalForecastCurve.resetForTests();
        Pref.setBoolean(ExternalForecastCurve.PREF_ENABLED, false);
    }

    // ===== Payload parsing =======================================================================

    @Test
    public void parsePayload_validGlycCurveArray_usesGlycCurvePointsOverPredBGs() {
        final ExternalForecastCurve.ParseResult res =
                ExternalForecastCurve.parsePayload(VALID_GLYCCURVE_ARRAY, NOW_FRESH);

        assertThat(res.errorCode).isNull();
        assertThat(res.curve).isNotNull();
        assertThat(res.curve.fromPredBGsFallback).isFalse();
        assertThat(res.curve.sampleTimeMs).isEqualTo(SAMPLE_TS);
        assertThat(res.curve.points).hasSize(6);
        assertThat(res.curve.points.get(0).tMin).isEqualTo(5);
        assertThat(res.curve.points.get(0).valueMgDl).isWithin(1e-6).of(112.5);
        assertThat(res.curve.points.get(5).tMin).isEqualTo(30);
        assertThat(res.curve.points.get(5).valueMgDl).isWithin(1e-6).of(117.2);
    }

    @Test
    public void parsePayload_singleObjectAndUnsortedPoints_sortsAscending() {
        final String json = "{"
                + "\"device\":\"glyc-curve\","
                + "\"glycCurve\":{"
                + "  \"sample_time\":\"2026-12-30T12:00:00+00:00\","
                + "  \"points\":[{\"t_min\":20,\"value\":120},{\"t_min\":5,\"value\":110},{\"t_min\":10,\"value\":115}]"
                + "}}";

        final ExternalForecastCurve.ParseResult res =
                ExternalForecastCurve.parsePayload(json, NOW_FRESH);

        assertThat(res.curve).isNotNull();
        assertThat(res.curve.points).hasSize(3);
        assertThat(res.curve.points.get(0).tMin).isEqualTo(5);
        assertThat(res.curve.points.get(1).tMin).isEqualTo(10);
        assertThat(res.curve.points.get(2).tMin).isEqualTo(20);
    }

    @Test
    public void parsePayload_predBGsFallback_usedOnlyWhenGlycCurveAbsent() {
        final String json = "[{"
                + "\"device\":\"glyc-curve\","
                + "\"created_at\":\"2026-12-30T12:00:00Z\","
                + "\"openaps\":{\"suggested\":{\"predBGs\":{\"IOB\":[112,113,114,115,116,117,118,125]}}}"
                + "}]";

        final ExternalForecastCurve.ParseResult res =
                ExternalForecastCurve.parsePayload(json, NOW_FRESH);

        assertThat(res.errorCode).isNull();
        assertThat(res.curve).isNotNull();
        assertThat(res.curve.fromPredBGsFallback).isTrue();
        assertThat(res.curve.points).hasSize(6); // capped at +5..+30 min (indices 1..6)
        assertThat(res.curve.points.get(0).tMin).isEqualTo(5);
        assertThat(res.curve.points.get(0).valueMgDl).isWithin(1e-6).of(113.0);
        assertThat(res.curve.points.get(5).tMin).isEqualTo(30);
        assertThat(res.curve.points.get(5).valueMgDl).isWithin(1e-6).of(118.0);
    }

    @Test
    public void parsePayload_malformedGlycCurve_doesNotFallBackToPredBGs() {
        final String json = "[{"
                + "\"device\":\"glyc-curve\","
                + "\"created_at\":\"2026-12-30T12:00:00Z\","
                + "\"glycCurve\":{\"sample_time\":\"2026-12-30T12:00:00Z\",\"points\":[{\"t_min\":5,\"value\":\"bad\"}]},"
                + "\"openaps\":{\"suggested\":{\"predBGs\":{\"IOB\":[112,113,114]}}}"
                + "}]";

        final ExternalForecastCurve.ParseResult res =
                ExternalForecastCurve.parsePayload(json, NOW_FRESH);

        assertThat(res.curve).isNull();
        assertThat(res.errorCode).isEqualTo("malformed_payload");
    }

    @Test
    public void parsePayload_rejectsWrongDeviceAndMalformedAndImplausibleValues() {
        // Wrong device
        assertThat(ExternalForecastCurve.parsePayload(
                "[{\"device\":\"openaps\",\"created_at\":\"2026-12-30T12:00:00Z\",\"glycCurve\":{\"points\":[{\"t_min\":5,\"value\":110}]}}]",
                NOW_FRESH).errorCode).isEqualTo("unexpected_device");

        // Empty array
        assertThat(ExternalForecastCurve.parsePayload("[]", NOW_FRESH).errorCode).isEqualTo("no_data");

        // Empty body
        assertThat(ExternalForecastCurve.parsePayload("   ", NOW_FRESH).errorCode).isEqualTo("empty_response");

        // Invalid JSON
        assertThat(ExternalForecastCurve.parsePayload("{not json", NOW_FRESH).errorCode).isEqualTo("malformed_payload");

        // Boolean value (must not coerce to 1)
        assertThat(ExternalForecastCurve.parsePayload(
                "{\"device\":\"glyc-curve\",\"glycCurve\":{\"sample_time\":\"2026-12-30T12:00:00Z\",\"points\":[{\"t_min\":5,\"value\":true}]}}",
                NOW_FRESH).errorCode).isEqualTo("malformed_payload");

        // Implausible low (< 20 mg/dL)
        assertThat(ExternalForecastCurve.parsePayload(
                "{\"device\":\"glyc-curve\",\"glycCurve\":{\"sample_time\":\"2026-12-30T12:00:00Z\",\"points\":[{\"t_min\":5,\"value\":19.9}]}}",
                NOW_FRESH).errorCode).isEqualTo("malformed_payload");

        // Implausible high (> 600 mg/dL)
        assertThat(ExternalForecastCurve.parsePayload(
                "{\"device\":\"glyc-curve\",\"glycCurve\":{\"sample_time\":\"2026-12-30T12:00:00Z\",\"points\":[{\"t_min\":5,\"value\":600.1}]}}",
                NOW_FRESH).errorCode).isEqualTo("malformed_payload");

        // Duplicate t_min
        assertThat(ExternalForecastCurve.parsePayload(
                "{\"device\":\"glyc-curve\",\"glycCurve\":{\"sample_time\":\"2026-12-30T12:00:00Z\",\"points\":[{\"t_min\":5,\"value\":110},{\"t_min\":5,\"value\":115}]}}",
                NOW_FRESH).errorCode).isEqualTo("malformed_payload");

        // Invalid horizon (not in 5..30 step 5)
        assertThat(ExternalForecastCurve.parsePayload(
                "{\"device\":\"glyc-curve\",\"glycCurve\":{\"sample_time\":\"2026-12-30T12:00:00Z\",\"points\":[{\"t_min\":35,\"value\":110}]}}",
                NOW_FRESH).errorCode).isEqualTo("malformed_payload");
    }

    @Test
    public void parseIsoTimestampMs_supportsColonlessOffsets() {
        final long parsed = ExternalForecastCurve.parseIsoTimestampMs("2026-12-30T14:00:00+0200");
        assertThat(parsed).isEqualTo(SAMPLE_TS);
    }

    // ===== Stale-hide boundaries (parse time & render time) ======================================

    @Test
    public void staleHideBoundary_exactTenMinutesIsFresh_tenMinutesPlusOneMsIsStale() {
        final long exactTenMin = SAMPLE_TS + ExternalForecastCurve.MAX_STALE_AGE_MS;
        final ExternalForecastCurve.ParseResult atBoundary =
                ExternalForecastCurve.parsePayload(VALID_GLYCCURVE_ARRAY, exactTenMin);
        assertThat(atBoundary.curve).isNotNull();
        assertThat(ExternalForecastCurve.buildLines(atBoundary.curve, true, exactTenMin)).hasSize(1);

        final long pastBoundary = exactTenMin + 1L;
        final ExternalForecastCurve.ParseResult pastParse =
                ExternalForecastCurve.parsePayload(VALID_GLYCCURVE_ARRAY, pastBoundary);
        assertThat(pastParse.curve).isNull();
        assertThat(pastParse.errorCode).isEqualTo("stale_curve");
        assertThat(pastParse.sampleTimeMs).isEqualTo(SAMPLE_TS);

        // Render-time expiration of an already-cached curve
        assertThat(ExternalForecastCurve.buildLines(atBoundary.curve, true, pastBoundary)).isEmpty();
    }

    @Test
    public void staleHideBoundary_futureSkewBeyondTwoMinutesIsHidden() {
        final long withinFuture = SAMPLE_TS - ExternalForecastCurve.MAX_FUTURE_SKEW_MS;
        assertThat(ExternalForecastCurve.parsePayload(VALID_GLYCCURVE_ARRAY, withinFuture).curve).isNotNull();

        final long beyondFuture = withinFuture - 1L;
        final ExternalForecastCurve.ParseResult res =
                ExternalForecastCurve.parsePayload(VALID_GLYCCURVE_ARRAY, beyondFuture);
        assertThat(res.curve).isNull();
        assertThat(res.errorCode).isEqualTo("future_curve");
    }

    // ===== Gap splitting (no interpolation) & rendering ==========================================

    @Test
    public void buildLines_splitsGapsWithoutInterpolation() {
        final String gapJson = "{"
                + "\"device\":\"glyc-curve\","
                + "\"glycCurve\":{"
                + "  \"sample_time\":\"2026-12-30T12:00:00Z\","
                + "  \"points\":["
                + "    {\"t_min\":5,\"value\":110},"
                + "    {\"t_min\":10,\"value\":112},"
                + "    {\"t_min\":20,\"value\":118},"
                + "    {\"t_min\":25,\"value\":120},"
                + "    {\"t_min\":30,\"value\":122}"
                + "  ]"
                + "}}";

        final ExternalForecastCurve.ParseResult res = ExternalForecastCurve.parsePayload(gapJson, NOW_FRESH);
        assertThat(res.curve).isNotNull();

        final List<Line> lines = ExternalForecastCurve.buildLines(res.curve, true, NOW_FRESH);
        assertThat(lines).hasSize(2);

        final Line seg1 = lines.get(0);
        assertThat(seg1.getTag()).isEqualTo(ExternalForecastCurve.LINE_TAG);
        assertThat(seg1.getShape()).isEqualTo(ValueShape.DIAMOND);
        assertThat(seg1.hasLines()).isTrue();
        assertThat(seg1.hasPoints()).isTrue();
        assertThat(seg1.hasLabels()).isFalse();
        assertThat(seg1.getValues()).hasSize(2);
        assertThat(((HPointValue) seg1.getValues().get(0)).getTimeStamp()).isEqualTo(SAMPLE_TS + 5L * 60_000L);
        assertThat(((HPointValue) seg1.getValues().get(1)).getTimeStamp()).isEqualTo(SAMPLE_TS + 10L * 60_000L);

        final Line seg2 = lines.get(1);
        assertThat(seg2.hasLines()).isTrue();
        assertThat(seg2.getValues()).hasSize(3);
        assertThat(((HPointValue) seg2.getValues().get(0)).getTimeStamp()).isEqualTo(SAMPLE_TS + 20L * 60_000L);
        assertThat(((HPointValue) seg2.getValues().get(2)).getTimeStamp()).isEqualTo(SAMPLE_TS + 30L * 60_000L);
    }

    @Test
    public void buildLines_isolatedPointsDrawMarkersOnlyWithoutLines() {
        final String json = "{"
                + "\"device\":\"glyc-curve\","
                + "\"created_at\":\"2026-12-30T12:00:00Z\","
                + "\"openaps\":{\"suggested\":{\"predBGs\":{\"IOB\":[110,112,null,116,118]}}}"
                + "}";

        final ExternalForecastCurve.ParseResult res = ExternalForecastCurve.parsePayload(json, NOW_FRESH);
        assertThat(res.curve).isNotNull();

        final List<Line> lines = ExternalForecastCurve.buildLines(res.curve, true, NOW_FRESH);
        assertThat(lines).hasSize(2);
        // +5 min is isolated -> markers only, no connecting line
        assertThat(lines.get(0).getValues()).hasSize(1);
        assertThat(lines.get(0).hasLines()).isFalse();
        assertThat(lines.get(0).hasPoints()).isTrue();
        // +15 min & +20 min are contiguous -> connected segment
        assertThat(lines.get(1).getValues()).hasSize(2);
        assertThat(lines.get(1).hasLines()).isTrue();
    }

    @Test
    public void buildLines_scalesMmolUnitsCorrectly() {
        final ExternalForecastCurve.ParseResult res =
                ExternalForecastCurve.parsePayload(VALID_GLYCCURVE_ARRAY, NOW_FRESH);
        final List<Line> mmolLines = ExternalForecastCurve.buildLines(res.curve, false, NOW_FRESH);

        assertThat(mmolLines).hasSize(1);
        final PointValue first = mmolLines.get(0).getValues().get(0);
        assertThat((double) first.getY()).isWithin(0.01).of(112.5 * Constants.MGDL_TO_MMOLL);
    }

    // ===== Feature flag default OFF & BgGraphBuilder integration =================================

    @Test
    public void featureOffByDefault_noFetchAndNoDrawAndStockIdenticalBgGraphBuilder() {
        assertThat(ExternalForecastCurve.isEnabled()).isFalse();

        final long now = JoH.tsl();
        final ExternalForecastCurve.ForecastCurve freshCurve = new ExternalForecastCurve.ForecastCurve(
                now - 60_000L,
                java.util.Arrays.asList(
                        new ExternalForecastCurve.ForecastPoint(5, 115.0),
                        new ExternalForecastCurve.ForecastPoint(10, 118.0),
                        new ExternalForecastCurve.ForecastPoint(15, 120.0),
                        new ExternalForecastCurve.ForecastPoint(20, 122.0),
                        new ExternalForecastCurve.ForecastPoint(25, 124.0),
                        new ExternalForecastCurve.ForecastPoint(30, 126.0)
                ),
                false
        );
        ExternalForecastCurve.setCachedCurveForTests(freshCurve);

        // When OFF: no chart lines built, maybeRefreshAsync does nothing
        assertThat(ExternalForecastCurve.buildChartLines(true, now, now - Constants.DAY_IN_MS, now + 600_000L)).isEmpty();
        ExternalForecastCurve.maybeRefreshAsync("new data");
        assertThat(ExternalForecastCurve.getLastFetchSuccessMs()).isEqualTo(0L);
        assertThat(ExternalForecastCurve.getLastErrorCode()).isNull();

        // BgGraphBuilder with toggle OFF has zero external_forecast lines
        final long start = now - Constants.DAY_IN_MS;
        final long end = now + 600_000L;
        final BgGraphBuilder stockBuilder = new BgGraphBuilder(RuntimeEnvironment.application, start, end);
        final List<Line> stockLines = stockBuilder.defaultLines(false);
        assertThat(countExternalForecastLines(stockLines)).isEqualTo(0);

        // Toggle ON -> main chart includes external_forecast line and extends predictive_end_time
        Pref.setBoolean(ExternalForecastCurve.PREF_ENABLED, true);
        final BgGraphBuilder enabledBuilder = new BgGraphBuilder(RuntimeEnvironment.application, start, end);
        final List<Line> enabledLines = enabledBuilder.defaultLines(false);
        assertThat(countExternalForecastLines(enabledLines)).isEqualTo(1);
        assertThat(enabledBuilder.predictive_end_time * BgGraphBuilder.FUZZER)
                .isAtLeast(freshCurve.sampleTimeMs + 30L * 60_000L);

        // Preview chart cloning (Cloner.deepClone + tag switch) succeeds without exception
        assertThat(enabledBuilder.previewLineData(enabledBuilder.lineData())).isNotNull();

        // Historical chart window (yesterday) excludes live forecast curve
        final long histEnd = now - Constants.DAY_IN_MS;
        final long histStart = histEnd - Constants.DAY_IN_MS;
        assertThat(ExternalForecastCurve.buildChartLines(true, now, histStart, histEnd)).isEmpty();

        // Simple mode (widgets/notifications) still excludes external_forecast even when enabled
        final BgGraphBuilder simpleBuilder = new BgGraphBuilder(RuntimeEnvironment.application, start, end);
        final List<Line> simpleLines = simpleBuilder.defaultLines(true);
        assertThat(countExternalForecastLines(simpleLines)).isEqualTo(0);
    }

    @Test
    public void parsePayload_malformedGlycCurveSampleTime_failsClosedEvenIfCreatedAtValid() {
        final String json = "{"
                + "\"device\":\"glyc-curve\","
                + "\"created_at\":\"2026-12-30T12:00:00Z\","
                + "\"glycCurve\":{\"sample_time\":\"not-a-timestamp\",\"points\":[{\"t_min\":5,\"value\":112}]}"
                + "}";

        final ExternalForecastCurve.ParseResult res =
                ExternalForecastCurve.parsePayload(json, NOW_FRESH);

        assertThat(res.curve).isNull();
        assertThat(res.errorCode).isEqualTo("missing_sample_time");
    }

    // ===== Nightscout URL / auth sanitization & fetch isolation ==================================

    @Test
    public void parseNightscoutTarget_stripsCredentialsAndHashesApiSecret() {
        final ExternalForecastCurve.NightscoutTarget target =
                ExternalForecastCurve.parseNightscoutTarget(
                        "https://my-super-secret@ns.example.org/api/v1/ https://ignored@second.example.org/api/v1/");

        assertThat(target.isValid()).isTrue();
        assertThat(target.requestUrl.toString())
                .isEqualTo("https://ns.example.org/api/v1/devicestatus.json?find%5Bdevice%5D=glyc-curve&count=1");
        assertThat(target.requestUrl.username()).isEmpty();
        assertThat(target.requestUrl.password()).isEmpty();
        assertThat(target.requestUrl.toString()).doesNotContain("my-super-secret");
        assertThat(target.apiSecretSha1).isEqualTo(ExternalForecastCurve.sha1Hex("my-super-secret"));
        assertThat(target.apiSecretSha1).hasLength(40);
    }

    @Test
    public void parseNightscoutTarget_supportsSubpathAndTokenFallbackAndRejectsInsecureOrPlaceholder() {
        // Subpath without trailing slash
        final ExternalForecastCurve.NightscoutTarget subpath =
                ExternalForecastCurve.parseNightscoutTarget("https://pass@ns.example.org/sub/api/v1");
        assertThat(subpath.isValid()).isTrue();
        assertThat(subpath.requestUrl.encodedPath()).isEqualTo("/sub/api/v1/devicestatus.json");

        // Token query auth when userInfo absent
        final ExternalForecastCurve.NightscoutTarget tokenTarget =
                ExternalForecastCurve.parseNightscoutTarget("https://ns.example.org/api/v1/?token=viewer-abc123");
        assertThat(tokenTarget.isValid()).isTrue();
        assertThat(tokenTarget.apiSecretSha1).isNull();
        assertThat(tokenTarget.requestUrl.queryParameter("token")).isEqualTo("viewer-abc123");
        assertThat(tokenTarget.requestUrl.queryParameter("find[device]")).isEqualTo("glyc-curve");

        // Stock placeholder rejected
        assertThat(ExternalForecastCurve.parseNightscoutTarget(
                "https://yourpassphrase@{YOUR-SITE}.azurewebsites.net/api/v1/").errorCode)
                .isEqualTo("not_configured");

        // HTTP rejected
        assertThat(ExternalForecastCurve.parseNightscoutTarget(
                "http://secret@ns.example.org/api/v1/").errorCode)
                .isEqualTo("https_required");

        // Malformed rejected
        assertThat(ExternalForecastCurve.parseNightscoutTarget("not a url").errorCode)
                .isEqualTo("invalid_url");
    }

    @Test
    public void fetchOnce_isolatesFailuresClearsCacheFailClosedAndSanitizesStatus() {
        final String secretBase = "https://topSecretPassphrase99@private-ns.example.org/api/v1/";

        // 1. Successful fetch populates cache
        final boolean changed1 = ExternalForecastCurve.fetchOnce(
                secretBase,
                NOW_FRESH,
                target -> new ExternalForecastCurve.HttpResult(200, VALID_GLYCCURVE_ARRAY, null));
        assertThat(changed1).isTrue();
        assertThat(ExternalForecastCurve.getCachedCurve()).isNotNull();
        assertThat(ExternalForecastCurve.getLastErrorCode()).isNull();

        // 2. Identical fetch reports unchanged
        final boolean changed2 = ExternalForecastCurve.fetchOnce(
                secretBase,
                NOW_FRESH + 1000L,
                target -> new ExternalForecastCurve.HttpResult(200, VALID_GLYCCURVE_ARRAY, null));
        assertThat(changed2).isFalse();

        // 3. Network timeout clears cached curve (fail-closed) and records safe error code
        final boolean changed3 = ExternalForecastCurve.fetchOnce(
                secretBase,
                NOW_FRESH + 2000L,
                target -> new ExternalForecastCurve.HttpResult(0, null, "timeout"));
        assertThat(changed3).isTrue();
        assertThat(ExternalForecastCurve.getCachedCurve()).isNull();
        assertThat(ExternalForecastCurve.getLastErrorCode()).isEqualTo("timeout");

        // 4. Redirect blocked
        ExternalForecastCurve.fetchOnce(
                secretBase,
                NOW_FRESH + 3000L,
                target -> new ExternalForecastCurve.HttpResult(302, null, null));
        assertThat(ExternalForecastCurve.getLastErrorCode()).isEqualTo("redirect_blocked");

        // 5. HTTP 401
        ExternalForecastCurve.fetchOnce(
                secretBase,
                NOW_FRESH + 4000L,
                target -> new ExternalForecastCurve.HttpResult(401, null, null));
        assertThat(ExternalForecastCurve.getLastErrorCode()).isEqualTo("http_401");

        // 6. Status summary never leaks secret or URL
        final String status = ExternalForecastCurve.formatStatusSummary(true, NOW_FRESH + 4000L);
        assertThat(status).contains("Error: http_401");
        assertThat(status).doesNotContain("topSecretPassphrase99");
        assertThat(status).doesNotContain("private-ns.example.org");
        assertThat(status).doesNotContain("https://");

        // 7. Disabled status
        assertThat(ExternalForecastCurve.formatStatusSummary(false, NOW_FRESH))
                .isEqualTo("Disabled (off by default)");
    }

    @Test
    public void readBoundedUtf8_rejectsOversizedResponses() throws Exception {
        final byte[] okBytes = "hello".getBytes(StandardCharsets.UTF_8);
        assertThat(ExternalForecastCurve.readBoundedUtf8(new ByteArrayInputStream(okBytes), 5))
                .isEqualTo("hello");

        final byte[] tooLarge = new byte[ExternalForecastCurve.MAX_RESPONSE_BYTES + 1];
        assertThat(ExternalForecastCurve.readBoundedUtf8(
                new ByteArrayInputStream(tooLarge), ExternalForecastCurve.MAX_RESPONSE_BYTES))
                .isNull();
    }

    private static int countExternalForecastLines(final List<Line> lines) {
        int count = 0;
        for (Line line : lines) {
            if (ExternalForecastCurve.LINE_TAG.equals(line.getTag())) {
                count++;
            }
        }
        return count;
    }
}
